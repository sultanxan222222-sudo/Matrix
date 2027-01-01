package org.matrixvpn.network

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.amnezia.awg.crypto.KeyPair
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class GeneratedWarpProfile(val name: String, val content: String)

/**
 * Independent basic WARP registration fallback.
 *
 * It registers a client directly with Cloudflare's consumer registration API, enables WARP,
 * and builds ordinary WireGuard profiles from the returned peer/address data. It does not
 * add Amnezia obfuscation and cannot make a WARP endpoint work when the carrier blocks it.
 */
object CloudflareWarpRegistrationClient {
    private const val API = "https://api.cloudflareclient.com/v0i1909051800"
    private const val USER_AGENT = "okhttp/3.12.1"
    private const val MAX_RESPONSE_CHARS = 2 * 1024 * 1024
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun generateProfiles(maxProfiles: Int = 3): List<GeneratedWarpProfile> {
        require(maxProfiles in 1..3) { "Допускается создать от 1 до 3 профилей." }
        val keys = KeyPair()
        val registrationBody = JSONObject()
            .put("install_id", "")
            .put("tos", java.time.Instant.now().toString())
            .put("key", keys.publicKey.toBase64())
            .put("fcm_token", "")
            .put("type", "ios")
            .put("locale", "en_US")

        val registered = request("POST", "$API/reg", registrationBody, null)
        val result = registered.optJSONObject("result")
            ?: throw IOException("Cloudflare не вернул данные регистрации.")
        val id = result.optString("id").takeIf { it.isNotBlank() }
            ?: throw IOException("В ответе Cloudflare отсутствует ID регистрации.")
        val token = result.optString("token").takeIf { it.isNotBlank() }
            ?: throw IOException("В ответе Cloudflare отсутствует токен регистрации.")

        request("PATCH", "$API/reg/$id", JSONObject().put("warp_enabled", true), token)
        val refreshed = runCatching { request("GET", "$API/reg/$id", null, token) }.getOrNull()
        val config = refreshed?.optJSONObject("result")?.optJSONObject("config")
            ?: result.optJSONObject("config")
            ?: throw IOException("Cloudflare не вернул параметры туннеля.")

        val iface = config.optJSONObject("interface")
            ?: throw IOException("В конфигурации Cloudflare отсутствует интерфейс.")
        val addresses = iface.optJSONObject("addresses")
            ?: throw IOException("Cloudflare не вернул адреса клиента.")
        val ipv4 = addresses.optString("v4")
        require(isValidIpv4(ipv4)) { "Cloudflare вернул некорректный IPv4-адрес." }
        val ipv6 = addresses.optString("v6").takeIf(::isValidIpv6)

        val peers = config.optJSONArray("peers")
        val peer = peers?.optJSONObject(0)
            ?: throw IOException("Cloudflare не вернул серверный узел.")
        val publicKey = peer.optString("public_key").ifBlank {
            "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo="
        }
        require(runCatching { org.amnezia.awg.crypto.Key.fromBase64(publicKey) }.isSuccess) {
            "Cloudflare вернул некорректный публичный ключ."
        }

        val endpoint = peer.optJSONObject("endpoint")
        val hostCandidate = endpoint?.optString("host").orEmpty()
        val ipv4Candidate = endpoint?.optString("v4").orEmpty()
        val host = when {
            isValidHost(hostCandidate) -> hostCandidate
            isValidIpv4(ipv4Candidate) -> ipv4Candidate
            else -> "engage.cloudflareclient.com"
        }
        val portsJson = endpoint?.optJSONArray("ports")
        val allowedPorts = setOf(2408, 500, 1701, 4500)
        val ports = buildList {
            if (portsJson != null) {
                for (i in 0 until portsJson.length()) {
                    val port = portsJson.optInt(i, -1)
                    if (port in allowedPorts && port !in this) add(port)
                }
            }
            if (isEmpty()) addAll(listOf(2408, 500, 1701, 4500))
        }
        // Keep both the API-provided endpoint and the WARP hostname as alternatives:
        // some networks resolve the hostname to a blocked anycast address.
        val hosts = listOf(host, ipv4Candidate, "engage.cloudflareclient.com")
            .filter(::isValidHost)
            .distinct()
        val endpointVariants = buildList {
            for (port in ports) for (candidateHost in hosts) add(candidateHost to port)
        }.distinct().take(maxProfiles)

        val privateKey = keys.privateKey.toBase64()
        val addressLine = if (ipv6 != null) "$ipv4/32, $ipv6/128" else "$ipv4/32"
        val allowedIps = if (ipv6 != null) "0.0.0.0/0, ::/0" else "0.0.0.0/0"
        return endpointVariants.mapIndexed { index, variant ->
            val (endpointHost, port) = variant
            val text = buildString {
                appendLine("[Interface]")
                appendLine("PrivateKey = $privateKey")
                appendLine("Address = $addressLine")
                appendLine("DNS = 1.1.1.1, 1.0.0.1")
                appendLine("MTU = 1280")
                appendLine()
                appendLine("[Peer]")
                appendLine("PublicKey = $publicKey")
                appendLine("AllowedIPs = $allowedIps")
                appendLine("Endpoint = $endpointHost:$port")
                append("PersistentKeepalive = 25")
            }
            GeneratedWarpProfile("WARP Direct • $endpointHost:$port • ${index + 1}", text)
        }
    }

