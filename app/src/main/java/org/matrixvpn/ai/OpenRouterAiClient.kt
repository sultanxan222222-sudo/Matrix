package org.matrixvpn.ai

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Network AI adapter for MATRIX. Uses OpenRouter's OpenAI-compatible API.
 * No model weights are bundled or kept in memory. The API key is encrypted
 * with an Android Keystore AES-GCM key and never written to source/build config.
 */
class OpenRouterAiClient(context: Context) : Closeable {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("matrix_ai_secure", Context.MODE_PRIVATE)
    private val executor = Executors.newSingleThreadExecutor()
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()
    @Volatile private var closed = false

    fun hasApiKey(): Boolean = !readApiKey().isNullOrBlank()

    fun saveApiKey(value: String) {
        require(value.startsWith("sk-or-") && value.length in 20..300) {
            "Проверьте формат ключа OpenRouter."
        }
        prefs.edit().putString(KEY_PREF, encrypt(value)).apply()
    }

    fun clearApiKey() { prefs.edit().remove(KEY_PREF).apply() }

    fun chat(message: String): CompletableFuture<String> = submit {
        require(message.isNotBlank() && message.length <= 6000) { "Сообщение пустое или слишком длинное." }
        val system = """Ты — MATRIX AI, помощник приложения MATRIX VPN. Отвечай по-русски, кратко и точно.
Помогай диагностировать VPN, анализировать предоставленные показатели и объяснять настройки.
Не утверждай, что подключился к серверу или изменил VPN: это делает только приложение.
Не проси и не раскрывай приватные ключи, пароли и токены. Не выдумывай измерения."""
        complete(listOf(
            JSONObject().put("role", "system").put("content", system),
            JSONObject().put("role", "user").put("content", message)
        ))
    }

    /** Returns the model's raw JSON recommendation; the host must validate every field. */
    fun assess(observationJson: String): CompletableFuture<String> = submit {
        require(observationJson.length <= 64 * 1024) { "Слишком большой сетевой отчёт." }
        val system = """Ты — модуль ранжирования MATRIX VPN. Выбери один profile_id только из candidate_profile_ids.
Верни только JSON: {"action":"PROPOSE_FAILOVER" или "CONNECT_PROFILE","profile_id":"...","confidence":0.0,"reason":"..."}.
Используй только измеренные показатели. Не выдумывай скорость/задержку. Если данных недостаточно, confidence должен быть ниже 0.60."""
        complete(listOf(
            JSONObject().put("role", "system").put("content", system),
            JSONObject().put("role", "user").put("content", observationJson)
        ), jsonMode = true)
    }

    private fun complete(messages: List<JSONObject>, jsonMode: Boolean = false): String {
        val key = readApiKey() ?: throw IllegalStateException("Добавьте API-ключ OpenRouter в настройках MATRIX AI.")
        val models = listOf(
            "qwen/qwen3-4b:free",
            "meta-llama/llama-3.3-70b-instruct:free",
            "google/gemma-3-12b-it:free"
        )
        var lastError = "Бесплатные модели сейчас недоступны."
        for (model in models) {
            val body = JSONObject()
                .put("model", model)
                .put("messages", JSONArray(messages))
                .put("temperature", 0.2)
                .put("max_tokens", 700)
            if (jsonMode) body.put("response_format", JSONObject().put("type", "json_object"))
            val request = Request.Builder()
                .url("https://openrouter.ai/api/v1/chat/completions")
                .header("Authorization", "Bearer $key")
                .header("HTTP-Referer", "https://github.com/sultanxan222222-sudo/Matrix")
                .header("X-Title", "MATRIX VPN")
                .post(body.toString().toRequestBody(JSON))
                .build()
            try {
                http.newCall(request).execute().use { response ->
                    val raw = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        val root = JSONObject(raw)
                        return root.getJSONArray("choices").getJSONObject(0)
                            .getJSONObject("message").getString("content").trim()
                    }
                    lastError = when (response.code) {
                        401, 403 -> "OpenRouter отклонил API-ключ. Проверьте ключ."
                        402 -> "Для этой модели требуется платный доступ. Попробуйте позже."
                        429 -> "Бесплатный лимит OpenRouter исчерпан или превышена частота запросов."
                        else -> "OpenRouter: HTTP ${response.code}."
                    }
                    // Retry another free model only for model/provider availability and rate limits.
                    if (response.code !in listOf(404, 408, 429, 502, 503, 504)) break
                }
            } catch (e: Exception) {
                lastError = "Не удалось связаться с OpenRouter: ${e.message ?: "ошибка сети"}"
            }
        }
        throw IllegalStateException(lastError)
    }

    private fun submit(block: () -> String): CompletableFuture<String> {
        val result = CompletableFuture<String>()
        if (closed) return result.apply { completeExceptionally(IllegalStateException("AI-клиент закрыт.")) }
        executor.execute {
            try { result.complete(block()) }
            catch (e: Throwable) { result.completeExceptionally(e) }
        }
        return result
    }

    private fun readApiKey(): String? = runCatching {
        prefs.getString(KEY_PREF, null)?.let(::decrypt)
    }.getOrNull()

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String {
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        val iv = bytes.copyOfRange(0, 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
    }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(
            KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }

    override fun close() { closed = true; executor.shutdownNow(); http.dispatcher.cancelAll() }

    companion object {
        private const val KEY_ALIAS = "matrix.openrouter.api-key.v1"
        private const val KEY_PREF = "openrouter_key_encrypted"
        private val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
