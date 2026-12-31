package org.matrixvpn.proxy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.matrixvpn.MainActivity
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Executors

/**
 * Independent Android VPN service backed by hev-socks5-tunnel.
 * It does not read, modify, or depend on an OpenVPN/WireGuard profile.
 */
class ProxyVpnService : VpnService() {
    private val worker = Executors.newSingleThreadExecutor()
    private var tun: ParcelFileDescriptor? = null
    private var engine: HevSocks5Tunnel? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "MATRIX • Proxy Engine", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val host = intent.getStringExtra(EXTRA_HOST).orEmpty()
                val port = intent.getIntExtra(EXTRA_PORT, 0)
                val username = intent.getStringExtra(EXTRA_USERNAME).orEmpty()
                val password = intent.getStringExtra(EXTRA_PASSWORD).orEmpty()
                startForeground(NOTIFICATION_ID, notification("Подключение SOCKS5…"))
                publish(STATE_CONNECTING, "Запуск независимого SOCKS5-туннеля…")
                worker.execute { startTunnel(host, port, username, password) }
            }
            ACTION_STOP -> worker.execute { stopTunnel("Прокси отключён.") }
        }
        return START_NOT_STICKY
    }

    private fun startTunnel(host: String, port: Int, username: String, password: String) {
        try {
            require(host.isNotBlank() && port in 1..65535) { "Неверный адрес SOCKS5-сервера." }
            stopEngineOnly()
            val resolved = InetAddress.getAllByName(host).firstOrNull { it is Inet4Address }
                ?: error("SOCKS5-сервер не имеет доступного IPv4-адреса.")
            val builder = Builder()
                .setSession("MATRIX • Standalone SOCKS5")
                .setMtu(1500)
                .addAddress("198.18.0.1", 15)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("1.1.1.1")
                .addDnsServer("8.8.8.8")
            if (Build.VERSION.SDK_INT >= 33) {
                builder.excludeRoute(android.net.IpPrefix(resolved, 32))
            }
            val descriptor = builder.establish() ?: error("Android не разрешил создать VPN-интерфейс.")
            tun = descriptor
            val config = buildString {
                appendLine("tunnel:")
                appendLine("  name: tun0")
                appendLine("  mtu: 1500")
                appendLine("  ipv4: 198.18.0.1")
                appendLine("  icmp: 'off'")
                appendLine("socks5:")
                appendLine("  address: ${resolved.hostAddress}")
                appendLine("  port: $port")
                appendLine("  udp: 'udp'")
                if (username.isNotBlank()) appendLine("  username: ${yaml(username)}")
                if (password.isNotBlank()) appendLine("  password: ${yaml(password)}")
                appendLine("misc:")
                appendLine("  log-level: warn")
            }
            val configFile = File(cacheDir, "matrix-socks5.yml").apply { writeText(config) }
            val fd = descriptor.detachFd()
            val native = HevSocks5Tunnel()
            engine = native
            if (!native.TProxyStartService(configFile.absolutePath, fd)) {
                runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
                error("HEV не смог запустить SOCKS5-туннель.")
            }
            Thread.sleep(900)
            if (!native.TProxyIsRunning()) error("SOCKS5-туннель завершился сразу после запуска.")
            publish(STATE_CONNECTED, "SOCKS5-туннель запущен через ${resolved.hostAddress}:$port.")
            getSystemService(NotificationManager::class.java).notify(
                NOTIFICATION_ID, notification("SOCKS5-туннель активен")
            )
        } catch (error: Throwable) {
            stopEngineOnly()
            publish(STATE_ERROR, error.message ?: "Ошибка независимого прокси-туннеля.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopTunnel(message: String) {
        try {
            stopEngineOnly()
            publish(STATE_DISCONNECTED, message)
        } catch (error: Throwable) {
            publish(STATE_ERROR, error.message ?: "Не удалось остановить прокси.")
        } finally {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopEngineOnly() {
        val active = engine
        engine = null
        if (active != null) runCatching { active.TProxyStopService() }
        tun?.let { runCatching { it.close() } }
        tun = null
    }

    private fun yaml(value: String): String =
        "'" + value.replace("'", "''").replace("\n", "").replace("\r", "") + "'"

    private fun publish(state: String, message: String) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putString(KEY_STATE, state).putString(KEY_MESSAGE, message.take(1200)).apply()
        sendBroadcast(
            Intent(ACTION_STATUS).setPackage(packageName)
                .putExtra(EXTRA_STATE, state).putExtra(EXTRA_MESSAGE, message)
        )
    }

    private fun notification(message: String): Notification {
        val open = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("MATRIX • Proxy Engine")
            .setContentText(message)
            .setContentIntent(open)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    override fun onRevoke() {
        worker.execute { stopTunnel("Доступ VPN отозван Android.") }
        super.onRevoke()
    }

    override fun onDestroy() {
        runCatching { engine?.TProxyStopService() }
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "org.matrixvpn.proxy.START"
        const val ACTION_STOP = "org.matrixvpn.proxy.STOP"
        const val ACTION_STATUS = "org.matrixvpn.proxy.STATUS"
        const val EXTRA_HOST = "socks5_host"
        const val EXTRA_PORT = "socks5_port"
        const val EXTRA_USERNAME = "socks5_username"
        const val EXTRA_PASSWORD = "socks5_password"
        const val EXTRA_STATE = "proxy_state"
        const val EXTRA_MESSAGE = "proxy_message"
        const val STATE_CONNECTING = "CONNECTING"
        const val STATE_CONNECTED = "CONNECTED"
        const val STATE_DISCONNECTED = "DISCONNECTED"
        const val STATE_ERROR = "ERROR"
        private const val PREFS = "matrix_proxy_session"
        private const val KEY_STATE = "state"
        private const val KEY_MESSAGE = "message"
        private const val CHANNEL_ID = "matrix_proxy_engine"
        private const val NOTIFICATION_ID = 4318

        fun start(context: Context, host: String, port: Int, username: String = "", password: String = "") {
            val intent = Intent(context, ProxyVpnService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_HOST, host)
                putExtra(EXTRA_PORT, port)
                putExtra(EXTRA_USERNAME, username)
                putExtra(EXTRA_PASSWORD, password)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, ProxyVpnService::class.java).setAction(ACTION_STOP))
        }

        fun currentState(context: Context): String =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_STATE, STATE_DISCONNECTED) ?: STATE_DISCONNECTED
    }
}
