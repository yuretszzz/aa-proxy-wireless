package me.aap.aaproxy

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * Experiment (opt-in, enable in Settings -> Accessibility): logs which app is foreground on each display,
 * to find out whether the proxy can see the app on Android Auto's virtual car display without the AA stream.
 * Read-only: it never acts on the UI. Logs under tag [TAG] so Detailed logging captures it into the report.
 */
class WindowProbe : AccessibilityService() {
    // Last reported foreground package per display, to log only on change
    private val top = HashMap<Int, String>()

    override fun onServiceConnected() {
        Log.i(TAG, "WindowProbe connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val all =
            try {
                windowsOnAllDisplays
            } catch (e: Exception) {
                Log.w(TAG, "WindowProbe: windowsOnAllDisplays failed: $e")
                return
            }
        for (i in 0 until all.size()) {
            val displayId = all.keyAt(i)
            val windows = all.valueAt(i)
            // The focused/active window is the foreground app on that display
            val focused =
                windows.firstOrNull { it.isActive || it.isFocused }
                    ?: windows.firstOrNull()
            val pkg = focused?.root?.packageName?.toString() ?: focused?.title?.toString() ?: "?"
            if (top[displayId] != pkg) {
                top[displayId] = pkg
                Log.i(TAG, "WindowProbe: display $displayId foreground=$pkg (windows=${windows.size})")
            }
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        top.clear()
        Log.i(TAG, "WindowProbe disconnected")
        return super.onUnbind(intent)
    }
}
