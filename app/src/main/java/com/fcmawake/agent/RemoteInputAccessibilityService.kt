package com.fcmawake.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent

class RemoteInputAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        private var instance: RemoteInputAccessibilityService? = null

        fun getInstance(): RemoteInputAccessibilityService? = instance
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    fun handleTap(xRatio: Float, yRatio: Float) {
        val metrics = resources.displayMetrics
        val x = (xRatio.coerceIn(0f, 1f) * metrics.widthPixels).coerceIn(1f, (metrics.widthPixels - 2).toFloat())
        val y = (yRatio.coerceIn(0f, 1f) * metrics.heightPixels).coerceIn(1f, (metrics.heightPixels - 2).toFloat())

        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun handleSwipe(sx: Float, sy: Float, ex: Float, ey: Float, durationMs: Long) {
        val metrics = resources.displayMetrics
        val maxX = (metrics.widthPixels - 2).coerceAtLeast(2).toFloat()
        val maxY = (metrics.heightPixels - 2).coerceAtLeast(2).toFloat()

        val startX = (sx.coerceIn(0f, 1f) * metrics.widthPixels).coerceIn(1f, maxX)
        val startY = (sy.coerceIn(0f, 1f) * metrics.heightPixels).coerceIn(1f, maxY)
        val endX = (ex.coerceIn(0f, 1f) * metrics.widthPixels).coerceIn(1f, maxX)
        val endY = (ey.coerceIn(0f, 1f) * metrics.heightPixels).coerceIn(1f, maxY)

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(80L, 1200L))
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun triggerAction(actionName: String) {
        when (actionName) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        }
    }
}
