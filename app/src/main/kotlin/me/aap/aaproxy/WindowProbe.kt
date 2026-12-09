package me.aap.aaproxy

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import kotlin.math.abs

/**
 * Opt-in accessibility service (Settings -> Accessibility): reports which app is foreground on the car display,
 * so the nav HUD can be limited to chosen apps (e.g. show only over Fermata companion) without the AA stream.
 * The car display is told apart by matching its window size to the car's video size; read-only, never acts on the UI.
 */
class WindowProbe : AccessibilityService() {
    override fun onServiceConnected() {
        connected = true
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
        val tw = Overlay.viewWidth
        val th = Overlay.viewHeight
        var bestPkg: String? = null
        var bestScore = -1
        val r = Rect()
        for (i in 0 until all.size()) {
            val displayId = all.keyAt(i)
            if (displayId == 0) continue // the phone's own screen
            for (w in all.valueAt(i)) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val pkg = w.root?.packageName?.toString() ?: continue
                w.getBoundsInScreen(r)
                val sizeMatch = tw > 0 && th > 0 && abs(r.width() - tw) <= 4 && abs(r.height() - th) <= 4
                // Prefer the car-sized window, then the active/focused one
                val score = (if (sizeMatch) 100 else 0) + (if (w.isActive) 10 else 0) + (if (w.isFocused) 5 else 0)
                if (score > bestScore) {
                    bestScore = score
                    bestPkg = pkg
                }
            }
        }
        val pkg = bestPkg ?: return
        if (pkg != Overlay.carApp) {
            Overlay.carApp = pkg
            Log.i(TAG, "WindowProbe: car foreground=$pkg")
            Overlay.app?.let { app ->
                val prefs = Prefs(app)
                if (pkg !in prefs.navHudSeenApps) {
                    prefs.navHudSeenApps = prefs.navHudSeenApps + pkg
                }
            }
            NavHud.refresh()
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        connected = false
        Overlay.carApp = null
        Log.i(TAG, "WindowProbe disconnected")
        return super.onUnbind(intent)
    }

    companion object {
        // Whether the service is enabled and running: the HUD gate falls open (ignores the app filter) when it is not
        @Volatile
        var connected = false
            private set

        /** Whether the user has enabled this accessibility service in system settings. */
        fun isEnabled(ctx: android.content.Context): Boolean {
            val flat =
                android.provider.Settings.Secure.getString(
                    ctx.contentResolver,
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                ) ?: return false
            return flat.split(':').any { it.substringBefore('/') == ctx.packageName }
        }
    }
}
