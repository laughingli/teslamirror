package com.teslacast.app.stream

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.WindowManager
import com.teslacast.app.model.CastConfig
import com.teslacast.app.util.FileLog
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

class JpegStreamManager private constructor() {

    interface FrameListener {
        fun onJpegFrame(jpegData: ByteArray, frameSeq: Long)
        fun onStreamError(error: String)
    }

    companion object {
        private const val TAG = "TC-Jpeg"
        @Volatile private var instance: JpegStreamManager? = null
        fun getInstance(): JpegStreamManager = instance ?: synchronized(this) {
            instance ?: JpegStreamManager().also { instance = it }
        }
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var workThread: HandlerThread? = null
    private var workHandler: Handler? = null
    private val isStreaming = AtomicBoolean(false)
    private val frameSeq = AtomicLong(0)
    private val listeners = CopyOnWriteArrayList<FrameListener>()
    private val lastFrameBytes = AtomicLong(0)
    private val lastFrameTime = AtomicLong(0)
    private var fpsCounter = 0
    private var fpsLastTime = 0L
    private var currentFps = 0
    private var rawCallbacks = 0
    private var rawLastTime = 0L
    private var formatLogged = false

    private var reusableBitmap: Bitmap? = null
    private var cropBitmap: Bitmap? = null
    private var cropCanvas: Canvas? = null
    private var jpegBuffer: ByteArrayOutputStream? = null
    private var srcRect: Rect? = null
    private var dstRect: Rect? = null
    private var streamW = 0
    private var streamH = 0
    private var jpegQuality = 50

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            FileLog.i(TAG, "MediaProjection onStop")
            stopInternal()
        }
    }

    private var config: CastConfig = CastConfig()

    fun start(
        context: Context,
        resultCode: Int,
        resultData: android.content.Intent,
        cfg: CastConfig,
        listener: FrameListener? = null
    ): Boolean {
        if (isStreaming.get()) {
            FileLog.w(TAG, "Already streaming, stopping first")
            stopInternal()
        }
        listener?.let { addListener(it) }
        this.config = resolveConfig(context, cfg)
        val w = config.width
        val h = config.height
        streamW = w
        streamH = h
        jpegQuality = max(20, min(90, config.jpegQuality))
        FileLog.i(TAG, "Starting JPEG stream ${w}x${h}@${config.fps}fps q=$jpegQuality")

        reusableBitmap = null
        cropBitmap = null
        cropCanvas = null
        jpegBuffer = ByteArrayOutputStream(w * h / 4)
        formatLogged = false

        try {
            val pm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = pm.getMediaProjection(resultCode, resultData).apply {
                registerCallback(projectionCallback, null)
            }
            mediaProjection = mp
            val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 5)
            imageReader = reader
            workThread = HandlerThread("Jpeg-Stream").apply { start() }
            workHandler = Handler(workThread!!.looper)

            reader.setOnImageAvailableListener({ r ->
                rawCallbacks++
                val nowR = System.currentTimeMillis()
                if (nowR - rawLastTime >= 1000) {
                    FileLog.i(TAG, "raw callback rate: $rawCallbacks/s (ImageReader produces frames)")
                    rawCallbacks = 0
                    rawLastTime = nowR
                }
                var img: Image? = null
                try {
                    img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                    var stale: Image? = null
                    while (true) {
                        val next = r.acquireLatestImage() ?: break
                        stale?.close()
                        stale = next
                        img?.close()
                        img = next
                    }
                    stale?.close()
                    processImage(img)
                } catch (e: Exception) {
                    FileLog.w(TAG, "Image processing error: ${e.message}")
                } finally {
                    img?.close()
                }
            }, workHandler)

            val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
            virtualDisplay = mp.createVirtualDisplay(
                "TeslaCast-Jpeg",
                w, h, getDensityDpi(context),
                flags, reader.surface, null, workHandler
            )
            isStreaming.set(true)
            fpsLastTime = System.currentTimeMillis()
            rawLastTime = fpsLastTime
            fpsCounter = 0
            rawCallbacks = 0
            currentFps = 0
            FileLog.i(TAG, "JPEG stream started successfully ${w}x${h}")
            return true
        } catch (e: Exception) {
            FileLog.e(TAG, "Failed to start JPEG stream", e)
            stopInternal()
            listeners.forEach { it.onStreamError("启动失败: ${e.message}") }
            return false
        }
    }

    private fun processImage(img: Image) {
        val planes = img.planes
        if (planes.isEmpty()) return
        val buffer = planes[0].buffer
        val pixelStride = planes[0].pixelStride
        val rowStride = planes[0].rowStride
        val w = img.width
        val h = img.height
        if (w <= 0 || h <= 0) return

        if (!formatLogged) {
            FileLog.i(TAG, "Format: pixelStride=$pixelStride rowStride=$rowStride expectedRowStride=${w * 4} w=$w h=$h")
            formatLogged = true
        }

        val now = System.currentTimeMillis()
        val frameIntervalMs = 1000L / config.fps
        val lastT = lastFrameTime.get()
        if (lastT > 0 && now - lastT < frameIntervalMs) {
            return
        }
        lastFrameTime.set(now)

        try {
            val bitmap: Bitmap
            if (pixelStride == 4 && rowStride == w * 4) {
                var bm = reusableBitmap
                if (bm == null || bm.width != w || bm.height != h || bm.isRecycled) {
                    bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    reusableBitmap = bm
                }
                buffer.rewind()
                bm.copyPixelsFromBuffer(buffer)
                bitmap = bm
            } else {
                val rowPixels = rowStride / pixelStride
                var fullBm = reusableBitmap
                if (fullBm == null || fullBm.width != rowPixels || fullBm.height != h || fullBm.isRecycled) {
                    fullBm = Bitmap.createBitmap(rowPixels, h, Bitmap.Config.ARGB_8888)
                    reusableBitmap = fullBm
                    cropBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    cropCanvas = Canvas(cropBitmap!!)
                    srcRect = Rect(0, 0, w, h)
                    dstRect = Rect(0, 0, w, h)
                    FileLog.i(TAG, "Allocated padded bitmap: fullWidth=$rowPixels h=$h crop to ${w}x${h}")
                }
                buffer.rewind()
                fullBm.copyPixelsFromBuffer(buffer)
                cropCanvas!!.drawBitmap(fullBm, srcRect!!, dstRect!!, null)
                bitmap = cropBitmap!!
            }

            val baos = jpegBuffer!!
            baos.reset()
            val t0 = System.currentTimeMillis()
            bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos)
            val encMs = System.currentTimeMillis() - t0
            val jpeg = baos.toByteArray()
            val seq = frameSeq.incrementAndGet()
            lastFrameBytes.set(jpeg.size.toLong())

            fpsCounter++
            val now2 = System.currentTimeMillis()
            if (now2 - fpsLastTime >= 1000) {
                currentFps = fpsCounter
                fpsCounter = 0
                fpsLastTime = now2
                FileLog.i(TAG, "JPEG stats: fps=$currentFps frameSize=${jpeg.size / 1024}KB enc=${encMs}ms listeners=${listeners.size}")
            }

            dispatchFrame(jpeg, seq)
        } catch (e: Exception) {
            FileLog.w(TAG, "Frame encoding error: ${e.message}")
        }
    }

    private fun dispatchFrame(jpeg: ByteArray, seq: Long) {
        if (listeners.isEmpty()) return
        for (l in listeners) {
            try {
                l.onJpegFrame(jpeg, seq)
            } catch (e: Exception) {
                FileLog.w(TAG, "Listener dispatch error: ${e.message}")
            }
        }
    }

    fun addListener(l: FrameListener) { listeners.addIfAbsent(l) }
    fun removeListener(l: FrameListener) { listeners.remove(l) }
    val listenerCount: Int get() = listeners.size
    val fps: Int get() = currentFps
    val isActive: Boolean get() = isStreaming.get()

    fun getLastFrameSize(): Long = lastFrameBytes.get()

    private fun resolveConfig(context: Context, raw: CastConfig): CastConfig {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(metrics)
        val realW = metrics.widthPixels
        val realH = metrics.heightPixels
        val devFps = wm.defaultDisplay.refreshRate.toInt().coerceAtLeast(30).coerceAtMost(60)
        val fps = if (raw.fps > 0) raw.fps.coerceAtMost(30) else min(devFps, 30)
        var w = if (raw.width > 0) raw.width else realW
        var h = if (raw.height > 0) raw.height else realH
        val scale = if (w > 1280 || h > 720) {
            val s = min(1280f / w, 720f / h)
            s
        } else 1f
        w = (w * scale).toInt() and 0xFFFE
        h = (h * scale).toInt() and 0xFFFE
        val jq = if (raw.jpegQuality > 0) raw.jpegQuality else 50
        FileLog.i(TAG, "resolveConfig(jpeg): $realW x$realH -> ${w}x${h} @${fps}fps q=$jq scale=$scale")
        return raw.copy(width = w, height = h, fps = fps, jpegQuality = jq)
    }

    private fun getDensityDpi(context: Context): Int {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(metrics)
        return metrics.densityDpi
    }

    fun stop() {
        FileLog.i(TAG, "stop() called externally")
        listeners.clear()
        stopInternal()
    }

    private fun stopInternal() {
        isStreaming.set(false)
        try { virtualDisplay?.release() } catch (e: Exception) { FileLog.w(TAG, "vd release: ${e.message}") }
        virtualDisplay = null
        try { imageReader?.close() } catch (e: Exception) { FileLog.w(TAG, "ir close: ${e.message}") }
        imageReader = null
        try {
            mediaProjection?.stop()
            mediaProjection?.unregisterCallback(projectionCallback)
        } catch (e: Exception) { FileLog.w(TAG, "mp stop: ${e.message}") }
        mediaProjection = null
        try { workThread?.quitSafely() } catch (e: Exception) {}
        workThread = null
        workHandler = null
        reusableBitmap?.recycle()
        reusableBitmap = null
        cropBitmap?.recycle()
        cropBitmap = null
        cropCanvas = null
        jpegBuffer = null
        srcRect = null
        dstRect = null
        FileLog.i(TAG, "JPEG stream stopped")
    }
}
