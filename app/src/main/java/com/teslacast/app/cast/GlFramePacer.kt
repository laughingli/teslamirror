package com.teslacast.app.cast

import android.graphics.SurfaceTexture
import android.opengl.*
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.teslacast.app.util.FileLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class EglCore {
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null

    fun init() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay !== EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, numConfigs, 0)) { "eglChooseConfig failed" }
        eglConfig = configs[0]
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        check(eglContext !== EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
    }

    fun createWindowSurface(surface: Surface): EGLSurface {
        val surf = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
        check(surf !== EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        return surf
    }

    fun makeCurrent(surface: EGLSurface) {
        check(EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)) {
            "eglMakeCurrent failed err=0x${Integer.toHexString(EGL14.eglGetError())}"
        }
    }

    fun setPresentationTime(surface: EGLSurface, nsecs: Long) {
        EGLExt.eglPresentationTimeANDROID(eglDisplay, surface, nsecs)
    }

    fun swapBuffers(surface: EGLSurface): Boolean = EGL14.eglSwapBuffers(eglDisplay, surface)

    fun releaseSurface(surface: EGLSurface) {
        EGL14.eglDestroySurface(eglDisplay, surface)
    }

    fun release() {
        if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglConfig = null
    }
}

internal class Texture2dProgram {
    val textureId: Int
    private var programId = 0
    private var uMVPMatrixLoc = 0
    private var uTexMatrixLoc = 0
    private var aPositionLoc = 0
    private var aTextureCoordLoc = 0

    private val vertexShader = """
        attribute vec4 aPosition;
        attribute vec2 aTextureCoord;
        uniform mat4 uMVPMatrix;
        uniform mat4 uTexMatrix;
        varying vec2 vTextureCoord;
        void main() {
            gl_Position = uMVPMatrix * aPosition;
            vTextureCoord = (uTexMatrix * vec4(aTextureCoord, 0.0, 1.0)).xy;
        }
    """.trimIndent()

