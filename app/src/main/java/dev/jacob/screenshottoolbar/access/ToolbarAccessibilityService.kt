package dev.jacob.screenshottoolbar.access

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.jacob.screenshottoolbar.detect.DetectionService

class ToolbarAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "ToolbarAccessibility"
        private const val SYSTEMUI = "com.android.systemui"
        private const val PREVIEW_ID = "$SYSTEMUI:id/screenshot_preview"
        private const val STATIC_ID = "$SYSTEMUI:id/screenshot_static"

        @Volatile
        var instance: ToolbarAccessibilityService? = null
            private set

        val isEnabled: Boolean get() = instance != null
    }

    private val handler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Accessibility service connected")
    }

    override fun onDestroy() {
        instance = null
        Log.i(TAG, "Accessibility service destroyed")
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.packageName != SYSTEMUI) return
        if (!getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getBoolean("hide_system_chrome", false)
        ) return
        // Never hide the system chrome when our own popup isn't running —
        // the user would be left with no screenshot UI at all.
        if (!DetectionService.isRunning) return
        // The preview/chips attach after the first window event; try a few times.
        for (delay in longArrayOf(250, 800, 1600)) {
            handler.postDelayed({ dismissSystemChrome() }, delay)
        }
    }

    private fun dismissSystemChrome() {
        windows.forEach { w ->
            val root = w.root ?: return@forEach
            if (root.packageName != SYSTEMUI) return@forEach
            val isScreenshotUi =
                root.findAccessibilityNodeInfosByViewId(PREVIEW_ID).isNotEmpty() ||
                    root.findAccessibilityNodeInfosByViewId(STATIC_ID).isNotEmpty()
            if (!isScreenshotUi) return@forEach
            if (tryActionDismiss(root)) {
                Log.i(TAG, "System screenshot chrome dismissed (ACTION_DISMISS)")
            } else if (swipePreviewAway(root)) {
                Log.i(TAG, "System screenshot chrome dismissed (swipe gesture)")
            }
        }
    }

    private fun tryActionDismiss(node: AccessibilityNodeInfo): Boolean {
        if (node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_DISMISS } &&
            node.performAction(AccessibilityNodeInfo.ACTION_DISMISS)
        ) return true
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { if (tryActionDismiss(it)) return true }
        }
        return false
    }

    private fun swipePreviewAway(root: AccessibilityNodeInfo): Boolean {
        val preview = root.findAccessibilityNodeInfosByViewId(PREVIEW_ID).firstOrNull()
            ?: return false
        val bounds = Rect().also { preview.getBoundsInScreen(it) }
        if (bounds.isEmpty) return false
        // Fast leftward fling to the left screen edge — AOSP dismisses the
        // screenshot preview (and its action chips) on a horizontal fling.
        // Gesture paths must stay on-screen (>= 0), so clamp the end to x=1.
        val path = Path().apply {
            moveTo(bounds.exactCenterX(), bounds.exactCenterY())
            lineTo(1f, bounds.exactCenterY())
        }
        dispatchGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 40))
                .build(),
            null,
            null,
        )
        return true
    }
}
