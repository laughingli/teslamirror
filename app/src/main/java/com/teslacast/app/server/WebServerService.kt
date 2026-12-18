package com.teslacast.app.server

import android.app.ActivityManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import com.teslacast.app.R
import com.teslacast.app.cast.ScreenCaptureService
import com.teslacast.app.control.RemoteControlAccessibilityService
import com.teslacast.app.model.CastConfig
import com.teslacast.app.shizuku.ShizukuManager
import com.teslacast.app.ui.MainActivity
import com.teslacast.app.util.CastPrefs
import com.teslacast.app.util.CloudflaredManager
import com.teslacast.app.util.DuckDnsUpdater
import com.teslacast.app.util.FileLog
import com.teslacast.app.util.NetworkUtil
import com.teslacast.app.util.SslUtil
import com.teslacast.app.vpn.LocalVpnService
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.math.roundToInt
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper

class WebServerService : Service() {

    companion object {
        private const val TAG = "TC-Server"
        const val CHANNEL_ID = "server_channel"
        const val ACTION_START = "com.teslacast.app.START_SERVER"
        const val ACTION_STOP = "com.teslacast.app.STOP_SERVER"
        const val ACTION_UPDATE_PROJECTION = "com.teslacast.app.UPDATE_PROJECTION"
        const val ACTION_RC_CONNECTED = "com.teslacast.app.RC_CONNECTED"
        const val ACTION_RC_DISCONNECTED = "com.teslacast.app.RC_DISCONNECTED"
        const val EXTRA_USE_VPN = "use_vpn"
        const val EXTRA_CONFIG = "cast_config"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CLIENT_VERSION = "1.34.4"

        private const val NOTIFICATION_ID = 1002
        private const val PERMISSION_REQUEST_RC = 1001

        @Volatile
        private var _instance: WebServerService? = null
        val instance: WebServerService? get() = _instance

        fun isRunning(): Boolean = _instance != null

        var onServerStarted: ((String) -> Unit)? = null
        var onTunnelUrlReady: ((String) -> Unit)? = null
    }

    private var httpServer: CastServer? = null
    private var httpsServer: CastServer? = null
    private val clients = CopyOnWriteArrayList<StreamWebSocketClient>()
    private val gson = Gson()
    private lateinit var config: CastConfig
    private var isRunning = AtomicBoolean(false)
    private var useVpn = false
    @Volatile private var serverIp: String? = null
    @Volatile private var lastPublishedIp: String? = null
    @Volatile private var waitingForPermission = false
    private var permissionRequestLaunchTime: Long = 0
    private var wakeLock: PowerManager.WakeLock? = null

    private var cloudflaredManager: CloudflaredManager? = null
    @Volatile private var tunnelUrl: String? = null
    private var projectionResultCode: Int = 0
    private var projectionResultData: Intent? = null
    @Volatile private var h264Ready = false
    @Volatile private var lastFrameTimeMs: Long = 0
    private var healthCheckThread: Thread? = null
    @Volatile private var healthCheckRunning = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var displayListener: DisplayManager.DisplayListener? = null
    @Volatile private var lastLandscapeOrientation: Boolean? = null

    private fun isRcActive(): Boolean {
        return config.enableRemoteControl &&
            (RemoteControlAccessibilityService.isServiceEnabled() || ShizukuManager.isReady())
    }

    private fun buildReadyMsg(): String = buildReadyMsgFor(0)

    private fun buildReadyMsgFor(streamId: Int): String {
        val info = ScreenCaptureService.streamInfo(streamId)
        val codec = info?.codec ?: ScreenCaptureService.cachedCodecStr
        val w = info?.width ?: config.width
        val h = info?.height ?: config.height
        val fps = info?.fps ?: config.fps
        return """{"type":"ready","stream":$streamId,"width":$w,"height":$h,"fps":$fps,"codec":"$codec","mode":"h264","rc":${isRcActive()}}"""
    }

    fun broadcastReadyMsg() {
        for (c in clients.toList()) {
            if (c.clientOpen) c.sendSafe(buildReadyMsgFor(c.streamId))
        }
    }

