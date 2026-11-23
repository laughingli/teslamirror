package com.teslacast.app.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PointF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.content.Intent
import com.teslacast.app.util.FileLog
import java.util.concurrent.atomic.AtomicBoolean

class RemoteControlAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "RCAS"
        @Volatile
        var instance: RemoteControlAccessibilityService? = null
            private set

        fun isServiceEnabled(): Boolean = instance != null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isDragging = AtomicBoolean(false)
    private val downPoint = PointF()
    private val lastPoint = PointF()
    private var downTime = 0L
    private var currentStroke: GestureDescription.StrokeDescription? = null
    private var currentGesture: GestureDescription? = null
    private var pendingDown = false

    private val clickTimeout = 120L
    private val dragThreshold = 10f

    private val executeClickRunnable = Runnable {
        if (!pendingDown) return@Runnable
        pendingDown = false
        performClickAt(downPoint.x, downPoint.y)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        FileLog.i(TAG, "onServiceConnected: AccessibilityService ready")
        Log.i(TAG, "onServiceConnected")
        notifyWebServer(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        FileLog.w(TAG, "onInterrupt")
        cancelCurrentGesture()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        cancelCurrentGesture()
        instance = null
        FileLog.i(TAG, "onDestroy")
        notifyWebServer(false)
        super.onDestroy()
    }

    private fun notifyWebServer(connected: Boolean) {
        try {
            val serverInstance = com.teslacast.app.server.WebServerService.instance
            if (serverInstance != null) {
                serverInstance.onRemoteControlServiceChanged(connected)
            }
        } catch (e: Exception) {
            FileLog.w(TAG, "notifyWebServer error: ${e.message}")
        }
    }

    fun dispatchTouchDown(x: Float, y: Float) {
        mainHandler.post {
            cancelCurrentGesture()
            pendingDown = true
            isDragging.set(false)
            downPoint.set(x, y)
            lastPoint.set(x, y)
            downTime = System.currentTimeMillis()
            mainHandler.postDelayed(executeClickRunnable, clickTimeout)
        }
    }

    fun dispatchTouchMove(x: Float, y: Float) {
        mainHandler.post {
            val dx = x - downPoint.x
            val dy = y - downPoint.y
            val dist = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()

            if (pendingDown && dist > dragThreshold) {
                mainHandler.removeCallbacks(executeClickRunnable)
                pendingDown = false
                isDragging.set(true)
                startDrag(downPoint.x, downPoint.y)
            }

            if (isDragging.get()) {
                lastPoint.set(x, y)
                continueDrag(x, y)
            }
        }
    }

    fun dispatchTouchUp(x: Float, y: Float) {
        mainHandler.post {
            mainHandler.removeCallbacks(executeClickRunnable)

            if (pendingDown) {
                pendingDown = false
                performClickAt(x, y)
                return@post
            }

            if (isDragging.get()) {
                isDragging.set(false)
                endDrag(x, y)
            }
        }
    }

    private fun performClickAt(x: Float, y: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            FileLog.w(TAG, "performClickAt: SDK < N, cannot dispatchGesture")
            return
        }
        try {
            val x2 = x + 1f
            val y2 = y
            val path = Path().apply {
                moveTo(x, y)
                lineTo(x2, y2)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 100L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    FileLog.i(TAG, "click at ($x,$y) completed OK")
                }
                override fun onCancelled(g: GestureDescription?) {
                    FileLog.w(TAG, "click at ($x,$y) CANCELLED by system")
                }
            }, null)
            FileLog.i(TAG, "performClickAt ($x,$y) dispatchGesture returned $dispatched")
        } catch (e: Exception) {
            FileLog.e(TAG, "performClickAt error: ${e.message}", e)
        }
    }

    private fun startDrag(x: Float, y: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            FileLog.w(TAG, "startDrag: SDK < N")
            return
        }
        try {
            val path = Path().apply {
                moveTo(x, y)
                lineTo(x + 1f, y)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 50L, true)
            currentStroke = stroke
            currentGesture = GestureDescription.Builder().addStroke(stroke).build()
            val ok = dispatchGesture(currentGesture!!, null, null)
            FileLog.i(TAG, "startDrag at ($x,$y) dispatch=$ok")
        } catch (e: Exception) {
            FileLog.e(TAG, "startDrag error: ${e.message}", e)
        }
    }

    private fun continueDrag(x: Float, y: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val stroke = currentStroke ?: return
        try {
            val path = Path().apply {
                moveTo(x, y)
                lineTo(x + 1f, y)
            }
            val newStroke = stroke.continueStroke(path, 0L, 50L, true)
            currentStroke = newStroke
        } catch (e: Exception) {
            FileLog.e(TAG, "continueDrag error: ${e.message}", e)
        }
    }

    private fun endDrag(x: Float, y: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    val path = Path().apply {
                        moveTo(downPoint.x, downPoint.y)
                        lineTo(x, y)
                    }
                    val duration = (System.currentTimeMillis() - downTime).coerceAtLeast(50L).coerceAtMost(2000L)
                    val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
                    val gesture = GestureDescription.Builder().addStroke(stroke).build()
                    dispatchGesture(gesture, null, null)
                } catch (e: Exception) {
                    FileLog.e(TAG, "endDrag(fallback) error: ${e.message}", e)
                }
            }
            currentStroke = null
            currentGesture = null
            return
        }
        val stroke = currentStroke
        if (stroke == null) {
            FileLog.w(TAG, "endDrag: no currentStroke")
            currentGesture = null
            return
        }
        try {
            val path = Path().apply {
                moveTo(x, y)
                lineTo(x + 1f, y)
            }
            stroke.continueStroke(path, 0L, 30L, false)
            FileLog.i(TAG, "endDrag at ($x,$y)")
        } catch (e: Exception) {
            FileLog.e(TAG, "endDrag error: ${e.message}", e)
        }
        currentStroke = null
        currentGesture = null
    }

    private fun cancelCurrentGesture() {
        mainHandler.removeCallbacks(executeClickRunnable)
        pendingDown = false
        isDragging.set(false)
        currentStroke = null
        currentGesture = null
    }

    fun performClick(x: Float, y: Float) {
        mainHandler.post { performClickAt(x, y) }
    }

    fun performSwipe(startX: Float, startY: Float, endX: Float, endY: Float, duration: Long = 200) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        mainHandler.post {
            cancelCurrentGesture()
            try {
                val path = Path().apply {
                    moveTo(startX, startY)
                    lineTo(endX, endY)
                }
                val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                val ok = dispatchGesture(gesture, null, null)
                FileLog.i(TAG, "performSwipe ($startX,$startY)->($endX,$endY) dur=$duration dispatch=$ok")
            } catch (e: Exception) {
                FileLog.e(TAG, "performSwipe error: ${e.message}", e)
            }
        }
    }

    fun performBack() {
        mainHandler.post {
            cancelCurrentGesture()
            val ok = performGlobalAction(GLOBAL_ACTION_BACK)
            FileLog.i(TAG, "performBack result=$ok")
        }
    }

    fun performHome() {
        mainHandler.post {
            cancelCurrentGesture()
            val ok = performGlobalAction(GLOBAL_ACTION_HOME)
            FileLog.i(TAG, "performHome result=$ok")
        }
    }

    fun performRecents() {
        mainHandler.post {
            cancelCurrentGesture()
            val ok = performGlobalAction(GLOBAL_ACTION_RECENTS)
            FileLog.i(TAG, "performRecents result=$ok")
        }
    }
}
