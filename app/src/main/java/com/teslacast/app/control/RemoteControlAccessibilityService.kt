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
    private var downTime = 0L

    private val dragThreshold = 12f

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
            isDragging.set(false)
            downPoint.set(x, y)
            downTime = System.currentTimeMillis()
        }
    }

    fun dispatchTouchMove(x: Float, y: Float) {
        mainHandler.post {
            val dx = x - downPoint.x
            val dy = y - downPoint.y
            val dist = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (dist > dragThreshold) isDragging.set(true)
        }
    }

    fun dispatchTouchUp(x: Float, y: Float) {
        mainHandler.post {
            if (isDragging.get()) {
                isDragging.set(false)
                val dur = (System.currentTimeMillis() - downTime).coerceIn(100L, 1200L)
                FileLog.i(TAG, "drag -> swipe (${downPoint.x},${downPoint.y})->($x,$y) dur=$dur")
                performSwipe(downPoint.x, downPoint.y, x, y, dur)
            } else {
                performClickAt(x, y)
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

    private fun cancelCurrentGesture() {
        isDragging.set(false)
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
