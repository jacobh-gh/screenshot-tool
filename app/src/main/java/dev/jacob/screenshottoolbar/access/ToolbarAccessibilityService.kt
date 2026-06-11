package dev.jacob.screenshottoolbar.access

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent

class ToolbarAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "ToolbarAccessibility"

        @Volatile
        var instance: ToolbarAccessibilityService? = null
            private set

        val isEnabled: Boolean get() = instance != null
    }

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
        // Chrome dismissal arrives in Task 2; scaffold does nothing.
    }
}
