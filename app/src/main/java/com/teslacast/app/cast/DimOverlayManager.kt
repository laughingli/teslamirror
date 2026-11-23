package com.teslacast.app.cast

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.teslacast.app.util.CastPrefs
import com.teslacast.app.util.FileLog

class DimOverlayManager(private val context: Context) {

    companion object {
        private const val TAG = "DimOverlay"
        private const val MIN_BRIGHTNESS = 1
        private const val FOLLOW_SYSTEM_FALLBACK_MS = 30_000L
    }

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var touchWatcher: View? = null
    private var isDimmed = false
    private var isActive = false
    private var canControlBrightness = false

    private var savedBrightness = -1
    private var savedBrightnessMode = -1

    private val dimRunnable = Runnable { dimScreen() }

    fun start() {
        if (isActive) return
        isActive = true
        isDimmed = false
        canControlBrightness = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.System.canWrite(context)
        } else {
            true
        }
        Log.i(TAG, "start: canControlBrightness=$canControlBrightness")
        FileLog.i(TAG, "Dim monitor started (timeout=${effectiveTimeoutMs()}ms, canControlBrightness=$canControlBrightness)")
        addTouchWatcher()
        if (canControlBrightness) {
            scheduleDim()
        } else {
            FileLog.w(TAG, "WRITE_SETTINGS not granted; keep-screen-on only, no dimming")
        }
    }

    fun stop() {
        if (!isActive) return
        isActive = false
        mainHandler.removeCallbacks(dimRunnable)
        if (isDimmed) restoreBrightness()
        removeTouchWatcher()
        Log.i(TAG, "stop: monitor stopped")
        FileLog.i(TAG, "Dim monitor stopped")
    }

    fun onUserInteraction() {
        if (!isActive) return
        Log.d(TAG, "onUserInteraction: isDimmed=$isDimmed canControl=$canControlBrightness")
        FileLog.i(TAG, "onUserInteraction (isDimmed=$isDimmed)")
        if (isDimmed) {
            restoreBrightness()
        }
        if (canControlBrightness) {
            scheduleDim()
        }
    }

    private fun scheduleDim() {
        mainHandler.removeCallbacks(dimRunnable)
        mainHandler.postDelayed(dimRunnable, effectiveTimeoutMs())
    }

    private fun effectiveTimeoutMs(): Long {
        val timeout = if (CastPrefs.isDimFollowSystem(context)) {
            try {
                Settings.System.getInt(
                    context.contentResolver,
                    Settings.System.SCREEN_OFF_TIMEOUT
                ).toLong()
            } catch (_: Exception) {
                FOLLOW_SYSTEM_FALLBACK_MS
            }
        } else {
            CastPrefs.getDimTimeoutMs(context)
        }
        return timeout.coerceIn(CastPrefs.DIM_TIMEOUT_MIN_MS, CastPrefs.DIM_TIMEOUT_MAX_MS)
    }

    private fun addTouchWatcher() {
        try {
            removeTouchWatcher()
            val view = View(context)
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
            val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            val params = WindowManager.LayoutParams(1, 1, type, flags, PixelFormat.TRANSLUCENT)
            params.gravity = Gravity.TOP or Gravity.START
            params.x = 0
            params.y = 0
            view.setOnTouchListener { _, event ->
                Log.d(TAG, "Touch event: action=${event.action} x=${event.x.toInt()} y=${event.y.toInt()}")
                FileLog.i(TAG, "Touch event: action=${event.action}")
                val action = event.action
                if (action == MotionEvent.ACTION_DOWN ||
                    action == MotionEvent.ACTION_OUTSIDE ||
                    action == MotionEvent.ACTION_UP ||
                    action == MotionEvent.ACTION_MOVE) {
                    onUserInteraction()
                }
                false
            }
            wm.addView(view, params)
            touchWatcher = view
            Log.i(TAG, "Touch watcher added (1x1, FLAG_WATCH_OUTSIDE_TOUCH)")
            FileLog.i(TAG, "Touch watcher added (1x1, FLAG_WATCH_OUTSIDE_TOUCH)")
        } catch (e: Exception) {
            Log.e(TAG, "addTouchWatcher failed", e)
            FileLog.w(TAG, "addTouchWatcher failed: ${e.message}")
        }
    }

    private fun removeTouchWatcher() {
        try {
            touchWatcher?.let { wm.removeViewImmediate(it) }
            Log.i(TAG, "Touch watcher removed")
        } catch (e: Exception) {
            Log.w(TAG, "removeTouchWatcher: ${e.message}")
        }
        touchWatcher = null
    }

    private fun dimScreen() {
        if (!isActive || isDimmed || !canControlBrightness) return
        try {
            val resolver = context.contentResolver

            savedBrightnessMode = try {
                Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
            } catch (_: Exception) {
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            }

            savedBrightness = try {
                Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS)
            } catch (_: Exception) {
                128
            }

            if (savedBrightness <= MIN_BRIGHTNESS) {
                Log.i(TAG, "Brightness already at minimum ($savedBrightness), rescheduling")
                FileLog.i(TAG, "Brightness already at minimum ($savedBrightness), rescheduling")
                scheduleDim()
                return
            }

            try {
                Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            } catch (_: Exception) {}

            try {
                Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, MIN_BRIGHTNESS)
            } catch (e: Exception) {
                Log.e(TAG, "set SCREEN_BRIGHTNESS failed", e)
                FileLog.w(TAG, "set SCREEN_BRIGHTNESS failed: ${e.message}")
                return
            }

            isDimmed = true
            Log.i(TAG, "Screen dimmed: savedBrightness=$savedBrightness mode=$savedBrightnessMode")
            FileLog.i(TAG, "Screen dimmed: savedBrightness=$savedBrightness mode=$savedBrightnessMode")
        } catch (e: Exception) {
            Log.e(TAG, "dimScreen failed", e)
            FileLog.w(TAG, "dimScreen failed: ${e.message}")
        }
    }

    private fun restoreBrightness() {
        if (!isDimmed) return
        try {
            val resolver = context.contentResolver

            if (savedBrightness in 0..255) {
                try {
                    Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, savedBrightness)
                } catch (e: Exception) {
                    Log.e(TAG, "restore SCREEN_BRIGHTNESS failed", e)
                    FileLog.w(TAG, "restore SCREEN_BRIGHTNESS failed: ${e.message}")
                }
            }

            if (savedBrightnessMode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) {
                try {
                    Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
                } catch (_: Exception) {}
            }

            Log.i(TAG, "Screen brightness restored to $savedBrightness (mode=$savedBrightnessMode)")
            FileLog.i(TAG, "Screen brightness restored to $savedBrightness (mode=$savedBrightnessMode)")
        } catch (e: Exception) {
            Log.e(TAG, "restoreBrightness failed", e)
            FileLog.w(TAG, "restoreBrightness failed: ${e.message}")
        }
        isDimmed = false
    }
}
