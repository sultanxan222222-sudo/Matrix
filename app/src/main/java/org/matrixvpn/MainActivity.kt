package org.matrixvpn

import android.app.Activity
import android.animation.ObjectAnimator
import android.app.AlertDialog
import android.content.Intent
import android.content.ClipboardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Animatable
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.amnezia.awg.backend.GoBackend
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.backend.TunnelActionHandler
import org.amnezia.awg.backend.Tunnel.State
import org.amnezia.awg.config.Config
import org.matrixvpn.network.NetworkWatcher
import org.matrixvpn.network.TunnelConnectivityProbe
import org.matrixvpn.network.DownloadSpeedProbe
import org.matrixvpn.network.CloudflareWarpRegistrationClient
import org.matrixvpn.network.PublicHttpConnectProxyScout
import org.matrixvpn.update.MatrixReleaseUpdater
import org.matrixvpn.caravan.OpenVpnRouteScout
import org.matrixvpn.caravan.RelayProbeStatus
import org.matrixvpn.caravan.RelayProbeTarget
import org.matrixvpn.profile.OpenVpnHttpProxy
import org.matrixvpn.profile.ImportedVpnProfile
import org.matrixvpn.profile.VpnProfileInspector
import org.matrixvpn.profile.SecureProfileVault
import org.matrixvpn.vpn.MatrixVpnService
import androidx.core.content.ContextCompat
import org.matrixvpn.recovery.NodeHealthStore
import org.matrixvpn.recovery.TunnelQuality
import org.matrixvpn.recovery.TunnelQualityTracker
import org.matrixvpn.ai.GarlicProfileSelector
import org.matrixvpn.ai.GarlicModelPackInstaller
import java.io.ByteArrayInputStream
import java.io.File
import java.lang.ref.WeakReference

private const val QUALITY_INTERVAL_MS = 30_000L
private const val QUALITY_FIRST_PROBE_DELAY_MS = 4_000L
private const val DOWNLOAD_PROBE_INTERVAL_MS = 10 * 60_000L
private const val MAX_CROSS_ENGINE_CANDIDATES = 12
private const val MAX_VPN_GATE_AUTO_CANDIDATES = 6

private object MatrixWireGuardSession {
    @Volatile var backend: GoBackend? = null
    @Volatile private var activityRef: WeakReference<MainActivity>? = null

    val actions = object : TunnelActionHandler {
        override fun runPreUp(scripts: MutableCollection<String>) {}
        override fun runPostUp(scripts: MutableCollection<String>) {}
        override fun runPreDown(scripts: MutableCollection<String>) {}
        override fun runPostDown(scripts: MutableCollection<String>) {}
    }

    // One stable Tunnel identity is required because GoBackend tracks the active tunnel by object identity.
    val tunnel = object : Tunnel {
        override fun getName(): String = "matrix"
        override fun onStateChange(newState: State) {
            activityRef?.get()?.handleWireGuardStateChange(newState)
        }
        override fun isIpv4ResolutionPreferred(): Boolean = true
        override fun isMetered(): Boolean = false
    }

    fun attach(activity: MainActivity) {
        activityRef = WeakReference(activity)
    }