    private fun request(method: String, url: String, payload: JSONObject?, token: String?): JSONObject {
        val body = payload?.toString()?.toRequestBody(jsonType)
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
        if (!token.isNullOrBlank()) builder.header("Authorization", "Bearer $token")
        when (method) {
            "POST" -> builder.post(body ?: "{}".toRequestBody(jsonType))
            "PATCH" -> builder.patch(body ?: "{}".toRequestBody(jsonType))
            "GET" -> builder.get()
            else -> throw IllegalArgumentException("Unsupported HTTP method.")
        }
        val request = builder.build()
        var lastError: IOException? = null
        for (attempt in 0..2) {
            val response = try {
                http.newCall(request).execute()
            } catch (error: IOException) {
                lastError = error
                if (attempt == 2) throw error
                Thread.sleep(450L shl attempt)
                continue
            }
            try {
                val responseText = response.body?.string().orEmpty()
                if (responseText.length > MAX_RESPONSE_CHARS) {
                    throw IOException("Ответ Cloudflare слишком большой.")
                }
                if (!response.isSuccessful) {
                    val reason = runCatching { JSONObject(responseText).optString("message") }.getOrNull().orEmpty()
                    val error = IOException("Cloudflare API: HTTP ${response.code}" +
                        (reason.takeIf { it.isNotBlank() }?.let { " • ${it.take(180)}" } ?: ""))
                    val retryable = response.code == 408 || response.code == 429 ||
                        response.code in 500..599
                    if (retryable && attempt < 2) {
                        lastError = error
                        val retryAfter = response.header("Retry-After")?.toLongOrNull()
                            ?.coerceIn(1L, 4L)?.times(1_000L)
                        Thread.sleep(retryAfter ?: (450L shl attempt))
                        continue
                    }
                    throw error
                }
                return JSONObject(responseText)
            } finally {
                response.close()
            }
        }
        throw lastError ?: IOException("Cloudflare API не ответил.")
    }

    private fun isValidIpv4(value: String): Boolean {
        val parts = value.split(".")
        return parts.size == 4 && parts.all {
            it.matches(Regex("\\d{1,3}")) && (it.toIntOrNull() ?: -1) in 0..255
        }
    }

    private fun isValidIpv6(value: String): Boolean =
        value.contains(':') && value.matches(Regex("[0-9a-fA-F:]+"))

    private fun isValidHost(value: String): Boolean =
        value.length in 1..253 && value.matches(Regex("[A-Za-z0-9.-]+")) &&
            !value.startsWith(".") && !value.endsWith(".")
}
