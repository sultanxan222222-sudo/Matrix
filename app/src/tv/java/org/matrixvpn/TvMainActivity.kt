package org.matrixvpn

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.VpnService
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.amnezia.awg.backend.GoBackend
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.backend.TunnelActionHandler
import org.amnezia.awg.backend.Tunnel.State
import org.amnezia.awg.config.Config
import java.io.ByteArrayInputStream

/** Remote-first MATRIX interface; mobile activity remains unchanged. */
class TvMainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var connect: Button
    private var config: Config? = null
    private var isUp = false
    private var busy = false
    private val vpnRequest = 5101
    private val pickerRequest = 5102
    private val actions = object : TunnelActionHandler {
        override fun runPreUp(scripts: MutableCollection<String>) {}
        override fun runPostUp(scripts: MutableCollection<String>) {}
        override fun runPreDown(scripts: MutableCollection<String>) {}
        override fun runPostDown(scripts: MutableCollection<String>) {}
    }
    private val backend by lazy { GoBackend(applicationContext, actions) }
    private val tunnel = object : Tunnel {
        override fun getName() = "matrix-tv"
        override fun onStateChange(state: State) {
            runOnUiThread {
                isUp = state == State.UP
                status.text = if (isUp) "ЗАЩИЩЁННОЕ СОЕДИНЕНИЕ\nVPN-туннель активен" else "СОЕДИНЕНИЕ ОТКЛЮЧЕНО"
                updateConnectButton()
            }
        }
        override fun isIpv4ResolutionPreferred() = true
        override fun isMetered() = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(2, 10, 6)
        window.navigationBarColor = Color.rgb(2, 10, 6)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(56), dp(28), dp(56), dp(28))
            setBackgroundColor(Color.rgb(2, 10, 6))
        }
        val title = TextView(this).apply {
            text = "MATRIX VPN"
            textSize = 38f
            letterSpacing = .16f
            setTextColor(Color.rgb(0, 255, 92))
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = "TELEVISION EDITION  •  REMOTE CONTROL"
            textSize = 13f
            letterSpacing = .12f
            setTextColor(Color.rgb(105, 190, 130))
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(26))
        }
        status = TextView(this).apply {
            text = "СОЕДИНЕНИЕ ОТКЛЮЧЕНО\nИмпортируйте профиль WireGuard / AmneziaWG"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(18), dp(20), dp(18), dp(20))
            setBackgroundColor(Color.rgb(9, 28, 17))
        }
        root.addView(title, matchWrap())
        root.addView(subtitle, matchWrap())
        root.addView(status, LinearLayout.LayoutParams(dp(720), ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(20) })
        val importFile = tvButton("ИМПОРТИРОВАТЬ ФАЙЛ VPN") { chooseProfile() }
        val paste = tvButton("ВСТАВИТЬ КОНФИГУРАЦИЮ") { pasteProfile() }
        val warp = tvButton("ПОЛУЧИТЬ ПРОФИЛЬ WARP") { fetchWarp() }
        connect = tvButton("ПОДКЛЮЧИТЬ VPN") { connectOrDisconnect() }
        connect.isEnabled = false
        listOf(importFile, paste, warp, connect).forEach {
            root.addView(it, LinearLayout.LayoutParams(dp(560), dp(58)).apply { bottomMargin = dp(10) })
        }
        val foot = TextView(this).apply {
            text = "Управление стрелками и кнопкой OK на пульте  •  MATRIX VPN"
            textSize = 12f
            setTextColor(Color.rgb(100, 145, 112))
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, 0)
        }
        root.addView(foot, matchWrap())
        setContentView(ScrollView(this).apply { isFillViewport = true; addView(root) })
        importFile.requestFocus()
    }

    private fun tvButton(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        textSize = 15f
        isAllCaps = false
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.rgb(0, 105, 48))
        isFocusable = true
        isFocusableInTouchMode = true
        setOnClickListener { action() }
        setOnFocusChangeListener { view, focused ->
            view.setBackgroundColor(if (focused) Color.rgb(0, 175, 75) else Color.rgb(0, 105, 48))
            view.scaleX = if (focused) 1.035f else 1f
            view.scaleY = if (focused) 1.035f else 1f
        }
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private fun updateConnectButton() {
        connect.text = if (isUp) "ОТКЛЮЧИТЬ VPN" else "ПОДКЛЮЧИТЬ VPN"
        connect.isEnabled = config != null && !busy
    }
    private fun chooseProfile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, pickerRequest)
    }
    private fun pasteProfile() {
        val field = EditText(this).apply { hint = "[Interface] ... [Peer] ..."; minLines = 7; gravity = Gravity.TOP }
        AlertDialog.Builder(this).setTitle("Импорт профиля").setView(field)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Проверить") { _, _ -> acceptProfile(field.text.toString()) }.show()
    }
    private fun fetchWarp() {
        status.text = "ЗАПРАШИВАЮ ПРОФИЛЬ WARP…"
        busy = true
        updateConnectButton()
        Thread {
            var connection: java.net.HttpURLConnection? = null
            try {
                connection = (java.net.URL("https://awgconfig.com/api/warp?mode=legacy&count=1&dns=cloudflare").openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 15000; readTimeout = 20000
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "MATRIX-VPN-TV/0.5.1")
                }
                val code = connection.responseCode
                require(code in 200..299) { "Сервис WARP ответил HTTP $code" }
                val json = org.json.JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                var encoded = json.optString("content")
                if (encoded.isBlank()) encoded = json.optJSONArray("configs")?.optJSONObject(0)?.optString("content").orEmpty()
                require(encoded.isNotBlank()) { "Профиль не получен" }
                val decoded = try { android.util.Base64.decode(encoded, android.util.Base64.DEFAULT) } catch (_: Exception) { encoded.toByteArray() }
                runOnUiThread { busy = false; acceptProfile(String(decoded, Charsets.UTF_8)) }
            } catch (e: Exception) {
                runOnUiThread { busy = false; updateConnectButton(); showError("WARP недоступен", e.message ?: "Не удалось получить профиль.") }
            } finally { connection?.disconnect() }
        }.start()
    }
    private fun acceptProfile(text: String) {
        try {
            require(text.length <= 2_000_000 && text.contains("[Interface]", true) && text.contains("[Peer]", true)) {
                "Нужен полный профиль WireGuard / AmneziaWG."
            }
            config = Config.parse(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))
            status.text = "ПРОФИЛЬ ПРИНЯТ\nГотов к подключению"
            updateConnectButton()
        } catch (e: Exception) {
            config = null; updateConnectButton()
            showError("Профиль не принят", e.message ?: "Проверьте конфигурацию.")
        }
    }
    private fun connectOrDisconnect() {
        if (busy) return
        if (!isUp && config == null) return
        if (!isUp) {
            val permission = VpnService.prepare(this)
            if (permission != null) startActivityForResult(permission, vpnRequest) else startTunnel()
        } else {
            busy = true; updateConnectButton()
            Thread {
                try { backend.setState(tunnel, State.DOWN, null) }
                catch (e: Exception) { runOnUiThread { showError("Ошибка отключения", e.message ?: "Не удалось отключить VPN.") } }
                finally { runOnUiThread { busy = false; updateConnectButton() } }
            }.start()
        }
    }
    private fun startTunnel() {
        val selected = config ?: return
        busy = true; status.text = "ПОДКЛЮЧЕНИЕ…"; updateConnectButton()
        Thread {
            try {
                backend.setState(tunnel, State.UP, selected)
                runOnUiThread { status.text = "VPN-ТУННЕЛЬ ЗАПУЩЕН\nПроверка внешнего соединения не подтверждает handshake." }
            } catch (e: Exception) {
                runOnUiThread { showError("Не удалось подключиться", e.message ?: "Проверьте профиль и разрешение Android.") }
            } finally { runOnUiThread { busy = false; updateConnectButton() } }
        }.start()
    }
    private fun showError(title: String, message: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("OK", null).show()
    }
    @Deprecated("Android document and VPN permission result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        if (requestCode == vpnRequest) startTunnel()
        if (requestCode == pickerRequest) {
            val uri = data?.data ?: return
            try {
                val content = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    ?: throw IllegalArgumentException("Файл не удалось прочитать.")
                acceptProfile(content)
            } catch (e: Exception) { showError("Ошибка импорта", e.message ?: "Не удалось открыть файл.") }
        }
    }
}