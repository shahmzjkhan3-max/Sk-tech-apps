package pk.sktech.ytdl

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Lets SK Remote control THIS phone when another phone is driving it (host mode).
 * The user turns it on once in Settings → Accessibility → SK Downloader. It only acts while a
 * remote session is connected (RemoteHost sends the commands); it never reads the screen's text
 * or sends anything out by itself.
 *
 * Android blocks all of this on the lock screen, so the phone must be unlocked to be controlled.
 */
class RemoteInputService : AccessibilityService() {

    override fun onServiceConnected() { instance = this }
    override fun onInterrupt() {}
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onUnbind(intent: android.content.Intent?): Boolean { instance = null; return super.onUnbind(intent) }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    // real screen size in pixels (gestures use real pixels, viewer sends 0..1)
    private fun screenSize(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    private fun px(fx: Double, fy: Double): Pair<Float, Float> {
        val (w, h) = screenSize()
        return (fx.coerceIn(0.0, 1.0) * w).toFloat() to (fy.coerceIn(0.0, 1.0) * h).toFloat()
    }

    fun tap(fx: Double, fy: Double, doubleTap: Boolean = false) {
        val (x, y) = px(fx, fy)
        val path = Path().apply { moveTo(x, y) }
        val b = GestureDescription.Builder()
        b.addStroke(GestureDescription.StrokeDescription(path, 0, 50))
        if (doubleTap) b.addStroke(GestureDescription.StrokeDescription(Path().apply { moveTo(x, y) }, 120, 50))
        dispatchGesture(b.build(), null, null)
    }

    fun longPress(fx: Double, fy: Double) {
        val (x, y) = px(fx, fy)
        val path = Path().apply { moveTo(x, y) }
        dispatchGesture(GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 600)).build(), null, null)
    }

    /** A finger moving across the screen (scroll, swipe, drag a slider). */
    fun swipe(fx1: Double, fy1: Double, fx2: Double, fy2: Double, ms: Long = 120) {
        val (x1, y1) = px(fx1, fy1)
        val (x2, y2) = px(fx2, fy2)
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        dispatchGesture(GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, ms.coerceIn(20, 2000))).build(), null, null)
    }

    fun back() = performGlobalAction(GLOBAL_ACTION_BACK)
    fun home() = performGlobalAction(GLOBAL_ACTION_HOME)
    fun recents() = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun notifications() = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    /** Type into whatever text box has focus on this phone. */
    fun typeText(s: String) {
        val node = findFocusedEditable() ?: return
        val existing = node.text?.toString() ?: ""
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, existing + s)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        node.recycle()
    }

    fun backspace() {
        val node = findFocusedEditable() ?: return
        val t = node.text?.toString() ?: ""
        if (t.isNotEmpty()) {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t.dropLast(1))
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }
        node.recycle()
    }

    private fun findFocusedEditable(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        return when {
            focused != null && focused.isEditable -> focused
            focused != null -> { focused.recycle(); null }
            else -> null
        }
    }

    companion object {
        @Volatile var instance: RemoteInputService? = null
        fun available() = instance != null
    }
}