    private fun isLandscapeOrientation(): Boolean {
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val r = wm.defaultDisplay.rotation
            r == Surface.ROTATION_90 || r == Surface.ROTATION_270
        } catch (e: Exception) {
            false
        }
    }

    private fun orientationMsg(): String =
        """{"type":"orientation","landscape":${isLandscapeOrientation()}}"""

    private fun startOrientationMonitor() {
        if (displayListener != null) return
        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            lastLandscapeOrientation = isLandscapeOrientation()
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {}
                override fun onDisplayRemoved(displayId: Int) {}
                override fun onDisplayChanged(displayId: Int) {
                    val ls = isLandscapeOrientation()
                    if (lastLandscapeOrientation != ls) {
                        lastLandscapeOrientation = ls
                        FileLog.i(TAG, "Orientation changed landscape=$ls clients=${clients.size}")
                        mainHandler.post {
                            broadcastToClients(orientationMsg())
                            try { ScreenCaptureService.requestSyncFrame() } catch (_: Exception) {}
                        }
                    }
                }
            }
            dm.registerDisplayListener(listener, mainHandler)
            displayListener = listener
            FileLog.i(TAG, "Orientation monitor started landscape=$lastLandscapeOrientation")
        } catch (e: Exception) {
            FileLog.w(TAG, "startOrientationMonitor failed: ${e.message}")
        }
    }

    private fun stopOrientationMonitor() {
        val l = displayListener ?: return
        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            dm.unregisterDisplayListener(l)
        } catch (_: Exception) {}
        displayListener = null
    }

    fun onRemoteControlServiceChanged(connected: Boolean) {
        if (::config.isInitialized && config.enableRemoteControl == !connected) {
            config = config.copy(enableRemoteControl = connected)
        }
        FileLog.i(TAG, "onRemoteControlServiceChanged connected=$connected rcCfg=${if (::config.isInitialized) config.enableRemoteControl else "init"} clients=${clients.size}")
        if (isRunning.get()) {
            mainHandler.post { broadcastReadyMsg() }
        }
    }

    private var rcStatusRunnable: Runnable? = null
    private fun startRcStatusMonitor() {
        rcStatusRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                if (!isRunning.get()) return
                val rcAlive = RemoteControlAccessibilityService.isServiceEnabled() || ShizukuManager.isReady()
                if (::config.isInitialized && config.enableRemoteControl) {
                    if (!rcAlive) {
                        FileLog.w(TAG, "RC status monitor: not alive, disabling rc")
                        config = config.copy(enableRemoteControl = false)
                        broadcastReadyMsg()
                    }
                } else if (::config.isInitialized && !config.enableRemoteControl) {
                    if (rcAlive) {
                        FileLog.i(TAG, "RC status monitor: alive, enabling rc")
                        config = config.copy(enableRemoteControl = true)
                        broadcastReadyMsg()
                    }
                }
                mainHandler.postDelayed(this, 2000)
            }
        }
        rcStatusRunnable = r
        mainHandler.postDelayed(r, 1000)
    }

    private val h264FrameListener: (Int, ByteArray, Boolean) -> Unit = { streamId, data, isKey ->
        if (streamId == 0) lastFrameTimeMs = System.currentTimeMillis()
        val snapshot = clients.toList()
        for (c in snapshot) {
            if (c.clientOpen && c.streaming && c.mode == "h264" && c.streamId == streamId) {
                c.setPendingFrame(data, isKey)
            }
        }
    }

    private fun startSendLoop() {
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _instance = this
        FileLog.i(TAG, "WebServerService onCreate")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                config = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getSerializableExtra(EXTRA_CONFIG, CastConfig::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getSerializableExtra(EXTRA_CONFIG) as? CastConfig
                } ?: CastConfig()
                config = resolveConfig(config)
                if (config.enableRemoteControl && RemoteControlAccessibilityService.isServiceEnabled()) {
                    FileLog.i(TAG, "ACTION_START: RC service already active, rc confirmed")
                } else if (config.enableRemoteControl) {
                    FileLog.i(TAG, "ACTION_START: rc=true in config but RC service not yet connected, will sync on connect")
                }
                useVpn = intent.getBooleanExtra(EXTRA_USE_VPN, false)
                projectionResultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                projectionResultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                CastPrefs.setCastActive(this, true, useVpn, config)
                FileLog.i(TAG, "ACTION_START http=${NetworkUtil.SERVER_PORT} https=${NetworkUtil.HTTPS_SERVER_PORT} vpn=$useVpn cfg=${config.width}x${config.height}@${config.fps}fps ${config.bitrate/1000}kbps rc=${config.enableRemoteControl} hasProjection=${projectionResultCode != 0 && projectionResultData != null}")
                if (isRunning.get()) {
                    if (projectionResultCode != 0 && projectionResultData != null) {
                        FileLog.i(TAG, "Server already running, updating projection data and restarting H.264 stream")
                        waitingForPermission = false
                        startH264Stream()
                    }
                } else {
                    startServer()
                }
            }
            ACTION_UPDATE_PROJECTION -> {
                projectionResultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                projectionResultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                FileLog.i(TAG, "ACTION_UPDATE_PROJECTION received, rc=$projectionResultCode hasData=${projectionResultData != null}")
                if (projectionResultCode != 0 && projectionResultData != null) {
                    waitingForPermission = false
                    if (isRunning.get()) {
                        if (Build.VERSION.SDK_INT >= 34) {
                            try { startForeground(true) } catch (e: Exception) { FileLog.w(TAG, "upgrade FGS type: ${e.message}") }
                        }
                        startH264Stream()
                    }
                }
            }
            ACTION_STOP -> {
                CastPrefs.clearCastActive(this)
                stopServer()
            }
        }
        return START_REDELIVER_INTENT
    }

    private fun getPhysicalDisplayInfo(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val display = wm.defaultDisplay

        var physW = 0
        var physH = 0
        var physRefresh = 0f

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val mode = display.mode
                physW = mode.physicalWidth
                physH = mode.physicalHeight
                physRefresh = mode.refreshRate
            }
        } catch (_: Exception) {}

        if (physW <= 0 || physH <= 0) {
            try {
                val metrics = DisplayMetrics()
                display.getRealMetrics(metrics)
                physW = metrics.widthPixels
                physH = metrics.heightPixels
                physRefresh = display.refreshRate
            } catch (_: Exception) {}
        }

        if (physW <= 0 || physH <= 0) {
            val dm = resources.displayMetrics
            physW = dm.widthPixels
            physH = dm.heightPixels
            physRefresh = display.refreshRate
        }

        if (physRefresh <= 0f) physRefresh = 60f
        return Triple(physW, physH, physRefresh.roundToInt().coerceAtLeast(30))
    }

    private fun resolveConfig(raw: CastConfig): CastConfig {
        val (physW, physH, devFps) = getPhysicalDisplayInfo()

        val isPortrait = physH > physW
        val shortSide = minOf(physW, physH)
        val longSide = maxOf(physW, physH)

        val actMgr = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        actMgr.getMemoryInfo(memInfo)
        val totalRamGb = memInfo.totalMem / (1024L * 1024L * 1024L)
        val sdkVer = Build.VERSION.SDK_INT

        val isHighEnd = totalRamGb >= 7 || sdkVer >= 33
        val isLowEnd = totalRamGb <= 3

        val isPreset = raw.width > 0 && raw.height > 0
        val presetShortEdge = if (isPreset) minOf(raw.width, raw.height) else 0

        var targetShort: Int
        var targetLong: Int
        var targetFps: Int
        var targetBpp: Float
        var targetMaxBitrate: Int

        if (isPreset) {
            targetShort = presetShortEdge
            val presetRatio = maxOf(raw.width, raw.height).toFloat() / presetShortEdge.toFloat()
            targetLong = (targetShort * presetRatio).toInt()
            targetFps = raw.fps.coerceIn(15, if (isLowEnd) 30 else 60)
            when {
                presetShortEdge <= 480 -> { targetBpp = 0.10f; targetMaxBitrate = 3_000_000 }
                presetShortEdge <= 720 -> { targetBpp = 0.14f; targetMaxBitrate = if (isLowEnd) 4_000_000 else 6_000_000 }
                else -> { targetBpp = if (isLowEnd) 0.12f else 0.16f; targetMaxBitrate = if (isLowEnd) 6_000_000 else 12_000_000 }
            }
        } else {
            targetShort = shortSide
            targetLong = longSide
            when {
                isLowEnd -> {
                    if (shortSide > 480) {
                        targetShort = 480
                        targetLong = (480 * longSide.toFloat() / shortSide.toFloat()).toInt()
                    }
                    targetFps = 30; targetBpp = 0.10f; targetMaxBitrate = 4_000_000
                }
                isHighEnd -> {
                    if (shortSide > 1080) {
                        targetShort = 1080
                        targetLong = (1080 * longSide.toFloat() / shortSide.toFloat()).toInt()
                    }
                    targetFps = minOf(devFps, 60)
                    targetBpp = 0.16f
                    targetMaxBitrate = when {
                        targetShort * targetLong <= 1280 * 720 -> 6_000_000
                        targetShort * targetLong <= 1920 * 1080 -> 8_000_000
                        else -> 12_000_000
                    }
                }
                else -> {
                    if (shortSide > 720) {
                        targetShort = 720
                        targetLong = (720 * longSide.toFloat() / shortSide.toFloat()).toInt()
                    }
                    targetFps = minOf(devFps, 60); targetBpp = 0.14f; targetMaxBitrate = 8_000_000
                }
            }
        }

        val encW: Int
        val encH: Int
        if (isPortrait) {
            encW = (targetShort / 16) * 16
            encH = (targetLong / 16) * 16
        } else {
            encW = (targetLong / 16) * 16
            encH = (targetShort / 16) * 16
        }

        val fps = targetFps
        val autoBitrate = (encW * encH * fps * targetBpp).toInt()
        val bitrate = if (raw.bitrate > 0 && isPreset) {
            raw.bitrate.coerceAtMost(targetMaxBitrate)
        } else {
            autoBitrate.coerceAtMost(targetMaxBitrate)
        }

        val mode = if (isPreset) "preset($presetShortEdge p)" else "native"
        val tier = if (isLowEnd) "low" else if (isHighEnd) "high" else "mid"
        val msg = "resolveConfig(server): physical=${physW}x$physH@${devFps}Hz ram=${totalRamGb}GB sdk=$sdkVer tier=$tier mode=$mode -> ${encW}x$encH @${fps}fps ${bitrate/1_000_000}Mbps"
        Log.i(TAG, msg)
        FileLog.i(TAG, msg)
        return raw.copy(width = encW, height = encH, fps = fps, bitrate = bitrate)
    }

    private fun startHealthCheck() {
        if (healthCheckRunning) return
        healthCheckRunning = true
        healthCheckThread = Thread({
            FileLog.i(TAG, "H264 health check thread started")
            var consecutiveFailures = 0
            var permissionRetryCount = 0
            while (healthCheckRunning) {
                try {
                    Thread.sleep(3000)
                    if (!isRunning.get()) continue
                    if (waitingForPermission) {
                        permissionRetryCount++
                        if (permissionRetryCount >= 10) {
                            permissionRetryCount = 0
                            FileLog.w(TAG, "Still waiting for permission, re-prompting user")
                            enterWaitingForPermission()
                        }
                        continue
                    }
                    permissionRetryCount = 0
                    if (!h264Ready || !ScreenCaptureService.isPipelineActive) {
                        if (ScreenCaptureService.isRunning() && !ScreenCaptureService.isPipelineActive) {
                            consecutiveFailures++
                            if (consecutiveFailures >= 2) {
                                FileLog.w(TAG, "Pipeline inactive detected (failures=$consecutiveFailures), notifying clients and triggering restart")
                                h264Ready = false
                                broadcastToClients("""{"type":"stream-paused"}""")
                                consecutiveFailures = 0
                                restartH264Stream()
                            }
                        } else if (!ScreenCaptureService.isRunning() && projectionResultCode != 0 && projectionResultData != null) {
                            consecutiveFailures++
                            if (consecutiveFailures >= 2) {
                                FileLog.w(TAG, "ScreenCaptureService not running, attempting to restart H264")
                                consecutiveFailures = 0
                                restartH264Stream()
                            }
                        }
                        continue
                    }
                    val now = System.currentTimeMillis()
                    val elapsed = now - lastFrameTimeMs
                    if (elapsed > 8000) {
                        consecutiveFailures++
                        FileLog.w(TAG, "No H.264 frame for ${elapsed}ms (failures=$consecutiveFailures)")
                        if (consecutiveFailures >= 2) {
                            FileLog.w(TAG, "Stream appears frozen, notifying clients and restarting pipeline")
                            h264Ready = false
                            broadcastToClients("""{"type":"stream-paused"}""")
                            restartH264Stream()
                            consecutiveFailures = 0
                        }
                    } else {
                        consecutiveFailures = 0
                    }
                } catch (e: Exception) {
                    FileLog.w(TAG, "Health check error: ${e.message}")
                }
            }
            FileLog.i(TAG, "H264 health check thread ended")
        }, "H264-HealthCheck").apply { isDaemon = true; start() }
    }

    private fun stopHealthCheck() {
        healthCheckRunning = false
        try { healthCheckThread?.join(2000) } catch (_: Exception) {}
        healthCheckThread = null
    }

    private fun broadcastToClients(msg: String) {
        for (c in clients.toList()) {
            if (c.clientOpen) c.sendSafe(msg)
        }
    }

    private fun restartH264Stream() {
        val rc = projectionResultCode
        val rd = projectionResultData
        if (rc == 0 || rd == null) {
            FileLog.w(TAG, "Cannot restart H.264 stream: no saved projection data, requesting permission")
            enterWaitingForPermission()
            return
        }
        FileLog.i(TAG, "Triggering ScreenCaptureService pipeline restart...")
        val intent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_RESTART_PIPELINE
        }
        try { startService(intent) } catch (e: Exception) {
            FileLog.e(TAG, "Failed to send restart intent, attempting full start", e)
            startH264Stream()
        }
        waitForH264Ready()
    }

    private fun waitForH264Ready() {
        Thread({
            try {
                for (wait in 0 until 60) {
                    if (!isRunning.get()) return@Thread
                    if (ScreenCaptureService.cachedSps != null && ScreenCaptureService.cachedPps != null && ScreenCaptureService.isPipelineActive) {
                        break
                    }
                    Thread.sleep(500)
                }
                if (ScreenCaptureService.cachedSps != null && ScreenCaptureService.cachedPps != null) {
                    h264Ready = true
                    val readyMsg = buildReadyMsg()
                    FileLog.i(TAG, "H.264 stream recovered, notifying clients")
                    broadcastToClients(readyMsg)
                    ScreenCaptureService.requestSyncFrame()
                } else {
                    FileLog.w(TAG, "H.264 stream did not recover within timeout")
                    broadcastToClients("""{"type":"stream-error"}""")
                }
            } catch (e: Exception) {
                FileLog.e(TAG, "waitForH264Ready error: ${e.message}")
            }
        }, "H264-WaitRecovery").start()
    }

    private fun setupPipelineCallback() {
        ScreenCaptureService.onPipelineStateChanged = { active ->
            mainHandler.post {
                FileLog.i(TAG, "Pipeline state changed: active=$active h264Ready=$h264Ready")
                if (active) {
                    if (ScreenCaptureService.cachedSps != null && ScreenCaptureService.cachedPps != null) {
                        h264Ready = true
                        val readyMsg = buildReadyMsg()
                        FileLog.i(TAG, "Pipeline active with codec data, notifying clients")
                        broadcastToClients(readyMsg)
                        ScreenCaptureService.requestSyncFrame()
                    }
                } else {
                    if (h264Ready) {
                        FileLog.w(TAG, "Pipeline became inactive while marked ready")
                        h264Ready = false
                        broadcastToClients("""{"type":"stream-paused"}""")
                    }
                    enterWaitingForPermission()
                }
            }
        }
    }

    private fun startServer() {
        startForeground()
        acquireWakeLock()
        isRunning.set(true)
        logAllInterfaces()

        setupPipelineCallback()
        startSendLoop()
        startHealthCheck()
        startRcStatusMonitor()
        startOrientationMonitor()

        val bindHost = "0.0.0.0"

        val sslFactories = try {
            SslUtil.createSslFactories(this)
        } catch (e: Exception) {
            FileLog.e(TAG, "Failed to create SSL factory: ${e.message}")
            null
        }
        val sslFactory = sslFactories?.serverSocketFactory
        val sslSocketFactory = sslFactories?.socketFactory

        httpServer = CastServer(bindHost, NetworkUtil.SERVER_PORT, false).also { server ->
            server.setServerSocketFactory(createBindFactory(bindHost, NetworkUtil.SERVER_PORT))
        }

        httpsServer = if (sslFactory != null && sslSocketFactory != null) {
            var protocols: Array<String>? = null
            val allProtoCandidates = listOf(
                arrayOf("TLSv1.2", "TLSv1.3"),
                arrayOf("TLSv1.3", "TLSv1.2"),
                arrayOf("TLSv1.2"),
                null as Array<String>?
            )
            for (p in allProtoCandidates) {
                try {
                    val testSs = sslFactory.createServerSocket() as javax.net.ssl.SSLServerSocket
                    if (p != null) testSs.enabledProtocols = p else testSs.enabledProtocols = testSs.supportedProtocols
                    protocols = p ?: testSs.enabledProtocols
                    testSs.close()
                    FileLog.i(TAG, "SSL protocols selected: ${protocols?.joinToString(",") ?: "default"}")
                    break
                } catch (e: Exception) {
                    FileLog.w(TAG, "SSL protocol probe failed for ${p?.joinToString(",")}: ${e.message}")
                }
            }
            if (protocols == null) {
                FileLog.e(TAG, "SSL protocol selection completely failed, HTTPS will not be available")
                null
            } else {
                CastServer(bindHost, NetworkUtil.HTTPS_SERVER_PORT, true).also { server ->
                    server.setServerSocketFactory(createSslBindFactory(bindHost, NetworkUtil.HTTPS_SERVER_PORT, sslSocketFactory, protocols))
                }
            }
        } else null

        try {
            httpServer?.start(5000, false)
            Log.i(TAG, "HTTP server started on $bindHost:${NetworkUtil.SERVER_PORT}")
            FileLog.i(TAG, "HTTP server started on $bindHost:${NetworkUtil.SERVER_PORT}")

            httpsServer?.start(5000, false)
            if (httpsServer != null) {
                Log.i(TAG, "HTTPS server started on $bindHost:${NetworkUtil.HTTPS_SERVER_PORT}")
                FileLog.i(TAG, "HTTPS server started on $bindHost:${NetworkUtil.HTTPS_SERVER_PORT}")
            } else {
                Log.w(TAG, "HTTPS server NOT started (no SSL context available)")
                FileLog.w(TAG, "HTTPS server NOT started (no SSL context available)")
            }

            val clientIp = NetworkUtil.getBestClientFacingIp()
            serverIp = if (useVpn) NetworkUtil.VPN_VIRTUAL_IP else clientIp
            onServerStarted?.invoke(serverIp ?: "")

            logAllInterfaces()
            val hotspotActive = NetworkUtil.isHotspotActive(this@WebServerService)
            val wlanClientIp = NetworkUtil.findWlanClientIp()
            FileLog.i(TAG, "Network state: hotspotActive=$hotspotActive wlanClientIp=$wlanClientIp bestClientIp=$clientIp")

            startH264Stream()
            if (useVpn) {
                val vpnUrl = NetworkUtil.getVpnHttpsUrl()
                FileLog.i(TAG, "VPN mode: broadcasting VPN URL: $vpnUrl")
                tunnelUrl = vpnUrl
                sendBroadcast(Intent("com.teslacast.app.TUNNEL_URL").apply {
                    putExtra("url", vpnUrl)
                    setPackage(packageName)
                })
                onTunnelUrlReady?.invoke(vpnUrl)
                registerNetworkCallback()
                scheduleDuckDnsUpdate()
            } else {
                startCloudflared()
            }

        } catch (e: Exception) {
            Log.e(TAG, "Failed to start server", e)
            FileLog.e(TAG, "Failed to start server: ${e.message}")
            isRunning.set(false)
            httpServer?.stop()
            httpsServer?.stop()
            httpServer = null
            httpsServer = null
            sendBroadcast(Intent("com.teslacast.app.SERVER_ERROR").apply {
                putExtra("error", e.message ?: e.javaClass.simpleName)
                setPackage(packageName)
            })
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun createBindFactory(bindHost: String, port: Int): NanoHTTPD.ServerSocketFactory {
        return object : NanoHTTPD.ServerSocketFactory {
            override fun create(): ServerSocket {
                val bindAddr = InetAddress.getByName(bindHost) as Inet4Address
                return object : ServerSocket() {
                    private fun protectSocket(s: Socket) {
                        try {
                            LocalVpnService.protectSocket(s)
                        } catch (e: Exception) {
                            Log.w(TAG, "protect socket failed: ${e.message}")
                        }
                    }
                    private fun protectServerSocket() {
                        LocalVpnService.protectServerSocket(this)
                    }
                    override fun bind(endpoint: SocketAddress, backlog: Int) {
                        val forcedPort = when (endpoint) {
                            is InetSocketAddress -> endpoint.port
                            else -> port
                        }
                        val forced = InetSocketAddress(bindAddr, forcedPort)
                        Log.i(TAG, "ServerSocket.bind() $bindAddr:$forcedPort")
                        FileLog.i(TAG, "ServerSocket.bind() $bindAddr:$forcedPort")
                        super.bind(forced, backlog)
                        protectServerSocket()
                    }
                    override fun accept(): Socket {
                        val s = super.accept()
                        protectSocket(s)
                        try { s.tcpNoDelay = true } catch (_: Exception) {}
                        try { s.sendBufferSize = 512 * 1024 } catch (_: Exception) {}
                        try { s.receiveBufferSize = 256 * 1024 } catch (_: Exception) {}
                        try { s.trafficClass = 0x10 } catch (_: Exception) {}
                        try { s.setPerformancePreferences(1, 2, 0) } catch (_: Exception) {}
                        return s
                    }
                }.apply { reuseAddress = true }
            }
        }
    }

    private fun createSslBindFactory(
        bindHost: String,
        port: Int,
        sslSocketFactory: SSLSocketFactory,
        sslProtocols: Array<String>
    ): NanoHTTPD.ServerSocketFactory {
        return object : NanoHTTPD.ServerSocketFactory {
            override fun create(): ServerSocket {
                val bindAddr = InetAddress.getByName(bindHost) as Inet4Address
                val plainSocket = object : ServerSocket() {
                    private fun doProtectAccepted(s: Socket) {
                        try { LocalVpnService.protectSocket(s) } catch (e: Exception) {
                            Log.w(TAG, "protect SSL-accepted socket failed: ${e.message}")
                        }
                        try { s.tcpNoDelay = true } catch (_: Exception) {}
                        try { s.sendBufferSize = 512 * 1024 } catch (_: Exception) {}
                        try { s.receiveBufferSize = 256 * 1024 } catch (_: Exception) {}
                        try { s.trafficClass = 0x10 } catch (_: Exception) {}
                        try { s.setPerformancePreferences(1, 2, 0) } catch (_: Exception) {}
                    }
                    private fun tuneSslSocket(ssl: SSLSocket) {
                        try { ssl.tcpNoDelay = true } catch (_: Exception) {}
                        try { ssl.sendBufferSize = 512 * 1024 } catch (_: Exception) {}
                        try { ssl.receiveBufferSize = 256 * 1024 } catch (_: Exception) {}
                        try { ssl.trafficClass = 0x10 } catch (_: Exception) {}
                    }
                    private fun doProtectServer() {
                        LocalVpnService.protectServerSocket(this)
                    }
                    override fun bind(endpoint: SocketAddress, backlog: Int) {
                        val forcedPort = when (endpoint) {
                            is InetSocketAddress -> endpoint.port
                            else -> port
                        }
                        val forced = InetSocketAddress(bindAddr, forcedPort)
                        Log.i(TAG, "SSL ServerSocket.bind() $bindAddr:$forcedPort")
                        FileLog.i(TAG, "SSL ServerSocket.bind() $bindAddr:$forcedPort")
                        super.bind(forced, backlog)
                        doProtectServer()
                    }
                    override fun accept(): Socket {
                        val plain = super.accept()
                        doProtectAccepted(plain)
                        return try {
                            val ssl = sslSocketFactory.createSocket(plain, plain.inetAddress.hostAddress, plain.port, true) as SSLSocket
                            ssl.useClientMode = false
                            ssl.enabledProtocols = sslProtocols
                            tuneSslSocket(ssl)
                            ssl
                        } catch (e: Exception) {
                            FileLog.e(TAG, "SSL wrap failed after accept: ${e.message}")
                            try { plain.close() } catch (_: Exception) {}
                            throw e
                        }
                    }
                }.apply { reuseAddress = true }
                return plainSocket
            }
        }
    }

    private fun startH264Stream() {
        Thread({
            try {
                val rc = projectionResultCode
                val rd = projectionResultData
                if (rc != 0 && rd != null) {
                    FileLog.i(TAG, "Starting ScreenCaptureService H.264 encoder...")
                    ScreenCaptureService.videoDataCallback = h264FrameListener

                    val intent = Intent(this, ScreenCaptureService::class.java).apply {
                        action = ScreenCaptureService.ACTION_START
                        putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, rc)
                        putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, rd)
                        putExtra(ScreenCaptureService.EXTRA_CONFIG, config)
                        putExtra(ScreenCaptureService.EXTRA_SURFACE_MODE, ScreenCaptureService.MODE_INTERNAL_CODEC)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(intent)
                    } else {
                        startService(intent)
                    }

                    Thread.sleep(500)
                    for (wait in 0 until 50) {
                        if (ScreenCaptureService.cachedSps != null && ScreenCaptureService.cachedPps != null) break
                        Thread.sleep(100)
                    }
                    h264Ready = true
                    waitingForPermission = false
                    val readyMsg = buildReadyMsg()
                    FileLog.i(TAG, "H.264 encoder started (sps=${ScreenCaptureService.cachedSps?.size ?: 0}B pps=${ScreenCaptureService.cachedPps?.size ?: 0}B codec=${ScreenCaptureService.cachedCodecStr}), notifying waiting clients")
                    for (c in clients) {
                        if (c.clientOpen && !c.streaming) {
                            c.sendSafe(readyMsg)
                        }
                    }
                } else {
                    FileLog.w(TAG, "No MediaProjection result data, entering waiting-for-permission mode")
                    enterWaitingForPermission()
                }
            } catch (e: Exception) {
                FileLog.e(TAG, "H.264 stream init failed", e)
                enterWaitingForPermission()
            }
        }, "H264-Init").start()
    }

    private fun enterWaitingForPermission() {
        waitingForPermission = true
        h264Ready = false
        broadcastToClients("""{"type":"need-permission"}""")
        val now = System.currentTimeMillis()
        if (now - permissionRequestLaunchTime > 1000) {
            permissionRequestLaunchTime = now
            FileLog.i(TAG, "Launching MainActivity for MediaProjection re-authorization")
            try {
                val resumeIntent = Intent(this, MainActivity::class.java).apply {
                    action = MainActivity.ACTION_RESUME_CAST
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                startActivity(resumeIntent)
            } catch (e: Exception) {
                FileLog.e(TAG, "Failed to launch MainActivity for permission: ${e.message}")
            }
        }
    }

    private fun startCloudflared() {
        Thread({
            try {
                val mgr = CloudflaredManager(this@WebServerService)
                cloudflaredManager = mgr
                mgr.startTunnel(NetworkUtil.SERVER_PORT, object : CloudflaredManager.Callback {
                    override fun onUrlReady(url: String) {
                        tunnelUrl = url
                        FileLog.i(TAG, "Cloudflared tunnel URL: $url")
                        onTunnelUrlReady?.invoke(url)
                        sendBroadcast(Intent("com.teslacast.app.TUNNEL_URL").apply {
                            putExtra("url", url)
                            setPackage(packageName)
                        })
                    }
                    override fun onError(error: String) {
                        FileLog.e(TAG, "Cloudflared error: $error")
                        sendBroadcast(Intent("com.teslacast.app.TUNNEL_ERROR").apply {
                            putExtra("error", error)
                            setPackage(packageName)
                        })
                    }
                    override fun onLog(line: String) {
                        FileLog.i(TAG, "cfd: $line")
                    }
                })
            } catch (e: Exception) {
                FileLog.e(TAG, "Failed to start cloudflared manager", e)
            }
        }, "cloudflared-launch").start()
    }

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    FileLog.i(TAG, "WiFi/AP network available, will re-check DuckDNS IP")
                    DuckDnsUpdater.resetBackoff()
                    mainHandler.postDelayed({ scheduleDuckDnsUpdate() }, 3000)
                }
                override fun onCapabilitiesChanged(network: Network, cap: NetworkCapabilities) {
                    DuckDnsUpdater.resetBackoff()
                    mainHandler.postDelayed({ scheduleDuckDnsUpdate() }, 3000)
                }
                override fun onLost(network: Network) {
                    FileLog.i(TAG, "WiFi network lost, will re-check when network returns")
                    mainHandler.postDelayed({ scheduleDuckDnsUpdate() }, 2000)
                }
            }
            cm.registerNetworkCallback(request, callback)
            networkCallback = callback
            FileLog.i(TAG, "Network callback registered for WiFi/AP changes")

            mainHandler.postDelayed({ scheduleDuckDnsUpdate() }, 5000)
        } catch (e: Exception) {
            FileLog.w(TAG, "Failed to register network callback: ${e.message}")
        }
    }

    private fun unregisterNetworkCallback() {
        try {
            networkCallback?.let {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(it)
                networkCallback = null
            }
        } catch (_: Exception) {}
    }

    private fun scheduleDuckDnsUpdate() {
        if (!useVpn || !isRunning.get()) return
        Thread({
            try {
                Thread.sleep(1500)

                val publishIp = resolvePublishableIp()
                if (publishIp == null) {
                    FileLog.w(TAG, "No publishable IP found for DuckDNS update (hotspot not active)")
                    FileLog.i(TAG, NetworkUtil.dumpNetworkInterfaces())
                    mainHandler.postDelayed({ scheduleDuckDnsUpdate() }, 5000)
                    return@Thread
                }
                if (publishIp == lastPublishedIp) {
                    FileLog.i(TAG, "DuckDNS already points to $publishIp, skip update")
                    return@Thread
                }
                FileLog.i(TAG, "Updating DuckDNS: ${NetworkUtil.DOMAIN} -> $publishIp")
                val ok = DuckDnsUpdater.updateNow(publishIp)
                if (ok) {
                    lastPublishedIp = publishIp
                    val domainUrl = NetworkUtil.getDomainHttpsUrl()
                    FileLog.i(TAG, "DuckDNS updated OK: ${NetworkUtil.DOMAIN} -> $publishIp, URL: $domainUrl")
                } else {
                    FileLog.w(TAG, "DuckDNS update returned non-OK for IP $publishIp")
                    mainHandler.postDelayed({ scheduleDuckDnsUpdate() }, 10000)
                }
            } catch (e: Exception) {
                FileLog.e(TAG, "DuckDNS async update failed", e)
            }
        }, "duckdns-update").start()
    }

    private fun resolvePublishableIp(): String? {
        return NetworkUtil.VPN_VIRTUAL_IP
    }

    private fun isCarrierIp(ip: String): Boolean {
        return ip.startsWith("10.202.") || ip.startsWith("10.201.") || ip.startsWith("10.200.") ||
               ip.startsWith("10.192.") || ip.startsWith("10.199.") ||
               ip.startsWith("10.212.")
    }

    private fun isPrivateIp(ip: String): Boolean {
        if (ip.startsWith("10.") || ip.startsWith("192.168.")) return true
        if (ip.startsWith("172.")) {
            val parts = ip.split(".")
            if (parts.size == 4) {
                val second = parts[1].toIntOrNull() ?: return false
                if (second in 16..31) return true
            }
        }
        if (ip.startsWith("127.") || ip.startsWith("100.") ||
            ip.startsWith("169.254.") || ip.startsWith("0.")) return true
        return false
    }

    private fun findHotspotApIpDirectly(): String? {
        val tetheredIps = findTetheredIfaceIps()
        if (tetheredIps.isNotEmpty()) {
            return tetheredIps.first()
        }
        try {
            for (intf in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                val name = intf.name ?: continue
                if (!intf.isUp) continue
                if (name == "lo" || name.startsWith("tun") || name.startsWith("rmnet")
                    || name.startsWith("ppp") || name.startsWith("dummy")
                    || name.startsWith("sit") || name.startsWith("ip6tnl")
                    || name.startsWith("p2p") || name.startsWith("wifi-aware")) continue
                for (addr in Collections.list(intf.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip == "192.168.43.1" || ip == "192.168.137.1") return ip
                        val last = ip.split(".").getOrNull(3)
                        val isLikelyAp = (name.startsWith("ap") || name.contains("ap")) &&
                                (ip.startsWith("192.168.") || ip.startsWith("172.") ||
                                 (ip.startsWith("10.") && !isCarrierIp(ip)))
                        val isWlanTethered = name.startsWith("wlan") &&
                                (ip.startsWith("192.168.") || ip.startsWith("172.") ||
                                 (ip.startsWith("10.") && !isCarrierIp(ip))) && last != null
                        val isCommonGw = (ip.startsWith("192.168.") ||
                                (ip.startsWith("172.") && ip.split(".").getOrNull(1)?.toIntOrNull() in 16..31)) &&
                                (last == "1" || last == "254")
                        if (isLikelyAp || isWlanTethered || isCommonGw) {
                            return ip
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return null
    }

    private fun findTetheredIfaceIps(): List<String> {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return emptyList()
            val method = cm.javaClass.getDeclaredMethod("getTetheredIfaces")
            method.isAccessible = true
            val ifaces = method.invoke(cm) as? Array<*> ?: return emptyList()
            val result = mutableListOf<String>()
            for (iface in ifaces) {
                val name = iface?.toString() ?: continue
                try {
                    val nif = NetworkInterface.getByName(name) ?: continue
                    if (!nif.isUp) continue
                    for (addr in Collections.list(nif.inetAddresses)) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (ip != "0.0.0.0" && !ip.startsWith("100.") && !ip.startsWith("169.254.")) {
                                result.add(ip)
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
            result
        } catch (_: Exception) { emptyList() }
    }

    private fun isHotspotInterfaceUp(): Boolean {
        try {
            for (intf in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                val name = intf.name ?: continue
                if ((name.startsWith("ap") || name.contains("ap")) && intf.isUp) return true
            }
        } catch (_: Exception) {}
        return false
    }

    private fun logAllInterfaces() {
        try {
            val sb = StringBuilder("Network interfaces:\n")
            for (intf in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                val name = intf.name ?: continue
                if (name == "lo" || name.startsWith("tun") || name.startsWith("dummy")) continue
                sb.append("  [$name] up=${intf.isUp}")
                for (addr in Collections.list(intf.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        sb.append(" ").append(addr.hostAddress)
                    }
                }
                sb.append("\n")
            }
            FileLog.i(TAG, sb.toString())
            Log.i(TAG, sb.toString())
        } catch (e: Exception) {
            FileLog.w(TAG, "logAllInterfaces failed: ${e.message}")
        }
    }

    private fun handleClientMessage(message: String, client: StreamWebSocketClient) {
        try {
            val msg = gson.fromJson(message, Map::class.java)
            when (msg["type"]) {
                "start", "h264-start" -> {
                    FileLog.i(TAG, "Client requested stream start stream=${client.streamId} total=${clients.size}")
                    client.waitingForKeyframe = true
                    client.needsKeyframe = true
                    client.discardPendingFrame()
                    client.streaming = true
                    client.mode = "h264"
                    val info = ScreenCaptureService.streamInfo(client.streamId)
                    if (info != null) {
                        client.sendSafe(buildReadyMsgFor(client.streamId))
                    } else {
                        client.sendSafe("""{"type":"initializing"}""")
                    }
                }
                "request-keyframe" -> {
                    client.waitingForKeyframe = true
                    client.needsKeyframe = true
                    client.discardPendingFrame()
                }
                "touch" -> {
                    if (isRcActive()) {
                        @Suppress("UNCHECKED_CAST")
                        val payload = msg["payload"] as? Map<String, Any>
                        if (payload != null) {
                            val type = payload["type"] as? String
                            val nx = (payload["nx"] as? Number)?.toFloat()
                            val ny = (payload["ny"] as? Number)?.toFloat()
                            if (type != null && nx != null && ny != null) handleTouch(type, nx, ny)
                        }
                    }
                }
                "tap" -> {
                    if (isRcActive()) {
                        @Suppress("UNCHECKED_CAST")
                        val payload = msg["payload"] as? Map<String, Any>
                        if (payload != null) {
                            val nx = (payload["nx"] as? Number)?.toFloat()
                            val ny = (payload["ny"] as? Number)?.toFloat()
                            if (nx != null && ny != null) handleTap(nx, ny)
                        }
                    }
                }
                "swipe" -> {
                    if (isRcActive()) {
                        @Suppress("UNCHECKED_CAST")
                        val payload = msg["payload"] as? Map<String, Any>
                        if (payload != null) {
                            val x1 = (payload["nx1"] as? Number)?.toFloat()
                            val y1 = (payload["ny1"] as? Number)?.toFloat()
                            val x2 = (payload["nx2"] as? Number)?.toFloat()
                            val y2 = (payload["ny2"] as? Number)?.toFloat()
                            val dur = (payload["duration"] as? Number)?.toLong() ?: 300L
                            if (x1 != null && y1 != null && x2 != null && y2 != null) handleSwipe(x1, y1, x2, y2, dur)
                        }
                    }
                }
                "key" -> {
                    if (isRcActive()) {
                        @Suppress("UNCHECKED_CAST")
                        val payload = msg["payload"] as? Map<String, Any>
                        if (payload != null) {
                            val key = payload["key"] as? String
                            if (key != null) handleKey(key)
                        }
                    }
                }
                "ping" -> client.sendSafe("""{"type":"pong"}""")
            }
        } catch (e: Exception) {
            FileLog.w(TAG, "handleClientMessage error: ${e.message}")
        }
    }

    private fun getScreenPhysicalSize(): Pair<Float, Float> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val display = wm.defaultDisplay
        var w = 0
        var h = 0
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val b = wm.currentWindowMetrics.bounds
                w = b.width(); h = b.height()
            }
        } catch (_: Exception) {}
        if (w <= 0 || h <= 0) {
            val p = android.graphics.Point()
            @Suppress("DEPRECATION")
            display.getSize(p)
            w = p.x; h = p.y
        }
        val realMetrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(realMetrics)
        val landscape = display.rotation == Surface.ROTATION_90 || display.rotation == Surface.ROTATION_270
        if (landscape && w < h) {
            val t = w; w = h; h = t
        } else if (!landscape && w > h) {
            val t = w; w = h; h = t
        }
        FileLog.i(TAG, "screen logical=${w}x${h} real=${realMetrics.widthPixels}x${realMetrics.heightPixels} rot=${display.rotation}")
        return Pair(w.toFloat(), h.toFloat())
    }

    private fun handleTouch(type: String, nx: Float, ny: Float) {
        val (physW, physH) = getScreenPhysicalSize()
        val realX = nx * physW
        val realY = ny * physH
        FileLog.i(TAG, "touch: $type n=($nx,$ny) -> ($realX,$realY) screen=$physW,$physH")

        val svc = RemoteControlAccessibilityService.instance
        if (svc != null) {
            when (type) {
                "DOWN" -> svc.dispatchTouchDown(realX, realY)
                "MOVE" -> svc.dispatchTouchMove(realX, realY)
                "UP" -> svc.dispatchTouchUp(realX, realY)
            }
        } else if (ShizukuManager.isReady()) {
            val action = when (type) {
                "DOWN" -> 0
                "MOVE" -> 1
                else -> 2
            }
            ShizukuManager.injectTouch(0, realX, realY, action)
        } else {
            FileLog.w(TAG, "touch: no a11y service and shizuku not ready")
        }
    }

    private fun handleTap(nx: Float, ny: Float) {
        val (physW, physH) = getScreenPhysicalSize()
        val realX = nx * physW
        val realY = ny * physH
        FileLog.i(TAG, "tap: n=($nx,$ny) -> ($realX,$realY)")
        val svc = RemoteControlAccessibilityService.instance
        if (svc != null) {
            svc.performClick(realX, realY)
        } else if (ShizukuManager.isReady()) {
            ShizukuManager.shellNoResult("input -d 0 tap ${realX.toInt()} ${realY.toInt()}")
        } else {
            FileLog.w(TAG, "tap: no a11y service and shizuku not ready")
        }
    }

    private fun handleSwipe(nx1: Float, ny1: Float, nx2: Float, ny2: Float, duration: Long) {
        val (physW, physH) = getScreenPhysicalSize()
        val rx1 = nx1 * physW; val ry1 = ny1 * physH
        val rx2 = nx2 * physW; val ry2 = ny2 * physH
        FileLog.i(TAG, "swipe: ($nx1,$ny1)->($nx2,$ny2) dur=$duration")
        val svc = RemoteControlAccessibilityService.instance
        if (svc != null) {
            svc.performSwipe(rx1, ry1, rx2, ry2, duration)
        } else if (ShizukuManager.isReady()) {
            ShizukuManager.shellNoResult("input -d 0 swipe ${rx1.toInt()} ${ry1.toInt()} ${rx2.toInt()} ${ry2.toInt()} $duration")
        } else {
            FileLog.w(TAG, "swipe: no a11y service and shizuku not ready")
        }
    }

    private fun handleKey(key: String) {
        FileLog.i(TAG, "key: $key")
        val svc = RemoteControlAccessibilityService.instance
        if (svc != null) {
            when (key) {
                "back" -> svc.performBack()
                "home" -> svc.performHome()
                "recents" -> svc.performRecents()
            }
        } else if (ShizukuManager.isReady()) {
            val keyCode = when (key) {
                "back" -> 4
                "home" -> 3
                "recents" -> 187
                else -> return
            }
            ShizukuManager.injectKey(keyCode)
        } else {
            FileLog.w(TAG, "key: no a11y service and shizuku not ready")
        }
    }

    private fun startForeground() {
        startForeground(hasValidProjection())
    }

    private fun startForeground(withMediaProjection: Boolean) {
        val pendingIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(if (withMediaProjection) getString(R.string.cast_notification_text) else "等待投屏授权...")
            .setSmallIcon(R.drawable.ic_cast)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        val fgsType = if (Build.VERSION.SDK_INT >= 34) {
            if (withMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        startForeground(NOTIFICATION_ID, notification, fgsType)
    }

    private fun hasValidProjection(): Boolean {
        return projectionResultCode != 0 && projectionResultData != null
    }

    private fun stopServer() {
        FileLog.i(TAG, "stopServer begin, clients=${clients.size}")
        isRunning.set(false)
        waitingForPermission = false
        h264Ready = false

        ScreenCaptureService.onPipelineStateChanged = null
        stopHealthCheck()
        stopOrientationMonitor()
        rcStatusRunnable?.let { mainHandler.removeCallbacks(it) }
        rcStatusRunnable = null

        try { cloudflaredManager?.stopTunnel() } catch (e: Exception) { FileLog.w(TAG, "cloudflared stop: ${e.message}") }
        cloudflaredManager = null
        tunnelUrl = null
        unregisterNetworkCallback()

        try {
            ScreenCaptureService.videoDataCallback = null
            startService(Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_STOP
            })
        } catch (e: Exception) {
            FileLog.w(TAG, "ScreenCaptureService stop: ${e.message}")
        }

        clients.toList().forEach { it.closeWebSocket() }
        clients.clear()

        try { httpServer?.stop() } catch (_: Exception) {}
        try { httpsServer?.stop() } catch (_: Exception) {}
        httpServer = null
        httpsServer = null
        serverIp = null

        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        _instance = null
        onServerStarted = null
        onTunnelUrlReady = null
        FileLog.i(TAG, "stopServer done")
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TeslaCast::Server").apply {
                acquire(30 * 60 * 1000L)
            }
            FileLog.i(TAG, "WakeLock acquired")
        } catch (e: Exception) {
            FileLog.w(TAG, "WakeLock acquire failed: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
            wakeLock = null
        } catch (e: Exception) {
            FileLog.w(TAG, "WakeLock release failed: ${e.message}")
        }
    }

    override fun onDestroy() {
        stopServer()
        super.onDestroy()
    }

    private inner class CastServer(hostname: String?, port: Int, private val isHttps: Boolean) : NanoWSD(hostname, port) {
        override fun openWebSocket(handshake: NanoHTTPD.IHTTPSession): NanoWSD.WebSocket {
            val client = StreamWebSocketClient(handshake)
            clients.add(client)
            return client
        }

        override fun serveHttp(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
            val uri = session.uri
            val method = session.method ?: NanoHTTPD.Method.GET
            if (method == NanoHTTPD.Method.OPTIONS) {
                return newFixedLengthResponse("").apply {
                    addHeader("Access-Control-Allow-Origin", "*")
                    addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
                    addHeader("Access-Control-Allow-Headers", "Content-Type")
                    addHeader("Access-Control-Max-Age", "3600")
                }
            }
            return when {
                uri == "/" || uri == "/index.html" -> {
                    val html = HTML_PAGE.replace("__PLAYER_JS__", PLAYER_JS)
                    newFixedLengthResponse(
                        NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8",
                        html
                    ).apply {
                        addHeader("Access-Control-Allow-Origin", "*")
                        addHeader("Cache-Control", "no-cache, no-store, must-revalidate, max-age=0")
                        addHeader("Pragma", "no-cache")
                        addHeader("Expires", "0")
                    }
                }
                uri == "/config" -> {
                    newFixedLengthResponse(
                        NanoHTTPD.Response.Status.OK, "application/json",
                        gson.toJson(config)
                    ).apply { addHeader("Access-Control-Allow-Origin", "*") }
                }
                uri == "/health" -> newFixedLengthResponse("OK").apply {
                    addHeader("Access-Control-Allow-Origin", "*")
                }
                uri == "/streams" -> newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK, "application/json",
                    gson.toJson(ScreenCaptureService.listStreams())
                ).apply {
                    addHeader("Access-Control-Allow-Origin", "*")
                    addHeader("Cache-Control", "no-cache, no-store")
                }
                uri == "/multi" -> newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", MULTI_PAGE
                ).apply {
                    addHeader("Access-Control-Allow-Origin", "*")
                    addHeader("Cache-Control", "no-cache, no-store, must-revalidate, max-age=0")
                }
                uri == "/diag" -> newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", DIAG_PAGE
                )
                else -> newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "Not Found")
            }
        }
    }

    private fun parseStreamId(session: NanoHTTPD.IHTTPSession): Int {
        return try {
            val v = session.parms?.get("stream")
            v?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        } catch (_: Exception) {
            0
        }
    }

    private inner class StreamWebSocketClient(handshake: NanoHTTPD.IHTTPSession) : NanoWSD.WebSocket(handshake) {
        val streamId: Int = parseStreamId(handshake)
        @Volatile var clientOpen = false
            private set
        @Volatile var streaming = false
        @Volatile var mode: String = "h264"

        private val pendingLock = Object()
        private var pendingData: ByteArray? = null
        private var pendingIsKey: Boolean = false
        private var pendingGen: Long = 0
        private var droppedFrames = 0L
        @Volatile var needsKeyframe = false
        @Volatile var waitingForKeyframe = false
        private var sendThread: Thread? = null
        @Volatile private var sendThreadRunning = false
        private var lastKeyframeReqMs = 0L

        fun setPendingFrame(data: ByteArray, isKey: Boolean) {
            synchronized(pendingLock) {
                val old = pendingData
                pendingData = data
                pendingIsKey = isKey
                pendingGen++
                if (old != null) {
                    droppedFrames++
                    if (droppedFrames % 30L == 0L) {
                        needsKeyframe = true
                        FileLog.w(TAG, "Client dropped $droppedFrames frames (send too slow), requesting keyframe")
                    }
                }
                pendingLock.notify()
            }
        }

        private fun pollNextFrame(maxWaitMs: Long): Triple<ByteArray, Boolean, Long>? {
            synchronized(pendingLock) {
                var remaining = maxWaitMs
                while (sendThreadRunning && clientOpen && streaming) {
                    val d = pendingData
                    if (d != null) {
                        val k = pendingIsKey
                        val g = pendingGen
                        pendingData = null
                        return Triple(d, k, g)
                    }
                    if (remaining <= 0) return null
                    val start = System.currentTimeMillis()
                    try { pendingLock.wait(remaining) } catch (_: InterruptedException) { return null }
                    remaining -= (System.currentTimeMillis() - start).toInt().coerceAtLeast(0)
                }
                return null
            }
        }

        fun discardPendingFrame() {
            synchronized(pendingLock) { pendingData = null }
        }

        fun startSendThread() {
            if (sendThreadRunning) return
            sendThreadRunning = true
            waitingForKeyframe = true
            discardPendingFrame()
            sendThread = Thread({
                FileLog.i(TAG, "Send thread started for client stream=$streamId")
                while (sendThreadRunning && clientOpen) {
                    try {
                        if (!streaming) {
                            Thread.sleep(5)
                            continue
                        }

                        if (needsKeyframe) {
                            needsKeyframe = false
                            waitingForKeyframe = true
                            discardPendingFrame()
                            requestKeyframeThrottled()
                        }

                        val frame = pollNextFrame(if (waitingForKeyframe) 50 else 100) ?: continue
                        val data = frame.first
                        val isKey = frame.second
                        val genBefore = frame.third

                        if (waitingForKeyframe) {
                            if (!isKey) continue
                            waitingForKeyframe = false
                        }

                        send(data)

                        val genAfter = synchronized(pendingLock) { pendingGen }
                        if (genAfter > genBefore + 8) {
                            needsKeyframe = true
                        }
                    } catch (e: Exception) {
                        if (sendThreadRunning && clientOpen) {
                            FileLog.w(TAG, "Send thread error: ${e.javaClass.simpleName}: ${e.message}")
                        }
                        streaming = false
                        break
                    }
                }
                sendThreadRunning = false
                FileLog.i(TAG, "Send thread ended for client stream=$streamId dropped=$droppedFrames")
            }, "H264Send-${streamId}-${System.identityHashCode(this)}").apply {
                isDaemon = true
                start()
            }
        }

        private fun requestKeyframeThrottled() {
            val now = System.currentTimeMillis()
            if (now - lastKeyframeReqMs > 200) {
                lastKeyframeReqMs = now
                mainHandler.post {
                    try {
                        if (streamId == 0) ScreenCaptureService.requestSyncFrame()
                        else ScreenCaptureService.requestSyncKeyframe(streamId)
                    } catch (_: Exception) {}
                }
            }
        }

        fun stopSendThread() {
            sendThreadRunning = false
            synchronized(pendingLock) { pendingLock.notifyAll() }
            try { sendThread?.interrupt() } catch (_: Exception) {}
            try { sendThread?.join(300) } catch (_: Exception) {}
            sendThread = null
        }

        override fun onOpen() {
            clientOpen = true
            droppedFrames = 0
            FileLog.i(TAG, "WSS onOpen total=${clients.size}")
            try {
                send("""{"type":"hello","mode":"h264"}""")
                send(orientationMsg())
                send("""{"type":"version","v":"$CLIENT_VERSION"}""")
                if (waitingForPermission) {
                    send("""{"type":"need-permission"}""")
                } else if (h264Ready) {
                    send(buildReadyMsgFor(streamId))
                }
            } catch (e: Exception) {
                FileLog.e(TAG, "WSS send hello failed: ${e.javaClass.simpleName}: ${e.message}", e)
            }
            startSendThread()
        }
        override fun onClose(code: NanoWSD.WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            clientOpen = false; streaming = false; clients.remove(this)
            stopSendThread()
            FileLog.i(TAG, "WSS onClose code=$code reason=$reason remote=$initiatedByRemote dropped=$droppedFrames total=${clients.size}")
        }
        override fun onMessage(message: NanoWSD.WebSocketFrame) {
            if (message.textPayload != null) {
                val text = message.textPayload.toString()
                FileLog.i(TAG, "WSS recv: ${text.take(200)}")
                handleClientMessage(text, this)
            }
        }
        override fun onPong(pong: NanoWSD.WebSocketFrame?) {}
        override fun onException(exception: IOException) {
            FileLog.w(TAG, "WSS exception: ${exception.javaClass.name}: ${exception.message}")
            clientOpen = false; streaming = false; clients.remove(this)
            stopSendThread()
        }

        fun sendSafe(msg: String) {
            try { send(msg) } catch (e: Exception) {
                FileLog.w(TAG, "WSS sendSafe failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        fun closeWebSocket() {
            stopSendThread()
            try { close(NanoWSD.WebSocketFrame.CloseCode.NormalClosure, "bye", false) } catch (_: Exception) {}
        }
    }

    private val MULTI_PAGE = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta http-equiv="Cache-Control" content="no-cache, no-store, must-revalidate">
<meta name="viewport" content="width=device-width,initial-scale=1.0,maximum-scale=1.0,user-scalable=no">
<title>TeslaCast 多屏</title>
<style>
*{margin:0;padding:0;box-sizing:border-box}
html,body{width:100vw;height:100vh;width:100%;height:100%;background:#000;overflow:hidden}
#grid{display:grid;width:100vw;height:100vh;gap:2px;background:#111}
#grid.n1{grid-template-columns:1fr}
#grid.n2{grid-template-columns:1fr 1fr}
#grid.n3,#grid.n4{grid-template-columns:1fr 1fr;grid-template-rows:1fr 1fr}
#grid iframe{width:100%;height:100%;border:0;background:#000;display:block}
</style>
</head>
<body>
<div id="grid" class="n1"></div>
<script>
(function(){
var grid=document.getElementById('grid');
function layout(){
try{
fetch('/streams',{cache:'no-store'}).then(function(r){return r.json()}).then(function(list){
if(!Array.isArray(list))return;
var ids=list.map(function(s){return s.id}).sort(function(a,b){return a-b});
var key=ids.join(',');
if(grid.getAttribute('data-ids')===key)return;
grid.setAttribute('data-ids',key);
grid.innerHTML='';
for(var i=0;i<ids.length;i++){
var f=document.createElement('iframe');
f.src='/?stream='+ids[i];
f.setAttribute('allow','autoplay;fullscreen');
grid.appendChild(f);
}
grid.className='n'+Math.max(1,Math.min(ids.length,4));
}).catch(function(){});
}catch(e){}
}
layout();
setInterval(layout,2000);
})();
</script>
</body>
</html>"""

    private val DIAG_PAGE = """<!DOCTYPE html>
<html lang="zh-CN"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1.0"><title>diag</title>
<style>body{background:#111;color:#0f0;font-family:monospace;font-size:18px;padding:16px;white-space:pre-wrap;word-break:break-all}</style>
</head><body><div id="o">checking...</div>
<script>
var out=[];
function add(k,v){out.push(k+': '+v);document.getElementById('o').textContent=out.join('\n')}
add('UA',navigator.userAgent);
add('isSecureContext',window.isSecureContext);
add('url',location.href);
add('WebSocket',typeof WebSocket);
add('VideoDecoder',typeof VideoDecoder);
add('EncodedVideoChunk',typeof EncodedVideoChunk);
add('VideoFrame',typeof VideoFrame);
add('canvas',!!document.createElement('canvas').getContext);
if(typeof VideoDecoder!=='undefined'&&VideoDecoder.isConfigSupported){
var cfgs=[['H264',{codec:'avc1.42E01F'}],['HEVC_hvc1',{codec:'hvc1.1.6.L123.B0'}],['HEVC_hev1',{codec:'hev1.1.6.L123.B0'}]];
for(var ci=0;ci<cfgs.length;ci++){(function(c){try{VideoDecoder.isConfigSupported(c[1]).then(function(s){add(c[0]+'_decode',s&&s.supported)}).catch(function(e){add(c[0]+'_decode','error')})}catch(e){add(c[0]+'_decode','throw')}})(cfgs[ci]);}
}else{add('isConfigSupported','unavailable')}
</script></body></html>"""

    private val HTML_PAGE = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta http-equiv="Cache-Control" content="no-cache, no-store, must-revalidate">
<meta http-equiv="Pragma" content="no-cache">
<meta http-equiv="Expires" content="0">
<meta name="viewport" content="width=device-width,initial-scale=1.0,maximum-scale=1.0,user-scalable=no,viewport-fit=cover">
<meta name="mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-status-bar-style" content="black-translucent">
<title>TeslaCast</title>
<style>
*{margin:0;padding:0;box-sizing:border-box}
html,body{width:100vw;height:100vh;width:100%;height:100%;background:#000;overflow:hidden;touch-action:none;-webkit-user-select:none;user-select:none;position:fixed;top:0;left:0;right:0;bottom:0}
#screen{position:fixed;top:0;left:0;width:100vw;height:100vh;width:100%;height:100%;background:#000;z-index:1;display:block}
#status{display:none!important}
#overlay{position:fixed;top:0;left:0;width:100vw;height:100vh;z-index:30;display:none;flex-direction:column;align-items:center;justify-content:center;background:rgba(0,0,0,.85);color:#fff;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;text-align:center;padding:24px}
#overlay.show{display:flex}
#overlay .icon{font-size:64px;margin-bottom:20px;animation:pulse 1.5s ease-in-out infinite}
#overlay .title{font-size:22px;font-weight:600;margin-bottom:10px}
#overlay .msg{font-size:15px;color:rgba(255,255,255,.7);line-height:1.5;max-width:360px}
#overlay .spinner{width:40px;height:40px;border:3px solid rgba(255,255,255,.2);border-top-color:#fff;border-radius:50%;animation:spin 1s linear infinite;margin-bottom:20px}
@keyframes pulse{0%,100%{opacity:1}50%{opacity:.5}}
@keyframes spin{to{transform:rotate(360deg)}}
#sidebar{position:fixed;left:12px;top:50%;transform:translateY(-50%);z-index:20;display:flex;flex-direction:column;gap:6px;opacity:1;transition:opacity .3s ease}
.sidebtn{background:rgba(0,0,0,.82);border:1px solid rgba(255,255,255,.22);color:#fff;padding:9px 14px;border-radius:8px;font-size:13px;cursor:pointer;min-width:64px;text-align:center;white-space:nowrap}
.sidebtn.active{background:rgba(255,255,255,.18);border-color:rgba(255,255,255,.55)}
.divider{height:1px;background:rgba(255,255,255,.15);margin:2px 4px}
#stat{position:fixed;top:10px;right:10px;color:#0f0;font-family:monospace;font-size:11px;z-index:25;pointer-events:none;text-shadow:0 0 3px #000;opacity:1;transition:opacity .3s ease}
#stat.stat-always{opacity:1!important;pointer-events:none!important}
#stat.stat-off{opacity:0!important;pointer-events:none!important}
.ui-hidden{opacity:0!important;pointer-events:none!important}
</style>
</head>
<body>
<canvas id="screen"></canvas>
<div id="overlay">
  <div class="spinner"></div>
  <div class="title">等待手机授权投屏</div>
  <div class="msg">投屏服务已在手机上启动，请在手机上点击"立即开始"以授予屏幕录制权限。授权后画面将自动显示。</div>
</div>
<div id="stat"></div>
<div id="sidebar">
  <button class="sidebtn" id="backbtn">← 返回</button>
  <button class="sidebtn" id="homebtn">○ 主页</button>
  <button class="sidebtn" id="recentsbtn">□ 最近</button>
  <div class="divider"></div>
  <button class="sidebtn" id="modebtn">自动</button>
  <button class="sidebtn" id="fsbtn">全屏</button>
  <button class="sidebtn" id="retrybtn">重连</button>
  <button class="sidebtn" id="statbtn">信息</button>
</div>
<script>__PLAYER_JS__</script>
</body>
</html>"""

    private val PLAYER_JS = """(function(){
var canvas=document.getElementById('screen'),
ctx=canvas.getContext('2d',{alpha:false,desynchronized:true}),
statEl=document.getElementById('stat'),
overlayEl=document.getElementById('overlay'),
ws=null,codec='avc1.42E01F',
heartbeatTimer=null,reconnectTimer=null,
reconnectDelay=1000,statsTimer=null,
frameCount=0,statsLastT=0,currentFps=0,
killed=false,
decoder=null,decoderReady=false,needKeyframe=true,
decodeInFlight=0,lastDecodeTime=0,stallCount=0,decoderResetCount=0,
lastKeyframeTime=0,keyframeRetryTimer=null,skippedDeltaFrames=0,
lastDecodedFrameTime=0,stallTimer=null,pendingH264Data=null,pendingH264Dropped=0,
videoW=0,videoH=0,drawX=0,drawY=0,drawW=0,drawH=0,cssW=0,cssH=0,dpr=1,
srcX=0,srcY=0,srcW=0,srcH=0,phoneLandscape=false,
detX=0,detY=0,detW=0,detH=0,detValid=false,detTick=0,detSig='',detCanvas=null,detCtx=null,
scaleMode='auto',
effectiveMode='contain',
pendingFrame=null,
lastFrameCanvas=null,
hasRenderedFrame=false,
statMode='auto',
renderScheduled=false,
isPageVisible=true,
renderInterval=null,
keepaliveAudio=null,
keepaliveGain=null,
keepaliveTimer=null,
keepaliveStarted=false,
waitingForPermission=false;

var streamId=0;
try{
var sp=location.search.substring(1);
if(sp){
var params=sp.split('&');
for(var i=0;i<params.length;i++){
var kv=params[i].split('=');
if(kv[0]==='stream'){var v=parseInt(kv[1],10);if(!isNaN(v)&&v>=0)streamId=v}
}
}
}catch(e){}

function scheduleRender(){
if(renderScheduled)return;
renderScheduled=true;
if(isPageVisible){
try{
requestAnimationFrame(function(){
renderScheduled=false;
renderFrame();
});
return;
}catch(e){}
}
setTimeout(function(){
renderScheduled=false;
renderFrame();
},0);
}

function startKeepaliveAudio(){
if(keepaliveStarted)return;
keepaliveStarted=true;
try{
var AC=window.AudioContext||window.webkitAudioContext;
if(!AC)return;
keepaliveAudio=new AC();
keepaliveGain=keepaliveAudio.createGain();
keepaliveGain.gain.value=0.0001;
keepaliveGain.connect(keepaliveAudio.destination);
function playSilent(){
if(!keepaliveAudio)return;
try{
if(keepaliveAudio.state==='suspended')keepaliveAudio.resume();
var osc=keepaliveAudio.createOscillator();
var g=keepaliveAudio.createGain();
g.gain.value=0.0001;
osc.type='sine';osc.frequency.value=20;
osc.connect(g);g.connect(keepaliveGain);
osc.start();osc.stop(keepaliveAudio.currentTime+0.5);
}catch(e){}
keepaliveTimer=setTimeout(playSilent,2000);
}
document.addEventListener('touchstart',playSilent,{once:true,passive:true});
document.addEventListener('click',playSilent,{once:true,passive:true});
playSilent();
}catch(e){}
}

function startRenderInterval(){
if(renderInterval)return;
renderInterval=setInterval(function(){
if(pendingFrame&&!renderScheduled)scheduleRender();
},16);
}

function stopRenderInterval(){
if(renderInterval){clearInterval(renderInterval);renderInterval=null}
}

function applyStatMode(){
statEl.classList.remove('stat-always','stat-off');
var btn=document.getElementById('statbtn');
if(!btn)return;
if(statMode==='always'){statEl.classList.add('stat-always');btn.textContent='信息:常显';btn.classList.add('active')}
else if(statMode==='off'){statEl.classList.add('stat-off');btn.textContent='信息:关';btn.classList.remove('active')}
else{btn.textContent='信息';btn.classList.remove('active')}
}

function getViewportSize(){
var cw=canvas.clientWidth||0,ch=canvas.clientHeight||0;
if(cw>10&&ch>10)return{w:cw,h:ch};
var w=window.innerWidth||0,h=window.innerHeight||0;
var de=document.documentElement;
if(de&&de.clientWidth>10)w=de.clientWidth;
if(de&&de.clientHeight>10)h=de.clientHeight;
if(w<10)w=1920;if(h<10)h=1080;
return{w:w,h:h};
}

function findNALStart(data,off){
for(var i=off;i<data.length-3;i++){
if(data[i]===0&&data[i+1]===0&&data[i+2]===1)return i;
if(i<data.length-4&&data[i]===0&&data[i+1]===0&&data[i+2]===0&&data[i+3]===1)return i;
}
return -1;
}
function getFirstNALType(data){
var start=findNALStart(data,0);
if(start<0)return -1;
var h=(data[start+2]===0)?4:3;
if(start+h>=data.length)return -1;
return data[start+h]&0x1F;
}
function isKeyFramePacket(data){
var t=getFirstNALType(data);
return t===5||t===7;
}

function resizeCanvas(){
var vp=getViewportSize();
var vw=vp.w,vh=vp.h;
cssW=vw;cssH=vh;
dpr=Math.min(window.devicePixelRatio||1,1.5);
var pw=Math.round(vw*dpr),ph=Math.round(vh*dpr);
var sizeChanged=(canvas.width!==pw||canvas.height!==ph);
if(sizeChanged){
canvas.width=pw;canvas.height=ph;
}
ctx.setTransform(dpr,0,0,dpr,0,0);
ctx.imageSmoothingEnabled=true;
ctx.imageSmoothingQuality='low';
if(!videoW||!videoH){
if(sizeChanged||!hasRenderedFrame){
ctx.fillStyle='#000';
ctx.fillRect(0,0,vw,vh);
}
return;
}
var effective;
if(scaleMode==='auto'){
srcX=0;srcY=0;srcW=videoW;srcH=videoH;
effective='contain';
}else{
effective=scaleMode;
srcX=0;srcY=0;srcW=videoW;srcH=videoH;
}
effectiveMode=effective;
var sw=srcW||videoW,sh=srcH||videoH;
if(effective==='stretch'){
drawW=vw;drawH=vh;drawX=0;drawY=0;
}else{
var scale=(effective==='cover')?Math.max(vw/sw,vh/sh):Math.min(vw/sw,vh/sh);
drawW=Math.round(sw*scale);
drawH=Math.round(sh*scale);
drawX=Math.round((vw-drawW)/2);
drawY=Math.round((vh-drawH)/2);
}
ctx.fillStyle='#000';
ctx.fillRect(0,0,vw,vh);
if(hasRenderedFrame&&lastFrameCanvas){
try{ctx.drawImage(lastFrameCanvas,drawX,drawY,drawW,drawH)}catch(e){}
}
}

function detectContent(frame,fw,fh){
try{
var SW=32;
var SH=Math.max(8,Math.round(SW*fh/fw));
if(!detCanvas){detCanvas=document.createElement('canvas');detCtx=detCanvas.getContext('2d',{willReadFrequently:true});}
if(!detCtx)return false;
if(detCanvas.width!==SW||detCanvas.height!==SH){detCanvas.width=SW;detCanvas.height=SH;}
detCtx.drawImage(frame,0,0,SW,SH);
var d=detCtx.getImageData(0,0,SW,SH).data;
var TH=16;
function rowBlack(y){var o=y*SW*4;for(var x=0;x<SW;x++){var i=o+x*4;if(d[i]>TH||d[i+1]>TH||d[i+2]>TH)return false;}return true;}
function colBlack(x){for(var y=0;y<SH;y++){var i=(y*SW+x)*4;if(d[i]>TH||d[i+1]>TH||d[i+2]>TH)return false;}return true;}
var top=0;while(top<SH-2&&rowBlack(top))top++;
var bot=SH-1;while(bot>top+1&&rowBlack(bot))bot--;
var left=0;while(left<SW-2&&colBlack(left))left++;
var right=SW-1;while(right>left+1&&colBlack(right))right--;
var nx=Math.round(left*fw/SW),ny=Math.round(top*fh/SH);
var nw=Math.round((right-left+1)*fw/SW),nh=Math.round((bot-top+1)*fh/SH);
if(nw<16||nh<16){detValid=true;return false}
var sig=nx+','+ny+','+nw+','+nh;
if(sig!==detSig){detSig=sig;detX=nx;detY=ny;detW=nw;detH=nh;detValid=true;return true;}
detValid=true;
return false;
}catch(e){return false}
}

function scheduleReconnect(ms){
if(killed)return;
if(reconnectTimer)return;
if(ms<500)ms=500;
if(ms>10000)ms=10000;
statEl.textContent='重连中 ('+Math.round(ms/1000)+'s)...';
reconnectTimer=setTimeout(function(){reconnectTimer=null;connect()},ms);
}

function showOverlay(title,msg){
if(!overlayEl)return;
var t=overlayEl.querySelector('.title');
var m=overlayEl.querySelector('.msg');
if(t&&title)t.textContent=title;
if(m&&msg)m.textContent=msg;
overlayEl.classList.add('show');
}
function hideOverlay(){
if(!overlayEl)return;
overlayEl.classList.remove('show');
}

window.addEventListener('resize',function(){resizeCanvas()});
window.addEventListener('orientationchange',function(){setTimeout(resizeCanvas,200)});

function closeDecoder(){
try{if(decoder&&decoder.state!=='closed')decoder.close()}catch(e){}
decoder=null;decoderReady=false;decodeInFlight=0;
lastFrameCanvas=null;
}

function resetDecoder(){
if(killed)return;
decoderResetCount++;
stallCount=0;
statEl.textContent='重置解码器...';
pendingH264Data=null;pendingH264Dropped=0;decodeInFlight=0;
try{if(pendingFrame){pendingFrame.close()}}catch(x){}
pendingFrame=null;
try{if(decoder&&decoder.state==='configured'){decoder.flush()}}catch(e){}
closeDecoder();
if(initDecoder()){
needKeyframe=true;
requestKeyframe();
}
}

function initDecoder(){
closeDecoder();
if(typeof VideoDecoder==='undefined'){
scheduleReconnect(2000);
return false;
}
try{
decoder=new VideoDecoder({
output:function(frame){
try{
decodeInFlight=Math.max(0,decodeInFlight-1);
if(pendingFrame){try{pendingFrame.close()}catch(x){}}
pendingFrame=frame;
scheduleRender();
frameCount++;
lastDecodedFrameTime=performance.now();
stallCount=0;
if(pendingH264Data){var d=pendingH264Data;pendingH264Data=null;feedDecoder(d)}
}catch(e){try{frame.close()}catch(x){}}
},
error:function(e){
decoderReady=false;
needKeyframe=true;
decodeInFlight=0;
setTimeout(function(){resetDecoder()},500);
}
});
var decCfg={codec:codec,optimizeForLatency:true};
try{decCfg.hardwareAcceleration='prefer-hardware'}catch(e){}
decoder.configure(decCfg);
decoderReady=true;
needKeyframe=true;
return true;
}catch(e){
scheduleReconnect(2000);
return false;
}
}

function renderFrame(){
if(!pendingFrame)return;
var frame=pendingFrame;
pendingFrame=null;
try{
var fw=frame.displayWidth||frame.codedWidth||videoW;
var fh=frame.displayHeight||frame.codedHeight||videoH;
if(fw&&fh&&(videoW!==fw||videoH!==fh)){
videoW=fw;videoH=fh;detValid=false;detSig='';detTick=0;
resizeCanvas();
}
if(!cssW||!cssH)resizeCanvas();
if(videoW&&videoH){
var cw=cssW||canvas.clientWidth||(canvas.width/dpr)||1920;
var ch=cssH||canvas.clientHeight||(canvas.height/dpr)||1080;
ctx.fillStyle='#000';
ctx.fillRect(0,0,cw,ch);
if(drawW&&drawH&&srcW&&srcH){
ctx.drawImage(frame,srcX,srcY,srcW,srcH,drawX,drawY,drawW,drawH);
}else if(drawW&&drawH){
ctx.drawImage(frame,drawX,drawY,drawW,drawH);
}else{
ctx.drawImage(frame,0,0,cw,ch);
}
hasRenderedFrame=true;
lastDecodedFrameTime=performance.now();
hideOverlay();
}
frame.close();
}catch(e){try{frame.close()}catch(x){}}
if(pendingFrame)scheduleRender();
}

function feedDecoder(data){
if(!decoderReady||!decoder)return false;
try{
var isKey=isKeyFramePacket(data);
if(needKeyframe){
if(!isKey)return true;
needKeyframe=false;
skippedDeltaFrames=0;
}
var chunk=new EncodedVideoChunk({type:isKey?'key':'delta',timestamp:performance.now()*1000,data:data});
decoder.decode(chunk);
decodeInFlight++;
lastDecodeTime=performance.now();
lastKeyframeTime=isKey?lastDecodeTime:lastKeyframeTime;
return true;
}catch(e){
decodeInFlight=0;
if(performance.now()-lastKeyframeTime>200){
needKeyframe=true;requestKeyframe();
}
return false;
}
}

function queueH264Frame(data){
var isKey=isKeyFramePacket(data);
if(needKeyframe&&!isKey)return;
if(isKey){
pendingH264Data=data;
pendingH264Dropped=0;
needKeyframe=false;
skippedDeltaFrames=0;
}else{
if(pendingH264Data&&!isKeyFramePacket(pendingH264Data)){
pendingH264Dropped++;
if(pendingH264Dropped>=45){pendingH264Dropped=0;needKeyframe=true;requestKeyframe()}
}
pendingH264Data=data;
}
if(decodeInFlight<3){
var d=pendingH264Data;pendingH264Data=null;
if(d)feedDecoder(d);
}
}

function requestKeyframe(){
if(keyframeRetryTimer)return;
lastKeyframeTime=performance.now();
wsSend(JSON.stringify({type:'request-keyframe'}));
keyframeRetryTimer=setTimeout(function(){keyframeRetryTimer=null;if(needKeyframe)requestKeyframe()},300);
}

function tryFullscreen(){
try{
var el=document.documentElement;
if(!document.fullscreenElement&&!document.webkitFullscreenElement){
var r=(el.requestFullscreen||el.webkitRequestFullscreen||el.mozRequestFullScreen);
if(r){r.call(el);return}
}
}catch(e){}
}
var fsTried=false;
function firstInteraction(){
if(!fsTried){fsTried=true;tryFullscreen();setTimeout(tryFullscreen,500)}
startKeepaliveAudio();
document.removeEventListener('touchstart',firstInteraction);
document.removeEventListener('mousedown',firstInteraction);
document.removeEventListener('click',firstInteraction);
}
document.addEventListener('touchstart',firstInteraction,{passive:true});
document.addEventListener('mousedown',firstInteraction,{passive:true});
document.addEventListener('click',firstInteraction,{passive:true});

window.addEventListener('blur',function(){isPageVisible=false;startRenderInterval()});
window.addEventListener('focus',function(){
isPageVisible=true;stopRenderInterval();
if(pendingFrame)scheduleRender();
if(decoderReady&&lastDecodedFrameTime>0&&performance.now()-lastDecodedFrameTime>1000){
resetDecoder();
}
});
if(document.hidden||!document.hasFocus()){isPageVisible=false;startRenderInterval()}

function connect(){
if(killed)return;
if(reconnectTimer){clearTimeout(reconnectTimer);reconnectTimer=null}
if(heartbeatTimer){clearInterval(heartbeatTimer);heartbeatTimer=null}
if(statsTimer){clearInterval(statsTimer);statsTimer=null}
if(stallTimer){clearInterval(stallTimer);stallTimer=null}
if(ws){try{ws.onclose=null;ws.onerror=null;ws.onmessage=null;ws.close()}catch(e){}ws=null}
needKeyframe=true;
hasRenderedFrame=false;
waitingForPermission=false;
videoW=0;videoH=0;drawW=0;drawH=0;
detValid=false;detSig='';detTick=0;
lastDecodedFrameTime=0;
decodeInFlight=0;stallCount=0;
resizeCanvas();
var proto=location.protocol==='https:'?'wss:':'ws:';
var wsUrl=proto+'//'+location.host+'/ws?stream='+streamId;
var lastMsg=Date.now();

showOverlay('正在连接','正在连接投屏服务...');

ws=new WebSocket(wsUrl);
ws.binaryType='arraybuffer';

ws.onopen=function(){
lastMsg=Date.now();
reconnectDelay=1000;
statEl.textContent='连接中...';
wsSend(JSON.stringify({type:'start'}));
};

ws.onmessage=function(e){
lastMsg=Date.now();
if(e.data instanceof ArrayBuffer){
var buf=new Uint8Array(e.data);
queueH264Frame(buf);
return;
}
if(typeof e.data!=='string')return;
try{
var m=JSON.parse(e.data);
if(m.type==='hello'){
wsSend(JSON.stringify({type:'start'}));
}else if(m.type==='orientation'){
var ls=!!m.landscape;
if(ls!==phoneLandscape){phoneLandscape=ls;resizeCanvas();}
}else if(m.type==='version'){
try{
var cur=null;try{cur=localStorage.getItem('tc_ver')}catch(er){}
if(m.v&&cur!==m.v){
try{localStorage.setItem('tc_ver',m.v)}catch(er){return}
location.reload();
}
}catch(er){}
}else if(m.type==='ready'){
if(keyframeRetryTimer){clearTimeout(keyframeRetryTimer);keyframeRetryTimer=null}
if(m.codec)codec=m.codec;
var w=m.width||0,h=m.height||0;
if(w&&h){videoW=w;videoH=h;resizeCanvas()}
if(!decoderReady)initDecoder();
if(decoderReady){
needKeyframe=true;
requestKeyframe();
}
waitingForPermission=false;
if(!hasRenderedFrame){
showOverlay('正在接收视频','已连接到投屏服务，正在等待视频画面...');
}
}else if(m.type==='need-permission'){
waitingForPermission=true;
showOverlay('等待手机授权投屏','投屏服务已在手机上启动，请在手机弹窗中点击"立即开始"以授予屏幕录制权限。授权后画面将自动显示。');
statEl.textContent='等待授权...';
}else if(m.type==='initializing'){
showOverlay('投屏初始化中','投屏服务正在启动，请稍候...');
statEl.textContent='初始化中...';
setTimeout(function(){wsSend(JSON.stringify({type:'start'}))},1000);
}else if(m.type==='stream-error'){
scheduleReconnect(3000);
}else if(m.type==='stream-paused'){
needKeyframe=true;
statEl.textContent='恢复中...';
}
}catch(err){}
};

ws.onclose=function(e){
if(killed){return}
try{if(heartbeatTimer){clearInterval(heartbeatTimer);heartbeatTimer=null}}catch(x){}
try{if(statsTimer){clearInterval(statsTimer);statsTimer=null}}catch(x){}
try{if(stallTimer){clearInterval(stallTimer);stallTimer=null}}catch(x){}
stopRenderInterval();
closeDecoder();
if(pendingFrame){try{pendingFrame.close()}catch(x){}pendingFrame=null}
hasRenderedFrame=false;
if(!waitingForPermission){
showOverlay('连接已断开','正在重新连接投屏服务...');
}
var delay=reconnectDelay;
scheduleReconnect(delay);
reconnectDelay=Math.min(reconnectDelay*2,10000);
};
ws.onerror=function(){
try{if(heartbeatTimer){clearInterval(heartbeatTimer);heartbeatTimer=null}}catch(x){}
try{if(statsTimer){clearInterval(statsTimer);statsTimer=null}}catch(x){}
try{if(stallTimer){clearInterval(stallTimer);stallTimer=null}}catch(x){}
stopRenderInterval();
showOverlay('连接错误','无法连接到投屏服务，正在重试...');
scheduleReconnect(reconnectDelay);
reconnectDelay=Math.min(reconnectDelay*2,10000);
};

heartbeatTimer=setInterval(function(){
if(ws&&ws.readyState===1){
wsSend(JSON.stringify({type:'ping'}));
if(Date.now()-lastMsg>15000){try{ws.close()}catch(e){}}
}
},3000);

statsTimer=setInterval(function(){
var now=Date.now();
if(statsLastT>0){
var dt=(now-statsLastT)/1000;
currentFps=Math.round(frameCount/dt);
statEl.textContent=currentFps+' fps '+(videoW||0)+'x'+(videoH||0)+(phoneLandscape?' L':' P');
}
frameCount=0;statsLastT=now;
},1000);

stallTimer=setInterval(function(){
if(!decoderReady||!ws||ws.readyState!==1)return;
var now=performance.now();
var stalled=false;
if(decodeInFlight>0&&lastDecodeTime>0&&now-lastDecodeTime>2500){
stalled=true;
}
if(stalled){
stallCount++;
if(stallCount>=2){
stallCount=0;
pendingH264Data=null;
resetDecoder();
}
}else{
stallCount=0;
}
},200);
}

function wsSend(s){if(ws&&ws.readyState===1)ws.send(s)}

document.addEventListener('visibilitychange',function(){
if(document.hidden){
isPageVisible=false;startRenderInterval();
}else{
isPageVisible=true;stopRenderInterval();
if(pendingFrame)scheduleRender();
if(!killed){
if(!ws||ws.readyState!==1){scheduleReconnect(300)}
else{resetDecoder()}
}
}
});

window.addEventListener('online',function(){
if(!killed&&(!ws||ws.readyState!==1)){reconnectDelay=1000;scheduleReconnect(300)}
});
window.addEventListener('offline',function(){
statEl.textContent='网络断开...';
});
window.addEventListener('pagehide',function(){killed=true});
window.addEventListener('beforeunload',function(){killed=true});

function sndPoint(type,clientX,clientY){
if(!ws||ws.readyState!==1)return;
if(!drawW||!drawH||!srcW||!srcH)return;
var r=canvas.getBoundingClientRect();
var lx=clientX-r.left-drawX,ly=clientY-r.top-drawY;
if(lx<-5||lx>drawW+5||ly<-5||ly>drawH+5)return;
if(lx<0)lx=0;if(lx>drawW)lx=drawW;if(ly<0)ly=0;if(ly>drawH)ly=drawH;
var px=(srcX||0)+lx*(srcW/drawW);
var py=(srcY||0)+ly*(srcH/drawH);
var nx=videoW?px/videoW:0,ny=videoH?py/videoH:0;
if(nx<0)nx=0;if(nx>1)nx=1;if(ny<0)ny=0;if(ny>1)ny=1;
wsSend(JSON.stringify({type:'touch',payload:{type:type,nx:nx,ny:ny}}))
}
function sndTouch(type,touches){
for(var i=0;i<touches.length;i++){var t=touches[i];sndPoint(type,t.clientX,t.clientY)}
}
canvas.addEventListener('touchstart',function(e){e.preventDefault();sndTouch('DOWN',e.changedTouches)},{passive:false});
canvas.addEventListener('touchmove',function(e){e.preventDefault();sndTouch('MOVE',e.changedTouches)},{passive:false});
canvas.addEventListener('touchend',function(e){e.preventDefault();sndTouch('UP',e.changedTouches)},{passive:false});
canvas.addEventListener('touchcancel',function(e){e.preventDefault();sndTouch('UP',e.changedTouches)},{passive:false});

var mouseDown=false;
function cancelMouse(){if(!mouseDown)return;mouseDown=false;sndPoint('UP',lastMouseX,lastMouseY)}
var lastMouseX=0,lastMouseY=0;
canvas.addEventListener('mousedown',function(e){e.preventDefault();mouseDown=true;lastMouseX=e.clientX;lastMouseY=e.clientY;sndPoint('DOWN',e.clientX,e.clientY)});
canvas.addEventListener('mousemove',function(e){lastMouseX=e.clientX;lastMouseY=e.clientY;if(!mouseDown)return;e.preventDefault();sndPoint('MOVE',e.clientX,e.clientY)});
canvas.addEventListener('mouseup',function(e){if(!mouseDown)return;e.preventDefault();mouseDown=false;lastMouseX=e.clientX;lastMouseY=e.clientY;sndPoint('UP',e.clientX,e.clientY)});
canvas.addEventListener('mouseleave',function(e){if(mouseDown){mouseDown=false;sndPoint('UP',lastMouseX,lastMouseY)}});
window.addEventListener('blur',function(){cancelMouse()});
canvas.addEventListener('dragstart',function(e){e.preventDefault()});

function sndKey(key){wsSend(JSON.stringify({type:'key',payload:{key:key}}))}
document.getElementById('backbtn').addEventListener('click',function(){sndKey('back')});
document.getElementById('homebtn').addEventListener('click',function(){sndKey('home')});
document.getElementById('recentsbtn').addEventListener('click',function(){sndKey('recents')});

var modeNames={auto:'自动',cover:'填充',contain:'适应'};
var modeOrder=['auto','cover','contain'];
var modeBtn=document.getElementById('modebtn');
function updateModeBtn(){
modeBtn.textContent=modeNames[scaleMode]||'自动';
if(scaleMode!=='auto')modeBtn.classList.add('active');else modeBtn.classList.remove('active');
}
function cycleScaleMode(){
var idx=modeOrder.indexOf(scaleMode);
scaleMode=modeOrder[(idx+1)%modeOrder.length];
updateModeBtn();resizeCanvas();
needKeyframe=true;
requestKeyframe();
}
modeBtn.addEventListener('click',cycleScaleMode);
updateModeBtn();

var lastTap=0;
canvas.addEventListener('dblclick',function(e){e.preventDefault();cycleScaleMode()});

document.getElementById('fsbtn').addEventListener('click',function(){
if(document.fullscreenElement||document.webkitFullscreenElement){
(document.exitFullscreen||document.webkitExitFullscreen||function(){}).call(document);
}else{
tryFullscreen();
}
});
document.getElementById('retrybtn').addEventListener('click',function(){killed=false;reconnectDelay=1000;connect()});

document.getElementById('statbtn').addEventListener('click',function(){
if(statMode==='auto')statMode='always';
else if(statMode==='always')statMode='off';
else statMode='auto';
applyStatMode();
});
applyStatMode();

var uiTimer=null;
var uiSidebar=document.getElementById('sidebar');
function showUI(){
uiSidebar.classList.remove('ui-hidden');
if(statMode==='auto')statEl.classList.remove('ui-hidden','stat-off');
if(uiTimer)clearTimeout(uiTimer);
uiTimer=setTimeout(hideUI,5000);
}
function hideUI(){
uiSidebar.classList.add('ui-hidden');
if(statMode==='auto')statEl.classList.add('ui-hidden');
}
['click','touchstart','mousemove','mousedown'].forEach(function(ev){
document.addEventListener(ev,function(e){
if(e.target.closest('#sidebar'))return;
showUI();
},{passive:true});
});
uiSidebar.addEventListener('click',function(){clearTimeout(uiTimer);uiTimer=setTimeout(hideUI,5000)});
uiTimer=setTimeout(hideUI,5000);

setTimeout(resizeCanvas,100);
setTimeout(resizeCanvas,500);
setTimeout(resizeCanvas,1000);
resizeCanvas();
connect();
})();"""
}
