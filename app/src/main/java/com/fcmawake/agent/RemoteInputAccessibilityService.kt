package com.fcmawake.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

class RemoteInputAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var mistouchGuardView: View? = null
    private var mistouchLocked: Boolean = false

    companion object {
        @Volatile
        private var instance: RemoteInputAccessibilityService? = null

        fun getInstance(): RemoteInputAccessibilityService? = instance
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        setMistouchGuard(false)
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun isMistouchGuardEnabled(): Boolean = mistouchLocked

    fun setMistouchGuard(enabled: Boolean) {
        mainHandler.post {
            if (enabled) attachMistouchOverlay() else removeMistouchOverlay()
        }
    }

    private fun attachMistouchOverlay() {
        if (mistouchGuardView != null) {
            mistouchLocked = true
            return
        }
        val wm = windowManager ?: (getSystemService(Context.WINDOW_SERVICE) as? WindowManager) ?: return
        windowManager = wm
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }
            val guard = View(this).apply {
                setBackgroundColor(Color.argb(2, 0, 0, 0))
                isClickable = true
                isFocusable = false
                setOnTouchListener { _, _ -> true }
            }
            wm.addView(guard, params)
            mistouchGuardView = guard
            mistouchLocked = true
        } catch (_: Exception) {
            mistouchLocked = false
        }
    }

    private fun removeMistouchOverlay() {
        try {
            mistouchGuardView?.let { windowManager?.removeView(it) }
        } catch (_: Exception) {}
        mistouchGuardView = null
        mistouchLocked = false
    }

    fun handleTap(xRatio: Float, yRatio: Float) {
        val metrics = resources.displayMetrics
        val x = (xRatio.coerceIn(0f, 1f) * metrics.widthPixels).coerceIn(1f, (metrics.widthPixels - 1).toFloat())
        val y = (yRatio.coerceIn(0f, 1f) * metrics.heightPixels).coerceIn(1f, (metrics.heightPixels - 1).toFloat())
        val path = Path().apply { moveTo(x, y) }
        dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, 65L)).build(), null, null)
    }

    fun handleLongPress(xRatio: Float, yRatio: Float, durationMs: Long = 650L) {
        val metrics = resources.displayMetrics
        val x = (xRatio.coerceIn(0f, 1f) * metrics.widthPixels).coerceIn(1f, (metrics.widthPixels - 1).toFloat())
        val y = (yRatio.coerceIn(0f, 1f) * metrics.heightPixels).coerceIn(1f, (metrics.heightPixels - 1).toFloat())
        val path = Path().apply { moveTo(x, y) }
        dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(450L, 2500L))).build(), null, null)
    }

    fun handleSwipe(sxRatio: Float, syRatio: Float, exRatio: Float, eyRatio: Float, durationMs: Long = 220L) {
        val metrics = resources.displayMetrics
        val sx = (sxRatio.coerceIn(0f, 1f) * metrics.widthPixels).coerceIn(1f, (metrics.widthPixels - 1).toFloat())
        val sy = (syRatio.coerceIn(0f, 1f) * metrics.heightPixels).coerceIn(1f, (metrics.heightPixels - 1).toFloat())
        val ex = (exRatio.coerceIn(0f, 1f) * metrics.widthPixels).coerceIn(1f, (metrics.widthPixels - 1).toFloat())
        val ey = (eyRatio.coerceIn(0f, 1f) * metrics.heightPixels).coerceIn(1f, (metrics.heightPixels - 1).toFloat())
        val path = Path().apply { moveTo(sx, sy); lineTo(ex, ey) }
        dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(80L, 1200L))).build(), null, null)
    }

    private fun wakeScreenBriefly() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "RedStack:RemoteWake"
            )
            wl.acquire(2500L)
        } catch (_: Exception) {}
    }

    private fun adjustVolume(direction: Int) {
        try {
            val audio = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        } catch (_: Exception) {}
    }

    fun triggerAction(name: String) {
        when (name.lowercase()) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents", "tabs" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "power_dialog", "power" -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
            "wake_screen", "screen_on" -> wakeScreenBriefly()
            "lock_screen", "lock" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                } else {
                    performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
                }
            }
            "vol_up" -> adjustVolume(AudioManager.ADJUST_RAISE)
            "vol_down" -> adjustVolume(AudioManager.ADJUST_LOWER)
            "mistouch_on" -> setMistouchGuard(true)
            "mistouch_off" -> setMistouchGuard(false)
        }
    }
}
