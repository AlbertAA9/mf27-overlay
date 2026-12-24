package com.madfut27.hilo.overlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import com.madfut27.hilo.util.SessionLogger

/**
 * Minimal gesture-only AccessibilityService used exclusively when the user
 * explicitly enables the optional "Auto-tap Higher / Lower" toggle.
 * Does NOT read window content, capture keystrokes, or act in the background
 * without OverlayService verifying the live MADFUT 27 buttons via OCR.
 */
class AutoTapService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AutoTapService? = null
            private set

        val isEnabled: Boolean get() = instance != null

        fun tap(x: Float, y: Float, onResult: ((Boolean) -> Unit)? = null): Boolean {
            val svc = instance ?: return false
            if (x <= 0f || y <= 0f) return false

            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 55L)
            val gesture = GestureDescription.Builder()
                .addStroke(stroke)
                .build()

            val callback = object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    SessionLogger.log("AutoTap COMPLETED at ($x, $y)")
                    onResult?.invoke(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    SessionLogger.warn("AutoTap CANCELLED at ($x, $y)")
                    onResult?.invoke(false)
                }
            }

            val ok = svc.dispatchGesture(gesture, callback, null)
            SessionLogger.log("AutoTap dispatch ($x, $y) -> $ok")
            return ok
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally unused (no window content monitoring)
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }
}