    fun detach(activity: MainActivity) {
        if (activityRef?.get() === activity) activityRef = null
    }
}

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var networkStatus: TextView
    private lateinit var connectButton: Button
    private lateinit var warpModeButton: Button
    private lateinit var networkWatcher: NetworkWatcher
    private val pickProfileRequest = 4102
    private val vpnPermissionRequest = 4103
    private val wireGuardBackend by lazy {
        synchronized(MatrixWireGuardSession) {
            MatrixWireGuardSession.backend
                ?: GoBackend(applicationContext, MatrixWireGuardSession.actions).also { MatrixWireGuardSession.backend = it }
        }
    }
    private var wireGuardConfig: Config? = null
    @Volatile private var tunnelUp = false
    private var activeProfileId: String? = null
    private var activeProfileName: String = "Нет профиля"
    private var activeProfileProvider: String = "Импорт"
    private var openVpnProfileText: String? = null
    @Volatile private var selectedHttpProxyHost: String? = null
    @Volatile private var selectedHttpProxyPort: Int? = null
    private var pendingOpenVpnStart = false
    private var pendingRecoveryReason: String? = null
    private var pendingRecoveryExcludedId: String? = null
    private var pendingRecoveryPreferredIds: List<String> = emptyList()
    @Volatile private var pendingRecoveryGarlicToken: Long? = null
    @Volatile private var pendingVpnOperationToken: Long? = null
    @Volatile private var vpnOperationGeneration = 0L
    @Volatile private var activeVpnOperationToken = 0L
    @Volatile private var vpnStopInProgress = false
    @Volatile private var pendingAiStopAfterRecovery = false
    private var openVpnRunning = false
    private var openVpnState: String = MatrixVpnService.STATE_DISCONNECTED
    private var openVpnReceiverRegistered = false
    private val qualityHandler = Handler(Looper.getMainLooper())
    private val wireGuardLifecycleLock = Any()
    private var fistIconAnimation: Animatable? = null
    private var splashFistIconAnimation: Animatable? = null
    private var activityStarted = false
    private var mainScreenShown = false
    private val qualityTracker = TunnelQualityTracker(failoverFailureThreshold = 3)
    @Volatile private var qualityProbeInProgress = false
    @Volatile private var lastDownloadProbeAt = 0L
    @Volatile private var autoRecoveryInProgress = false
    @Volatile private var manualDisconnectInProgress = false
    @Volatile private var emergencyStopInProgress = false
    @Volatile private var wireGuardStartupInProgress = false
    @Volatile private var wireGuardStartupToken = 0L
    @Volatile private var engineSwitchInProgress = false
    private lateinit var garlicStatus: TextView
    private lateinit var garlicActivityIndicator: TextView
    private var garlicWorkCount = 0
    private var garlicWorkLabel = ""
    private var garlicDiagnosticDetail = "Проверка встроенной модели ещё не завершена."
    private var garlicWorkAnimator: ObjectAnimator? = null
    private lateinit var aiPowerButton: Button
    private val garlicChatHistory = mutableListOf<Pair<String, String>>()
    private lateinit var emergencyStopButton: Button
    private val garlicProfileSelector by lazy { GarlicProfileSelector(applicationContext) }
    private val garlicModelPackInstaller by lazy { GarlicModelPackInstaller(applicationContext) }
    private val garlicModelPackRequest = 4110
    @Volatile private var garlicRunToken = 0L
    @Volatile private var garlicInitializationInProgress = false
    private val pendingGarlicInitCallbacks = mutableListOf<(Boolean) -> Unit>()
    private var pendingGarlicProfiles: List<org.matrixvpn.profile.SavedVpnProfile>? = null
    private var pendingGarlicMode: String? = null
    @Volatile private var pendingGarlicSelectionToken = 0L
    private val qualityMonitorRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            val serviceState = MatrixVpnService.currentState(this@MainActivity)
            if (openVpnProfileText != null && serviceState == MatrixVpnService.STATE_ERROR &&
                isMatrixLockdownEnabled() && !autoRecoveryInProgress && !manualDisconnectInProgress) {
                startCrossEngineRecovery(activeProfileId, "OpenVPN остановился с ошибкой в фоновом режиме.")
            } else if (isVpnSessionConnected()) {
                runQualityProbe()
            }
            qualityHandler.postDelayed(this, QUALITY_INTERVAL_MS)
        }
    }
    private val openVpnStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            openVpnState = intent?.getStringExtra(MatrixVpnService.EXTRA_STATE)
                ?: MatrixVpnService.currentState(this@MainActivity)
            openVpnRunning = openVpnState == MatrixVpnService.STATE_CONNECTING ||
                openVpnState == MatrixVpnService.STATE_CONNECTED ||
                openVpnState == MatrixVpnService.STATE_DISCONNECTING
            val message = intent?.getStringExtra(MatrixVpnService.EXTRA_MESSAGE).orEmpty()
            if (openVpnRunning || openVpnState == MatrixVpnService.STATE_ERROR) {
                status.text = "Встроенный OpenVPN 3 • $openVpnState\n$message"
            }
            connectButton.isEnabled = !emergencyStopInProgress && !vpnStopInProgress
            warpModeButton.isEnabled = !emergencyStopInProgress && !vpnStopInProgress
            refreshModeButtons()
            when (openVpnState) {
                MatrixVpnService.STATE_CONNECTED -> {
                    if (!autoRecoveryInProgress) checkYouTubeAfterOpenVpnConnect()
                    scheduleQualityMonitor(QUALITY_FIRST_PROBE_DELAY_MS)
                }
                MatrixVpnService.STATE_ERROR -> {
                    qualityTracker.reset()
                    val userStopped = manualDisconnectInProgress
                    manualDisconnectInProgress = false
                    if (userStopped && !emergencyStopInProgress) {
                        engineSwitchInProgress = false
                        connectButton.isEnabled = true
                        warpModeButton.isEnabled = true
                    }
                    if (!userStopped && !autoRecoveryInProgress && isMatrixLockdownEnabled()) {
                        startCrossEngineRecovery(activeProfileId, message.ifBlank { "OpenVPN завершился с ошибкой." })
                    }
                }
                MatrixVpnService.STATE_DISCONNECTED -> {
                    qualityTracker.reset()
                    val userStopped = manualDisconnectInProgress
                    manualDisconnectInProgress = false
                    // Do not unlock a user-initiated mode switch when the old engine reports down.
                    // The exclusive-start worker still has to stop and verify both backends.
                    if (userStopped && !emergencyStopInProgress) {
                        engineSwitchInProgress = false
                        connectButton.isEnabled = true
                        warpModeButton.isEnabled = true
                    }
                }
            }
        }
    }

    private var youtubeProbeInProgress = false
    private var lastYoutubeProbeAt = 0L

    private fun checkYouTubeAfterOpenVpnConnect() {
        val now = SystemClock.elapsedRealtime()
        if (youtubeProbeInProgress || now - lastYoutubeProbeAt < 60_000L) return
        youtubeProbeInProgress = true
        lastYoutubeProbeAt = now
        status.text = "Встроенный OpenVPN 3 • CONNECTED\nПроверяю доступность YouTube через VPN…"
        val testedProfileId = activeProfileId
        val probeStartedAt = SystemClock.elapsedRealtime()
        Thread {
            val result = TunnelConnectivityProbe.checkYouTube()
            val latencyMs = (SystemClock.elapsedRealtime() - probeStartedAt).coerceAtLeast(1L)
            runOnUiThread {
                youtubeProbeInProgress = false
                if (testedProfileId != null) {
                    NodeHealthStore.record(this, testedProfileId, result.reachable, latencyMs)
                }
                if (openVpnState != MatrixVpnService.STATE_CONNECTED) return@runOnUiThread
                status.text = if (result.reachable) {
                    "Встроенный OpenVPN 3 • CONNECTED\nYouTube доступен через VPN (HTTP " + result.httpCode + ")."
                } else {
                    "Встроенный OpenVPN 3 • CONNECTED\nYouTube не прошёл проверку" +
                        (result.httpCode?.let { " (HTTP " + it + ")" } ?: "") +
                        ". Возможны ограничения узла, DNS или маршрутизации."
                }
            }
        }.start()
    }

    private val matrixTunnel: Tunnel
        get() = MatrixWireGuardSession.tunnel

    internal fun handleWireGuardStateChange(newState: State) {
        val wasUp = tunnelUp
        runOnUiThread {
            tunnelUp = newState == State.UP
            status.text = if (tunnelUp) {
                "Локальный VPN-интерфейс создан\nПрофиль: $activeProfileName\nОжидаю peer-handshake и проверку реального трафика…"
            } else {
                "VPN-туннель: отключён\nАктивный профиль: $activeProfileName"
            }
            refreshModeButtons()
            if (tunnelUp) {
                scheduleQualityMonitor(QUALITY_FIRST_PROBE_DELAY_MS)
            } else {
                qualityTracker.reset()
                val userStopped = manualDisconnectInProgress
                manualDisconnectInProgress = false
                if (wasUp && !userStopped && !wireGuardStartupInProgress &&
                    !autoRecoveryInProgress && !engineSwitchInProgress && isMatrixLockdownEnabled()) {
                    startCrossEngineRecovery(activeProfileId, "WireGuard/AmneziaWG остановился во время работы.")
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MatrixWireGuardSession.attach(this)
        val iconSize = (108f * resources.displayMetrics.density).toInt()
        val title = ImageView(this).apply {
            contentDescription = "MATRIX VPN — кулак пробивает бетонную стену"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageResource(R.drawable.matrix_fist_loop)
            layoutParams = LinearLayout.LayoutParams(iconSize, iconSize)
            fistIconAnimation = drawable as? Animatable
        }
        val menuSubtitle = TextView(this).apply {
            text = "PRIVATE NETWORK  /  0.9.0"
            textSize = 11f
            letterSpacing = 0.18f
            setTextColor(Color.rgb(166, 210, 190))
            gravity = Gravity.CENTER
            setPadding(8, 0, 8, 22)
        }
        val connectionHeading = sectionHeading("СОСТОЯНИЕ СОЕДИНЕНИЯ")
        val helpHeading = sectionHeading("СПРАВКА")
        status = TextView(this).apply {
            text = "MATRIX TV LITE  •  0.9.2\nVPN-туннель: не подключён\nOpenVPN 3 Core + AmneziaWG готовы к работе"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(16, 12, 16, 12)
        }
        networkStatus = TextView(this).apply {
            text = "Сеть: проверка…"
            textSize = 14f
            setTextColor(Color.rgb(180, 210, 185))
            gravity = Gravity.CENTER
            setPadding(8, 8, 8, 12)
        }
        val modeHeading = sectionHeading("РЕЖИМ ПОДКЛЮЧЕНИЯ")
                warpModeButton = Button(this).apply {
            text = "WARP  •  ВКЛЮЧИТЬ"
            isAllCaps = false
            textSize = 17f
            minHeight = (76 * resources.displayMetrics.density).toInt()
            setOnClickListener { onWarpModeClick() }
        }
        val importButton = Button(this).apply {
            text = "2. Импорт файла с телефона"
            setOnClickListener { chooseVpnProfile() }
        }
        val findWireGuardButton = Button(this).apply {
            text = "AMNEZIA WARP • СОЗДАТЬ И ВКЛЮЧИТЬ"
            setOnClickListener { fetchFreeWarpProfile(autoConnect = true) }
        }
        val profilesButton = Button(this).apply {
            text = "Мои профили • выбор вручную"
            setOnClickListener { showProfilePoolDialog() }
        }
        val recoveryButton = Button(this).apply {
            text = "Резервное восстановление"
            setOnClickListener { showRecoveryStatus() }
        }
        garlicStatus = TextView(this).apply {
            text = "MATRIX AI • встроенная модель загружается…"
            textSize = 11.5f
            setTextColor(Color.rgb(180, 225, 195))
            gravity = Gravity.CENTER
            setPadding(8, 8, 8, 8)
            setOnClickListener {
                showError(
                    "MATRIX AI • диагностика",
                    (text?.toString() ?: "Статус AI пока недоступен.") + "\n\n" + garlicDiagnosticDetail
                )
            }
        }
        garlicActivityIndicator = TextView(this).apply {
            text = "● GARLIC • ОЖИДАНИЕ"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(125, 135, 145))
            setPadding(8, 4, 8, 8)
            contentDescription = "Индикатор реальной активности модели Garlic"
        }
        aiPowerButton = Button(this).apply {
            text = "MATRIX AI • ВКЛЮЧИТЬ"
            isAllCaps = false
            setOnClickListener { toggleGarlicAutopilot() }
        }
        val aiChatButton = Button(this).apply {
            text = "РАЗГОВОР С MATRIX AI"
            isAllCaps = false
            setOnClickListener { showAiChatDialog() }
        }
        val installGarlicButton = Button(this).apply {
            text = "MATRIX AI • УСТАНОВИТЬ МОДЕЛЬ"
            setOnClickListener { chooseGarlicModelPack() }
        }
        emergencyStopButton = Button(this).apply {
            text = "АВАРИЙНО ОСТАНОВИТЬ AI + VPN"
            isAllCaps = false
            setOnClickListener { emergencyStopAiAndVpn() }
        }
        val findVpnButton = Button(this).apply {
            text = "VPN ДОБРОВОЛЬЦЕВ • НАЙТИ И ВКЛЮЧИТЬ"
            setOnClickListener { findAndConnectVolunteerVpn() }
        }
        val scanProxyButton = Button(this).apply {
            text = "СКАНИРОВАТЬ И ИСКАТЬ ПРОКСИ"
            isAllCaps = false
            setOnClickListener { scanHttpConnectProxies() }
        }
        val enableProxyButton = Button(this).apply {
            text = "ВКЛЮЧИТЬ ВЫБРАННЫЙ ПРОКСИ"
            isAllCaps = false
            setOnClickListener { enableSelectedHttpConnectProxy() }
        }
        val updateButton = Button(this).apply {
            text = "ПРОВЕРИТЬ ОБНОВЛЕНИЯ MATRIX"
            isAllCaps = false
            setOnClickListener { checkMatrixUpdates() }
        }
        val pasteButton = Button(this).apply {
            text = "1. Импорт из буфера телефона"
            setOnClickListener { importFromClipboard() }
        }
        connectButton = Button(this).apply {
            text = "VPN  •  НАЙТИ / ВКЛЮЧИТЬ"
            isEnabled = true
            isAllCaps = false
            textSize = 17f
            minHeight = (76 * resources.displayMetrics.density).toInt()
            setOnClickListener { onVpnModeClick() }
        }
        val help = TextView(this).apply {
            text = "Облегчённая сборка для TCL Android TV. WARP и VPN управляются отдельно: WARP использует AmneziaWG, а OpenVPN — встроенный OpenVPN 3 Core. Профили защищены Android Keystore. Локальная AI-модель и её фоновые процессы удалены из TV Lite."
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(8, 12, 8, 12)
        }
        val primaryOrbRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(4, 8, 4, 8)
            addView(connectButton, LinearLayout.LayoutParams(0, (122 * resources.displayMetrics.density).toInt(), 1f).apply {
                marginEnd = (12 * resources.displayMetrics.density).toInt()
            })
            addView(warpModeButton, LinearLayout.LayoutParams(0, (122 * resources.displayMetrics.density).toInt(), 1f).apply {
                marginStart = (12 * resources.displayMetrics.density).toInt()
            })
        }
        val utilityOrbRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 10, 0, 4)
            addView(findWireGuardButton, LinearLayout.LayoutParams(0, (92 * resources.displayMetrics.density).toInt(), 1f))
            addView(findVpnButton, LinearLayout.LayoutParams(0, (92 * resources.displayMetrics.density).toInt(), 1f))
            addView(scanProxyButton, LinearLayout.LayoutParams(0, (92 * resources.displayMetrics.density).toInt(), 1f))
            addView(enableProxyButton, LinearLayout.LayoutParams(0, (92 * resources.displayMetrics.density).toInt(), 1f))
        }
        val modePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(18, 12, 18, 18)
            background = glassSurface(Color.argb(70, 105, 205, 180), Color.argb(175, 235, 202, 128), 34f)
            elevation = 14f * resources.displayMetrics.density
            addView(modeHeading)
            addView(primaryOrbRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(utilityOrbRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val statusPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18, 12, 18, 16)
            background = glassSurface(Color.argb(48, 125, 225, 190), Color.argb(112, 150, 205, 180), 26f)
            elevation = 8f * resources.displayMetrics.density
            addView(connectionHeading)
            addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(networkStatus, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val toolsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14, 14, 14, 14)
            background = glassSurface(Color.argb(30, 130, 205, 175), Color.argb(78, 135, 175, 145), 26f)
            addView(pasteButton, menuButtonParams())
            addView(importButton, menuButtonParams())
            addView(profilesButton, menuButtonParams())
            addView(updateButton, menuButtonParams())
            addView(recoveryButton, menuButtonParams())
            // Restore the existing model-management and emergency-stop controls.
        }
        val menuContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(16, 16, 16, 34)
            // Keep the glass cards, but let the animated globe remain visible behind them.
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.argb(42, 3, 15, 13), Color.argb(48, 5, 10, 15), Color.argb(42, 3, 17, 12))
            )
            addView(title)
            addView(menuSubtitle)
            addView(modePanel, menuButtonParams())
            addView(statusPanel, menuButtonParams())
            addView(toolsPanel, menuButtonParams())
            addView(helpHeading)
            addView(help, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val mainScreen = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.TRANSPARENT)
            clipToPadding = false
            addView(menuContent, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        listOf(importButton, pasteButton, profilesButton, updateButton, recoveryButton).forEachIndexed { index, button ->
            button.background = MatrixCodeGlassDrawable(
                if (index % 2 == 0) Color.argb(58, 125, 210, 180) else Color.argb(48, 160, 190, 220),
                Color.argb(92, 170, 205, 175), 20f * resources.displayMetrics.density
            )
            button.backgroundTintList = null
            button.setTextColor(Color.rgb(222, 239, 228))
            button.textSize = 12.5f
            button.minHeight = (44 * resources.displayMetrics.density).toInt()
            button.minWidth = 0
            button.setPadding(10, 2, 10, 2)
            button.isAllCaps = false
            button.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            button.elevation = 5f * resources.displayMetrics.density
            button.stateListAnimator = null
            button.setShadowLayer(3f, 0f, 1f, Color.argb(95, 95, 235, 175))
        }
        styleOrbButton(findWireGuardButton, 92, Color.rgb(80, 190, 155))
        styleOrbButton(findVpnButton, 92, Color.rgb(75, 145, 225))
        styleOrbButton(scanProxyButton, 92, Color.rgb(85, 180, 215))
        styleOrbButton(enableProxyButton, 92, Color.rgb(205, 165, 85))
        emergencyStopButton.background = glassSurface(Color.argb(145, 120, 25, 32), Color.argb(220, 230, 105, 105), 18f)
        emergencyStopButton.backgroundTintList = null
        emergencyStopButton.setTextColor(Color.rgb(255, 225, 220))
        emergencyStopButton.textSize = 12f
        emergencyStopButton.minHeight = (42 * resources.displayMetrics.density).toInt()
        emergencyStopButton.elevation = 5f * resources.displayMetrics.density
        emergencyStopButton.stateListAnimator = null
        styleGlassModeButton(warpModeButton, false)
        styleGlassModeButton(connectButton, false)
        refreshAiPowerButton()
        help.setTextColor(Color.rgb(165, 198, 184))
        help.textSize = 12f
        val density = resources.displayMetrics.density
        if (isTelevision()) {
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            menuContent.setPadding((36 * density).toInt(), (28 * density).toInt(),
                (36 * density).toInt(), (48 * density).toInt())
            applyTvPresentation(menuContent)
        }
        val screenRoot = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(2, 9, 8))
            addView(MatrixGlobeView(this@MainActivity), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(mainScreen, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(
                TrafficMeterView(this@MainActivity),
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                    topMargin = (9 * density).toInt()
                    marginEnd = (10 * density).toInt()
                }
            )
        }
        val splashIcon = ImageView(this).apply {
            contentDescription = "MATRIX VPN — кулак пробивает бетонную стену"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageResource(R.drawable.matrix_fist_loop)
            layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
            splashFistIconAnimation = drawable as? Animatable
        }
        val splashRoot = FrameLayout(this).apply {
            addView(
                MatrixRainView(this@MainActivity),
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            addView(splashIcon, FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER))
        }
        setContentView(splashRoot)
        window.decorView.postDelayed({
            if (!isFinishing && !isDestroyed) {
                mainScreenShown = true
                setContentView(screenRoot)
                splashFistIconAnimation?.stop()
                if (activityStarted) fistIconAnimation?.start()
            }
        }, 1800L)
        networkWatcher = NetworkWatcher(this) { state ->
            runOnUiThread { networkStatus.text = state.summary() }
        }
        openVpnState = MatrixVpnService.currentState(this)
        openVpnRunning = openVpnState == MatrixVpnService.STATE_CONNECTING ||
            openVpnState == MatrixVpnService.STATE_CONNECTED ||
            openVpnState == MatrixVpnService.STATE_DISCONNECTING
        restoreSavedProfile()
        garlicRunToken = garlicProfileSelector.restoreAutopilot()
        garlicStatus.text = "MATRIX AI отключён в облегчённой TV-сборке."
        garlicActivityIndicator.text = "● AI ОТКЛЮЧЁН"
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        if (mainScreenShown) fistIconAnimation?.start() else splashFistIconAnimation?.start()
        MatrixWireGuardSession.attach(this)
        tunnelUp = isWireGuardActive()
        networkWatcher.start()
        qualityHandler.removeCallbacks(qualityMonitorRunnable)
        qualityHandler.postDelayed(qualityMonitorRunnable, QUALITY_FIRST_PROBE_DELAY_MS)
        openVpnState = MatrixVpnService.currentState(this)
        openVpnRunning = openVpnState == MatrixVpnService.STATE_CONNECTING ||
            openVpnState == MatrixVpnService.STATE_CONNECTED ||
            openVpnState == MatrixVpnService.STATE_DISCONNECTING
        if (!openVpnReceiverRegistered) {
            ContextCompat.registerReceiver(
                this, openVpnStatusReceiver, IntentFilter(MatrixVpnService.ACTION_STATUS),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            openVpnReceiverRegistered = true
        }
        refreshModeButtons()
    }

    override fun onStop() {
        activityStarted = false
        fistIconAnimation?.stop()
        splashFistIconAnimation?.stop()
        networkWatcher.stop()
        if (openVpnReceiverRegistered) {
            try { unregisterReceiver(openVpnStatusReceiver) } catch (_: Exception) { }
            openVpnReceiverRegistered = false
        }
        super.onStop()
    }


    override fun onDestroy() {
        qualityHandler.removeCallbacks(qualityMonitorRunnable)
        MatrixWireGuardSession.detach(this)
        garlicWorkAnimator?.cancel()
        garlicProfileSelector.close()
        super.onDestroy()
    }


    private fun isTelevision(): Boolean {
        val manager = packageManager
        return manager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK) ||
            manager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TELEVISION) ||
            !manager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)
    }

    /** Makes every action reachable and clearly visible with a TV remote. */
    private fun applyTvPresentation(root: ViewGroup) {
        val density = resources.displayMetrics.density
        fun visit(group: ViewGroup) {
            for (index in 0 until group.childCount) {
                val child = group.getChildAt(index)
                if (child is Button) {
                    child.isFocusable = true
                    child.isFocusableInTouchMode = true
                    child.minHeight = (76f * density).toInt()
                    child.textSize = maxOf(child.textSize, 18f)
                    child.setPadding((22f * density).toInt(), (14f * density).toInt(),
                        (22f * density).toInt(), (14f * density).toInt())
                    child.isAllCaps = false
                    val focusRing = android.graphics.drawable.StateListDrawable().apply {
                        addState(intArrayOf(android.R.attr.state_focused),
                            GradientDrawable().apply {
                                shape = GradientDrawable.RECTANGLE
                                cornerRadius = 18f * density
                                setColor(Color.argb(24, 0, 255, 110))
                                setStroke((3f * density).toInt().coerceAtLeast(2), Color.rgb(0, 255, 110))
                            })
                        addState(intArrayOf(), GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = 18f * density
                            setColor(Color.TRANSPARENT)
                            setStroke((1f * density).toInt().coerceAtLeast(1), Color.argb(90, 150, 210, 175))
                        })
                    }
                    child.foreground = focusRing
                } else if (child is ViewGroup) {
                    visit(child)
                }
            }
        }
        visit(root)
        root.isFocusable = false
        root.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
    }

    private fun roundedPanel(fill: Int, stroke: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(fill, Color.argb(165, 7, 13, 12))).apply {
            cornerRadius = radiusDp * resources.displayMetrics.density
            setStroke((1.6f * resources.displayMetrics.density).toInt().coerceAtLeast(1), stroke)
        }

    private fun glassSurface(tint: Int, stroke: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(
                Color.argb(148, 224, 255, 246),
                tint,
                Color.argb(88, 70, 112, 100)
            )
        ).apply {
            cornerRadius = radiusDp * resources.displayMetrics.density
            setStroke((1.2f * resources.displayMetrics.density).toInt().coerceAtLeast(1), stroke)
        }

    private fun styleGlassModeButton(button: Button, active: Boolean) {
        val density = resources.displayMetrics.density
        val gold = if (active) Color.rgb(255, 230, 160) else Color.rgb(205, 220, 210)
        val fill = if (active) Color.argb(225, 133, 103, 45) else Color.argb(178, 18, 68, 61)
        button.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.argb(235, 220, 255, 242), fill, Color.argb(210, 8, 28, 38))
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke((if (active) 3f else 1.6f).times(density).toInt().coerceAtLeast(1), gold)
        }
        button.backgroundTintList = null
        button.setTextColor(if (active) Color.rgb(255, 248, 220) else Color.rgb(232, 250, 243))
        button.textSize = 15f
        button.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        button.minHeight = (112 * density).toInt()
        button.minWidth = 0
        button.setPadding(8, 8, 8, 8)
        button.gravity = Gravity.CENTER
        button.elevation = if (active) 24f * density else 13f * density
        button.stateListAnimator = null
        button.setShadowLayer(if (active) 24f else 10f, 0f, 0f, if (active) Color.rgb(255, 204, 105) else Color.rgb(108, 210, 175))
    }

    private fun styleOrbButton(button: Button, diameterDp: Int, accent: Int) {
        val density = resources.displayMetrics.density
        button.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.argb(225, 210, 248, 237), Color.argb(175, Color.red(accent), Color.green(accent), Color.blue(accent)), Color.argb(215, 8, 28, 38))
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke((1.5f * density).toInt().coerceAtLeast(1), Color.argb(225, 210, 232, 220))
        }
        button.backgroundTintList = null
        button.setTextColor(Color.WHITE)
        button.textSize = 10f
        button.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        button.minWidth = 0
        button.minHeight = 0
        button.setPadding(4, 5, 4, 5)
        button.gravity = Gravity.CENTER
        button.elevation = 13f * density
        button.stateListAnimator = null
        button.setShadowLayer(9f, 0f, 0f, accent)
        button.isAllCaps = false
    }

    private fun refreshModeButtons() {
        if (!::warpModeButton.isInitialized || !::connectButton.isInitialized) return
        val openVpnActive = isOpenVpnActive()
        val wireGuardActive = isWireGuardActive()
        // A single active engine owns the Android VPN slot. Never paint both modes as active.
        val warpActive = !openVpnActive && wireGuardActive && activeProfileProvider.equals("WARP", true)
        val vpnActive = openVpnActive || (wireGuardActive && !activeProfileProvider.equals("WARP", true))
        styleGlassModeButton(warpModeButton, warpActive)
        styleGlassModeButton(connectButton, vpnActive)
        listOf(warpModeButton, connectButton).forEach { button ->
            button.animate().cancel()
            val selected = (button === warpModeButton && warpActive) || (button === connectButton && vpnActive)
            button.animate().scaleX(if (selected) 1.015f else 1f)
                .scaleY(if (selected) 1.015f else 1f).setDuration(220L).start()
        }
        if (emergencyStopInProgress || vpnStopInProgress) {
            warpModeButton.text = "ОТКЛЮЧЕНИЕ…"
            connectButton.text = "ОТКЛЮЧЕНИЕ…"
            warpModeButton.isEnabled = false
            connectButton.isEnabled = false
            return
        }
        if (engineSwitchInProgress || wireGuardStartupInProgress || autoRecoveryInProgress) {
            warpModeButton.text = "ОСТАНОВИТЬ MATRIX"
            connectButton.text = "ОСТАНОВИТЬ MATRIX"
            warpModeButton.isEnabled = true
            connectButton.isEnabled = true
            return
        }
        warpModeButton.text = when {
            warpActive -> "WARP  •  ОТКЛЮЧИТЬ\n$activeProfileName"
            activeProfileProvider.equals("WARP", true) && activeProfileName != "Нет профиля" -> "WARP  •  ВКЛЮЧИТЬ\n$activeProfileName"
            else -> "WARP  •  ВКЛЮЧИТЬ"
        }
        connectButton.text = when {
            openVpnActive && openVpnState == MatrixVpnService.STATE_DISCONNECTING -> "VPN  •  ОТКЛЮЧЕНИЕ…"
            openVpnActive -> "VPN  •  ОТКЛЮЧИТЬ"
            wireGuardActive && !activeProfileProvider.equals("WARP", true) -> "VPN  •  ОТКЛЮЧИТЬ"
            else -> "VPN  •  ПОИСК / ВКЛЮЧИТЬ"
        }
    }

        private fun onWarpModeClick() {
        if (emergencyStopInProgress || vpnStopInProgress) return
        if (autoRecoveryInProgress) {
            emergencyStopAiAndVpn()
            return
        }
        if (engineSwitchInProgress || wireGuardStartupInProgress) {
            disconnectVpnEnginesOnly()
            return
        }
        if (isOpenVpnActive()) {
            showError("VPN уже активен", "Сначала отключите OpenVPN 3, затем включите WARP.")
            return
        }
        if (isWireGuardActive()) {
            if (activeProfileProvider.equals("WARP", true)) connectOrDisconnect()
            else showError("VPN уже активен", "Сначала отключите текущий VPN, затем включите WARP.")
            return
        }
        val profiles = SecureProfileVault.list(this).filter { it.provider.equals("WARP", true) }
        if (profiles.isEmpty()) fetchFreeWarpProfile() else showSavedModeProfiles(profiles, "WARP")
    }

        private fun onVpnModeClick() {
        if (emergencyStopInProgress || vpnStopInProgress) return
        if (autoRecoveryInProgress) {
            emergencyStopAiAndVpn()
            return
        }
        if (engineSwitchInProgress || wireGuardStartupInProgress) {
            disconnectVpnEnginesOnly()
            return
        }
        if (isOpenVpnActive()) {
            connectOrDisconnect()
            return
        }
        if (isWireGuardActive()) {
            if (!activeProfileProvider.equals("WARP", true)) connectOrDisconnect()
            else showError("WARP уже активен", "Сначала отключите WARP, затем включите VPN.")
            return
        }
        val profiles = SecureProfileVault.list(this).filter { !it.provider.equals("WARP", true) }
        if (profiles.isEmpty()) {
            searchVpnServices()
            return
        }
        chooseSavedProfilesWithGarlic(profiles, "VPN")
    }

        private fun showSavedModeProfiles(profiles: List<org.matrixvpn.profile.SavedVpnProfile>, mode: String) {
        AlertDialog.Builder(this)
            .setTitle(if (mode == "WARP") "ВЫБОР WARP-ПРОФИЛЯ" else "ВЫБОР VPN-ПРОФИЛЯ")
            .setItems(profiles.map { it.name }.toTypedArray()) { _, which ->
                try {
                    val chosen = profiles[which]
                    val raw = SecureProfileVault.load(this, chosen.id)
                        ?: throw IllegalStateException("Не удалось прочитать сохранённый профиль.")
                    val inspected = VpnProfileInspector.inspect(raw)
                    when (inspected.format) {
                        ImportedVpnProfile.Format.OPENVPN -> {
                            openVpnProfileText = raw
                            wireGuardConfig = null
                            pendingOpenVpnStart = true
                        }
                        ImportedVpnProfile.Format.WIREGUARD, ImportedVpnProfile.Format.AMNEZIAWG -> {
                            openVpnProfileText = null
                            wireGuardConfig = Config.parse(ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8)))
                            pendingOpenVpnStart = false
                        }
                        else -> throw IllegalArgumentException("Формат профиля не поддерживается.")
                    }
                    activeProfileId = chosen.id
                    activeProfileName = chosen.name
                    activeProfileProvider = chosen.provider
                    SecureProfileVault.setActive(this, chosen.id)
                    refreshModeButtons()
                    warpModeButton.isEnabled = true
                    connectButton.isEnabled = true
                    status.text = "$mode • выбран профиль: ${chosen.name}\nЗапрашиваю разрешение Android…"
                    requestSelectedProfileVpnPermission()
                } catch (e: Exception) {
                    showError("Не удалось выбрать профиль", e.message ?: "Проверьте конфигурацию и попробуйте снова.")
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    /**
     * Tie Android's asynchronous VPN consent result to the exact autopilot generation
     * that selected this profile. A later emergency stop invalidates the token, so a
     * delayed "Allow" result cannot resurrect a tunnel after the user stopped MATRIX.
     */
    private fun beginVpnOperation(): Long {
        return synchronized(this) {
            vpnOperationGeneration += 1L
            val token = -vpnOperationGeneration
            activeVpnOperationToken = token
            token
        }
    }

    private fun isVpnOperationActive(token: Long): Boolean =
        token < 0L && activeVpnOperationToken == token

    private fun cancelVpnOperation() {
        synchronized(this) {
            vpnOperationGeneration += 1L
            activeVpnOperationToken = 0L
        }
    }

    private fun requestSelectedProfileVpnPermission() {
        if (emergencyStopInProgress || vpnStopInProgress || engineSwitchInProgress ||
            wireGuardStartupInProgress || autoRecoveryInProgress) {
            status.text = "Подключение не начато: MATRIX уже выполняет переключение или остановку VPN."
            return
        }
        val token = beginVpnOperation()
        pendingVpnOperationToken = token
        val permission = VpnService.prepare(this)
        if (permission != null) {
            startActivityForResult(permission, vpnPermissionRequest)
        } else {
            pendingVpnOperationToken = null
            if (isVpnOperationActive(token)) startSelectedVpnTunnel(token)
        }
    }

    private fun setGarlicWork(active: Boolean, label: String = "") {
        runOnUiThread {
            if (isFinishing || isDestroyed || !::garlicActivityIndicator.isInitialized) return@runOnUiThread
            if (active) {
                garlicWorkCount += 1
                garlicWorkLabel = label
            } else {
                garlicWorkCount = (garlicWorkCount - 1).coerceAtLeast(0)
            }
            val working = garlicWorkCount > 0
            garlicWorkAnimator?.cancel()
            garlicWorkAnimator = null
            garlicActivityIndicator.animate().cancel()
            if (working) {
                garlicActivityIndicator.text = "● GARLIC • РАБОТАЕТ: $garlicWorkLabel"
                garlicActivityIndicator.setTextColor(Color.rgb(255, 65, 65))
                garlicActivityIndicator.alpha = 1f
                garlicWorkAnimator = ObjectAnimator.ofFloat(garlicActivityIndicator, "alpha", 1f, 0.22f).apply {
                    duration = 520L
                    repeatCount = ObjectAnimator.INFINITE
                    repeatMode = ObjectAnimator.REVERSE
                    start()
                }
            } else {
                garlicActivityIndicator.text = if (garlicProfileSelector.isReady) {
                    "● GARLIC • ОЖИДАНИЕ ЗАДАЧИ"
                } else {
                    "● GARLIC • OFFLINE / НЕ ГОТОВ"
                }
                garlicActivityIndicator.setTextColor(Color.rgb(125, 135, 145))
                garlicActivityIndicator.alpha = 0.72f
            }
        }
    }

    private fun refreshAiPowerButton() {
        if (!::aiPowerButton.isInitialized) return
        val active = garlicProfileSelector.isActive(garlicRunToken)
        aiPowerButton.isEnabled = !pendingAiStopAfterRecovery
        aiPowerButton.text = when {
            pendingAiStopAfterRecovery -> "MATRIX AI • ЗАВЕРШАЕТ ПЕРЕКЛЮЧЕНИЕ…"
            active && garlicProfileSelector.isReady -> "MATRIX AI • УСНУТЬ"
            active && garlicInitializationInProgress -> "MATRIX AI • ЗАГРУЖАЕТСЯ… • СТОП"
            active -> "MATRIX AI • OFFLINE • СТОП"
            else -> "MATRIX AI • ПРОСНУТЬСЯ"
        }
    }

    private fun restoreGarlicAutopilotState() {
        garlicRunToken = garlicProfileSelector.restoreAutopilot()
        garlicStatus.text = if (garlicRunToken != 0L) {
            "MATRIX AI • автопилот включён • готов к анализу"
        } else {
            "MATRIX AI • СПИТ • нажмите кнопку для запуска"
        }
        refreshAiPowerButton()
    }

    private fun beginGarlicAutopilotSession() {
        garlicRunToken = garlicProfileSelector.beginAutopilot()
        garlicStatus.text = when {
            garlicProfileSelector.isReady -> "MATRIX AI • агент активен • анализирует пул профилей…"
            garlicInitializationInProgress -> "MATRIX AI • модель загружается • выбор будет передан агенту автоматически"
            else -> "MATRIX AI • модель недоступна; ручной режим сохранён"
        }
        refreshAiPowerButton()
    }

    private fun toggleGarlicAutopilot() {
        if (pendingAiStopAfterRecovery) return
        if (garlicProfileSelector.isActive(garlicRunToken)) {
            if (autoRecoveryInProgress) {
                pendingAiStopAfterRecovery = true
                garlicStatus.text = "MATRIX AI • завершаю уже начатое безопасное переключение; новые задачи не запускаются"
                refreshAiPowerButton()
                return
            }
            stopGarlicAutopilotOnly()
            return
        }

        beginGarlicAutopilotSession()
        val token = garlicRunToken
        if (!garlicProfileSelector.isReady) {
            garlicStatus.text = if (garlicInitializationInProgress) {
                "MATRIX AI • просыпается • загружается модель"
            } else {
                "MATRIX AI • просыпается • повторная инициализация модели"
            }
            if (!garlicInitializationInProgress) initializeInstalledGarlicModel()
            refreshAiPowerButton()
            return
        }
        analyzeCurrentProfilePool(token)
    }

    private fun buildAiContext(): String {
        val profiles = runCatching { SecureProfileVault.list(this) }.getOrDefault(emptyList())
        val tunnel = when {
            isOpenVpnActive() -> "OpenVPN активен: $openVpnState"
            isWireGuardActive() -> "WireGuard/AmneziaWG активен"
            else -> "VPN-туннель не подключён"
        }
        return "Статус приложения: ${status.text}. Сеть: ${networkStatus.text}. " +
            "Туннель: $tunnel. Профилей в защищённом хранилище: ${profiles.size}. " +
            "Текущий профиль: $activeProfileName. Провайдер: $activeProfileProvider. " +
            "Статус модели: ${garlicStatus.text}."
    }

    private fun showAiChatDialog() {
        val density = resources.displayMetrics.density
        val transcript = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(12, 12, 12, 12)
            text = if (garlicChatHistory.isEmpty()) {
                "MATRIX AI • Локальный чат\\nЗадай вопрос о VPN, WARP, профилях или состоянии приложения. Сообщение будет отправлено автоматически после запуска модели."
            } else {
                garlicChatHistory.joinToString("\\n\\n") { (role, message) ->
                    (if (role == "user") "ТЫ" else "MATRIX AI") + ":\\n" + message
                }
            }
        }
        val transcriptScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(transcript)
        }
        val input = EditText(this).apply {
            hint = "Напиши сообщение MATRIX AI…"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            setPadding(14, 12, 14, 12)
            minLines = 2
            maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = glassSurface(Color.argb(65, 30, 65, 52), Color.argb(150, 125, 210, 170), 18f)
        }
        val send = Button(this).apply {
            text = "ОТПРАВИТЬ"
            isAllCaps = false
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * density).toInt(), (8 * density).toInt(), (12 * density).toInt(), (8 * density).toInt())
            addView(transcriptScroll, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (300 * density).toInt(), 1f
            ))
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = (8 * density).toInt()
            })
            addView(send, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("РАЗГОВОР С MATRIX AI")
            .setView(content)
            .setNegativeButton("ЗАКРЫТЬ", null)
            .create()

        fun dispatchToModel(message: String) {
            if (!dialog.isShowing || isFinishing || isDestroyed) return
            val context = buildAiContext()
            val history = garlicChatHistory.takeLast(4).joinToString("\\n") { (role, text) ->
                (if (role == "user") "Пользователь" else "MATRIX AI") + ": " + text.take(300)
            }
            val prompt = "Контекст MATRIX VPN (снимок на момент вопроса): $context\\n" +
                "Краткая история диалога:\\n$history\\n\\nСообщение пользователя: $message"
            garlicChatHistory.add("user" to message)
            transcript.append("\\n\\nТЫ:\\n$message\\n\\nMATRIX AI: думаю…")
            input.setText("")
            send.isEnabled = false
            send.text = "ДУМАЮ…"
            transcriptScroll.post { transcriptScroll.fullScroll(ViewGroup.FOCUS_DOWN) }
            setGarlicWork(true, "ЧАТ")
            try {
                garlicProfileSelector.chat(prompt).whenComplete { answer, error ->
                    setGarlicWork(false)
                    runOnUiThread {
                        send.isEnabled = true
                        send.text = "ОТПРАВИТЬ"
                        val reply = if (error == null) answer?.trim().orEmpty()
                            else "Ошибка локальной модели: ${error.cause?.message ?: error.message ?: "неизвестная ошибка"}"
                        val safeReply = reply.ifBlank { "Модель вернула пустой ответ. Проверь установку модели и попробуй снова." }
                        garlicChatHistory.add("assistant" to safeReply)
                        transcript.append("\\n$safeReply")
                        transcriptScroll.post { transcriptScroll.fullScroll(ViewGroup.FOCUS_DOWN) }
                    }
                }
            } catch (error: Throwable) {
                setGarlicWork(false)
                send.isEnabled = true
                send.text = "ОТПРАВИТЬ"
                val visibleError = "Не удалось запустить локальный чат: ${error.message ?: error.javaClass.simpleName}"
                garlicChatHistory.add("assistant" to visibleError)
                transcript.append("\\n\\nMATRIX AI: $visibleError")
                transcriptScroll.post { transcriptScroll.fullScroll(ViewGroup.FOCUS_DOWN) }
            }
        }

        send.setOnClickListener {
            val message = input.text?.toString()?.trim().orEmpty()
            if (message.isBlank()) return@setOnClickListener
            if (message.length > 1000) {
                transcript.append("\\n\\nMATRIX AI: Сообщение слишком длинное. Отправь до 1000 символов.")
                return@setOnClickListener
            }
            if (!garlicProfileSelector.isReady) {
                send.isEnabled = false
                send.text = "ЗАПУСК GARLIC…"
                transcript.append("\\n\\nMATRIX AI: Запускаю встроенную модель. Твоё сообщение сохранено и будет отправлено автоматически, повторять его не нужно.")
                transcriptScroll.post { transcriptScroll.fullScroll(View.FOCUS_DOWN) }
                initializeInstalledGarlicModel { ready ->
                    runOnUiThread {
                        if (!dialog.isShowing) return@runOnUiThread
                        if (ready && garlicProfileSelector.isReady) {
                            dispatchToModel(message)
                        } else {
                            send.isEnabled = true
                            send.text = "ПОВТОРИТЬ ЗАПУСК"
                            transcript.append("\\n\\nMATRIX AI: Модель не запустилась. Посмотри причину в строке статуса MATRIX AI на главном экране.")
                            transcriptScroll.post { transcriptScroll.fullScroll(View.FOCUS_DOWN) }
                        }
                    }
                }
                return@setOnClickListener
            }
            dispatchToModel(message)
        }
        dialog.show()
    }

    private fun stopGarlicAutopilotOnly() {
        if (autoRecoveryInProgress) {
            pendingAiStopAfterRecovery = true
            refreshAiPowerButton()
            return
        }
        pendingGarlicProfiles = null
        pendingGarlicMode = null
        pendingGarlicSelectionToken = 0L
        pendingRecoveryReason = null
        pendingRecoveryExcludedId = null
        pendingRecoveryPreferredIds = emptyList()
        pendingRecoveryGarlicToken = null
        garlicRunToken = garlicProfileSelector.emergencyStop()
        pendingAiStopAfterRecovery = false
        garlicStatus.text = "MATRIX AI • СПИТ • VPN-туннель не затронут"
        refreshAiPowerButton()
    }

    private fun finishDeferredAiStop() {
        if (!pendingAiStopAfterRecovery) return
        stopGarlicAutopilotOnly()
    }

    private fun analyzeCurrentProfilePool(token: Long) {
        if (!garlicProfileSelector.isActive(token)) return
        val profiles = SecureProfileVault.list(this)
        if (profiles.isEmpty()) {
            garlicStatus.text = "MATRIX AI • выполняю стартовую диагностику…"
            refreshAiPowerButton()
            val context = buildAiContext()
            setGarlicWork(true, "ДИАГНОСТИКА")
            garlicProfileSelector.chat(
                "Пользователь нажал кнопку пробуждения MATRIX AI. Выполни стартовую диагностику приложения по этому контексту: $context. Скажи, что реально работает, чего не хватает для проверки VPN, и предложи следующий конкретный шаг. Не утверждай, что подключался к серверам."
            ).whenComplete { answer, error ->
                setGarlicWork(false)
                runOnUiThread {
                    if (!garlicProfileSelector.isActive(token)) return@runOnUiThread
                    val reply = if (error == null) answer else "Не удалось выполнить диагностику: ${error.cause?.message ?: error.message}"
                    garlicStatus.text = "MATRIX AI • ONLINE • диагностика завершена"
                    status.text = "MATRIX AI • РЕЗУЛЬТАТ ДИАГНОСТИКИ\n$reply"
                    refreshAiPowerButton()
                }
            }
            return
        }
        garlicStatus.text = "MATRIX AI • анализирую сохранённые профили и историю каналов…"
        setGarlicWork(true, "АНАЛИЗ ПРОФИЛЕЙ")
        garlicProfileSelector.recommend(
            suppliedProfiles = profiles,
            tunnelActive = false,
            currentProfileId = null,
            excludedProfileIds = emptySet(),
            token = token
        ).whenComplete { chosen, error ->
            setGarlicWork(false)
            runOnUiThread {
                if (!garlicProfileSelector.isActive(token)) return@runOnUiThread
                garlicStatus.text = if (error == null && chosen != null) {
                    "MATRIX AI • ONLINE • " + garlicProfileSelector.lastDecisionSummary
                } else {
                    "MATRIX AI • ONLINE • профильных данных пока недостаточно; жду следующую задачу"
                }
                if (chosen != null) {
                    status.text = "MATRIX AI изучил пул из " + profiles.size +
                        " профилей. Рекомендация: " + chosen.name +
                        ". Подключение без вашей команды не выполнялось."
                }
                refreshAiPowerButton()
            }
        }
    }

    private fun completePendingGarlicSelection(modelReady: Boolean) {
        val profiles = pendingGarlicProfiles
        val mode = pendingGarlicMode
        val token = pendingGarlicSelectionToken
        pendingGarlicProfiles = null
        pendingGarlicMode = null
        pendingGarlicSelectionToken = 0L

        if (profiles.isNullOrEmpty() || mode.isNullOrBlank()) return
        if (!garlicProfileSelector.isActive(token)) return

        if (modelReady && garlicProfileSelector.isReady) {
            garlicStatus.text = "MATRIX AI • модель готова • продолжаю отложенный анализ"
            chooseSavedProfilesWithGarlic(profiles, mode)
        } else {
            garlicStatus.text = "MATRIX AI • OFFLINE • показан безопасный ручной выбор"
            showSavedModeProfiles(profiles, mode)
        }
    }

    private fun initializeInstalledGarlicModel(onComplete: ((Boolean) -> Unit)? = null) {
        if (onComplete != null) pendingGarlicInitCallbacks.add(onComplete)
        if (garlicInitializationInProgress) return
        // Garlic's complete Qwen3.5 model is bundled in the APK. The native
        // loader copies the verified build assets into app-private storage.
        val directory = File(filesDir, "models/garlic")
        garlicInitializationInProgress = true
        garlicStatus.text = "MATRIX AI • загрузка встроенной модели Garlic…"
        refreshAiPowerButton()
        setGarlicWork(true, "ЗАПУСК МОДЕЛИ")
        garlicProfileSelector.initialize(directory).whenComplete { result, error ->
            setGarlicWork(false)
            runOnUiThread {
                garlicInitializationInProgress = false
                if (isFinishing || isDestroyed) {
                    val callbacks = pendingGarlicInitCallbacks.toList()
                    pendingGarlicInitCallbacks.clear()
                    callbacks.forEach { callback -> runCatching { callback(false) } }
                    pendingGarlicProfiles = null
                    pendingGarlicMode = null
                    pendingGarlicSelectionToken = 0L
                    return@runOnUiThread
                }
                if (error == null && result?.ready == true) {
                    val agentState = if (garlicProfileSelector.isActive(garlicRunToken)) {
                        "автопилот активен"
                    } else {
                        "готов к запуску"
                    }
                    garlicDiagnosticDetail = "Модель успешно прошла нативный запуск и проверку генерации. ABI устройства: " + result.deviceAbi
                    garlicStatus.text = "MATRIX AI • GARLIC ONLINE • $agentState • " + result.deviceAbi
                    refreshAiPowerButton()
                    if (garlicProfileSelector.isActive(garlicRunToken)) analyzeCurrentProfilePool(garlicRunToken)
                    completePendingGarlicSelection(true)
                    val callbacks = pendingGarlicInitCallbacks.toList()
                    pendingGarlicInitCallbacks.clear()
                    callbacks.forEach { callback -> runCatching { callback(true) } }
                } else {
                    // Preserve the actual native/runtime failure instead of hiding every
                    // device incompatibility behind the same generic "unavailable" label.
                    val causes = generateSequence(error) { it.cause }.toList()
                    val detail = causes.joinToString("\n") { cause ->
                        cause.javaClass.simpleName + (cause.message?.takeIf(String::isNotBlank)?.let { ": $it" } ?: "")
                    }.ifBlank { "Неизвестная ошибка запуска Garlic." }
                    garlicDiagnosticDetail = "Полная причина сбоя запуска модели:\n" + detail
                    garlicStatus.text = "MATRIX AI • OFFLINE • нажмите для причины"
                    refreshAiPowerButton()
                    completePendingGarlicSelection(false)
                    val callbacks = pendingGarlicInitCallbacks.toList()
                    pendingGarlicInitCallbacks.clear()
                    callbacks.forEach { callback -> runCatching { callback(false) } }
                }
            }
        }
    }

    private fun chooseGarlicModelPack() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, garlicModelPackRequest)
        } catch (_: android.content.ActivityNotFoundException) {
            val fallback = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivityForResult(
                    Intent.createChooser(fallback, "Выберите пакет модели Garlic Qwen3.5"),
                    garlicModelPackRequest
                )
            } catch (error: Exception) {
                showError("Выбор модели недоступен", error.message ?: "Android не открыл выбор файлов.")
            }
        }
    }

    private fun installGarlicModelPack(uri: Uri) {
        garlicStatus.text = "MATRIX AI • проверка и установка модели…"
        garlicModelPackInstaller.install(uri).whenComplete { result, error ->
            runOnUiThread {
                if (error != null) {
                    garlicStatus.text = "MATRIX AI • пакет модели не установлен"
                    showError(
                        "Не удалось установить Garlic",
                        error.cause?.message ?: error.message ?: "Архив модели не прошёл проверку."
                    )
                } else {
                    garlicStatus.text = "MATRIX AI • " + result.modelName + " проверена • запуск…"
                    garlicInitializationInProgress = true
                    refreshAiPowerButton()
                    setGarlicWork(true, "ПРОВЕРКА МОДЕЛИ")
                    garlicProfileSelector.initialize(File(result.directory)).whenComplete { initialized, initError ->
                        setGarlicWork(false)
                        runOnUiThread {
                            garlicInitializationInProgress = false
                            if (initError != null || initialized?.ready != true) {
                                refreshAiPowerButton()
                                garlicStatus.text = "MATRIX AI • Garlic не запустился на этом устройстве"
                                showError(
                                    "Garlic не запустился",
                                    initError?.cause?.message ?: initError?.message ?: "Проверьте Vulkan/OpenCL."
                                )
                                completePendingGarlicSelection(false)
                            } else {
                                refreshAiPowerButton()
                                garlicStatus.text = "MATRIX AI • GARLIC ONLINE • " + initialized.deviceAbi
                                completePendingGarlicSelection(true)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun chooseSavedProfilesWithGarlic(
        profiles: List<org.matrixvpn.profile.SavedVpnProfile>,
        mode: String
    ) {
        val token = garlicRunToken
        if (!garlicProfileSelector.isActive(token)) {
            showSavedModeProfiles(profiles, mode)
            return
        }
        if (!garlicProfileSelector.isReady) {
            if (garlicInitializationInProgress) {
                pendingGarlicProfiles = profiles.toList()
                pendingGarlicMode = mode
                pendingGarlicSelectionToken = token
                garlicStatus.text = "MATRIX AI • профиль принят • ожидание завершения загрузки модели"
            } else {
                showSavedModeProfiles(profiles, mode)
            }
            return
        }
        garlicStatus.text = "MATRIX AI • Garlic оценивает " + profiles.size + " профилей режима " + mode + "…"
        setGarlicWork(true, "ВЫБОР VPN-ПРОФИЛЯ")
        garlicProfileSelector.recommend(
            profiles,
            tunnelActive = false,
            currentProfileId = null,
            excludedProfileIds = emptySet(),
            token = token
        ).whenComplete { chosen, error ->
            setGarlicWork(false)
            runOnUiThread {
                if (!garlicProfileSelector.isActive(token)) return@runOnUiThread
                if (error != null || chosen == null) {
                    garlicStatus.text = "MATRIX AI • решение не прошло проверку; ручной выбор сохранён"
                    showSavedModeProfiles(profiles, mode)
                } else {
                    garlicStatus.text = "MATRIX AI • " + garlicProfileSelector.lastDecisionSummary
                    activateAiSelectedProfile(chosen, mode)
                }
            }
        }
    }

    private fun activateAiSelectedProfile(chosen: org.matrixvpn.profile.SavedVpnProfile, mode: String) {
        try {
            val raw = SecureProfileVault.load(this, chosen.id)
                ?: throw IllegalStateException("Не удалось прочитать сохранённый профиль.")
            val format = VpnProfileInspector.inspect(raw).format
            when (format) {
                ImportedVpnProfile.Format.OPENVPN -> {
                    openVpnProfileText = raw
                    wireGuardConfig = null
                    pendingOpenVpnStart = true
                }
                ImportedVpnProfile.Format.WIREGUARD, ImportedVpnProfile.Format.AMNEZIAWG -> {
                    openVpnProfileText = null
                    wireGuardConfig = Config.parse(ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8)))
                    pendingOpenVpnStart = false
                }
                else -> throw IllegalArgumentException("Формат профиля не поддерживается.")
            }
            activeProfileId = chosen.id
            activeProfileName = chosen.name
            activeProfileProvider = chosen.provider
            SecureProfileVault.setActive(this, chosen.id)
            connectButton.isEnabled = true
            status.text = mode + " • Garlic выбрал: " + chosen.name + "\nЗапрашиваю разрешение Android…"
            requestSelectedProfileVpnPermission()
        } catch (error: Exception) {
            showError("Garlic не смог активировать профиль", error.message ?: "Профиль не прошёл проверку.")
        }
    }

    private fun disconnectVpnEnginesOnly() {
        if (emergencyStopInProgress || vpnStopInProgress) return
        if (autoRecoveryInProgress) {
            emergencyStopAiAndVpn()
            return
        }
        vpnStopInProgress = true
        cancelVpnOperation()
        pendingVpnOperationToken = null
        pendingOpenVpnStart = false
        pendingRecoveryReason = null
        pendingRecoveryExcludedId = null
        pendingRecoveryPreferredIds = emptyList()
        pendingRecoveryGarlicToken = null
        qualityHandler.removeCallbacks(qualityMonitorRunnable)
        manualDisconnectInProgress = true
        engineSwitchInProgress = true
        connectButton.isEnabled = false
        warpModeButton.isEnabled = false
        status.text = "Отключаю VPN-движки… MATRIX AI продолжает работать отдельно."
        refreshModeButtons()
        Thread {
            var openStopped = false
            var wireStopped = false
            try {
                openStopped = stopOpenVpnAndWait(12_000L)
                wireStopped = stopWireGuardAndWait(7_000L)
            } catch (_: Exception) {
                // Report the actual state below; never claim an unconfirmed stop.
            }
            runOnUiThread {
                manualDisconnectInProgress = false
                engineSwitchInProgress = false
                wireGuardStartupInProgress = false
                wireGuardStartupToken = 0L
                vpnStopInProgress = false
                openVpnState = MatrixVpnService.currentState(this)
                openVpnRunning = isOpenVpnActive()
                tunnelUp = isWireGuardActive()
                connectButton.isEnabled = true
                warpModeButton.isEnabled = true
                status.text = if (openStopped && wireStopped && !openVpnRunning && !tunnelUp) {
                    "VPN отключён. MATRIX AI: " +
                        if (garlicProfileSelector.isActive(garlicRunToken)) "работает дальше." else "спит."
                } else {
                    "Не удалось подтвердить отключение обоих VPN-движков. Проверьте раздел VPN в настройках Android."
                }
                refreshModeButtons()
                refreshAiPowerButton()
                if (!openStopped || !wireStopped || openVpnRunning || tunnelUp) {
                    showError("VPN не подтвердил отключение", "Откройте настройки Android → VPN и проверьте состояние MATRIX.")
                }
            }
        }.start()
    }

    private fun emergencyStopAiAndVpn() {
        if (emergencyStopInProgress) return
        emergencyStopInProgress = true
        pendingGarlicProfiles = null
        pendingGarlicMode = null
        pendingGarlicSelectionToken = 0L
        pendingVpnOperationToken = null
        cancelVpnOperation()
        pendingRecoveryReason = null
        pendingRecoveryExcludedId = null
        pendingRecoveryPreferredIds = emptyList()
        pendingRecoveryGarlicToken = null
        pendingOpenVpnStart = false
        garlicRunToken = garlicProfileSelector.emergencyStop()
        qualityHandler.removeCallbacks(qualityMonitorRunnable)
        manualDisconnectInProgress = true
        engineSwitchInProgress = true
        autoRecoveryInProgress = false
        connectButton.isEnabled = false
        warpModeButton.isEnabled = false
        emergencyStopButton.isEnabled = false
        emergencyStopButton.text = "ОСТАНОВКА AI + VPN…"
        garlicStatus.text = "MATRIX AI • аварийная остановка активирована"
        status.text = "Останавливаю оба VPN-движка…"
        refreshModeButtons()
        Thread {
            var openStopped = false
            var wireStopped = false
            try {
                openStopped = stopOpenVpnAndWait(12_000L)
                wireStopped = stopWireGuardAndWait(7_000L)
            } catch (_: Exception) {
                // Keep the UI responsive and report that the engine did not confirm shutdown.
            }
            runOnUiThread {
                manualDisconnectInProgress = false
                engineSwitchInProgress = false
                wireGuardStartupInProgress = false
                wireGuardStartupToken = 0L
                autoRecoveryInProgress = false
                emergencyStopInProgress = false
                vpnStopInProgress = false
                pendingAiStopAfterRecovery = false
                openVpnState = MatrixVpnService.currentState(this)
                openVpnRunning = isOpenVpnActive()
                tunnelUp = isWireGuardActive()
                emergencyStopButton.isEnabled = true
                emergencyStopButton.text = "АВАРИЙНО ОСТАНОВИТЬ AI + VPN"
                connectButton.isEnabled = true
                warpModeButton.isEnabled = true
                if (openStopped && wireStopped && !openVpnRunning && !tunnelUp) {
                    status.text = "VPN отключён. Выбранный профиль сохранён; можно подключить снова."
                    garlicStatus.text = "MATRIX AI • ОСТАНОВЛЕН • ручной запуск разрешён"
                } else {
                    status.text = "Не удалось подтвердить отключение обоих VPN-движков."
                    garlicStatus.text = "MATRIX AI • остановлен; один движок не подтвердил отключение"
                    showError("Аварийная остановка не подтверждена", "Откройте настройки Android → VPN и проверьте статус MATRIX.")
                }
                refreshModeButtons()
                refreshAiPowerButton()
            }
        }.start()
    }

    private fun isOpenVpnActive(): Boolean {
        val state = MatrixVpnService.currentState(this)
        return openVpnRunning || state == MatrixVpnService.STATE_CONNECTING ||
            state == MatrixVpnService.STATE_CONNECTED || state == MatrixVpnService.STATE_DISCONNECTING
    }

    private fun isWireGuardActive(): Boolean {
        if (tunnelUp) return true
        val backend = MatrixWireGuardSession.backend ?: return false
        return try {
            backend.getState(matrixTunnel) == State.UP
        } catch (_: Exception) {
            false
        }
    }

    /** Stop and verify both engines before starting either one. Android has one VPN slot per user. */
    private fun startSelectedVpnTunnel(token: Long) {
        if (!isVpnOperationActive(token)) {
            status.text = "Подключение отменено пользователем."
            return
        }
        if (engineSwitchInProgress || autoRecoveryInProgress) return
        engineSwitchInProgress = true
        manualDisconnectInProgress = false
        connectButton.isEnabled = true
        warpModeButton.isEnabled = true
        status.text = "Подготавливаю выбранный режим…\nОтключаю предыдущий VPN-движок. Нажмите кнопку режима ещё раз, чтобы отменить."
        refreshModeButtons()

        Thread {
            val openVpnStopped = stopOpenVpnAndWait(12_000L)
            val wireGuardStopped = openVpnStopped && stopWireGuardAndWait(5_000L)
            if (!isVpnOperationActive(token)) {
                // A cancelled start belongs to the stop worker; do not let an old
                // worker stop a new profile after the user has already started it.
                return@Thread
            }
            runOnUiThread {
                if (!isVpnOperationActive(token)) return@runOnUiThread
                warpModeButton.isEnabled = true
                connectButton.isEnabled = true
                openVpnState = MatrixVpnService.currentState(this)
                openVpnRunning = isOpenVpnActive()
                if (!openVpnStopped || !wireGuardStopped || isWireGuardActive() || isOpenVpnActive()) {
                    engineSwitchInProgress = false
                    refreshModeButtons()
                    showError(
                        "Не удалось освободить VPN-подключение",
                        "Предыдущий VPN-движок не подтвердил отключение. Новый режим не запущен, чтобы два туннеля не конфликтовали. Отключите активный VPN и повторите попытку."
                    )
                    return@runOnUiThread
                }
                qualityTracker.reset()
                if (openVpnProfileText != null) startEmbeddedOpenVpnTunnel(token)
                else startWireGuardTunnel(token)
            }
        }.start()
    }

    private fun stopOpenVpnAndWait(timeoutMs: Long = 12_000L): Boolean {
        val state = MatrixVpnService.currentState(this)
        val active = openVpnRunning || state == MatrixVpnService.STATE_CONNECTING ||
            state == MatrixVpnService.STATE_CONNECTED || state == MatrixVpnService.STATE_DISCONNECTING
        if (!active) return true
        if (state != MatrixVpnService.STATE_DISCONNECTING) MatrixVpnService.stop(this)
        return waitForOpenVpnStop(timeoutMs)
    }

    private fun stopWireGuardAndWait(timeoutMs: Long = 5_000L): Boolean {
        return try {
            synchronized(wireGuardLifecycleLock) {
                if (isWireGuardActive()) {
                    wireGuardBackend.setState(matrixTunnel, State.DOWN, null)
                }
            }
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (SystemClock.elapsedRealtime() < deadline) {
                if (!isWireGuardActive()) return true
                Thread.sleep(50L)
            }
            !isWireGuardActive()
        } catch (_: Exception) {
            false
        }
    }

    private fun startEmbeddedOpenVpnTunnel(token: Long) {
        if (!isVpnOperationActive(token)) return
        val profile = openVpnProfileText
        if (profile.isNullOrBlank()) {
            engineSwitchInProgress = false
            connectButton.isEnabled = true
            warpModeButton.isEnabled = true
            showError("Нет профиля OpenVPN", "Выберите или импортируйте профиль OpenVPN.")
            return
        }
        val needsCredentials = profile.lineSequence().any { it.trim().startsWith("auth-user-pass", true) } &&
            !profile.contains("<auth-user-pass>", true)
        if (needsCredentials && !activeProfileProvider.equals("VPN Gate", true)) {
            val username = EditText(this).apply { hint = "Имя пользователя" }
            val password = EditText(this).apply {
                hint = "Пароль"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val fields = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24, 8, 24, 8)
                addView(username)
                addView(password)
            }
            AlertDialog.Builder(this)
                .setTitle("Учётные данные OpenVPN")
                .setMessage("Этот профиль требует имя пользователя и пароль. Данные используются только для текущего подключения.")
                .setView(fields)
                .setOnCancelListener {
                    if (isVpnOperationActive(token)) {
                        engineSwitchInProgress = false
                        connectButton.isEnabled = true
                        warpModeButton.isEnabled = true
                    }
                }
                .setNegativeButton("Отмена") { _, _ ->
                    if (isVpnOperationActive(token)) {
                        engineSwitchInProgress = false
                        connectButton.isEnabled = true
                        warpModeButton.isEnabled = true
                    }
                }
                .setPositiveButton("Подключить") { _, _ ->
                    launchEmbeddedOpenVpn(profile, username.text.toString(), password.text.toString(), token)
                }
                .show()
            return
        }
        val user = if (activeProfileProvider.equals("VPN Gate", true)) "vpn" else ""
        val pass = if (activeProfileProvider.equals("VPN Gate", true)) "vpn" else ""
        launchEmbeddedOpenVpn(profile, user, pass, token)
    }

    private fun launchEmbeddedOpenVpn(profile: String, username: String, password: String, token: Long) {
        if (!isVpnOperationActive(token)) return
        try {
            pendingOpenVpnStart = false
            status.text = "Запуск встроенного OpenVPN 3…\nСервер: $activeProfileName"
            connectButton.isEnabled = true
            warpModeButton.isEnabled = true
            MatrixVpnService.start(this, profile, username, password)
            if (!isVpnOperationActive(token)) {
                MatrixVpnService.stop(this)
                return
            }
            openVpnRunning = true
            openVpnState = MatrixVpnService.STATE_CONNECTING
            engineSwitchInProgress = false
            warpModeButton.isEnabled = true
            refreshModeButtons()
        } catch (error: Exception) {
            engineSwitchInProgress = false
            connectButton.isEnabled = true
            warpModeButton.isEnabled = true
            showError("Не удалось запустить OpenVPN 3", error.message ?: "Android не смог запустить VPN-службу.")
        }
    }

        private fun sectionHeading(label: String): TextView = TextView(this).apply {
        text = label
        textSize = 12f
        setTextColor(Color.rgb(0, 255, 70))
        gravity = Gravity.START
        setPadding(4, 18, 4, 6)
    }

    private fun menuButtonParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply {
        val side = (8 * resources.displayMetrics.density).toInt()
        marginStart = side
        marginEnd = side
        bottomMargin = (6 * resources.displayMetrics.density).toInt()
    }

    /** Fetches a fresh free Cloudflare WARP-compatible WireGuard profile from the public generator API. */
    private fun fetchFreeWarpProfile(autoConnect: Boolean = false) {
        val previousVaultProfile = SecureProfileVault.activeId(this)
        status.text = "Получаю мобильный пул WARP AWG 2.0 • CPS5…"
        connectButton.isEnabled = false
        Thread {
            val savedProfiles = mutableListOf<org.matrixvpn.profile.SavedVpnProfile>()
            val savedProfileIds = HashSet<String>()
            val errors = mutableListOf<String>()
            try {
                // Request recently checked WARP endpoints first; use hostname mode if Lab is unavailable.
                for (endpointMode in listOf("lab", "hostname", "hostname-legacy")) {
                    var connection: java.net.HttpURLConnection? = null
                    try {
                        val url = java.net.URL(
                            if (endpointMode == "hostname-legacy") {
                                "https://awgconfig.com/api/warp?mode=legacy&count=3&dns=cloudflare&endpointMode=hostname"
                            } else {
                                "https://awgconfig.com/api/warp?mode=awg2&count=3&dns=cloudflare&mobile=1&cps5=1&cps=auto&cpsCompat=all&endpointMode=$endpointMode"
                            }
                        )
                        connection = (url.openConnection() as java.net.HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = 20000
                            readTimeout = 30000
                            setRequestProperty("Accept", "application/json")
                            setRequestProperty("User-Agent", "MATRIX-VPN-Android/0.6.1")
                        }
                        val code = connection.responseCode
                        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                        val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                            ?: throw IllegalStateException("Генератор не вернул ответ (HTTP $code).")
                        require(response.length <= 4_000_000) { "Ответ генератора слишком большой." }
                        if (code !in 200..299) {
                            errors.add("$endpointMode: HTTP $code")
                            // The Lab and the hostname/legacy modes share a backend; a
                            // transient 4xx/5xx must not prevent trying the next compatible mode.
                            continue
                        }
                        val json = org.json.JSONObject(response)
                        if (!json.optBoolean("success", true)) {
                            errors.add("$endpointMode: " + json.optString("error").ifBlank { "генератор отклонил запрос" })
                            continue
                        }
                        // CPS5/mobile are optional generator extras, not prerequisites
                        // for a valid WARP profile. Accept a verified basic profile if
                        // the service no longer applies those optional parameters.
                        val appliedExtras = json.optJSONObject("appliedExtras")
                        val cps5Applied = appliedExtras?.optBoolean("cps5", false) == true
                        val mobileApplied = appliedExtras?.optBoolean("mobile", false) == true
                        if (!mobileApplied || !cps5Applied) {
                            errors.add("$endpointMode: выдан совместимый профиль без подтверждения всех дополнительных CPS5/mobile-параметров")
                        }
                        val cpsStability = json.optString("cpsStability", "stable")
                        if (!cpsStability.equals("stable", true)) {
                            errors.add("$endpointMode: экспериментальный CPS-режим $cpsStability пропущен")
                            continue
                        }

                        val configs = json.optJSONArray("configs")
                        val encodedConfigs = mutableListOf<String>()
                        if (configs != null && configs.length() > 0) {
                            for (i in 0 until configs.length()) {
                                val encoded = configs.optJSONObject(i)?.optString("content").orEmpty()
                                if (encoded.isNotBlank()) encodedConfigs.add(encoded)
                            }
                        } else {
                            json.optString("content").takeIf { it.isNotBlank() }?.let(encodedConfigs::add)
                        }

                        for (encoded in encodedConfigs) {
                            if (savedProfiles.size >= 3) break
                            try {
                                val text = try {
                                    String(android.util.Base64.decode(encoded, android.util.Base64.DEFAULT), Charsets.UTF_8)
                                } catch (_: IllegalArgumentException) { encoded }
                                require(text.contains("[Interface]", true) && text.contains("[Peer]", true)) {
                                    "Конфигурация не похожа на WireGuard."
                                }
                                val inspected = VpnProfileInspector.inspect(text)
                                require(inspected.format == ImportedVpnProfile.Format.WIREGUARD ||
                                    inspected.format == ImportedVpnProfile.Format.AMNEZIAWG) {
                                    "Формат не поддерживается встроенным движком."
                                }
                                Config.parse(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))
                                // WARP commonly uses Cloudflare anycast endpoints. Two
                                // genuinely different client configs may share that endpoint,
                                // so deduplicate by the full config fingerprint in the vault,
                                // not by endpoint IP alone.
                                val number = savedProfiles.size + 1
                                val endpoint = inspected.endpointHints.firstOrNull()?.take(42)
                                val generationLabel = when {
                                    endpointMode == "hostname-legacy" -> "WARP Legacy"
                                    cps5Applied && mobileApplied -> "WARP AWG2 Mobile CPS5"
                                    else -> "WARP AWG2 Basic"
                                }
                                val name = if (endpoint.isNullOrBlank()) "$generationLabel • $number"
                                    else "$generationLabel • $number • $endpoint"
                                val saved = SecureProfileVault.save(this, name, "WARP", text)
                                if (savedProfileIds.add(saved.id)) savedProfiles.add(saved)
                            } catch (e: Exception) {
                                errors.add("Профиль ${savedProfiles.size + 1}: ${e.message ?: "ошибка проверки"}")
                            }
                        }
                        if (savedProfiles.isNotEmpty()) break
                        errors.add("$endpointMode: совместимых конфигураций нет")
                    } catch (endpointError: Exception) {
                        errors.add("$endpointMode: ${endpointError.message ?: "сервис недоступен"}")
                    } finally {
                        connection?.disconnect()
                    }
                }
                if (savedProfiles.isEmpty()) {
                    // Independent fallback: register directly with Cloudflare if the public
                    // AWG generator is unavailable. These are basic WARP/WireGuard profiles,
                    // not obfuscated Amnezia profiles.
                    try {
                        val directProfiles = CloudflareWarpRegistrationClient.generateProfiles(3)
                        for (candidate in directProfiles) {
                            if (savedProfiles.size >= 3) break
                            Config.parse(ByteArrayInputStream(candidate.content.toByteArray(Charsets.UTF_8)))
                            val saved = SecureProfileVault.save(this, candidate.name, "WARP", candidate.content)
                            if (savedProfileIds.add(saved.id)) savedProfiles.add(saved)
                        }
                    } catch (directError: Exception) {
                        errors.add("Cloudflare Direct: ${directError.message ?: "регистрация не удалась"}")
                    }
                }
                // If this run only returned configs already in the vault, offer those
                // saved unique variants instead of reporting a false generation failure.
                if (savedProfiles.isEmpty()) {
                    savedProfiles.addAll(
                        SecureProfileVault.list(this)
                            .filter { it.provider.equals("WARP", true) }
                            .take(3)
                    )
                }
                require(savedProfiles.isNotEmpty()) {
                    errors.joinToString("\n").ifBlank { "Генератор не выдал совместимых профилей." }
                }
                // New candidates do not replace the selected profile until the user chooses one.
                SecureProfileVault.setActive(this, previousVaultProfile)
                runOnUiThread {
                    status.text = "Получено WARP-профилей: ${savedProfiles.size}\nВыберите узел."
                    connectButton.isEnabled = wireGuardConfig != null
                    showGeneratedWarpProfiles(savedProfiles, autoConnect)
                }
            } catch (e: Exception) {
                SecureProfileVault.setActive(this, previousVaultProfile)
                runOnUiThread {
                    connectButton.isEnabled = wireGuardConfig != null
                    status.text = "Не удалось обновить пул WARP"
                    showError("Генерация WARP не удалась",
                        (e.message ?: "Сервис временно недоступен.") +
                            "\n\nAWGConfig — сторонний генератор, а не официальный клиент Cloudflare.")
                }
            }
        }.start()
    }

    private fun showGeneratedWarpProfiles(profiles: List<org.matrixvpn.profile.SavedVpnProfile>, autoConnect: Boolean = false) {
        val labels = profiles.map { profile ->
            val text = SecureProfileVault.load(this, profile.id)
            val endpoint = if (text == null) "адрес не определён"
                else VpnProfileInspector.inspect(text).endpointHints.firstOrNull() ?: "адрес не определён"
            "${profile.name}\n$endpoint\nДоступность и скорость проверяются после подключения"
        }.toTypedArray()
        if (autoConnect) {
            status.text = "WARP создан и сохранён. Подготавливаю подключение…"
            activateGeneratedWarpProfile(profiles.first())
            return
        }
        AlertDialog.Builder(this)
            .setTitle("ПУЛ WARP • ВЫБОР УЗЛА")
            .setMessage("Профили подготовлены и проверены на формат. Реальная доступность и скорость проверяются после подключения.")
            .setItems(labels) { _, which -> activateGeneratedWarpProfile(profiles[which]) }
            .setNegativeButton("Позже", null)
            .show()
    }

    private fun activateGeneratedWarpProfile(chosen: org.matrixvpn.profile.SavedVpnProfile) {
        try {
            val text = SecureProfileVault.load(this, chosen.id)
                ?: throw IllegalStateException("Не удалось расшифровать профиль.")
            wireGuardConfig = Config.parse(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))
            openVpnProfileText = null
            pendingOpenVpnStart = false
            activeProfileId = chosen.id
            activeProfileName = chosen.name
            activeProfileProvider = "WARP"
            SecureProfileVault.setActive(this, chosen.id)
            refreshModeButtons()
            warpModeButton.isEnabled = true
            connectButton.isEnabled = true
            status.text = "Выбран отдельный режим WARP\nУзел: ${chosen.name}\nЗапрашиваю разрешение Android…"
            requestSelectedProfileVpnPermission()
        } catch (e: Exception) {
            showError("Не удалось выбрать WARP-профиль", e.message ?: "Выберите другой узел.")
        }
    }

    /**
     * Loads the public VPN Gate relay directory. These are volunteer-run OpenVPN servers,
     * not WARP profiles. Selected profiles are validated, encrypted in MATRIX's profile
     * vault, and connected with the embedded OpenVPN 3 Core through MatrixVpnService.
     */

    /**
     * One-tap community VPN flow: refresh the volunteer directory, perform a transport
     * precheck, then ask before connecting to an independently operated relay.
     * A TCP precheck is not an OpenVPN handshake; the live tunnel + HTTPS probe remains
     * the final test after Android VPN consent.
     */
    private fun findAndConnectVolunteerVpn() {
        if (emergencyStopInProgress || vpnStopInProgress || autoRecoveryInProgress) {
            showError("MATRIX занят", "Дождитесь завершения текущего переключения VPN.")
            return
        }
        connectButton.isEnabled = false
        status.text = "MATRIX • загружаю добровольческие VPN-узлы и проверяю доступность…"
        val loading = AlertDialog.Builder(this)
            .setTitle("СЕТЬ ДОБРОВОЛЬЦЕВ")
            .setMessage("Обновляю каталог VPN Gate и проверяю доступность узлов. Это независимые серверы добровольцев.")
            .setNegativeButton("Отмена", null)
            .create()
        loading.show()
        Thread {
            try {
                val catalog = fetchVpnGateCatalog()
                val rawServers = catalog.first
                val probes = OpenVpnRouteScout(this).scout(
                    rawServers.map { RelayProbeTarget("${it.ip}|${it.host}", it.openVpnConfigBase64) }
                )
                val probeById = probes.associateBy { it.id }
                val candidate = rawServers.sortedBy { server ->
                    when (probeById["${server.ip}|${server.host}"]?.status) {
                        RelayProbeStatus.TCP_REACHABLE -> 0
                        RelayProbeStatus.UDP_OR_UNKNOWN -> 1
                        RelayProbeStatus.NO_PHYSICAL_NETWORK -> 2
                        RelayProbeStatus.PROBE_ERROR -> 3
                        RelayProbeStatus.TCP_UNREACHABLE -> 4
                        null -> 2
                    }
                }.firstOrNull() ?: throw IllegalStateException("VPN Gate не вернул подходящих узлов.")
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    loading.dismiss()
                    connectButton.isEnabled = true
                    val probeStatus = probeById["${candidate.ip}|${candidate.host}"]?.status
                    val transport = when (probeStatus) {
                        RelayProbeStatus.TCP_REACHABLE -> "TCP-предпроверка пройдена"
                        RelayProbeStatus.UDP_OR_UNKNOWN -> "UDP/транспорт пока не подтверждён"
                        RelayProbeStatus.TCP_UNREACHABLE -> "TCP-предпроверка не пройдена"
                        else -> "транспорт не удалось подтвердить"
                    }
                    AlertDialog.Builder(this)
                        .setTitle("Найден узел добровольца")
                        .setMessage(
                            "${candidate.country} • ${candidate.host}\nIP: ${candidate.ip}\n${transport}\n\n" +
                            "MATRIX загрузит профиль и попробует подключиться. Реальная работоспособность подтвердится только после запуска OpenVPN и проверки HTTPS. " +
                            "Оператор добровольческого сервера может видеть метаданные трафика. Не используйте его для банковских операций и конфиденциальных данных."
                        )
                        .setNegativeButton("Отмена", null)
                        .setPositiveButton("ЗАГРУЗИТЬ И ПОДКЛЮЧИТЬ") { _, _ ->
                            status.text = "MATRIX • подключаюсь к добровольческому узлу ${candidate.host}…"
                            connectVpnGateProfile(candidate)
                        }
                        .show()
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    loading.dismiss()
                    connectButton.isEnabled = true
                    status.text = "Не удалось найти добровольческий VPN-узел."
                    showError("Сеть добровольцев недоступна", error.message ?: "Каталог VPN Gate временно недоступен.")
                }
            }
        }.start()
    }

    private fun searchVpnServices() {
        status.text = "Поиск работающих добровольческих узлов MATRIX…"
        connectButton.isEnabled = false
        val loading = AlertDialog.Builder(this)
            .setTitle("Сеть добровольцев MATRIX")
            .setMessage("Загружаю актуальные узлы добровольцев из официального каталога VPN Gate. Адреса меняются: MATRIX получает их заново при каждом поиске. Узлы принадлежат независимым операторам, а не MATRIX.")
            .setNegativeButton("Отмена", null)
            .create()
        loading.show()
        Thread {
            try {
                val catalog = fetchVpnGateCatalog()
                val rawServers = catalog.first
                val scoutResults = OpenVpnRouteScout(this).scout(
                    rawServers.map { RelayProbeTarget("${it.ip}|${it.host}", it.openVpnConfigBase64) }
                )
                val scoutById = scoutResults.associateBy { it.id }
                val servers = rawServers.sortedBy { server ->
                    when (scoutById["${server.ip}|${server.host}"]?.status) {
                        RelayProbeStatus.TCP_REACHABLE -> 0
                        RelayProbeStatus.UDP_OR_UNKNOWN -> 1
                        RelayProbeStatus.NO_PHYSICAL_NETWORK -> 2
                        RelayProbeStatus.PROBE_ERROR -> 3
                        RelayProbeStatus.TCP_UNREACHABLE -> 4
                        null -> 2
                    }
                }
                val tcpReachable = scoutResults.count { it.status == RelayProbeStatus.TCP_REACHABLE }
                val tcpTested = scoutResults.count { it.status == RelayProbeStatus.TCP_REACHABLE || it.status == RelayProbeStatus.TCP_UNREACHABLE }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    loading.dismiss()
                    connectButton.isEnabled = true
                    if (servers.isEmpty()) {
                        status.text = "Список бесплатных VPN-серверов пуст"
                        showError("Серверы не найдены", "Каталог не вернул доступных конфигураций. Попробуйте позже.")
                    } else {
                        status.text = "Найдено узлов добровольческой сети: " + servers.size + "\nИсточник: " + catalog.second +
                            "\nTCP-доступно: $tcpReachable из $tcpTested (предпроверка без OpenVPN handshake)."
                        val labels = servers.map { server ->
                            val pingLabel = if (server.ping >= 0) server.ping.toString() + " мс" else "ping неизвестен"
                            val speedLabel = if (server.speed > 0) " • " + (server.speed / 1_000_000) + " Мбит/с" else ""
                            val routeLabel = when (scoutById["${server.ip}|${server.host}"]?.status) {
                                RelayProbeStatus.TCP_REACHABLE -> " • TCP доступен"
                                RelayProbeStatus.TCP_UNREACHABLE -> " • TCP недоступен"
                                RelayProbeStatus.UDP_OR_UNKNOWN -> " • UDP/неизвестный транспорт"
                                else -> " • транспорт не проверен"
                            }
                            server.country + " • " + server.host + "\nIP: " + server.ip + " • " + pingLabel +
                                " • сессий: " + server.sessions + speedLabel + routeLabel
                        }.toTypedArray()
                        AlertDialog.Builder(this)
                            .setTitle("MATRIX • узлы добровольцев")
                            .setItems(labels) { _, which -> offerVpnGateProfile(servers[which]) }
                            .setPositiveButton("Автоподбор рабочего узла") { _, _ -> prepareVpnGateAutoQueue(servers) }
                            .setNegativeButton("Закрыть", null)
                            .setNeutralButton("Источник узлов") { _, _ ->
                                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.vpngate.net/"))) }
                                catch (_: Exception) { showError("Не удалось открыть сайт", "Откройте https://www.vpngate.net/ вручную.") }
                            }
                            .show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    loading.dismiss()
                    connectButton.isEnabled = true
                    status.text = "Поиск бесплатных VPN-серверов не выполнен"
                    showError("Ошибка поиска серверов", (e.message ?: "Каталоги VPN Gate сейчас недоступны.") +
                        "\n\nWARP и ручной импорт работают отдельно.")
                }
            }
        }.start()
    }

    private fun fetchVpnGateCatalog(): Pair<List<VpnGateServer>, String> {
        // This live index contributes freshness/priority only. Its CSV config field is
        // a short remote stub, not a complete OpenVPN profile, so connection profiles
        // still come from the verified snapshot or the official VPN Gate API.
        val liveMirrorIps = try {
            fetchVpnGateLiveMirrorIps()
        } catch (_: Exception) {
            emptySet()
        }

        val mirrorFailure: Exception
        try {
            val mirror = fetchVpnGateMirror()
            val ordered = prioritizeVpnGateServers(
                mirror.first.distinctBy { it.ip.trim() },
                liveMirrorIps
            ).take(30)
            val matches = ordered.count { it.ip in liveMirrorIps }
            val liveLabel = if (liveMirrorIps.isEmpty()) "" else
                " • live-зеркало: " + matches + " совпадений"
            return Pair(ordered, "проверенное зеркало VPN Gate • " + mirror.second + liveLabel)
        } catch (error: Exception) {
            mirrorFailure = error
        }

        try {
            val csvBytes = readHttpsBytes("https://www.vpngate.net/api/iphone/", 8 * 1024 * 1024)
            val csv = String(csvBytes, Charsets.UTF_8).removePrefix("\uFEFF")
            val lines = csv.lineSequence().map { it.trimEnd('\r') }
                .filter { it.isNotBlank() && it.trim() != "*" && !it.startsWith("*") }.toList()
            val header = lines.indexOfFirst { it.trimStart('#').startsWith("HostName,", ignoreCase = true) }
            require(header >= 0) { "Официальный CSV VPN Gate не содержит строки заголовков." }
            val columns = parseCsvLine(lines[header].trimStart('#')).map { it.trim() }
            val hostIndex = columns.indexOf("HostName")
            val ipIndex = columns.indexOf("IP")
            val scoreIndex = columns.indexOf("Score")
            val pingIndex = columns.indexOf("Ping")
            val speedIndex = columns.indexOf("Speed")
            val countryIndex = columns.indexOf("CountryLong")
            val countryShortIndex = columns.indexOf("CountryShort")
            val sessionsIndex = columns.indexOf("NumVpnSessions")
            val configIndex = columns.indexOf("OpenVPN_ConfigData_Base64")
            require(listOf(hostIndex, ipIndex, scoreIndex, pingIndex, speedIndex, countryIndex,
                countryShortIndex, sessionsIndex, configIndex).all { it >= 0 }) {
                "Формат CSV VPN Gate изменился: обязательные поля не найдены."
            }
            val servers = lines.drop(header + 1).mapNotNull { line ->
                if (line.startsWith("#")) return@mapNotNull null
                val fields = parseCsvLine(line)
                if (fields.size != columns.size) return@mapNotNull null
                val host = fields[hostIndex].trim()
                val ip = fields[ipIndex].trim()
                val score = fields[scoreIndex].toLongOrNull() ?: 0L
                val ping = fields[pingIndex].toLongOrNull() ?: -1L
                val speed = fields[speedIndex].toLongOrNull() ?: 0L
                val country = fields[countryIndex].trim().ifBlank {
                    fields[countryShortIndex].trim().ifBlank { "Неизвестная страна" }
                }
                val sessions = fields[sessionsIndex].toIntOrNull() ?: 0
                val config = fields[configIndex].trim()
                if (host.isBlank() || !isValidIpv4(ip) || config.isBlank()) null
                else VpnGateServer(host, ip, country, ping, speed, sessions, score, config)
            }.distinctBy { it.ip }
                .sortedWith(compareByDescending<VpnGateServer> { it.score }
                    .thenBy { if (it.ping < 0) Long.MAX_VALUE else it.ping })
            require(servers.isNotEmpty()) { "Официальный каталог не содержит пригодных OpenVPN-конфигураций." }
            val ordered = prioritizeVpnGateServers(servers, liveMirrorIps).take(30)
            val matches = ordered.count { it.ip in liveMirrorIps }
            val liveLabel = if (liveMirrorIps.isEmpty()) "" else
                " + live-зеркало: " + matches + " совпадений"
            return Pair(ordered, "официальный VPN Gate API" + liveLabel)
        } catch (officialFailure: Exception) {
            throw IllegalStateException(
                "Зеркало VPN Gate: " + (mirrorFailure.message ?: "ошибка") +
                    "\nОфициальный API: " + (officialFailure.message ?: "ошибка")
            )
        }
    }

    private fun fetchVpnGateLiveMirrorIps(): Set<String> {
        val urls = listOf(
            "https://cdn.jsdelivr.net/gh/svg8bit/vpngate-pool@main/servers.csv",
            "https://raw.githubusercontent.com/svg8bit/vpngate-pool/main/servers.csv"
        )
        var lastFailure: Exception? = null
        for (url in urls) {
            try {
                val bytes = readHttpsBytes(url, 4 * 1024 * 1024, 4_500, 6_500)
                val lines = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
                    .lineSequence().map { it.trimEnd('\r') }
                    .filter { it.isNotBlank() && it.trim() != "*" }.toList()
                require(lines.size in 3..5002) { "Live-зеркало VPN Gate пустое или имеет недопустимый размер." }
                val headerIndex = lines.indexOfFirst {
                    it.trimStart('#').startsWith("HostName,", ignoreCase = true)
                }
                require(headerIndex >= 0) { "Live-зеркало VPN Gate не содержит заголовок CSV." }
                val columns = parseCsvLine(lines[headerIndex].trimStart('#')).map { it.trim() }
                val hostIndex = columns.indexOf("HostName")
                val ipIndex = columns.indexOf("IP")
                val lastAliveIndex = columns.indexOf("LastAlive")
                require(hostIndex >= 0 && ipIndex >= 0 && lastAliveIndex >= 0) {
                    "Live-зеркало не содержит поля HostName/IP/LastAlive."
                }
                val now = System.currentTimeMillis() / 1000L
                val activeIps = lines.drop(headerIndex + 1).mapNotNull { line ->
                    if (line.startsWith("#")) return@mapNotNull null
                    val fields = parseCsvLine(line)
                    if (fields.size <= maxOf(hostIndex, ipIndex, lastAliveIndex)) return@mapNotNull null
                    val host = fields[hostIndex].trim()
                    val ip = fields[ipIndex].trim()
                    val lastAlive = fields[lastAliveIndex].trim().toLongOrNull() ?: 0L
                    val ageSeconds = now - lastAlive
                    if (host.matches(Regex("[A-Za-z0-9._-]{1,253}")) &&
                        isValidIpv4(ip) && lastAlive > 0L && ageSeconds in -300L..1_800L) ip else null
                }.toSet()
                require(activeIps.isNotEmpty()) { "Live-зеркало не вернуло узлы с актуальным LastAlive." }
                return activeIps
            } catch (error: Exception) {
                lastFailure = error
            }
        }
        throw IllegalStateException("Дополнительное live-зеркало VPN Gate недоступно.", lastFailure)
    }

    private fun prioritizeVpnGateServers(
        servers: List<VpnGateServer>,
        liveIps: Set<String>
    ): List<VpnGateServer> {
        if (liveIps.isEmpty()) return servers
        return servers.sortedWith(
            compareBy<VpnGateServer> { if (it.ip in liveIps) 0 else 1 }
                .thenByDescending { it.score }
                .thenBy { if (it.ping < 0L) Long.MAX_VALUE else it.ping }
        )
    }

    private fun fetchVpnGateMirror(): Pair<List<VpnGateServer>, String> {
        val indexUrls = listOf(
            "https://raw.githubusercontent.com/GeorgeXie2333/vpngate-list-mirror/main/latest.json",
            "https://cdn.jsdelivr.net/gh/GeorgeXie2333/vpngate-list-mirror@main/latest.json",
            "https://fastly.jsdelivr.net/gh/GeorgeXie2333/vpngate-list-mirror@main/latest.json"
        )
        var index: org.json.JSONObject? = null
        val indexErrors = mutableListOf<String>()
        for (url in indexUrls) {
            try {
                val bytes = readHttpsBytes(url, 128 * 1024)
                val candidate = org.json.JSONObject(String(bytes, Charsets.UTF_8))
                require(candidate.optInt("schema_version", -1) == 1) {
                    "Неизвестная версия каталога VPN Gate."
                }
                index = candidate
                break
            } catch (error: Exception) {
                indexErrors.add(error.message ?: "ошибка загрузки индекса")
            }
        }
        val snapshotIndex = index ?: throw IllegalStateException(
            indexErrors.joinToString("; ").ifBlank { "Не удалось загрузить индекс VPN Gate." }
        )
        require(snapshotIndex.optInt("schema_version", -1) == 1) { "Версия схемы зеркала VPN Gate не поддерживается." }
        val commit = snapshotIndex.optString("data_commit")
        require(commit.matches(Regex("[0-9a-fA-F]{40}"))) { "Неверный идентификатор снимка VPN Gate." }
        val metadata = snapshotIndex.getJSONObject("files").getJSONObject("data/servers.json")
        val expectedBytes = metadata.optInt("bytes", -1)
        val expectedHash = metadata.optString("sha256").lowercase()
        require(expectedBytes in 1..(16 * 1024 * 1024)) { "Размер снимка недопустим." }
        require(expectedHash.matches(Regex("[0-9a-f]{64}"))) { "Хеш снимка недопустим." }

        val urls = listOf(
            "https://cdn.jsdelivr.net/gh/GeorgeXie2333/vpngate-list-mirror@" + commit + "/data/servers.json",
            "https://fastly.jsdelivr.net/gh/GeorgeXie2333/vpngate-list-mirror@" + commit + "/data/servers.json",
            "https://gcore.jsdelivr.net/gh/GeorgeXie2333/vpngate-list-mirror@" + commit + "/data/servers.json",
            "https://raw.githubusercontent.com/GeorgeXie2333/vpngate-list-mirror/" + commit + "/data/servers.json"
        )
        var verified: ByteArray? = null
        val errors = mutableListOf<String>()
        for (url in urls) {
            try {
                val candidate = readHttpsBytes(url, 16 * 1024 * 1024)
                require(candidate.size == expectedBytes) { "Размер снимка не совпал с индексом." }
                require(sha256(candidate) == expectedHash) { "SHA-256 снимка не совпал с индексом." }
                verified = candidate
                break
            } catch (error: Exception) {
                errors.add(error.message ?: "ошибка загрузки")
            }
        }
        val bytes = verified ?: throw IllegalStateException(errors.joinToString("; ").ifBlank {
            "Не удалось получить проверенный снимок VPN Gate."
        })
        val root = org.json.JSONObject(String(bytes, Charsets.UTF_8))
        require(root.optInt("schema_version", -1) == 1) { "Снимок VPN Gate имеет неизвестную схему." }
        val rows = root.getJSONArray("servers")
        require(rows.length() in 1..5000) { "Снимок VPN Gate пуст или слишком велик." }
        require(root.optInt("server_count", -1) == rows.length()) {
            "Количество серверов в снимке не совпадает с его заголовком."
        }
        require(snapshotIndex.optInt("server_count", -1) == rows.length() &&
            metadata.optInt("server_count", -1) == rows.length()) {
            "Количество серверов не совпадает с проверенным индексом."
        }

        val servers = mutableListOf<VpnGateServer>()
        for (i in 0 until rows.length()) {
            val item = rows.optJSONObject(i) ?: continue
            val host = item.optString("hostname")
            val ip = item.optString("ip")
            val encoded = item.optString("openvpn_config_base64")
            if (!host.matches(Regex("[A-Za-z0-9._-]{1,253}")) || !isValidIpv4(ip) || encoded.isBlank()) continue
            try {
                val config = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
                val configSize = item.optInt("openvpn_config_bytes", -1)
                val configHash = item.optString("openvpn_config_sha256").lowercase()
                if (config.isEmpty() || config.size > 1024 * 1024) continue
                if (configSize > 0 && config.size != configSize) continue
                if (configHash.isNotBlank() && sha256(config) != configHash) continue
                val text = String(config, Charsets.UTF_8)
                if (!text.contains("remote ", true) || !text.contains("client", true)) continue
                servers.add(VpnGateServer(
                    host = host,
                    ip = ip,
                    country = item.optString("country_name", "Неизвестная страна"),
                    ping = if (item.isNull("ping_ms")) -1L else item.optLong("ping_ms", -1L),
                    speed = item.optLong("speed_bps", 0L).coerceAtLeast(0L),
                    sessions = item.optInt("num_vpn_sessions", 0).coerceAtLeast(0),
                    score = item.optLong("score", 0L).coerceAtLeast(0L),
                    openVpnConfigBase64 = encoded
                ))
            } catch (_: Exception) {
                // Ignore a malformed row rather than discarding the verified snapshot.
            }
        }
        require(servers.isNotEmpty()) { "Проверенный снимок не содержит корректных OpenVPN-конфигураций." }
        return Pair(
            servers.sortedWith(compareByDescending<VpnGateServer> { it.score }
                .thenBy { if (it.ping < 0) Long.MAX_VALUE else it.ping }),
            snapshotIndex.optString("fetched_at").replace("T", " ").take(16)
        )
    }

    private fun readHttpsBytes(
        url: String,
        maxBytes: Int,
        connectTimeoutMs: Int = 15000,
        readTimeoutMs: Int = 25000
    ): ByteArray {
        val connection = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MATRIX-VPN-Android/0.6.2")
            setRequestProperty("Accept", "application/json,text/csv,text/plain,*/*")
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val code = connection.responseCode
            require(code in 200..299) { "HTTP " + code + " при загрузке каталога." }
            val output = java.io.ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= maxBytes) { "Ответ каталога превысил лимит размера." }
                    output.write(buffer, 0, count)
                }
            }
            return output.toByteArray()
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { String.format("%02x", it) }

    private fun isValidIpv4(value: String): Boolean {
        val parts = value.split(".")
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() } &&
                (part.toIntOrNull()?.let { it in 0..255 } == true)
        }
    }

    private data class VpnGateServer(
        val host: String,
        val ip: String,
        val country: String,
        val ping: Long,
        val speed: Long,
        val sessions: Int,
        val score: Long,
        val openVpnConfigBase64: String
    )

    private fun parseCsvLine(line: String): List<String> {
        val fields = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var index = 0
        while (index < line.length) {
            val ch = line[index]
            when {
                ch == '"' && quoted && index + 1 < line.length && line[index + 1] == '"' -> {
                    field.append('"')
                    index++
                }
                ch == '"' -> quoted = !quoted
                ch == ',' && !quoted -> {
                    fields.add(field.toString())
                    field.setLength(0)
                }
                else -> field.append(ch)
            }
            index++
        }
        fields.add(field.toString())
        return fields
    }

    private fun offerVpnGateProfile(server: VpnGateServer) {
        AlertDialog.Builder(this)
            .setTitle("Узел добровольца: ${server.country}")
            .setMessage(
                "Адрес: ${server.host} (${server.ip})\n\n" +
                "Это компьютер независимого добровольца, доступный через сеть VPN Gate. MATRIX подключается к нему встроенным OpenVPN 3 Core. " +
                "Оператор узла может видеть метаданные вашего трафика и ваш выходной IP. Не используйте такие узлы для банковских операций или конфиденциальных данных."
            )
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Сохранить и подключить") { _, _ -> connectVpnGateProfile(server) }
            .show()
    }

    private fun connectVpnGateProfile(server: VpnGateServer) {
        try {
            val decoded = android.util.Base64.decode(server.openVpnConfigBase64, android.util.Base64.DEFAULT)
            val profileText = String(decoded, Charsets.UTF_8)
            val inspected = VpnProfileInspector.inspect(profileText)
            require(inspected.format == ImportedVpnProfile.Format.OPENVPN) {
                "VPN Gate вернул конфигурацию, которая не распознана как OpenVPN."
            }
            val saved = SecureProfileVault.save(this, "MATRIX Community • ${server.country} • ${server.host}", "VPN Gate", profileText)
            openVpnProfileText = profileText
            wireGuardConfig = null
            activeProfileId = saved.id
            activeProfileName = saved.name
            activeProfileProvider = "VPN Gate"
            pendingOpenVpnStart = true
            SecureProfileVault.setActive(this, saved.id)
            requestSelectedProfileVpnPermission()
        } catch (error: Exception) {
            showError("Не удалось подготовить профиль OpenVPN", error.message ?: "Профиль сервера не удалось проверить.")
        }
    }

        private fun showProfilePoolDialog() {
        val profiles = SecureProfileVault.list(this)
            .sortedWith(compareByDescending<org.matrixvpn.profile.SavedVpnProfile> { NodeHealthStore.score(this, it.id) }
                .thenByDescending { it.createdAt })
        if (profiles.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Пул MATRIX пока пуст")
                .setMessage("Добавьте WARP, WireGuard/AmneziaWG или OpenVPN. Конфигурации хранятся в зашифрованном виде.")
                .setPositiveButton("Импортировать") { _, _ -> chooseVpnProfile() }
                .setNegativeButton("Закрыть", null).show()
            return
        }
        val labels = profiles.map { profile ->
            val marker = if (profile.provider.equals("WARP", true)) "WARP" else profile.format
            "${profile.name}\n$marker • оценка ${NodeHealthStore.score(this, profile.id)}/100 • ${NodeHealthStore.describe(this, profile.id)}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("ПУЛ ПРОФИЛЕЙ MATRIX")
            .setItems(labels) { _, which ->
                val chosen = profiles[which]
                try {
                    val text = SecureProfileVault.load(this, chosen.id)
                        ?: throw IllegalStateException("Не удалось расшифровать профиль. Импортируйте его заново.")
                    val inspected = VpnProfileInspector.inspect(text)
                    when (inspected.format) {
                        ImportedVpnProfile.Format.OPENVPN -> {
                            openVpnProfileText = text
                            wireGuardConfig = null
                        }
                        ImportedVpnProfile.Format.WIREGUARD, ImportedVpnProfile.Format.AMNEZIAWG -> {
                            openVpnProfileText = null
                            wireGuardConfig = Config.parse(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))
                        }
                        else -> throw IllegalArgumentException("Формат профиля не поддерживается.")
                    }
                    activeProfileId = chosen.id
                    activeProfileName = chosen.name
                    activeProfileProvider = chosen.provider
                    SecureProfileVault.setActive(this, chosen.id)
                    connectButton.isEnabled = true
                    status.text = "Выбран профиль: ${chosen.name}\nТип: ${chosen.format}\nVPN-туннель: ${if (tunnelUp || openVpnRunning) "подключён" else "отключён"}"
                } catch (e: Exception) {
                    showError("Не удалось выбрать профиль", e.message ?: "Проверьте файл конфигурации.")
                }
            }
            .setPositiveButton("Добавить") { _, _ -> chooseVpnProfile() }
            .setNeutralButton("Удалить") { _, _ -> showDeleteProfileDialog(profiles) }
            .setNegativeButton("Закрыть", null)
            .show()
    }

        private fun showDeleteProfileDialog(profiles: List<org.matrixvpn.profile.SavedVpnProfile>) {
        val labels = profiles.map { "${it.name} • ${it.provider}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Удалить сохранённый профиль")
            .setItems(labels) { _, which ->
                val item = profiles[which]
                AlertDialog.Builder(this).setTitle("Удалить ${item.name}?")
                    .setMessage("Будут удалены зашифрованная конфигурация и история проверок.")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Удалить") { _, _ ->
                        SecureProfileVault.delete(this, item.id)
                        if (activeProfileId == item.id) {
                            activeProfileId = null
                            SecureProfileVault.setActive(this, null)
                            wireGuardConfig = null
                            openVpnProfileText = null
                            pendingOpenVpnStart = false
                            connectButton.isEnabled = false
                            connectButton.text = "Подключить VPN"
                            status.text = "Активный профиль удалён. Импортируйте или выберите другой профиль."
                        }
                    }.show()
            }.setNegativeButton("Отмена", null).show()
    }

    private fun isMatrixLockdownEnabled(): Boolean {
        return try {
            val alwaysOnPackage = Settings.Secure.getString(contentResolver, "always_on_vpn_app")
            val lockdown = Settings.Secure.getInt(contentResolver, "always_on_vpn_lockdown", 0) == 1
            alwaysOnPackage == packageName && lockdown
        } catch (_: Exception) { false }
    }

    private fun showRecoveryStatus() {
        val enabled = isMatrixLockdownEnabled()
        val message = if (enabled) {
            "Системная блокировка Android включена для MATRIX. При трёх последовательных неудачных HTTPS-проверках приложение автоматически переберёт сохранённые профили WireGuard/AmneziaWG и OpenVPN, отключая старый движок до запуска следующего. Качество измеряется, пока приложение открыто. HTTPS-проверка не подтверждает криптографическое рукопожатие."
        } else {
            "Для безопасного автоматического переключения между OpenVPN и WireGuard/AmneziaWG откройте настройки Android → VPN → MATRIX, включите «Постоянная VPN» (Always-on VPN) и «Блокировать подключения без VPN» (Block connections without VPN). Без системной блокировки MATRIX не отключит текущий туннель ради другого."
        }
        AlertDialog.Builder(this)
            .setTitle(if (enabled) "Защита переключения активна" else "Нужно включить системную защиту")
            .setMessage(message)
            .setPositiveButton("Открыть настройки VPN") { _, _ ->
                try { startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) }
                catch (e: Exception) { showError("Настройки недоступны", e.message ?: "Откройте настройки Android → VPN вручную.") }
            }
            .setNegativeButton("Закрыть", null).show()
    }

    private fun importFromClipboard() {
        try {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip
            val text = if (clipboard.hasPrimaryClip() && clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
            } else ""
            if (text.isBlank()) {
                showPasteProfileDialog()
                return
            }
            processProfileText(text)
        } catch (e: Exception) {
            showError("Не удалось прочитать буфер телефона", e.message ?: "Скопируйте полный профиль и повторите попытку.")
        }
    }

    private fun chooseVpnProfile() {
        // Storage Access Framework works across Android 13–16 without broad storage permissions.
        // Keep the picker MIME filter unrestricted: some OEM document providers hide .conf files
        // when EXTRA_MIME_TYPES contains non-standard WireGuard/OpenVPN MIME types.
        val documentIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivityForResult(documentIntent, pickProfileRequest)
        } catch (_: android.content.ActivityNotFoundException) {
            // Compatibility fallback for devices without a working ACTION_OPEN_DOCUMENT provider.
            val contentIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivityForResult(Intent.createChooser(contentIntent, "Выберите файл конфигурации VPN"), pickProfileRequest)
            } catch (e: Exception) {
                showError("Выбор файлов недоступен", "На телефоне недоступен выбор файлов. Вставьте полный текст через пункт «Вставить конфигурацию WARP / VPN». Подробности: ${e.message ?: "неизвестная ошибка"}")
            }
        } catch (e: Exception) {
            showError("Не удалось открыть файлы", "Попробуйте вставить полный текст конфигурации WARP/WireGuard. Подробности: ${e.message ?: "неизвестная ошибка"}")
        }
    }

    private fun showPasteProfileDialog() {
        val input = EditText(this).apply {
            hint = "[Interface]\\nPrivateKey = …\\nAddress = …\\n\\n[Peer]\\nPublicKey = …\\nEndpoint = host:port"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 8
            maxLines = 16
            gravity = Gravity.TOP or Gravity.START
            setPadding(24, 20, 24, 20)
        }
        AlertDialog.Builder(this)
            .setTitle("Вставить конфигурацию WARP / VPN")
            .setMessage("Откройте генератор WARP, скопируйте полную конфигурацию WireGuard/AmneziaWG и вставьте её сюда. Не вставляйте путь к папке или только адрес сервера.")
            .setView(input)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Проверить") { _, _ -> processProfileText(input.text.toString()) }
            .show()
    }

    private fun connectOrDisconnect() {
        if (emergencyStopInProgress || vpnStopInProgress) return
        if (autoRecoveryInProgress) {
            emergencyStopAiAndVpn()
            return
        }
        if (engineSwitchInProgress || wireGuardStartupInProgress ||
            isOpenVpnActive() || isWireGuardActive()) {
            disconnectVpnEnginesOnly()
            return
        }
        if (openVpnProfileText == null && wireGuardConfig == null) {
            showError("Нет профиля VPN", "Сначала выберите WARP, найдите VPN или импортируйте профиль.")
            return
        }
        requestSelectedProfileVpnPermission()
    }

    private fun finishCancelledWireGuardStartup(token: Long) {
        runOnUiThread {
            if (wireGuardStartupToken != token) return@runOnUiThread
            wireGuardStartupInProgress = false
            wireGuardStartupToken = 0L
            if (!emergencyStopInProgress && !autoRecoveryInProgress &&
                isVpnOperationActive(token)) {
                engineSwitchInProgress = false
                connectButton.isEnabled = true
                warpModeButton.isEnabled = true
                refreshModeButtons()
            }
        }
    }

    /**
     * Read the peer handshake from the official WireGuard statistics API without
     * binding the app to a fork-specific GoBackend method. Returns -1 if unavailable.
     */
    private fun readWireGuardPeerHandshakeEpochSeconds(): Long {
        return try {
            val statisticsMethod = wireGuardBackend.javaClass.methods.firstOrNull {
                it.name == "getStatistics" && it.parameterCount == 1
            } ?: return -1L
            val statistics = statisticsMethod.invoke(wireGuardBackend, matrixTunnel) ?: return -1L
            val peersMethod = statistics.javaClass.methods.firstOrNull {
                it.name == "getPeers" && it.parameterCount == 0
            } ?: return -1L
            val peers = peersMethod.invoke(statistics) as? Map<*, *> ?: return -1L
            peers.values.mapNotNull { peer ->
                if (peer == null) return@mapNotNull null
                val handshakeMethod = peer.javaClass.methods.firstOrNull {
                    (it.name == "getLastHandshakeTime" || it.name == "getLastHandshake") &&
                        it.parameterCount == 0
                } ?: return@mapNotNull null
                val value = handshakeMethod.invoke(peer) ?: return@mapNotNull null
                when (value) {
                    is java.time.Instant -> value.epochSecond.takeIf { it > 0L }
                    is Number -> value.toLong().takeIf { it > 0L }
                    else -> null
                }
            }.maxOrNull() ?: 0L
        } catch (_: Exception) {
            -1L
        }
    }

    private fun startWireGuardTunnel(token: Long) {
        if (!isVpnOperationActive(token)) return
        val config = wireGuardConfig ?: run {
            wireGuardStartupInProgress = false
            wireGuardStartupToken = 0L
            engineSwitchInProgress = false
            warpModeButton.isEnabled = true
            connectButton.isEnabled = true
            refreshModeButtons()
            return
        }
        manualDisconnectInProgress = false
        wireGuardStartupInProgress = true
        wireGuardStartupToken = token
        val startingProfileId = activeProfileId
        val startingProfileName = activeProfileName
        status.text = "Запуск VPN-туннеля: " + startingProfileName + "…"
        connectButton.isEnabled = true
        warpModeButton.isEnabled = true
        refreshModeButtons()
        Thread {
            var finalText = ""
            var connected = false
            try {
                if (!isVpnOperationActive(token)) {
                    finishCancelledWireGuardStartup(token)
                    return@Thread
                }
                val started = synchronized(wireGuardLifecycleLock) {
                    if (!isVpnOperationActive(token)) {
                        false
                    } else {
                        wireGuardBackend.setState(matrixTunnel, State.UP, config)
                        true
                    }
                }
                if (!started) {
                    finishCancelledWireGuardStartup(token)
                    return@Thread
                }
                if (!isVpnOperationActive(token)) {
                    // The stop worker owns shutdown now. A stale startup worker must not
                    // issue DOWN later and accidentally tear down a newly selected profile.
                    finishCancelledWireGuardStartup(token)
                    return@Thread
                }
                // Generate real traffic first: WireGuard starts its handshake only after
                // an outbound packet. State.UP alone means only that the local TUN exists.
                val firstProbeStartedAt = SystemClock.elapsedRealtime()
                TunnelConnectivityProbe.checkAfterStartup(maxAttempts = 3, retryDelayMs = 1_000L)
                val handshakeDeadline = SystemClock.elapsedRealtime() + 25_000L
                var lastHandshake = 0L
                var handshakeStatsUnavailable = false
                while (SystemClock.elapsedRealtime() < handshakeDeadline) {
                    if (!isVpnOperationActive(token)) {
                        finishCancelledWireGuardStartup(token)
                        return@Thread
                    }
                    lastHandshake = readWireGuardPeerHandshakeEpochSeconds()
                    if (lastHandshake > 0L) break
                    // Some AmneziaWG Android builds expose no public statistics method.
                    // A missing stats API is not proof of a failed peer handshake: verify
                    // the tunnel with real HTTPS traffic below instead of tearing it down.
                    if (lastHandshake == -1L) {
                        handshakeStatsUnavailable = true
                        break
                    }
                    Thread.sleep(1_000L)
                }
                if (lastHandshake == 0L) {
                    throw IllegalStateException(
                        "Сервер не ответил на peer-handshake за 25 секунд. " +
                            "Проверьте адрес, порт, ключи и доступность сервера."
                    )
                }
                if (lastHandshake < -1L) {
                    throw IllegalStateException("Не удалось прочитать состояние peer: код $lastHandshake.")
                }
                if (!isVpnOperationActive(token)) {
                    finishCancelledWireGuardStartup(token)
                    return@Thread
                }

                // A confirmed handshake is necessary but not sufficient: verify actual
                // app traffic through the established tunnel before reporting usable access.
                val probe = TunnelConnectivityProbe.checkAfterStartup(maxAttempts = 3, retryDelayMs = 1_000L)
                val latency = (SystemClock.elapsedRealtime() - firstProbeStartedAt).coerceAtLeast(1L)
                if (startingProfileId != null) {
                    NodeHealthStore.record(this, startingProfileId, probe.reachable, latency)
                }
                if (!isVpnOperationActive(token)) {
                    finishCancelledWireGuardStartup(token)
                    return@Thread
                }
                if (!probe.reachable) {
                    throw IllegalStateException(
                        "Peer-handshake подтверждён, но внешний HTTPS-трафик через туннель не прошёл проверку. " +
                            probe.message
                    )
                }
                connected = true
                finalText = "Подключено: " + startingProfileName +
                    (if (handshakeStatsUnavailable) {
                        "\nСтатистика peer-handshake недоступна в этой версии AmneziaWG; реальный HTTPS-трафик подтверждён."
                    } else {
                        "\nPeer-handshake подтверждён."
                    }) +
                    "\n" + probe.message
            } catch (e: Exception) {
                finalText = "Ошибка запуска VPN: " + (e.message ?: e.javaClass.simpleName)
                // Never let an obsolete worker turn off a later user session.
                if (isVpnOperationActive(token)) {
                    runCatching { stopWireGuardAndWait(3_000L) }
                }
            }
            if (!isVpnOperationActive(token)) {
                finishCancelledWireGuardStartup(token)
                return@Thread
            }
            runOnUiThread {
                if (wireGuardStartupToken != token || !isVpnOperationActive(token)) return@runOnUiThread
                wireGuardStartupInProgress = false
                wireGuardStartupToken = 0L
                engineSwitchInProgress = false
                warpModeButton.isEnabled = true
                connectButton.isEnabled = true
                status.text = finalText
                refreshModeButtons()
                if (!connected && finalText.startsWith("Ошибка") && isMatrixLockdownEnabled()) {
                    startCrossEngineRecovery(startingProfileId, finalText)
                }
            }
        }.start()
    }

    private fun prepareVpnGateAutoQueue(servers: List<VpnGateServer>) {
        beginGarlicAutopilotSession()
        if (!isMatrixLockdownEnabled()) {
            showRecoveryStatus()
            return
        }
        val previousActiveId = SecureProfileVault.activeId(this)
        connectButton.isEnabled = false
        status.text = "Подготавливаю профили узлов VPN Gate для последовательной проверки…"
        Thread {
            val savedProfiles = mutableListOf<org.matrixvpn.profile.SavedVpnProfile>()
            val failures = mutableListOf<String>()
            for (server in servers.take(MAX_VPN_GATE_AUTO_CANDIDATES)) {
                try {
                    val decoded = android.util.Base64.decode(server.openVpnConfigBase64, android.util.Base64.DEFAULT)
                    val profile = String(decoded, Charsets.UTF_8)
                    require(VpnProfileInspector.inspect(profile).format == ImportedVpnProfile.Format.OPENVPN) {
                        "Каталог вернул некорректный OpenVPN-профиль."
                    }
                    val saved = SecureProfileVault.save(
                        this,
                        "MATRIX Auto • ${server.country} • ${server.host}",
                        "VPN Gate",
                        profile
                    )
                    savedProfiles.add(saved)
                    // SecureProfileVault.save selects every newly added profile.
                    // Restore the original active ID after each save so vault trimming
                    // does not evict the user's current profile during a batch.
                    SecureProfileVault.setActive(this, previousActiveId)
                } catch (error: Exception) {
                    failures.add("${server.host}: ${error.message ?: "ошибка профиля"}")
                }
            }
            SecureProfileVault.setActive(this, previousActiveId)
            runOnUiThread {
                connectButton.isEnabled = true
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (savedProfiles.isEmpty()) {
                    showError("Автоподбор не подготовлен", failures.take(5).joinToString("\n").ifBlank {
                        "Не удалось сохранить ни одного подходящего узла."
                    })
                    return@runOnUiThread
                }
                startCrossEngineRecovery(
                    previousActiveId,
                    "Автоподбор: проверяю ${savedProfiles.size} узлов VPN Gate; после них доступны сохранённые резервные WARP/WireGuard-профили.",
                    savedProfiles.map { it.id }
                )
                if (failures.isNotEmpty()) {
                    networkStatus.text = "Подготовлено ${savedProfiles.size} узлов; пропущено ${failures.size} некорректных профилей."
                }
            }
        }.start()
    }

    private fun isVpnSessionConnected(): Boolean =
        tunnelUp || openVpnState == MatrixVpnService.STATE_CONNECTED ||
            MatrixVpnService.currentState(this) == MatrixVpnService.STATE_CONNECTED

    private fun scheduleQualityMonitor(delayMs: Long = QUALITY_INTERVAL_MS) {
        if (isFinishing || isDestroyed) return
        qualityHandler.removeCallbacks(qualityMonitorRunnable)
        qualityHandler.postDelayed(qualityMonitorRunnable, delayMs)
    }

    /** Foreground quality monitor: three consecutive failed probes are needed before a switch. */
    private fun runQualityProbe() {
        if (qualityProbeInProgress || autoRecoveryInProgress || manualDisconnectInProgress || !isVpnSessionConnected()) return
        qualityProbeInProgress = true
        val checkedProfileId = activeProfileId
        Thread {
            val started = SystemClock.elapsedRealtime()
            val result = TunnelConnectivityProbe.check()
            val latency = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
            // Reachability is checked every 30 seconds. The independent 512 KiB
            // download sample runs even when HTTPS reachability failed, so a tunnel
            // with outbound packets but almost no inbound traffic is recorded as 0.
            // Throttle it to once per 10 minutes to conserve mobile data.
            val now = SystemClock.elapsedRealtime()
            val shouldMeasureDownload = now - lastDownloadProbeAt >= DOWNLOAD_PROBE_INTERVAL_MS
            val download = if (shouldMeasureDownload) {
                lastDownloadProbeAt = now
                DownloadSpeedProbe.measure()
            } else null
            if (checkedProfileId != null) {
                NodeHealthStore.record(this, checkedProfileId, result.reachable, latency, download?.kilobitsPerSecond)
            }
            val snapshot = qualityTracker.record(result.reachable, latency)
            runOnUiThread {
                qualityProbeInProgress = false
                if (manualDisconnectInProgress || !isVpnSessionConnected() || isFinishing || isDestroyed) return@runOnUiThread
                val label = when (snapshot.quality) {
                    TunnelQuality.HEALTHY -> "ХОРОШЕЕ"
                    TunnelQuality.DEGRADED -> "НЕСТАБИЛЬНО"
                    TunnelQuality.UNREACHABLE -> "НЕТ ДОСТУПА"
                    TunnelQuality.UNKNOWN -> "ПРОВЕРКА"
                }
                val measuredSpeed = download?.kilobitsPerSecond
                    ?: checkedProfileId?.let { NodeHealthStore.snapshot(this, it).averageDownloadKbps.takeIf { speed -> speed > 0L } }
                networkStatus.text = "VPN • $label • ${if (result.reachable) "${latency} мс" else "ошибка проверки"}" +
                    (measuredSpeed?.let { " • ↓ ${it} Кбит/с" } ?: "")
                if (snapshot.shouldFailover) {
                    if (isMatrixLockdownEnabled()) {
                        startCrossEngineRecovery(checkedProfileId, "Три последовательные проверки внешней сети завершились ошибкой.")
                    } else {
                        status.text = "VPN-туннель запущен, но внешний доступ не подтверждён.\nДля автоматического переключения включите Always-on VPN и блокировку подключений без VPN."
                    }
                } else if (!result.reachable) {
                    status.text = "Проверка качества VPN: неудача ${snapshot.consecutiveFailures}/3.\n${result.message}"
                }
            }
        }.start()
    }

    /**
     * Switches sequentially between both embedded engines. Android lockdown
     * is required so a handover failure cannot expose traffic outside the VPN.
     */
    private fun startCrossEngineRecovery(
        excludedProfileId: String?,
        reason: String,
        preferredProfileIds: List<String> = emptyList(),
        garlicRankingComplete: Boolean = false,
        recoveryIsWarpOverride: Boolean? = null
    ) {
        if (!garlicProfileSelector.isActive(garlicRunToken)) {
            status.text = "$reason\nАвтопереключение остановлено пользователем."
            return
        }
        if (autoRecoveryInProgress || pendingRecoveryReason != null) return
        if (!isMatrixLockdownEnabled()) {
            status.text = "$reason\nАвтоматический переход заблокирован: включите Android Always-on VPN и блокировку подключений без VPN."
            return
        }
        val vpnConsent = VpnService.prepare(this)
        if (vpnConsent != null) {
            pendingRecoveryReason = reason
            pendingRecoveryExcludedId = excludedProfileId
            pendingRecoveryPreferredIds = preferredProfileIds
            pendingRecoveryGarlicToken = garlicRunToken
            startActivityForResult(vpnConsent, vpnPermissionRequest)
            return
        }

        autoRecoveryInProgress = true
        qualityHandler.removeCallbacks(qualityMonitorRunnable)
        connectButton.isEnabled = true
        warpModeButton.isEnabled = true
        status.text = "$reason\nЗапускаю безопасное переключение. Нажмите кнопку режима, чтобы отменить."
        refreshModeButtons()

        val preferredOrder = preferredProfileIds.withIndex().associate { it.value to it.index }
        // WARP and the ordinary VPN mode are separate products in the UI; recovery must never cross between them.
        // A VPN Gate queue is always ordinary VPN, even if the previously selected profile happened to be WARP.
        val recoveryIsWarp = recoveryIsWarpOverride
            ?: (preferredProfileIds.isEmpty() && activeProfileProvider.equals("WARP", true))
        val candidates = SecureProfileVault.list(this)
            .filter { it.id != excludedProfileId && it.provider.equals("WARP", true) == recoveryIsWarp }
            .sortedWith(
                compareBy<org.matrixvpn.profile.SavedVpnProfile> { preferredOrder[it.id] ?: Int.MAX_VALUE }
                    .thenByDescending { NodeHealthStore.score(this, it.id) }
                    .thenByDescending { it.createdAt }
            )
            .take(MAX_CROSS_ENGINE_CANDIDATES)

        if (candidates.isEmpty()) {
            autoRecoveryInProgress = false
            qualityTracker.reset()
            status.text = "$reason\nВ пуле нет другого сохранённого профиля этого режима. Текущий туннель оставлен включённым."
            refreshModeButtons()
            scheduleQualityMonitor(QUALITY_INTERVAL_MS)
            finishDeferredAiStop()
            return
        }

        if (!garlicRankingComplete && garlicProfileSelector.isReady &&
            garlicProfileSelector.isActive(garlicRunToken) && candidates.size > 1) {
            val rankingToken = garlicRunToken
            garlicStatus.text = "MATRIX AI • Garlic выбирает резервный маршрут…"
            garlicProfileSelector.recommend(
                candidates, true, activeProfileId, setOfNotNull(excludedProfileId), rankingToken
            ).whenComplete { recommendation, error ->
                runOnUiThread {
                    if (!garlicProfileSelector.isActive(rankingToken)) return@runOnUiThread
                    val rankedIds = if (error == null && recommendation != null) {
                        listOf(recommendation.id) + preferredProfileIds.filterNot { it == recommendation.id }
                    } else preferredProfileIds
                    garlicStatus.text = if (error == null && recommendation != null) {
                        "MATRIX AI • " + garlicProfileSelector.lastDecisionSummary
                    } else {
                        "MATRIX AI • резерв по измеренной истории узлов"
                    }
                    startCrossEngineRecovery(
                        excludedProfileId,
                        reason,
                        rankedIds,
                        garlicRankingComplete = true,
                        recoveryIsWarpOverride = recoveryIsWarp
                    )
                }
            }
            return
        }

        val recoveryToken = garlicRunToken
        Thread {
            var selectedProfile: org.matrixvpn.profile.SavedVpnProfile? = null
            var selectedRaw: String? = null
            var selectedConfig: Config? = null
            var selectedEngine = ""
            val attempts = mutableListOf<String>()

            fun stopOpenVpnAndWait(): Boolean = this@MainActivity.stopOpenVpnAndWait(12_000L)
            fun stopWireGuardAndWait(): Boolean = this@MainActivity.stopWireGuardAndWait(5_000L)

            try {
                if (!stopOpenVpnAndWait()) {
                    attempts.add("OpenVPN не подтвердил отключение; переключение остановлено для безопасности.")
                } else if (!stopWireGuardAndWait()) {
                    attempts.add("WireGuard/AmneziaWG не подтвердил отключение; переключение остановлено для безопасности.")
                }

                for (candidate in candidates) {
                    if (!garlicProfileSelector.isActive(recoveryToken)) {
                        attempts.add("Автоматическое восстановление остановлено пользователем.")
                        break
                    }
                    if (attempts.any { it.contains("переключение остановлено") }) break
                    if (selectedProfile != null) break
                    try {
                        val raw = SecureProfileVault.load(this, candidate.id) ?: continue
                        val inspected = VpnProfileInspector.inspect(raw)
                        when (inspected.format) {
                            ImportedVpnProfile.Format.WIREGUARD,
                            ImportedVpnProfile.Format.AMNEZIAWG -> {
                                val config = Config.parse(ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8)))
                                val startedTunnel = synchronized(wireGuardLifecycleLock) {
                                    if (!garlicProfileSelector.isActive(recoveryToken)) {
                                        false
                                    } else {
                                        wireGuardBackend.setState(matrixTunnel, State.UP, config)
                                        true
                                    }
                                }
                                if (!startedTunnel) {
                                    attempts.add("Автоматическое восстановление отменено до запуска следующего туннеля.")
                                    break
                                }
                                Thread.sleep(1_500L)
                                val started = SystemClock.elapsedRealtime()
                                val probe = TunnelConnectivityProbe.check()
                                val latency = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
                                NodeHealthStore.record(this, candidate.id, probe.reachable, latency)
                                if (!garlicProfileSelector.isActive(recoveryToken)) {
                                    attempts.add("Автоматическое восстановление отменено пользователем.")
                                    break
                                }
                                attempts.add("${candidate.name} • AmneziaWG/WireGuard")
                                if (probe.reachable) {
                                    selectedProfile = candidate
                                    selectedRaw = raw
                                    selectedConfig = config
                                    selectedEngine = "WireGuard/AmneziaWG"
                                } else if (!stopWireGuardAndWait()) {
                                    attempts.add("Туннель WireGuard не подтвердил остановку; перебор прерван.")
                                    break
                                }
                            }
                            ImportedVpnProfile.Format.OPENVPN -> {
                                val needsCredentials = raw.lineSequence().any {
                                    it.trim().startsWith("auth-user-pass", true)
                                } && !raw.contains("<auth-user-pass>", true)
                                if (needsCredentials && !candidate.provider.equals("VPN Gate", true)) {
                                    attempts.add("${candidate.name} • пропущен: нужны учётные данные")
                                    continue
                                }
                                val user = if (candidate.provider.equals("VPN Gate", true)) "vpn" else ""
                                val pass = if (candidate.provider.equals("VPN Gate", true)) "vpn" else ""
                                MatrixVpnService.start(this, raw, user, pass)
                                val connected = waitForOpenVpnConnected(45_000L)
                                if (!garlicProfileSelector.isActive(recoveryToken)) {
                                    attempts.add("Автоматическое восстановление отменено пользователем.")
                                    break
                                }
                                if (connected) {
                                    Thread.sleep(1_000L)
                                    val started = SystemClock.elapsedRealtime()
                                    val probe = TunnelConnectivityProbe.check()
                                    val latency = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
                                    NodeHealthStore.record(this, candidate.id, probe.reachable, latency)
                                    attempts.add("${candidate.name} • OpenVPN 3")
                                    if (probe.reachable) {
                                        selectedProfile = candidate
                                        selectedRaw = raw
                                        selectedEngine = "OpenVPN 3"
                                    }
                                } else {
                                    attempts.add("${candidate.name} • OpenVPN 3 не подключился")
                                }
                                if (selectedProfile == null && !stopOpenVpnAndWait()) {
                                    attempts.add("OpenVPN не подтвердил отключение; дальнейший перебор остановлен.")
                                    break
                                }
                            }
                            else -> attempts.add("${candidate.name} • неподдерживаемый формат")
                        }
                    } catch (error: Exception) {
                        attempts.add("${candidate.name} • ошибка: ${error.message ?: error.javaClass.simpleName}")
                        val stillOwner = garlicProfileSelector.isActive(recoveryToken)
                        val openVpnStopped = !stillOwner || stopOpenVpnAndWait()
                        val wireGuardStopped = !stillOwner || stopWireGuardAndWait()
                        if (stillOwner && (!openVpnStopped || !wireGuardStopped)) {
                            attempts.add("Активный VPN-движок не подтвердил остановку; дальнейшее переключение прекращено.")
                            break
                        }
                    }
                }
            } catch (error: Exception) {
                attempts.add("Ошибка восстановления: ${error.message ?: error.javaClass.simpleName}")
            }

            val stillRecoveryOwner = garlicProfileSelector.isActive(recoveryToken) &&
                garlicRunToken == recoveryToken
            if (!stillRecoveryOwner) {
                // The emergency-stop worker is responsible for both engines. An obsolete
                // recovery worker must never issue a late DOWN against a newer session.
                selectedProfile = null
                selectedRaw = null
                selectedConfig = null
                selectedEngine = ""
            }
            val recovered = stillRecoveryOwner && selectedProfile != null
            if (!recovered && stillRecoveryOwner) {
                stopOpenVpnAndWait()
                stopWireGuardAndWait()
            }
            runOnUiThread {
                if (!garlicProfileSelector.isActive(recoveryToken) || garlicRunToken != recoveryToken) return@runOnUiThread
                autoRecoveryInProgress = false
                connectButton.isEnabled = true
                if (recovered) {
                    val chosen = selectedProfile!!
                    activeProfileId = chosen.id
                    activeProfileName = chosen.name
                    activeProfileProvider = chosen.provider
                    SecureProfileVault.setActive(this, chosen.id)
                    if (selectedEngine == "OpenVPN 3") {
                        openVpnProfileText = selectedRaw
                        wireGuardConfig = null
                        openVpnState = MatrixVpnService.currentState(this)
                        openVpnRunning = openVpnState == MatrixVpnService.STATE_CONNECTED
                    } else {
                        openVpnProfileText = null
                        wireGuardConfig = selectedConfig
                        openVpnState = MatrixVpnService.STATE_DISCONNECTED
                        openVpnRunning = false
                    }
                    qualityTracker.reset()
                    status.text = "Автоматическое переключение выполнено.\nДвижок: $selectedEngine\nПрофиль: ${chosen.name}\nПроверка внешнего HTTPS успешна."
                    refreshModeButtons()
                    scheduleQualityMonitor(QUALITY_FIRST_PROBE_DELAY_MS)
                } else {
                    openVpnState = MatrixVpnService.currentState(this)
                    openVpnRunning = openVpnState == MatrixVpnService.STATE_CONNECTED ||
                        openVpnState == MatrixVpnService.STATE_CONNECTING || openVpnState == MatrixVpnService.STATE_DISCONNECTING
                    tunnelUp = false
                    status.text = "Автоматическое восстановление не нашло работающий профиль.\nПопыток: ${attempts.size}.\nСистемная блокировка Android остаётся включённой: обычный трафик не должен выходить напрямую.\n" +
                        attempts.take(8).joinToString("\n")
                    refreshModeButtons()
                }
                finishDeferredAiStop()
            }
        }.start()
    }

    private fun waitForOpenVpnConnected(timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            when (MatrixVpnService.currentState(this)) {
                MatrixVpnService.STATE_CONNECTED -> return true
                MatrixVpnService.STATE_ERROR, MatrixVpnService.STATE_DISCONNECTED -> return false
            }
            Thread.sleep(300L)
        }
        return false
    }

    private fun waitForOpenVpnStop(timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            when (MatrixVpnService.currentState(this)) {
                MatrixVpnService.STATE_DISCONNECTED, MatrixVpnService.STATE_ERROR -> return true
            }
            Thread.sleep(250L)
        }
        return false
    }

    private fun checkMatrixUpdates() {
        status.text = "MATRIX проверяет GitHub Releases…"
        Thread {
            val result = runCatching { MatrixReleaseUpdater.checkLatest(this) }
            runOnUiThread {
                val release = result.getOrNull()
                if (result.isFailure) {
                    showError("Не удалось проверить обновления", result.exceptionOrNull()?.message ?: "Проверьте подключение к интернету.")
                    return@runOnUiThread
                }
                if (release == null) {
                    status.text = "MATRIX: опубликованных обновлений пока нет."
                    AlertDialog.Builder(this)
                        .setTitle("MATRIX обновлён")
                        .setMessage("В репозитории пока нет опубликованного APK с новой версией.")
                        .setPositiveButton("Понятно", null)
                        .show()
                    return@runOnUiThread
                }
                AlertDialog.Builder(this)
                    .setTitle("Доступно обновление MATRIX")
                    .setMessage("Версия ${release.versionName} найдена в нашем GitHub-репозитории. Скачать и передать установку Android?")
                    .setPositiveButton("Скачать и установить") { _, _ ->
                        status.text = "MATRIX скачивает обновление…"
                        Thread {
                            val downloaded = runCatching { MatrixReleaseUpdater.downloadAndInstall(this, release) }
                            runOnUiThread {
                                downloaded.onSuccess { apk ->
                                    status.text = "APK загружен. Передаю установку Android…"
                                    runCatching { MatrixReleaseUpdater.requestInstall(this, apk) }
                                        .onFailure { showError("Установка обновления", it.message ?: "Android не запустил установщик.") }
                                }.onFailure {
                                    showError("Не удалось скачать обновление", it.message ?: "Ошибка загрузки APK.")
                                }
                            }
                        }.start()
                    }
                    .setNegativeButton("Позже", null)
                    .show()
            }
        }.start()
    }

    private fun scanHttpConnectProxies() {
        scanProxyButton.isEnabled = false
        scanProxyButton.text = "ПОИСК…"
        status.text = "MATRIX загружает бесплатные прокси и проверяет CONNECT + TLS…"
        Thread {
            val found = runCatching { PublicHttpConnectProxyScout.discoverAndCheck(12) }.getOrDefault(emptyList())
            runOnUiThread {
                scanProxyButton.isEnabled = true
                scanProxyButton.text = "ПРОКСИ\nСКАЧАТЬ"
                val fastest = found.firstOrNull()
                if (fastest == null) {
                    status.text = "Рабочие HTTP CONNECT прокси не найдены. Попробуйте позже."
                    showError("Прокси не найдены", "MATRIX скачал открытые списки и проверил HTTP CONNECT + TLS. Сейчас доступных адресов нет.")
                    return@runOnUiThread
                }
                selectedHttpProxyHost = fastest.host
                selectedHttpProxyPort = fastest.port
                status.text = "Прокси загружен и проверен: ${fastest.displayAddress} • ${fastest.latencyMs} мс. Нажмите «ПРОКСИ ПОДКЛЮЧИТЬ»."
            }
        }.start()
    }

    private fun enableSelectedHttpConnectProxy() {
        val host = selectedHttpProxyHost
        val port = selectedHttpProxyPort
        if (host.isNullOrBlank() || port == null) {
            showError("Сначала найдите прокси", "Нажмите «СКАНИРОВАТЬ И ИСКАТЬ ПРОКСИ» и выберите проверенный адрес.")
            return
        }
        var profile = openVpnProfileText
        if (profile.isNullOrBlank() && activeProfileId != null) {
            val stored = SecureProfileVault.load(this, activeProfileId!!)
            if (stored != null && VpnProfileInspector.inspect(stored).format == ImportedVpnProfile.Format.OPENVPN) profile = stored
        }
        if (profile.isNullOrBlank()) {
            showError("Нужен OpenVPN TCP-профиль", "Импортируйте или выберите OpenVPN TCP-профиль. HTTP CONNECT не работает с UDP-профилями.")
            return
        }
        try {
            val updated = OpenVpnHttpProxy.apply(profile, host, port)
            val saved = SecureProfileVault.save(this, "$activeProfileName • HTTP CONNECT".take(72), activeProfileProvider, updated)
            openVpnProfileText = updated
            wireGuardConfig = null
            activeProfileId = saved.id
            activeProfileName = saved.name
            activeProfileProvider = saved.provider
            pendingOpenVpnStart = false
            SecureProfileVault.setActive(this, saved.id)
            status.text = "Прокси $host:$port добавлен в отдельный профиль. Запускаю VPN…"
            refreshModeButtons()
            onVpnModeClick()
        } catch (error: Exception) {
            showError("Не удалось включить прокси", error.message ?: "Проверьте TCP-профиль.")
        }
    }

    private fun configureHttpConnectProxy() {
        var profile = openVpnProfileText
        if (profile.isNullOrBlank() && activeProfileId != null) {
            val stored = SecureProfileVault.load(this, activeProfileId!!)
            if (stored != null && VpnProfileInspector.inspect(stored).format == ImportedVpnProfile.Format.OPENVPN) {
                profile = stored
            }
        }
        if (profile.isNullOrBlank()) {
            showError("Нужен OpenVPN TCP-профиль", "Сначала выберите или импортируйте OpenVPN-профиль с TCP remote. Для UDP-профилей HTTP CONNECT не подходит.")
            return
        }

        val hostInput = EditText(this).apply {
            hint = "Адрес HTTP-прокси (например proxy.example)"
            setSingleLine(true)
            setText("")
        }
        val portInput = EditText(this).apply {
            hint = "Порт (например 8080)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
        }
        val findProxyButton = Button(this).apply {
            text = "НАЙТИ И ПРОВЕРИТЬ БЕСПЛАТНЫЕ ПРОКСИ"
            isAllCaps = false
            setOnClickListener {
                isEnabled = false
                text = "ПОИСК И ПРОВЕРКА…"
                status.text = "MATRIX ищет бесплатные HTTP CONNECT прокси и проверяет TLS-соединение через каждый адрес. Это может занять некоторое время."
                Thread {
                    val found = runCatching { PublicHttpConnectProxyScout.discoverAndCheck(12) }
                        .getOrDefault(emptyList())
                    runOnUiThread {
                        isEnabled = true
                        text = "НАЙТИ И ПРОВЕРИТЬ БЕСПЛАТНЫЕ ПРОКСИ"
                        if (found.isEmpty()) {
                            status.text = "Подходящих рабочих HTTP CONNECT прокси сейчас не найдено. Попробуйте позже."
                            showError("Прокси не найдены", "Публичные адреса часто отключаются или не пропускают защищённое соединение. MATRIX не будет выдавать простой открытый порт за рабочий прокси.")
                        } else {
                            val labels = found.map { "${it.displayAddress}  •  ${it.latencyMs} мс" }.toTypedArray()
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("Проверенные HTTP CONNECT прокси")
                                .setMessage("Выберите адрес. MATRIX автоматически заполнит адрес и порт. Проверка подтверждает CONNECT и TLS до тестового узла, но не гарантирует стабильность или безопасность публичного прокси.")
                                .setItems(labels) { _, which ->
                                    hostInput.setText(found[which].host)
                                    portInput.setText(found[which].port.toString())
                                    status.text = "Выбран прокси ${found[which].displayAddress}. Поля заполнены — можно сохранить профиль."
                                }
                                .setNegativeButton("Отмена", null)
                                .show()
                        }
                    }
                }.start()
            }
        }
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 8, 24, 8)
            addView(findProxyButton)
            addView(hostInput)
            addView(portInput)
        }
        AlertDialog.Builder(this)
            .setTitle("HTTP CONNECT • TCP")
            .setMessage("MATRIX может найти бесплатные публичные HTTP CONNECT прокси, проверить CONNECT + TLS и автоматически заполнить адрес и порт. Поддерживаются только TCP-профили OpenVPN; авторизация прокси пока не поддерживается. Публичные прокси недоверенные — не используйте их для чувствительных данных.")
            .setView(fields)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Сохранить копию") { _, _ ->
                try {
                    val updated = OpenVpnHttpProxy.apply(profile, hostInput.text.toString(), portInput.text.toString().toInt())
                    val baseName = "$activeProfileName • HTTP CONNECT".take(72)
                    val saved = SecureProfileVault.save(this, baseName, activeProfileProvider, updated)
                    openVpnProfileText = updated
                    wireGuardConfig = null
                    activeProfileId = saved.id
                    activeProfileName = saved.name
                    activeProfileProvider = saved.provider
                    pendingOpenVpnStart = false
                    SecureProfileVault.setActive(this, saved.id)
                    connectButton.isEnabled = true
                    status.text = "Создан отдельный TCP-прокси профиль.\n${saved.name}\nИсходная конфигурация сохранена без изменений."
                    refreshModeButtons()
                } catch (error: Exception) {
                    showError("Не удалось настроить HTTP CONNECT", error.message ?: "Проверьте TCP-профиль и адрес прокси.")
                }
            }
            .show()
    }

    /**
     * Restores the last supported profile after process/app restart.
     * The tunnel is deliberately not started automatically: Android VPN consent remains explicit.
     */
    private fun restoreSavedProfile() {
        val activeId = SecureProfileVault.activeId(this)
        if (activeId != null) {
            val metadata = SecureProfileVault.list(this).firstOrNull { it.id == activeId }
            val stored = SecureProfileVault.load(this, activeId)
            if (metadata != null && stored != null) {
                try {
                    val inspected = VpnProfileInspector.inspect(stored)
                    when (inspected.format) {
                        ImportedVpnProfile.Format.OPENVPN -> {
                            openVpnProfileText = stored
                            wireGuardConfig = null
                        }
                        ImportedVpnProfile.Format.WIREGUARD, ImportedVpnProfile.Format.AMNEZIAWG -> {
                            openVpnProfileText = null
                            wireGuardConfig = Config.parse(ByteArrayInputStream(stored.toByteArray(Charsets.UTF_8)))
                        }
                        else -> throw IllegalArgumentException("Сохранённый профиль имеет неподдерживаемый формат.")
                    }
                    activeProfileId = metadata.id
                    activeProfileName = metadata.name
                    activeProfileProvider = metadata.provider
                    connectButton.isEnabled = wireGuardConfig != null || openVpnProfileText != null
                    status.text = "Пул MATRIX восстановлен\nАктивный профиль: ${metadata.name}\nVPN-туннель: ${if (openVpnRunning) "работает" else "отключён"}"
                    return
                } catch (_: Exception) {
                    SecureProfileVault.delete(this, activeId)
                }
            }
        }
        val legacy = SecureProfileStore.load(this) ?: return
        try {
            val inspected = VpnProfileInspector.inspect(legacy)
            require(inspected.format == ImportedVpnProfile.Format.WIREGUARD ||
                inspected.format == ImportedVpnProfile.Format.AMNEZIAWG) {
                "Сохранённый профиль больше не поддерживается."
            }
            wireGuardConfig = Config.parse(ByteArrayInputStream(legacy.toByteArray(Charsets.UTF_8)))
            openVpnProfileText = null
            val saved = SecureProfileVault.save(this, "Мигрированный профиль", "Импорт", legacy)
            activeProfileId = saved.id
            activeProfileName = saved.name
            activeProfileProvider = saved.provider
            connectButton.isEnabled = true
            status.text = "Старый профиль перенесён в пул MATRIX\nVPN-туннель: отключён"
        } catch (e: Exception) {
            wireGuardConfig = null
            openVpnProfileText = null
            connectButton.isEnabled = false
            status.text = "Сохранённый профиль повреждён или больше не поддерживается."
            showError("Не удалось восстановить профиль", e.message ?: "Импортируйте конфигурацию заново.")
        }
    }

    private fun showError(title: String, message: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("Понятно", null).show()
    }

    @Deprecated("Используется системный выбор файлов для совместимости с разными версиями Android.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == garlicModelPackRequest) {
            if (resultCode == RESULT_OK) data?.data?.let { installGarlicModelPack(it) }
            return
        }
        if (requestCode == vpnPermissionRequest) {
            val recoveryReason = pendingRecoveryReason
            val recoveryToken = pendingRecoveryGarlicToken
            pendingRecoveryGarlicToken = null
            val selectedProfileToken = pendingVpnOperationToken
            pendingVpnOperationToken = null
            if (selectedProfileToken != null && !isVpnOperationActive(selectedProfileToken)) {
                pendingOpenVpnStart = false
                status.text = "Отложенное подключение отменено пользователем."
                refreshModeButtons()
                return
            }
            if (recoveryReason != null &&
                (recoveryToken == null || !garlicProfileSelector.isActive(recoveryToken))) {
                pendingRecoveryReason = null
                pendingRecoveryExcludedId = null
                pendingRecoveryPreferredIds = emptyList()
                status.text = "Автоматическое переключение отменено аварийной остановкой."
                return
            }
            if (resultCode == RESULT_OK && recoveryReason != null) {
                val excludedId = pendingRecoveryExcludedId
                val preferredIds = pendingRecoveryPreferredIds
                pendingRecoveryReason = null
                pendingRecoveryExcludedId = null
                pendingRecoveryPreferredIds = emptyList()
                startCrossEngineRecovery(excludedId, recoveryReason, preferredIds)
            } else if (resultCode == RESULT_OK) {
                if (selectedProfileToken != null) startSelectedVpnTunnel(selectedProfileToken)
                else {
                    status.text = "Подключение отменено: отсутствует действующий запрос MATRIX."
                    refreshModeButtons()
                }
            } else {
                pendingRecoveryReason = null
                pendingRecoveryExcludedId = null
                pendingRecoveryPreferredIds = emptyList()
                pendingRecoveryGarlicToken = null
                showError("Разрешение VPN не предоставлено", "Android не разрешил приложению MATRIX создать VPN-туннель.")
                scheduleQualityMonitor(QUALITY_FIRST_PROBE_DELAY_MS)
            }
            return
        }
        if (requestCode != pickProfileRequest || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        try {
            val profileText = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?: throw IllegalArgumentException("Не удалось прочитать выбранный файл.")
            processProfileText(profileText)
        } catch (e: Exception) {
            showError("Не удалось прочитать профиль VPN", e.message ?: "Не удалось проверить выбранный файл.")
        }
    }

    private fun processProfileText(
        profileText: String,
        suggestedName: String? = null,
        providerLabel: String = "Импорт"
    ) {
        try {
            require(profileText.isNotBlank()) { "Конфигурация пустая. Вставьте текст или выберите полный файл .conf." }
            require(profileText.length <= 2_000_000) { "Файл слишком большой для безопасного импорта." }
            val profile = VpnProfileInspector.inspect(profileText)
            val formatLabel = when (profile.format) {
                ImportedVpnProfile.Format.WIREGUARD -> "WireGuard"
                ImportedVpnProfile.Format.AMNEZIAWG -> "AmneziaWG (AWG)"
                ImportedVpnProfile.Format.OPENVPN -> "OpenVPN"
                ImportedVpnProfile.Format.UNKNOWN -> "Неизвестный формат профиля"
            }
            wireGuardConfig = null
            openVpnProfileText = if (profile.format == ImportedVpnProfile.Format.OPENVPN) profileText else null
            if (profile.format == ImportedVpnProfile.Format.WIREGUARD || profile.format == ImportedVpnProfile.Format.AMNEZIAWG) {
                try {
                    wireGuardConfig = Config.parse(ByteArrayInputStream(profileText.toByteArray(Charsets.UTF_8)))
                } catch (e: Exception) {
                    showError("Неверный профиль WireGuard", e.message ?: "Проверка WireGuard отклонила эту конфигурацию.")
                }
            }
            connectButton.isEnabled = wireGuardConfig != null || openVpnProfileText != null
            if (wireGuardConfig != null || openVpnProfileText != null) {
                try {
                    val defaultName = suggestedName
                        ?: profile.endpointHints.firstOrNull()?.substringBeforeLast(':')?.takeIf { it.isNotBlank() }
                        ?: "Профиль ${System.currentTimeMillis()}"
                    activeProfileId = null
                    activeProfileName = defaultName
                    activeProfileProvider = providerLabel
                    val saved = SecureProfileVault.save(this, defaultName, providerLabel, profileText)
                    activeProfileId = saved.id
                    activeProfileName = saved.name
                    activeProfileProvider = saved.provider
                    SecureProfileVault.setActive(this, saved.id)
                    if (wireGuardConfig != null) SecureProfileStore.save(this, profileText)
                } catch (e: Exception) {
                    activeProfileId = null
                    showError("Не удалось сохранить профиль", e.message ?: "Профиль проверен, но не добавлен в зашифрованный пул. Подключение останется доступно в памяти до закрытия приложения.")
                }
            } else if (profile.format != ImportedVpnProfile.Format.OPENVPN) {
                SecureProfileStore.clear(this)
            }
            val endpointText = if (profile.endpointHints.isEmpty()) "Адрес сервера не найден" else profile.endpointHints.joinToString("\n")
            val details = buildString {
                append("Определённый формат: ").append(formatLabel).append("\n")
                if (profile.peerCount > 0) append("Количество узлов: ").append(profile.peerCount).append("\n")
                append("Обнаруженные адреса серверов:\n").append(endpointText).append("\n\n")
                if (profile.hasInlineCredentials) append("Профиль содержит приватные ключи или учётные данные. Не передавайте его посторонним.\n\n")
                if (wireGuardConfig != null && profile.format == ImportedVpnProfile.Format.AMNEZIAWG) append("Профиль AmneziaWG принят встроенным AWG-модулем. Можно подключаться.")
                else if (wireGuardConfig != null) append("Конфигурация WireGuard проверена встроенным модулем. Можно подключаться.")
                else if (profile.format == ImportedVpnProfile.Format.OPENVPN) append("Профиль OpenVPN проверен и сохранён. Подключение выполняется встроенным OpenVPN 3 Core прямо внутри MATRIX.")
                else append("Подходящая конфигурация VPN не загружена.")
                if (wireGuardConfig != null) {
                    append("\n\nПрофиль WireGuard/AmneziaWG добавлен в зашифрованный пул MATRIX (Android Keystore) и выбран активным. Откройте «Мои профили» для управления несколькими конфигурациями. Автоподключение при запуске приложения не выполняется.")
                } else if (profile.format == ImportedVpnProfile.Format.OPENVPN) {
                    append("\n\nOpenVPN-профиль сохранён в зашифрованном хранилище MATRIX. Для VPN Gate используются стандартные учётные данные vpn/vpn; для частных серверов приложение запросит логин и пароль при подключении.")
                } else {
                    append("\n\nПрофиль не сохранён и не может быть подключён встроенным движком MATRIX.")
                }
            }
            status.text = if (wireGuardConfig != null || openVpnProfileText != null) "Профиль $formatLabel готов: $activeProfileName\nVPN-туннель: ${if (tunnelUp || openVpnRunning) "подключён" else "отключён"}"
            else "Профиль проверен: $formatLabel\nVPN-туннель: отключён"
            AlertDialog.Builder(this).setTitle("Профиль VPN обработан").setMessage(details).setPositiveButton("Понятно", null).show()
        } catch (e: Exception) {
            showError("Не удалось обработать профиль VPN", e.message ?: "Не удалось проверить конфигурацию.")
        }
    }
}