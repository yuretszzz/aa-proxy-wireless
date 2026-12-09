package me.aap.aaproxy

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import kotlin.math.abs

/**
 * Opt-in accessibility service (Settings -> Accessibility): reports which app is foreground on the car display,
 * so the nav HUD can be limited to chosen apps (e.g. show only over Fermata companion) without the AA stream.
 * The car display is told apart by matching its window size to the car's video size; read-only, never acts on the UI.
 *
 * Window scans are heavy and the service runs in the app's process, so they are coalesced and run on a background
 * thread: doing them on every event on the main thread froze the proxy UI while a session was active.
 */
class WindowProbe : AccessibilityService() {
    private var worker: HandlerThread? = null
    private var handler: Handler? = null
    private val scanTask = Runnable { scanWindows() }

    override fun onServiceConnected() {
        worker = HandlerThread("probe").apply { start() }
        handler = Handler(worker!!.looper)
        connected = true
        Log.i(TAG, "WindowProbe connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Coalesce bursts of window changes into one scan, off the main thread
        handler?.apply {
            removeCallbacks(scanTask)
            postDelayed(scanTask, 300)
        }
    }

    private fun scanWindows() {
        val all =
            try {
                windowsOnAllDisplays
            } catch (e: Exception) {
                return
            }
        val tw = Overlay.viewWidth
        val th = Overlay.viewHeight
        var bestPkg: String? = null
        var bestScore = -1
        val r = Rect()
        for (i in 0 until all.size()) {
            if (all.keyAt(i) == 0) continue // the phone's own screen
            for (w in all.valueAt(i)) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val pkg = w.root?.packageName?.toString() ?: continue
                w.getBoundsInScreen(r)
                val sizeMatch = tw > 0 && th > 0 && abs(r.width() - tw) <= 4 && abs(r.height() - th) <= 4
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
                if (pkg !in prefs.navHudSeenApps) prefs.navHudSeenApps = prefs.navHudSeenApps + pkg
            }
            Handler(Looper.getMainLooper()).post { NavHud.refresh() }
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        connected = false
        Overlay.carApp = null
        handler?.removeCallbacks(scanTask)
        worker?.quitSafely()
        worker = null
        handler = null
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