    private val fragmentShader = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        varying vec2 vTextureCoord;
        uniform samplerExternalOES sTexture;
        void main() {
            gl_FragColor = texture2D(sTexture, vTextureCoord);
        }
    """.trimIndent()

    init {
        programId = createProgram(vertexShader, fragmentShader)
        aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition")
        aTextureCoordLoc = GLES20.glGetAttribLocation(programId, "aTextureCoord")
        uMVPMatrixLoc = GLES20.glGetUniformLocation(programId, "uMVPMatrix")
        uTexMatrixLoc = GLES20.glGetUniformLocation(programId, "uTexMatrix")
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    fun draw(mvpMatrix: FloatArray, texMatrix: FloatArray, vertexBuf: ByteBuffer, texCoordBuf: ByteBuffer) {
        GLES20.glUseProgram(programId)
        GLES20.glUniformMatrix4fv(uMVPMatrixLoc, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        vertexBuf.position(0)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuf)
        GLES20.glEnableVertexAttribArray(aTextureCoordLoc)
        texCoordBuf.position(0)
        GLES20.glVertexAttribPointer(aTextureCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuf)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTextureCoordLoc)
    }

    fun release() {
        if (programId != 0) {
            GLES20.glDeleteProgram(programId)
            programId = 0
        }
        GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
    }

    private fun createProgram(vs: String, fs: String): Int {
        val vsId = compileShader(GLES20.GL_VERTEX_SHADER, vs)
        val fsId = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
        val prog = GLES20.glCreateProgram().apply {
            GLES20.glAttachShader(this, vsId)
            GLES20.glAttachShader(this, fsId)
            GLES20.glLinkProgram(this)
        }
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        check(linkStatus[0] == GLES20.GL_TRUE) { "glLinkProgram: ${GLES20.glGetProgramInfoLog(prog)}" }
        GLES20.glDeleteShader(vsId)
        GLES20.glDeleteShader(fsId)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val id = GLES20.glCreateShader(type).apply {
            GLES20.glShaderSource(this, src)
            GLES20.glCompileShader(this)
        }
        val status = IntArray(1)
        GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { "glCompileShader $type: ${GLES20.glGetShaderInfoLog(id)}" }
        return id
    }

    companion object {
        private val VERTICES = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        private val TEX_COORDS = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

        fun createVertexBuf(): ByteBuffer = ByteBuffer.allocateDirect(VERTICES.size * 4)
            .order(ByteOrder.nativeOrder()).apply { asFloatBuffer().put(VERTICES) }

        fun createTexCoordBuf(): ByteBuffer = ByteBuffer.allocateDirect(TEX_COORDS.size * 4)
            .order(ByteOrder.nativeOrder()).apply { asFloatBuffer().put(TEX_COORDS) }

        fun createIdentityMatrix(): FloatArray = FloatArray(16).apply { android.opengl.Matrix.setIdentityM(this, 0) }
    }
}

internal class GlFramePacer(
    private val encoderSurface: Surface,
    private val width: Int,
    private val height: Int,
    private val fps: Int
) {
    private val running = AtomicBoolean(false)
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var inputSurface: Surface? = null
    private var inputSurfaceReady = CountDownLatch(1)
    @Volatile private var initError: String? = null

    @Volatile private var frameAvailable = false
    @Volatile private var drawPosted = false

    private var core: EglCore? = null
    private var encSurf: EGLSurface? = null
    private var prog: Texture2dProgram? = null
    private var st: SurfaceTexture? = null
    private var texMatrix: FloatArray? = null
    private var mvp: FloatArray? = null
    private var vb: ByteBuffer? = null
    private var tb: ByteBuffer? = null
    private var frameCount = 0L
    private var haveFirstFrame = false
    private var t0 = 0L
    private var lastNewFrameMs = 0L
    private var lastSwapNs = 0L
    private var idleRedrawCount = 0L
    private var droppedFrames = 0L
    private var lastIdleKfRequestMs = 0L
    private val frameIntervalNs = (1_000_000_000L / fps.coerceIn(15, 60))
    private val idleKfThrottleMs = 3000L
    private val idleThresholdMs = 3000L
    private var drawRunnable: Runnable? = null

    var onIdleTooLong: (() -> Unit)? = null

    val virtualDisplaySurface: Surface
        get() {
            if (!inputSurfaceReady.await(5, TimeUnit.SECONDS) || initError != null) {
                throw IllegalStateException("GL init failed: ${initError ?: "timeout"}")
            }
            return inputSurface!!
        }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        FileLog.i("TC-GLPacer", "start() ${width}x${height} @${fps}fps")

        val t = HandlerThread("GL-Pacer")
        thread = t
        t.start()
        val h = Handler(t.looper)
        handler = h

        val initLatch = CountDownLatch(1)

        h.post {
            try {
                val eglCore = EglCore().also { it.init() }
                core = eglCore
                val es = eglCore.createWindowSurface(encoderSurface)
                encSurf = es
                eglCore.makeCurrent(es)
                GLES20.glViewport(0, 0, width, height)

                val p = Texture2dProgram()
                prog = p
                val surfaceTex = SurfaceTexture(p.textureId).apply { setDefaultBufferSize(width, height) }
                st = surfaceTex
                inputSurface = Surface(surfaceTex)

                texMatrix = FloatArray(16)
                mvp = Texture2dProgram.createIdentityMatrix()
                vb = Texture2dProgram.createVertexBuf()
                tb = Texture2dProgram.createTexCoordBuf()
                frameCount = 0
                haveFirstFrame = false
                t0 = System.currentTimeMillis()

                surfaceTex.setOnFrameAvailableListener({
                    synchronized(this@GlFramePacer) {
                        frameAvailable = true
                    }
                    if (running.get()) {
                        h.post { drawRunnable?.let { dr ->
                            h.removeCallbacks(dr)
                            drawPosted = true
                            h.post(dr)
                        } }
                    }
                }, h)

                drawRunnable = object : Runnable {
                    override fun run() {
                        drawPosted = false
                        if (!running.get()) return
                        try {
                            val now = System.currentTimeMillis()
                            val nowNs = System.nanoTime()
                            val sinceSwap = nowNs - lastSwapNs

                            var shouldDraw = false
                            var gotFrame = false
                            synchronized(this@GlFramePacer) {
                                if (frameAvailable) {
                                    frameAvailable = false
                                    gotFrame = true
                                }
                            }

                            if (gotFrame) {
                                val surfTex = st
                                if (surfTex != null) {
                                    try { surfTex.updateTexImage() } catch (_: Exception) {}
                                    surfTex.getTransformMatrix(texMatrix)
                                    val ptsNs = surfTex.timestamp
                                    val tooSoon = lastSwapNs != 0L && (nowNs - lastSwapNs) < (frameIntervalNs - 1_000_000L)

                                    if (tooSoon) {
                                        droppedFrames++
                                    } else if (lastSwapNs != 0L && ptsNs != 0L && (nowNs - ptsNs) > 500_000_000L) {
                                        droppedFrames++
                                    } else {
                                        if (!haveFirstFrame) {
                                            haveFirstFrame = true
                                            FileLog.i("TC-GLPacer", "first frame received pts=$ptsNs")
                                        }
                                        val idleMs = if (lastNewFrameMs > 0L) now - lastNewFrameMs else 0L
                                        val shouldRequestKf = idleMs > idleThresholdMs &&
                                            (lastIdleKfRequestMs == 0L || now - lastIdleKfRequestMs > idleKfThrottleMs)
                                        if (shouldRequestKf) {
                                            lastIdleKfRequestMs = now
                                            FileLog.i("TC-GLPacer", "resume after idle ${idleMs}ms, requesting keyframe (throttled)")
                                        }
                                        lastNewFrameMs = now
                                        GLES20.glClearColor(0f, 0f, 0f, 1f)
                                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                                        prog?.draw(mvp!!, texMatrix!!, vb!!, tb!!)
                                        core?.setPresentationTime(encSurf!!, if (ptsNs != 0L) ptsNs else now * 1_000_000L)
                                        core?.swapBuffers(encSurf!!)
                                        lastSwapNs = System.nanoTime()
                                        shouldDraw = true
                                        frameCount++
                                        if (shouldRequestKf) {
                                            try { onIdleTooLong?.invoke() } catch (_: Exception) {}
                                        }
                                        if (frameCount == 1L || frameCount % 120L == 0L) {
                                            val elapsed = (System.currentTimeMillis() - t0) / 1000
                                            val actualFps = if (elapsed > 0) frameCount / elapsed else 0
                                            FileLog.i("TC-GLPacer", "GL drew frame #$frameCount elapsed=${elapsed}s actualFps=$actualFps dropped=$droppedFrames pts=$ptsNs")
                                        }
                                    }
                                }
                            } else {
                                if (haveFirstFrame) {
                                    val idleMs = if (lastNewFrameMs > 0L) now - lastNewFrameMs else 0L
                                    val shouldRequestKf = idleMs > idleThresholdMs &&
                                        (lastIdleKfRequestMs == 0L || now - lastIdleKfRequestMs > idleKfThrottleMs)
                                    if (shouldRequestKf) {
                                        lastIdleKfRequestMs = now
                                        FileLog.i("TC-GLPacer", "idle ${idleMs}ms, requesting keyframe (throttled)")
                                        idleRedrawCount++
                                        try { onIdleTooLong?.invoke() } catch (_: Exception) {}
                                    }
                                }
                            }

                            if (!drawPosted && running.get()) {
                                val remaining = if (lastSwapNs != 0L) {
                                    frameIntervalNs - (System.nanoTime() - lastSwapNs)
                                } else 0L
                                val waitMs = when {
                                    remaining > 0L -> (remaining / 1_000_000L).coerceIn(1L, 4L)
                                    gotFrame -> 1L
                                    else -> if (haveFirstFrame) 2L else 1L
                                }
                                drawPosted = true
                                h.postDelayed(this, waitMs)
                            }
                        } catch (e: Throwable) {
                            FileLog.e("TC-GLPacer", "draw error", e as? Exception ?: Exception(e))
                            if (!drawPosted && running.get()) {
                                drawPosted = true
                                h.postDelayed(this, 2)
                            }
                        }
                    }
                }

                inputSurfaceReady.countDown()
                initLatch.countDown()
                FileLog.i("TC-GLPacer", "GL init done, posting draw loop")
                drawPosted = true
                h.postDelayed(drawRunnable!!, 0)
            } catch (e: Throwable) {
                initError = e.message ?: e.toString()
                FileLog.e("TC-GLPacer", "GL init error", e as? Exception ?: Exception(e))
                inputSurfaceReady.countDown()
                if (initLatch.count > 0) initLatch.countDown()
            }
        }

        initLatch.await(3, TimeUnit.SECONDS)
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        FileLog.i("TC-GLPacer", "stop() frames=$frameCount")
        val h = handler
        val dr = drawRunnable
        if (h != null && dr != null) {
            h.removeCallbacks(dr)
            val cleanupLatch = CountDownLatch(1)
            h.post {
                try {
                    val totalFrames = frameCount
                    st?.release()
                    inputSurface?.release()
                    prog?.release()
                    encSurf?.let { core?.releaseSurface(it) }
                    core?.release()
                    FileLog.i("TC-GLPacer", "GL resources released, frames=$totalFrames")
                } catch (e: Throwable) {
                    FileLog.e("TC-GLPacer", "cleanup error", e as? Exception ?: Exception(e))
                }
                cleanupLatch.countDown()
            }
            cleanupLatch.await(2, TimeUnit.SECONDS)
        }
        thread?.quitSafely()
        try { thread?.join(2000) } catch (_: Exception) {}
        thread = null
        handler = null
        drawRunnable = null
        core = null
        encSurf = null
        prog = null
        st = null
        inputSurface = null
        texMatrix = null
        mvp = null
        vb = null
        tb = null
        inputSurfaceReady = CountDownLatch(1)
        initError = null
        frameAvailable = false
        drawPosted = false
        haveFirstFrame = false
        frameCount = 0
        lastNewFrameMs = 0L
        lastSwapNs = 0L
        idleRedrawCount = 0L
        droppedFrames = 0L
        lastIdleKfRequestMs = 0L
        FileLog.i("TC-GLPacer", "stop() done")
    }
}
