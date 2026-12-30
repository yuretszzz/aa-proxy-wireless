package me.aap.aaproxy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * The way back for [NavShare]: an app that is on the car screen and draws the hint itself answers each [NavShare.ACTION]
 * with [ACTION] (`setPackage("me.aap.aaproxy")`, under [Overlay.PERMISSION]), with `package` (String) = the sender. While
 * answers keep coming (the last one within [SHOWN_MS]), the proxy draws nothing over the video.
 */
internal object NavShown {
	const val ACTION = "me.aap.aaproxy.action.NAV_SHOWN"
	const val EXTRA_PACKAGE = "package"

	// An answer holds this long: NavShare sends the state at least every 5 s while a route is guided
	private const val SHOWN_MS = 6_000L

	private val main = Handler(Looper.getMainLooper())

	// Main thread: the last answer and its sender
	private var shownAt = 0L
	private var shownBy: String? = null
	private val expire =
		Runnable {
			if (by() == null) {
				Log.i(TAG, "nav: $shownBy no longer draws the hints")
				shownBy = null
				NavHud.refresh()
			}
		}

	/** Main thread: the app on the car screen that draws the hint itself, null if none. */
	fun by(): String? = shownBy?.takeIf { SystemClock.elapsedRealtime() - shownAt < SHOWN_MS }

	/** Registered by the service with [Overlay.PERMISSION]. */
	val receiver =
		object : BroadcastReceiver() {
			override fun onReceive(ctx: Context, intent: Intent) {
				if (intent.action != ACTION) return
				val app = intent.getStringExtra(EXTRA_PACKAGE) ?: "an app"
				main.post {
					val was = by() != null
					shownAt = SystemClock.elapsedRealtime()
					shownBy = app
					main.removeCallbacks(expire)
					main.postDelayed(expire, SHOWN_MS + 100)
					if (!was) {
						Log.i(TAG, "nav: $app draws the hints, the proxy's overlay is off")
						NavHud.refresh()
					}
				}
			}
		}

	// Diagnostics: the last state logged by the test receiver
	private var testLogged: String? = null

	/**
	 * Diagnostics ([Prefs.navAppTest]): acts as an app that draws the hints itself. Logs what [NavShare.ACTION] brings and
	 * answers it, so the proxy's overlay goes off; checks both directions without such an app.
	 */
	val testReceiver =
		object : BroadcastReceiver() {
			override fun onReceive(ctx: Context, intent: Intent) {
				if (intent.action != NavShare.ACTION || !Prefs(ctx).navAppTest) return
				val active = intent.getBooleanExtra("active", false)
				val s =
					if (active) {
						"maneuver=${intent.getIntExtra("maneuver", 0)} distance=${intent.getStringExtra("distance")} " +
							"rerouting=${intent.getBooleanExtra("rerouting", false)} " +
							"lanes=${intent.getIntArrayExtra("lanes")?.size ?: 0}"
					} else {
						"inactive"
					}
				if (s != testLogged) {
					testLogged = s
					Log.i(TAG, "nav app (test): $s")
				}
				if (active) {
					ctx.sendBroadcast(
						Intent(ACTION).setPackage(ctx.packageName).putExtra(EXTRA_PACKAGE, "test"),
						Overlay.PERMISSION
					)
				}
			}
		}
}
