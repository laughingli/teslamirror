package com.teslacast.app.cast

import android.app.ActivityManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.teslacast.app.R
import com.teslacast.app.model.CastConfig
import com.teslacast.app.model.CastMode
import com.teslacast.app.ui.MainActivity
import com.teslacast.app.util.FileLog
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "TC-Cast"
        const val CHANNEL_ID = "cast_channel"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_CONFIG = "cast_config"
        const val EXTRA_SURFACE_MODE = "surface_mode"
        const val ACTION_START = "com.teslacast.app.START_CAST"
        const val ACTION_STOP = "com.teslacast.app.STOP_CAST"
        const val ACTION_CONFIG_UPDATE = "com.teslacast.app.CONFIG_UPDATE"
        const val ACTION_SET_SURFACE = "com.teslacast.app.SET_SURFACE"
        const val EXTRA_SURFACE = "extra_surface"
        const val ACTION_RESTART_PIPELINE = "com.teslacast.app.RESTART_PIPELINE"
        const val ACTION_ADD_APP_STREAM = "com.teslacast.app.ADD_APP_STREAM"
        const val ACTION_REMOVE_APP_STREAM = "com.teslacast.app.REMOVE_APP_STREAM"
        const val EXTRA_STREAM_ID = "stream_id"
        const val EXTRA_STREAM_LABEL = "stream_label"

        const val MODE_INTERNAL_CODEC = 0
        const val MODE_EXTERNAL_SURFACE = 1

        private const val NOTIFICATION_ID = 1001
        private const val MIME_TYPE = "video/avc"

        @Volatile
        private var instance: ScreenCaptureService? = null

        fun isRunning(): Boolean = instance != null

        data class StreamInfo(
            val id: Int,
            val label: String,
            val width: Int,
            val height: Int,
            val fps: Int,
            val codec: String
        )

        fun listStreams(): List<StreamInfo> = instance?.buildStreamList() ?: emptyList()

        fun streamInfo(id: Int): StreamInfo? = listStreams().firstOrNull { it.id == id }

        fun requestSyncKeyframe(streamId: Int) {
            instance?.requestSyncKeyframeInternal(streamId)
        }

        var videoDataCallback: ((Int, ByteArray, Boolean) -> Unit)? = null
            set(value) {
                field = value
                instance?.let { svc ->
                    synchronized(svc) { (svc as Object).notifyAll() }
                }
            }

        @Volatile var cachedSps: ByteArray? = null
            private set
        @Volatile var cachedPps: ByteArray? = null
            private set
        @Volatile var cachedCodecStr: String = "avc1.42E01F"
            private set

        @Volatile var isPipelineActive: Boolean = false
            private set

        var onPipelineStateChanged: ((Boolean) -> Unit)? = null

        fun requestSyncFrame() {
            instance?.doRequestSyncFrame()
        }

        fun setExternalSurface(surface: Surface?) {
            instance?.setExternalSurfaceInternal(surface)
        }
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var mediaCodec: MediaCodec? = null
    private var glPacer: GlFramePacer? = null
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var dimOverlayManager: DimOverlayManager? = null
    private var isEncoding = AtomicBoolean(false)
    private var encoderThread: Thread? = null
    private lateinit var config: CastConfig
    private var surfaceMode = MODE_INTERNAL_CODEC
    private var externalSurface: Surface? = null

    private val appStreams = java.util.concurrent.ConcurrentHashMap<Int, AppStream>()

    private var savedResultCode: Int = 0
    private var savedResultData: Intent? = null
    @Volatile private var userInitiatedStop: Boolean = false
    @Volatile private var screenIsOff: Boolean = false
    @Volatile private var pipelineRestarting: Boolean = false
    @Volatile private var projectionSuspended: Boolean = false
    private var pipelineRestartCount: Int = 0
    private val maxPipelineRestarts = 10
    private val mainHandler = Handler(Looper.getMainLooper())
    private var restartRunnable: Runnable? = null
    @Volatile private var lastSyncFrameRequestMs = 0L
    private val syncFrameThrottleMs = 300L

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenIsOff = true
                    FileLog.i(TAG, "Screen OFF detected")
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    val wasOff = screenIsOff
                    screenIsOff = false
                    dimOverlayManager?.onUserInteraction()
                    FileLog.i(TAG, "Screen ON detected (wasOff=$wasOff, active=$isPipelineActive suspended=$projectionSuspended restarting=$pipelineRestarting)")
                    if (wasOff && !userInitiatedStop) {
                        if (!isPipelineActive || projectionSuspended) {
                            if (!pipelineRestarting) schedulePipelineRestart(800)
                        } else {
                            doRequestSyncFrame()
                        }
                    }
                }
            }
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            FileLog.i(TAG, "MediaProjection onStop (userStop=$userInitiatedStop screenOff=$screenIsOff)")
            if (userInitiatedStop) {
                stopCast()
            } else {
                FileLog.w(TAG, "MediaProjection onStop from system - invalidating projection reference")
                projectionSuspended = true
                val deadProjection = mediaProjection
                mediaProjection = null
                savedResultCode = 0
                savedResultData = null
                try { deadProjection?.unregisterCallback(this) } catch (_: Exception) {}
                teardownCodecAndDisplayOnly()
                try { deadProjection?.stop() } catch (e: Exception) { FileLog.w(TAG, "stop dead projection: ${e.message}") }
                cancelPendingRestart()
                pipelineRestartCount = 0
                if (!screenIsOff) {
                    FileLog.i(TAG, "MediaProjection invalidated by system, requesting fresh authorization immediately")
                    notifyPipelineState(false)
                }
            }
        }
    }

    private val virtualDisplayCallback = object : VirtualDisplay.Callback() {
        override fun onPaused() {
            FileLog.i(TAG, "VirtualDisplay onPaused (screen off)")
        }
        override fun onResumed() {
            FileLog.i(TAG, "VirtualDisplay onResumed (screen on)")
            if (!pipelineRestarting && !projectionSuspended) {
                doRequestSyncFrame()
            }
        }
        override fun onStopped() {
            FileLog.i(TAG, "VirtualDisplay onStopped")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        FileLog.i(TAG, "onCreate")
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        registerReceiver(screenReceiver, filter)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                config = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getSerializableExtra(EXTRA_CONFIG, CastConfig::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getSerializableExtra(EXTRA_CONFIG) as? CastConfig
                } ?: CastConfig()
                surfaceMode = intent.getIntExtra(EXTRA_SURFACE_MODE, MODE_INTERNAL_CODEC)
                val msg = "ACTION_START config=${config.width}x${config.height} ${config.bitrate}bps ${config.fps}fps mode=$surfaceMode vpn=${config.enableVpn} rc=${config.enableRemoteControl} castMode=${config.castMode} resultCode=$resultCode hasData=${resultData != null}"
                Log.i(TAG, msg)
                FileLog.i(TAG, msg)
                if (resultCode != 0 && resultData != null) {
                    savedResultCode = resultCode
                    savedResultData = resultData
                    userInitiatedStop = false
                    pipelineRestartCount = 0
                    cancelPendingRestart()
                    startCast(resultCode, resultData, config)
                } else if (savedResultCode != 0 && savedResultData != null) {
                    FileLog.i(TAG, "ACTION_START without new data, using saved credentials")
                    userInitiatedStop = false
                    pipelineRestartCount = 0
                    cancelPendingRestart()
                    startCast(savedResultCode, savedResultData!!, config)
                } else {
                    FileLog.e(TAG, "resultData is null, cannot start cast")
                    Log.e(TAG, "resultData is null, cannot start cast")
                }
            }
            ACTION_STOP -> {
                FileLog.i(TAG, "ACTION_STOP received (user-initiated)")
                userInitiatedStop = true
                cancelPendingRestart()
                stopCast()
            }
            ACTION_RESTART_PIPELINE -> {
                FileLog.i(TAG, "ACTION_RESTART_PIPELINE")
                if (!userInitiatedStop && savedResultCode != 0 && savedResultData != null) {
                    restartPipeline()
                } else {
                    FileLog.w(TAG, "Cannot restart: userStop=$userInitiatedStop hasCode=$savedResultCode hasData=${savedResultData != null}")
                }
            }
            ACTION_CONFIG_UPDATE -> {
                config = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getSerializableExtra(EXTRA_CONFIG, CastConfig::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getSerializableExtra(EXTRA_CONFIG) as? CastConfig
                } ?: config
            }
            ACTION_ADD_APP_STREAM -> {
                val streamId = intent.getIntExtra(EXTRA_STREAM_ID, -1)
                val label = intent.getStringExtra(EXTRA_STREAM_LABEL) ?: "应用"
                val rc = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val rd = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (streamId >= 1 && rc != 0 && rd != null) {
                    FileLog.i(TAG, "ACTION_ADD_APP_STREAM id=$streamId label=$label")
                    startAppStream(streamId, label, rc, rd)
                } else {
                    FileLog.w(TAG, "ADD_APP_STREAM invalid: id=$streamId rc=$rc hasData=${rd != null}")
                }
            }
            ACTION_REMOVE_APP_STREAM -> {
                val streamId = intent.getIntExtra(EXTRA_STREAM_ID, -1)
                FileLog.i(TAG, "ACTION_REMOVE_APP_STREAM id=$streamId")
                if (streamId >= 1) stopAppStream(streamId)
            }
        }
        return START_REDELIVER_INTENT
    }

    private fun setExternalSurfaceInternal(surface: Surface?) {
        FileLog.i(TAG, "setExternalSurfaceInternal: ${surface != null}, vd=${virtualDisplay != null}")
        externalSurface = surface
        if (virtualDisplay != null && surface != null) {
            try {
                virtualDisplay?.surface = surface
                FileLog.i(TAG, "VirtualDisplay surface updated to external surface")
            } catch (e: Exception) {
                FileLog.e(TAG, "Failed to set VirtualDisplay surface", e)
            }
        } else if (virtualDisplay != null && surface == null && surfaceMode == MODE_EXTERNAL_SURFACE) {
            FileLog.w(TAG, "External surface cleared but VirtualDisplay still exists")
        }
    }

    private fun schedulePipelineRestart(delayMs: Long) {
        if (pipelineRestarting || userInitiatedStop) return
        if (pipelineRestartCount >= maxPipelineRestarts) {
            FileLog.e(TAG, "Pipeline restart count $pipelineRestartCount reached limit $maxPipelineRestarts, giving up. User must restart cast manually.")
            pipelineRestarting = false
            notifyPipelineState(false)
            return
        }
        pipelineRestartCount++
        pipelineRestarting = true
        cancelPendingRestart()
        restartRunnable = Runnable {
            restartRunnable = null
            if (userInitiatedStop) {
                pipelineRestarting = false
                return@Runnable
            }
            FileLog.i(TAG, "Pipeline restart attempt $pipelineRestartCount/$maxPipelineRestarts")
            restartPipeline()
        }
        mainHandler.postDelayed(restartRunnable!!, delayMs)
        FileLog.i(TAG, "Scheduled pipeline restart in ${delayMs}ms (attempt $pipelineRestartCount/$maxPipelineRestarts)")
    }

    private fun cancelPendingRestart() {
        restartRunnable?.let { mainHandler.removeCallbacks(it) }
        restartRunnable = null
        pipelineRestarting = false
    }

    private fun restartPipeline() {
        FileLog.i(TAG, "restartPipeline() called, screenOff=$screenIsOff suspended=$projectionSuspended projection=${mediaProjection != null} active=$isPipelineActive")
        if (screenIsOff) {
            FileLog.i(TAG, "Screen still off, deferring restart until screen on")
            pipelineRestarting = false
            return
        }
        if (isPipelineActive && mediaCodec != null && virtualDisplay != null) {
            FileLog.i(TAG, "Pipeline is already active and healthy, skipping restart (stale restart request)")
            pipelineRestarting = false
            return
        }
        cancelPendingRestart()
        teardownCodecAndDisplayOnly()
        val existingProjection = mediaProjection
        if (existingProjection != null) {
            try {
                existingProjection.unregisterCallback(projectionCallback)
            } catch (_: Exception) {}
            Handler(Looper.getMainLooper()).post {
                if (!userInitiatedStop) {
                    FileLog.i(TAG, "Restarting capture pipeline using existing MediaProjection")
                    try {
                        mediaProjection = existingProjection
                        existingProjection.registerCallback(projectionCallback, null)
                        startCastWithExistingProjection(existingProjection, config)
                    } catch (e: SecurityException) {
                        FileLog.e(TAG, "SecurityException using existing projection - it was invalidated (non-current or already used for VD). Will recreate from saved credentials.", e)
                        try { existingProjection.stop() } catch (_: Exception) {}
                        mediaProjection = null
                        pipelineRestarting = false
                        restartPipeline()
                    }
                }
            }
            return
        }
        val rc = savedResultCode
        val rd = savedResultData
        if (rc == 0 || rd == null) {
            FileLog.e(TAG, "Cannot restart pipeline: no saved projection credentials and no existing projection")
            pipelineRestarting = false
            notifyPipelineState(false)
            return
        }
        Handler(Looper.getMainLooper()).post {
            if (!userInitiatedStop) {
                FileLog.i(TAG, "Restarting capture pipeline with new MediaProjection from saved credentials")
                startCast(rc, rd, config)
            }
        }
    }

    private fun startCast(resultCode: Int, resultData: Intent, config: CastConfig) {
        startForeground()
        this.config = config
        acquireLocks()
        FileLog.i(TAG, "startCast() obtaining MediaProjection...")

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Exception) {}
        mediaProjection = null

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            mediaProjection = projectionManager.getMediaProjection(resultCode, resultData).apply {
                registerCallback(projectionCallback, null)
            }
            FileLog.i(TAG, "startCast() MediaProjection obtained")
        } catch (e: Exception) {
            FileLog.e(TAG, "Failed to get MediaProjection, credentials invalid, requesting re-authorization", e)
            teardownCodecAndDisplayOnly()
            pipelineRestarting = false
            savedResultCode = 0
            savedResultData = null
            if (!userInitiatedStop && !screenIsOff) {
                notifyPipelineState(false)
            }
            return
        }
        startCastWithExistingProjection(mediaProjection!!, config)
    }

    private fun startCastWithExistingProjection(projection: MediaProjection, cfg: CastConfig) {
        try {
            this.config = resolveConfig(cfg)
            if (surfaceMode == MODE_EXTERNAL_SURFACE) {
                startExternalSurfaceCaptureWithProjection(projection)
            } else {
                setupEncoderWithProjection(projection, this.config)
                startEncoding()
            }
            projectionSuspended = false
            isPipelineActive = true
            pipelineRestarting = false
            pipelineRestartCount = 0
            notifyPipelineState(true)
            FileLog.i(TAG, "startCastWithExistingProjection() capture pipeline initialized (mode=$surfaceMode)")
        } catch (e: SecurityException) {
            FileLog.e(TAG, "SecurityException: MediaProjection is invalid. Requesting re-authorization.", e)
            teardownCodecAndDisplayOnly()
            try { projection.unregisterCallback(projectionCallback) } catch (_: Exception) {}
            try { projection.stop() } catch (_: Exception) {}
            if (mediaProjection === projection) mediaProjection = null
            pipelineRestarting = false
            savedResultCode = 0
            savedResultData = null
            if (!userInitiatedStop && !screenIsOff) {
                notifyPipelineState(false)
            }
        } catch (e: Exception) {
            FileLog.e(TAG, "Failed to setup capture with existing projection", e)
            teardownCodecAndDisplayOnly()
            pipelineRestarting = false
            if (!userInitiatedStop && !screenIsOff) {
                schedulePipelineRestart(3000)
            }
        }
    }

    private fun startForeground() {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 1003, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.cast_notification_text))
            .setSmallIcon(R.drawable.ic_cast)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .addAction(0, getString(R.string.stop_cast), stopPendingIntent)
            .build()

        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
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

        val knownPresetEdges = setOf(480, 720, 854, 1080, 1280, 1920)
        val rawShort = if (raw.width > 0 && raw.height > 0) minOf(raw.width, raw.height) else 0
        val rawLong = if (raw.width > 0 && raw.height > 0) maxOf(raw.width, raw.height) else 0
        val matchesKnownPreset = rawShort > 0 && knownPresetEdges.any { it == rawShort }
        val isPreset = raw.width > 0 && raw.height > 0 && raw.bitrate > 0 && matchesKnownPreset

        var targetShort: Int
        var targetLong: Int
        var targetFps: Int
        var targetBpp: Float
        var targetMaxBitrate: Int

        if (isPreset) {
            targetShort = rawShort
            val presetRatio = rawLong.toFloat() / rawShort.toFloat()
            targetLong = (targetShort * presetRatio).toInt()
            targetFps = raw.fps.coerceIn(15, if (isLowEnd) 30 else 60)
            when {
                rawShort <= 480 -> { targetBpp = 0.12f; targetMaxBitrate = 4_000_000 }
                rawShort <= 720 -> { targetBpp = 0.15f; targetMaxBitrate = if (isLowEnd) 5_000_000 else 8_000_000 }
                else -> { targetBpp = if (isLowEnd) 0.12f else 0.18f; targetMaxBitrate = if (isLowEnd) 8_000_000 else 16_000_000 }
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
                    targetFps = 30; targetBpp = 0.12f; targetMaxBitrate = 5_000_000
                }
                isHighEnd -> {
                    if (shortSide > 1080) {
                        targetShort = 1080
                        targetLong = (1080 * longSide.toFloat() / shortSide.toFloat()).toInt()
                    }
                    targetFps = minOf(devFps, 60)
                    targetBpp = 0.18f
                    targetMaxBitrate = when {
                        targetShort * targetLong <= 1280 * 720 -> 12_000_000
                        targetShort * targetLong <= 1920 * 1080 -> 16_000_000
                        else -> 20_000_000
                    }
                }
                else -> {
                    if (shortSide > 720) {
                        targetShort = 720
                        targetLong = (720 * longSide.toFloat() / shortSide.toFloat()).toInt()
                    }
                    targetFps = minOf(devFps, 60); targetBpp = 0.15f; targetMaxBitrate = 12_000_000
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

        val mode = if (isPreset) "preset($rawShort p)" else "native"
        val tier = if (isLowEnd) "low" else if (isHighEnd) "high" else "mid"
        val msg = "resolveConfig(h264): physical=${physW}x$physH@${devFps}Hz ram=${totalRamGb}GB sdk=$sdkVer tier=$tier mode=$mode -> ${encW}x$encH @${fps}fps ${bitrate/1_000_000}Mbps"
        Log.i(TAG, msg)
        FileLog.i(TAG, msg)
        return raw.copy(width = encW, height = encH, fps = fps, bitrate = bitrate)
    }

    private fun buildEncoderFormat(width: Int, height: Int, fps: Int, bitrate: Int): MediaFormat {
        val maxDim = maxOf(width, height)
        val mbps = (width * height * fps) / 256
        val encProfile: Int
        val encLevels: List<Int>
        if (maxDim <= 720) {
            encProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
            encLevels = listOf(MediaCodecInfo.CodecProfileLevel.AVCLevel31,
                               MediaCodecInfo.CodecProfileLevel.AVCLevel4,
                               MediaCodecInfo.CodecProfileLevel.AVCLevel41)
        } else if (maxDim <= 1088 || mbps <= 245_760) {
            encProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileMain
            encLevels = listOf(MediaCodecInfo.CodecProfileLevel.AVCLevel4,
                               MediaCodecInfo.CodecProfileLevel.AVCLevel41,
                               MediaCodecInfo.CodecProfileLevel.AVCLevel31)
        } else if (mbps <= 983_040) {
            encProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileMain
            encLevels = listOf(MediaCodecInfo.CodecProfileLevel.AVCLevel5,
                               MediaCodecInfo.CodecProfileLevel.AVCLevel42,
                               MediaCodecInfo.CodecProfileLevel.AVCLevel41)
        } else {
            encProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileMain
            encLevels = listOf(MediaCodecInfo.CodecProfileLevel.AVCLevel51,
                               MediaCodecInfo.CodecProfileLevel.AVCLevel5,
                               MediaCodecInfo.CodecProfileLevel.AVCLevel42)
        }

        FileLog.i(TAG, "buildEncoderFormat: ${width}x$height @${fps}fps ${bitrate/1_000_000}Mbps mbps=$mbps profile=Main levels=${encLevels.map { "AVC$it" }}")

        return MediaFormat.createVideoFormat(MIME_TYPE, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            try { setInteger(MediaFormat.KEY_PROFILE, encProfile) } catch (_: Exception) {
                try { setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline) } catch (_: Exception) {}
            }
            for (lvl in encLevels) {
                try { setInteger(MediaFormat.KEY_LEVEL, lvl); break } catch (_: Exception) {}
            }
            try { setInteger("priority", 0) } catch (_: Exception) {}
            try { setInteger(MediaFormat.KEY_COMPLEXITY, 1) } catch (_: Exception) {}
            if (Build.VERSION.SDK_INT >= 30) {
                try { setInteger(MediaFormat.KEY_LOW_LATENCY, 1) } catch (_: Exception) {}
            }
            try { setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) } catch (_: Exception) {}
            try { setInteger("vendor.qti-ext-enc-cabac-entropy.enable", 1) } catch (_: Exception) {}
            try { setInteger("vendor.qti-ext-enc-low-latency.value", 1) } catch (_: Exception) {}
            try { setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1) } catch (_: Exception) {}
        }
    }

    private fun setupEncoderWithProjection(projection: MediaProjection, resolvedConfig: CastConfig) {
        val resolved = resolvedConfig

        val format = buildEncoderFormat(resolved.width, resolved.height, resolved.fps, resolved.bitrate)

        FileLog.i(TAG, "setupEncoder: creating codec for $MIME_TYPE ${resolved.width}x${resolved.height} @${resolved.fps}fps ${resolved.bitrate / 1_000_000}Mbps")
        var codec: MediaCodec? = null
        var encoderSurface: Surface? = null
        var pacer: GlFramePacer? = null
        var success = false
        try {
            codec = MediaCodec.createEncoderByType(MIME_TYPE)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoderSurface = codec.createInputSurface()
            FileLog.i(TAG, "setupEncoder: encoder input surface created")

            pacer = GlFramePacer(encoderSurface, resolved.width, resolved.height, resolved.fps)
            pacer.onIdleTooLong = { doRequestSyncFrame() }
            pacer.start()
            FileLog.i(TAG, "setupEncoder: GlFramePacer started")

            codec.start()
            FileLog.i(TAG, "setupEncoder: codec.start() called")

            try {
                val llParams = android.os.Bundle()
                if (Build.VERSION.SDK_INT >= 30) {
                    llParams.putInt(MediaCodec.PARAMETER_KEY_LOW_LATENCY, 1)
                }
                try { llParams.putInt("video-qti-enc-low-latency", 1) } catch (_: Exception) {}
                try { llParams.putInt("vendor.qti-ext-enc-low-latency.value", 1) } catch (_: Exception) {}
                codec.setParameters(llParams)
                FileLog.i(TAG, "setupEncoder: low-latency setParameters applied")
            } catch (e: Exception) {
                FileLog.w(TAG, "setupEncoder: low-latency setParameters failed: ${e.message}")
            }

            mediaCodec = codec
            glPacer = pacer
            virtualDisplay = createVirtualDisplayWithProjection(projection, pacer.virtualDisplaySurface)
            FileLog.i(TAG, "setupEncoder: virtualDisplay created, encoder pipeline ready")
            success = true
        } finally {
            if (!success) {
                FileLog.w(TAG, "setupEncoder: initialization failed, cleaning up partial resources")
                try { pacer?.stop() } catch (e: Exception) { FileLog.w(TAG, "cleanup pacer: ${e.message}") }
                try { encoderSurface?.release() } catch (e: Exception) { FileLog.w(TAG, "cleanup encoderSurface: ${e.message}") }
                try { codec?.stop() } catch (e: Exception) { FileLog.w(TAG, "cleanup codec.stop: ${e.message}") }
                try { codec?.release() } catch (e: Exception) { FileLog.w(TAG, "cleanup codec.release: ${e.message}") }
                if (glPacer === pacer) glPacer = null
                if (mediaCodec === codec) mediaCodec = null
            }
        }
    }

    private fun startExternalSurfaceCaptureWithProjection(projection: MediaProjection) {
        val surface = externalSurface
        if (surface != null) {
            virtualDisplay = createVirtualDisplayWithProjection(projection, surface)
            FileLog.i(TAG, "External surface mode: VirtualDisplay created directly on external surface")
        } else {
            val placeholder = Surface(android.graphics.SurfaceTexture(0))
            virtualDisplay = createVirtualDisplayWithProjection(projection, placeholder)
            FileLog.i(TAG, "External surface mode: VirtualDisplay created on placeholder, waiting for real surface")
        }
        isEncoding.set(true)
    }

    private fun createVirtualDisplayWithProjection(projection: MediaProjection, surface: Surface): VirtualDisplay {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val display = wm.defaultDisplay
        val metrics = DisplayMetrics()
        display.getRealMetrics(metrics)
        val densityDpi = metrics.densityDpi

        var flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR

        FileLog.i(TAG, "createVirtualDisplay: ${config.width}x${config.height} dpi=$densityDpi physical=${metrics.widthPixels}x${metrics.heightPixels}")

        val cbHandler = android.os.Handler(android.os.Looper.getMainLooper())
        return projection.createVirtualDisplay(
            "TeslaCast-Display",
            config.width, config.height, densityDpi,
            flags, surface, virtualDisplayCallback, cbHandler
        )
    }

    private fun startEncoding() {
        isEncoding.set(true)
        val codec = mediaCodec ?: return

        encoderThread = Thread({
            val bufferInfo = MediaCodec.BufferInfo()
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            var spsPpsPrefix: ByteArray? = null
            var frameCount = 0L
            var totalBytes = 0L
            var keyFrameCount = 0L
            val t0 = System.currentTimeMillis()
            var notifiedReady = false

            try {
                FileLog.i(TAG, "Encoder loop started")
                while (isEncoding.get()) {
                    val outputBufferId = codec.dequeueOutputBuffer(bufferInfo, 50_000)

                    if (outputBufferId >= 0) {
                        val outputBuffer: ByteBuffer? = codec.getOutputBuffer(outputBufferId)
                        if (outputBuffer != null && bufferInfo.size > 0) {
                            val rawData = ByteArray(bufferInfo.size)
                            outputBuffer.position(bufferInfo.offset)
                            outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                            outputBuffer.get(rawData)

                            val isKeyFrame = bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            val isCodecData = bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0

                            if (isCodecData) {
                                val parsed = if (isAnnexB(rawData)) parseAnnexBSpsPps(rawData) else parseAvccSpsPps(rawData)
                                if (parsed != null) {
                                    sps = annexBPrefix(parsed.first)
                                    pps = annexBPrefix(parsed.second)
                                    cachedSps = sps
                                    cachedPps = pps
                                    spsPpsPrefix = concatByteArrays(sps!!, pps!!)
                                    cachedCodecStr = extractCodecStr(parsed.first)
                                    FileLog.i(TAG, "Codec config(BUFFER_FLAG_CODEC_CONFIG): SPS=${parsed.first.size}B PPS=${parsed.second.size}B codec=$cachedCodecStr annexB=${isAnnexB(rawData)}")
                                    if (!notifiedReady) {
                                        notifiedReady = true
                                        Handler(Looper.getMainLooper()).post {
                                            FileLog.i(TAG, "First codec config available after restart, notifying server")
                                        }
                                    }
                                } else {
                                    FileLog.w(TAG, "Failed to parse codec config from CODEC_CONFIG buffer, size=${rawData.size} first4=${rawData.take(4).joinToString(",") { "%02X".format(it) }}")
                                }
                            } else {
                                if (isKeyFrame) {
                                    keyFrameCount++
                                    val firstNalType = getFirstNalType(rawData)
                                    val hasSps = firstNalType == 7
                                    val sendData: ByteArray
                                    if (!hasSps && spsPpsPrefix != null) {
                                        sendData = concatByteArrays(spsPpsPrefix!!, rawData)
                                    } else {
                                        sendData = rawData
                                    }
                                    videoDataCallback?.invoke(0, sendData, true)
                                    totalBytes += sendData.size
                                    if (keyFrameCount <= 3L) {
                                        FileLog.i(TAG, "Keyframe #$keyFrameCount size=${sendData.size}B firstNalType=$firstNalType prependSps=${!hasSps && spsPpsPrefix != null}")
                                    }
                                } else {
                                    videoDataCallback?.invoke(0, rawData, false)
                                    totalBytes += rawData.size
                                }
                                frameCount++
                                if (frameCount == 1L || frameCount % 120L == 0L) {
                                    val elapsed = (System.currentTimeMillis() - t0) / 1000
                                    val msg = "Frame #$frameCount key=$isKeyFrame kf=$keyFrameCount size=${rawData.size}B total=${totalBytes}B t=${elapsed}s"
                                    Log.i(TAG, msg)
                                    FileLog.i(TAG, msg)
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outputBufferId, false)
                    } else if (outputBufferId == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val newFormat = codec.outputFormat
                        FileLog.i(TAG, "Encoder output format changed: $newFormat")
                        val csd0 = newFormat.getByteBuffer("csd-0")
                        val csd1 = newFormat.getByteBuffer("csd-1")
                        if (csd0 != null && csd1 != null) {
                            val sArr = ByteArray(csd0.remaining()).also { csd0.get(it) }
                            val pArr = ByteArray(csd1.remaining()).also { csd1.get(it) }
                            var rawSps: ByteArray? = null
                            var rawPps: ByteArray? = null
                            if (isAnnexB(sArr)) {
                                FileLog.i(TAG, "csd-0 is AnnexB format, parsing directly")
                                rawSps = parseAnnexBSpsPps(sArr)?.first
                                if (rawSps == null && sArr.isNotEmpty() && (sArr[0].toInt() and 0x1F) == 7) rawSps = sArr
                            } else {
                                FileLog.i(TAG, "csd-0 is avcC format, parsing AVCDecoderConfigurationRecord, size=${sArr.size} first4=${sArr.take(4).joinToString(",") { "%02X".format(it) }}")
                                val parsed = parseAvccSpsPps(sArr)
                                if (parsed != null) {
                                    rawSps = parsed.first
                                    rawPps = parsed.second
                                }
                            }
                            if (rawSps == null && sArr.isNotEmpty()) {
                                val nalType = sArr[0].toInt() and 0x1F
                                if (nalType == 7) {
                                    FileLog.i(TAG, "csd-0 starts with SPS NAL (type 7), using directly")
                                    rawSps = sArr
                                } else if (sArr.size > 4 && sArr[4].toInt() and 0x1F == 7) {
                                    rawSps = sArr.copyOfRange(4, sArr.size)
                                }
                            }
                            if (rawPps == null && pArr.isNotEmpty()) {
                                val nalType = pArr[0].toInt() and 0x1F
                                if (nalType == 8) rawPps = pArr
                            }
                            if (rawSps != null && rawPps != null) {
                                sps = annexBPrefix(rawSps)
                                pps = annexBPrefix(rawPps)
                                cachedSps = sps
                                cachedPps = pps
                                spsPpsPrefix = concatByteArrays(sps!!, pps!!)
                                cachedCodecStr = extractCodecStr(rawSps)
                                FileLog.i(TAG, "SPS/PPS from format: SPS=${rawSps.size}B PPS=${rawPps.size}B codec=$cachedCodecStr")
                            } else {
                                FileLog.w(TAG, "Could not extract SPS/PPS from csd-0/csd-1: csd0size=${sArr.size} csd1size=${pArr.size} csd0first4=${sArr.take(4).joinToString(",") { "%02X".format(it) }}")
                            }
                        } else {
                            FileLog.w(TAG, "No csd-0/csd-1 in output format, waiting for CODEC_CONFIG buffer")
                        }
                    }

                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        FileLog.i(TAG, "Encoder EOS")
                        break
                    }
                }
                if (isEncoding.get()) {
                    FileLog.i(TAG, "Encoder loop: exited while loop but isEncoding is still true (EOS or error)")
                } else {
                    FileLog.i(TAG, "Encoder loop: isEncoding set to false (teardown requested)")
                }
            } catch (e: Exception) {
                FileLog.e(TAG, "Encoder error", e)
                Log.e(TAG, "Encoder error", e)
            }
            val msg = "Encoder loop ended, frames=$frameCount keyFrames=$keyFrameCount totalBytes=$totalBytes"
            Log.i(TAG, msg)
            FileLog.i(TAG, msg)
        }, "Encoder-Thread").apply { start() }
    }

    private val START_CODE = byteArrayOf(0x00, 0x00, 0x00, 0x01)

    private fun concatByteArrays(a: ByteArray, b: ByteArray): ByteArray {
        val result = ByteArray(a.size + b.size)
        System.arraycopy(a, 0, result, 0, a.size)
        System.arraycopy(b, 0, result, a.size, b.size)
        return result
    }

    private fun concatByteArrays(a: ByteArray, b: ByteArray, c: ByteArray): ByteArray {
        val result = ByteArray(a.size + b.size + c.size)
        System.arraycopy(a, 0, result, 0, a.size)
        System.arraycopy(b, 0, result, a.size, b.size)
        System.arraycopy(c, 0, result, a.size + b.size, c.size)
        return result
    }

    private fun readU16Be(data: ByteArray, offset: Int): Int {
        if (offset + 1 >= data.size) return 0
        return ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
    }

    private fun isAnnexB(data: ByteArray): Boolean {
        if (data.size < 4) return false
        return data[0] == 0x00.toByte() && data[1] == 0x00.toByte() &&
               (data[2] == 0x01.toByte() || (data[2] == 0x00.toByte() && data[3] == 0x01.toByte()))
    }

    private fun getFirstNalType(data: ByteArray): Int {
        if (data.size < 5) return -1
        val scLen = when {
            data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 0.toByte() && data[3] == 1.toByte() -> 4
            data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 1.toByte() -> 3
            else -> return -1
        }
        return data[scLen].toInt() and 0x1F
    }

    private fun parseAvccSpsPps(avcc: ByteArray): Pair<ByteArray, ByteArray>? {
        if (avcc.size < 8 || avcc[0] != 1.toByte()) return null
        var cursor = 5
        val numSps = avcc[cursor].toInt() and 0x1F
        cursor++
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (s in 0 until numSps) {
            if (cursor + 2 > avcc.size) break
            val len = readU16Be(avcc, cursor)
            cursor += 2
            if (cursor + len > avcc.size) break
            val nalu = avcc.copyOfRange(cursor, cursor + len)
            if (sps == null && (nalu[0].toInt() and 0x1F) == 7) sps = nalu
            cursor += len
        }
        if (cursor >= avcc.size) return null
        val numPps = avcc[cursor].toInt() and 0xFF
        cursor++
        for (p in 0 until numPps) {
            if (cursor + 2 > avcc.size) break
            val len = readU16Be(avcc, cursor)
            cursor += 2
            if (cursor + len > avcc.size) break
            val nalu = avcc.copyOfRange(cursor, cursor + len)
            if (pps == null && (nalu[0].toInt() and 0x1F) == 8) pps = nalu
            cursor += len
        }
        return if (sps != null && pps != null) Pair(sps, pps) else null
    }

    private fun parseAnnexBSpsPps(data: ByteArray): Pair<ByteArray, ByteArray>? {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var i = 0
        while (i < data.size - 3) {
            val scLen = when {
                data[i] == 0.toByte() && data[i+1] == 0.toByte() && data[i+2] == 0.toByte() && data[i+3] == 1.toByte() -> 4
                data[i] == 0.toByte() && data[i+1] == 0.toByte() && data[i+2] == 1.toByte() -> 3
                else -> { i++; continue }
            }
            val naluType = data[i + scLen].toInt() and 0x1F
            var nextStart = data.size
            for (j in i + scLen until data.size - 2) {
                val is4 = j + 3 < data.size && data[j] == 0.toByte() && data[j+1] == 0.toByte() && data[j+2] == 0.toByte() && data[j+3] == 1.toByte()
                val is3 = data[j] == 0.toByte() && data[j+1] == 0.toByte() && data[j+2] == 1.toByte()
                if (is4 || is3) { nextStart = j; break }
            }
            val nalu = data.copyOfRange(i + scLen, nextStart)
            when (naluType) {
                7 -> if (sps == null) sps = nalu
                8 -> if (pps == null) pps = nalu
            }
            i = nextStart
        }
        return if (sps != null && pps != null) Pair(sps, pps) else null
    }

    private fun extractCodecStr(spsNalu: ByteArray): String {
        if (spsNalu.size < 4) return "avc1.42E01F"
        val profileIdc = spsNalu[1].toInt() and 0xFF
        val constraintFlags = spsNalu[2].toInt() and 0xFF
        val levelIdc = spsNalu[3].toInt() and 0xFF
        return String.format("avc1.%02X%02X%02X", profileIdc, constraintFlags, levelIdc)
    }

    private fun annexBPrefix(nalu: ByteArray): ByteArray {
        if (isAnnexB(nalu)) return nalu
        val result = ByteArray(nalu.size + 4)
        System.arraycopy(START_CODE, 0, result, 0, 4)
        System.arraycopy(nalu, 0, result, 4, nalu.size)
        return result
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            val wl = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "TeslaCast:Cast")
            wl.setReferenceCounted(false)
            wl.acquire(12 * 60 * 60 * 1000L)
            wakeLock = wl
            val wmSvc = applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            val wfl = wmSvc.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "TeslaCast:Wifi")
            wfl.setReferenceCounted(false)
            wfl.acquire()
            wifiLock = wfl
            addKeepScreenOnOverlay()
            FileLog.i(TAG, "WakeLock + WifiLock + DimOverlay acquired")
        } catch (e: Exception) {
            FileLog.w(TAG, "acquireLocks failed: ${e.message}")
        }
    }

    private fun addKeepScreenOnOverlay() {
        removeKeepScreenOnOverlay()
        try {
            val mgr = DimOverlayManager(this)
            mgr.start()
            dimOverlayManager = mgr
        } catch (e: Exception) {
            FileLog.w(TAG, "start DimOverlayManager failed: ${e.message}")
        }
    }

    private fun removeKeepScreenOnOverlay() {
        try {
            dimOverlayManager?.stop()
        } catch (e: Exception) {
            FileLog.w(TAG, "stop DimOverlayManager failed: ${e.message}")
        }
        dimOverlayManager = null
    }

    private fun releaseLocks() {
        removeKeepScreenOnOverlay()
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
    }

    private fun doRequestSyncFrame() {
        try {
            val codec = mediaCodec ?: return
            val now = System.currentTimeMillis()
            if (lastSyncFrameRequestMs > 0L && now - lastSyncFrameRequestMs < syncFrameThrottleMs) {
                return
            }
            lastSyncFrameRequestMs = now
            val params = android.os.Bundle()
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            codec.setParameters(params)
            FileLog.i(TAG, "Sync frame requested")
        } catch (e: Exception) {
            FileLog.w(TAG, "requestSyncFrame failed: ${e.message}")
        }
    }

    @Synchronized
    fun waitForVideoFrame(timeoutMs: Long): ByteArray? {
        var result: ByteArray? = null
        val oldCallback = videoDataCallback
        videoDataCallback = { _, data, _ ->
            synchronized(this@ScreenCaptureService) {
                result = data
                (this@ScreenCaptureService as Object).notifyAll()
            }
        }
        try {
            (this as Object).wait(timeoutMs)
        } catch (_: InterruptedException) {
        }
        videoDataCallback = oldCallback
        return result
    }

    private fun notifyPipelineState(active: Boolean) {
        isPipelineActive = active
        val cb = onPipelineStateChanged
        if (cb != null) {
            Handler(Looper.getMainLooper()).post {
                try { cb(active) } catch (e: Exception) { FileLog.w(TAG, "notifyPipelineState callback error: ${e.message}") }
            }
        }
    }

    private fun teardownCodecAndDisplayOnly() {
        FileLog.i(TAG, "teardownCodecAndDisplayOnly() - releasing codec + VirtualDisplay (keeping MediaProjection alive)")
        isEncoding.set(false)
        isPipelineActive = false
        notifyPipelineState(false)

        encoderThread?.join(1500)
        encoderThread = null

        try { glPacer?.stop() } catch (e: Exception) { FileLog.w(TAG, "stop glPacer: ${e.message}") }
        glPacer = null
        try { virtualDisplay?.release() } catch (e: Exception) { FileLog.w(TAG, "release virtualDisplay: ${e.message}") }
        virtualDisplay = null
        try {
            mediaCodec?.stop()
            mediaCodec?.release()
        } catch (e: Exception) { FileLog.w(TAG, "stop/release codec: ${e.message}") }
        mediaCodec = null

        externalSurface = null

        cachedSps = null
        cachedPps = null

        FileLog.i(TAG, "teardownCodecAndDisplayOnly() completed (MediaProjection still alive)")
    }

    private fun stopCast() {
        FileLog.i(TAG, "stopCast() called - full shutdown")
        cancelPendingRestart()
        isEncoding.set(false)
        encoderThread?.join(1000)
        encoderThread = null

        try { glPacer?.stop() } catch (e: Exception) { FileLog.w(TAG, "stop glPacer: ${e.message}") }
        glPacer = null
        try { virtualDisplay?.release() } catch (e: Exception) { FileLog.w(TAG, "release virtualDisplay: ${e.message}") }
        virtualDisplay = null
        try {
            mediaCodec?.stop()
            mediaCodec?.release()
        } catch (e: Exception) { FileLog.w(TAG, "stop/release codec: ${e.message}") }
        mediaCodec = null
        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (e: Exception) { FileLog.w(TAG, "stop mediaProjection: ${e.message}") }
        mediaProjection = null

        externalSurface = null
        cachedSps = null
        cachedPps = null
        projectionSuspended = false
        isPipelineActive = false
        notifyPipelineState(false)
        releaseLocks()

        savedResultCode = 0
        savedResultData = null

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        instance = null
        FileLog.i(TAG, "stopCast() completed")
    }

    // ==================== 多应用并发投屏（附加应用流） ====================

    private fun buildStreamList(): List<StreamInfo> {
        val list = ArrayList<StreamInfo>()
        try {
            if (isPipelineActive && cachedSps != null) {
                val label = if (::config.isInitialized && config.castMode == CastMode.SINGLE_APP) "应用" else "主屏"
                val w = if (::config.isInitialized) config.width else 0
                val h = if (::config.isInitialized) config.height else 0
                val f = if (::config.isInitialized) config.fps else 30
                list.add(StreamInfo(0, label, w, h, f, cachedCodecStr))
            }
        } catch (_: Exception) {}
        for (s in appStreams.values.sortedBy { it.id }) {
            if (s.isReady()) list.add(StreamInfo(s.id, s.label, s.encW, s.encH, s.fps, s.codecStr))
        }
        return list
    }

    private fun requestSyncKeyframeInternal(streamId: Int) {
        if (streamId == 0) {
            doRequestSyncFrame()
            return
        }
        appStreams[streamId]?.requestKeyframe()
    }

    private fun startAppStream(streamId: Int, label: String, resultCode: Int, resultData: Intent) {
        stopAppStream(streamId)
        val s = AppStream(streamId, label)
        appStreams[streamId] = s
        if (!::config.isInitialized) config = CastConfig()
        s.start(resultCode, resultData, config)
    }

    private fun stopAppStream(streamId: Int) {
        val s = appStreams.remove(streamId) ?: return
        s.stop()
    }

    private fun stopAllAppStreams() {
        for (id in ArrayList(appStreams.keys)) stopAppStream(id)
    }

    private fun getDensityDpi(): Int {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(metrics)
        return metrics.densityDpi
    }

    private inner class AppStream(val id: Int, val label: String) {
        @Volatile var projection: MediaProjection? = null
        @Volatile var virtualDisplay: VirtualDisplay? = null
        @Volatile var codec: MediaCodec? = null
        @Volatile var pacer: GlFramePacer? = null
        @Volatile var thread: Thread? = null
        @Volatile var encW = 0
        @Volatile var encH = 0
        @Volatile var fps = 30
        @Volatile var codecStr = "avc1.42E01F"
        private val running = AtomicBoolean(false)
        @Volatile private var spsPpsPrefix: ByteArray? = null
        private var lastSyncMs = 0L

        fun isReady(): Boolean = running.get() && encW > 0 && encH > 0 && codec != null

        private val projCallback = object : MediaProjection.Callback() {
            override fun onStop() {
                FileLog.w(TAG, "AppStream[$id] projection onStop")
                stop()
                appStreams.remove(id)
            }
        }

        fun start(resultCode: Int, resultData: Intent, cfg: CastConfig) {
            try {
                val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val mp = pm.getMediaProjection(resultCode, resultData)
                mp.registerCallback(projCallback, null)
                projection = mp

                val resolved = resolveConfig(cfg)
                encW = resolved.width
                encH = resolved.height
                fps = resolved.fps

                val c = MediaCodec.createEncoderByType(MIME_TYPE)
                c.configure(buildEncoderFormat(encW, encH, resolved.fps, resolved.bitrate), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val inputSurface = c.createInputSurface()
                val p = GlFramePacer(inputSurface, encW, encH, resolved.fps)
                p.start()
                c.start()
                codec = c
                pacer = p

                virtualDisplay = mp.createVirtualDisplay(
                    "TeslaCast-App$id", encW, encH, getDensityDpi(),
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    p.virtualDisplaySurface, null, mainHandler
                )

                running.set(true)
                startEncodeLoop(c)
                FileLog.i(TAG, "AppStream[$id]='$label' started ${encW}x${encH}@${resolved.fps}")
            } catch (e: Exception) {
                FileLog.e(TAG, "AppStream[$id] start failed: ${e.message}", e)
                stop()
                appStreams.remove(id)
            }
        }

        private fun startEncodeLoop(c: MediaCodec) {
            thread = Thread({
                val info = MediaCodec.BufferInfo()
                var frameCount = 0L
                try {
                    while (running.get()) {
                        val oi = c.dequeueOutputBuffer(info, 20_000)
                        if (oi >= 0) {
                            val ob = c.getOutputBuffer(oi)
                            if (ob != null && info.size > 0) {
                                val flags = info.flags
                                val raw = ByteArray(info.size)
                                ob.position(info.offset)
                                ob.limit(info.offset + info.size)
                                ob.get(raw)
                                if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                    val parsed = if (isAnnexB(raw)) parseAnnexBSpsPps(raw) else parseAvccSpsPps(raw)
                                    if (parsed != null) {
                                        spsPpsPrefix = concatByteArrays(annexBPrefix(parsed.first), annexBPrefix(parsed.second))
                                        codecStr = extractCodecStr(parsed.first)
                                    }
                                } else {
                                    val isKey = (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                    val out = if (isKey && getFirstNalType(raw) != 7 && spsPpsPrefix != null) {
                                        concatByteArrays(spsPpsPrefix!!, raw)
                                    } else {
                                        raw
                                    }
                                    videoDataCallback?.invoke(id, out, isKey)
                                    frameCount++
                                }
                            }
                            c.releaseOutputBuffer(oi, false)
                        } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            try {
                                val f = c.outputFormat
                                val csd0 = f.getByteBuffer("csd-0")
                                val csd1 = f.getByteBuffer("csd-1")
                                if (csd0 != null && csd1 != null) {
                                    val s = ByteArray(csd0.remaining()).also { csd0.get(it) }
                                    val pp = ByteArray(csd1.remaining()).also { csd1.get(it) }
                                    var rawSps: ByteArray? = null
                                    var rawPps: ByteArray? = null
                                    if (isAnnexB(s)) {
                                        val parsed = parseAnnexBSpsPps(s)
                                        rawSps = parsed?.first
                                        rawPps = parsed?.second
                                    } else {
                                        val parsed = parseAvccSpsPps(s)
                                        rawSps = parsed?.first
                                        rawPps = parsed?.second
                                    }
                                    if (rawSps == null && s.isNotEmpty() && (s[0].toInt() and 0x1F) == 7) rawSps = s
                                    if (rawPps == null && pp.isNotEmpty() && (pp[0].toInt() and 0x1F) == 8) rawPps = pp
                                    if (rawSps != null && rawPps != null) {
                                        spsPpsPrefix = concatByteArrays(annexBPrefix(rawSps), annexBPrefix(rawPps))
                                        codecStr = extractCodecStr(rawSps)
                                    }
                                }
                            } catch (_: Exception) {}
                        }
                    }
                } catch (e: IllegalStateException) {
                    FileLog.w(TAG, "AppStream[$id] codec state ended: ${e.message}")
                } catch (e: Exception) {
                    FileLog.w(TAG, "AppStream[$id] encode loop error: ${e.message}")
                }
                FileLog.i(TAG, "AppStream[$id] encode loop ended frames=$frameCount")
            }, "AppStream-$id").apply { start() }
        }

        fun requestKeyframe() {
            try {
                val c = codec ?: return
                val now = System.currentTimeMillis()
                if (lastSyncMs > 0L && now - lastSyncMs < 500L) return
                lastSyncMs = now
                val params = android.os.Bundle()
                params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                c.setParameters(params)
            } catch (e: Exception) {
                FileLog.w(TAG, "AppStream[$id] requestKeyframe failed: ${e.message}")
            }
        }

        fun stop() {
            running.set(false)
            try { thread?.join(1000) } catch (_: Exception) {}
            thread = null
            try { pacer?.stop() } catch (_: Exception) {}
            pacer = null
            try { virtualDisplay?.release() } catch (_: Exception) {}
            virtualDisplay = null
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            codec = null
            try { projection?.unregisterCallback(projCallback) } catch (_: Exception) {}
            try { projection?.stop() } catch (_: Exception) {}
            projection = null
            spsPpsPrefix = null
            FileLog.i(TAG, "AppStream[$id] stopped")
        }
    }

    override fun onDestroy() {
        FileLog.i(TAG, "onDestroy")
        cancelPendingRestart()
        stopAllAppStreams()
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        userInitiatedStop = true
        isEncoding.set(false)
        try { glPacer?.stop() } catch (_: Exception) {}
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { mediaCodec?.stop() } catch (_: Exception) {}
        try { mediaCodec?.release() } catch (_: Exception) {}
        try { mediaProjection?.unregisterCallback(projectionCallback) } catch (_: Exception) {}
        if (isPipelineActive || projectionSuspended) {
            try { mediaProjection?.stop() } catch (_: Exception) {}
        }
        mediaProjection = null
        releaseLocks()
        isPipelineActive = false
        projectionSuspended = false
        onPipelineStateChanged = null
        instance = null
        super.onDestroy()
    }
}