package me.aap.aaproxy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * The navigation hint for apps that draw it themselves (e.g. Fermata over its own UI on the car screen), so that no video
 * is re-encoded while they are in front. Everything goes under [Overlay.PERMISSION], like the overlay API.
 *
 * [ACTION_NAV], from the proxy, on every change of the navigation state and at least every 5 s while it is active:
 * - `active` (Boolean): a route is guided; false once when it ends (then the other extras are absent).
 * - `near` (Boolean): the maneuver is near, show the full card; false: the small chip.
 * - `stale` (Boolean): the navigation app stopped sending (~15 s): the data may be outdated.
 * - `rerouting` (Boolean): the route is being recalculated.
 * - `maneuver`, `exit`, `angle` (Int): the next maneuver as androidx.car.app `Maneuver.TYPE_*`, roundabout exit number,
 *   roundabout exit angle in degrees (0 if none).
 * - `meters`, `seconds` (Int): to the maneuver (-1 if unknown); `distance` (String): as shown, with the unit ("1.7 km").
 * - `road`, `cue` (String): the maneuver's road and the navigation app's cue ("Toward DN2 E60 ...").
 * - `lanes` (IntArray): left to right, bit (1 << `LaneDirection.Shape`) per allowed direction, the same shifted by 16
 *   for the recommended ones (STRAIGHT 1, SLIGHT/NORMAL/SHARP/U_TURN LEFT 2/4/6/8, RIGHT 3/5/7/9).
 * - `then`, `then_exit` (Int): the maneuver after the next one (0 if none).
 * - `eta` (String): the arrival time as the phone formats it ("19:09"; empty if unknown); `arrival_seconds` (Int).
 * - `night` (Boolean): the car reports night.
 * - `image` (ByteArray, PNG): the proxy's own rendering of the chip or the card, when it changes and every 10 s;
 *   `x`, `y` (Float, 0..1): where the user placed it, as [Overlay.EXTRA_X]/[Overlay.EXTRA_Y].
 *
 * [ACTION_NAV_SHOWN], to the proxy (`setPackage("me.aap.aaproxy")`), from an app that is on the car screen and draws the
 * hint itself: send it in reply to each [ACTION_NAV] while that holds, with `package` (String) = the sender. While answers
 * keep coming (the last one within [SHOWN_MS]), the proxy draws nothing over the video.
 */
object NavShare {
    const val ACTION_NAV = "me.aap.aaproxy.action.NAV"
    const val ACTION_NAV_SHOWN = "me.aap.aaproxy.action.NAV_SHOWN"
    const val EXTRA_PACKAGE = "package"

    // An app's NAV_SHOWN holds this long: it answers each NAV, sent at least every 5 s while a route is active
    private const val SHOWN_MS = 6_000L

    private val main = Handler(Looper.getMainLooper())

    // Main thread: the last NAV_SHOWN and its sender
    private var shownAt = 0L
    private var shownBy: String? = null
    private val expire = Runnable { if (!appDraws()) gone() }

    /** Main thread: an app on the car screen draws the hint itself. */
    fun appDraws(): Boolean = shownBy != null && SystemClock.elapsedRealtime() - shownAt < SHOWN_MS

    private fun gone() {
        Log.i(TAG, "nav: $shownBy no longer draws the hints")
        shownBy = null
        NavHud.refresh()
    }

    /** Registered by the service with [Overlay.PERMISSION]. */
    val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                ctx: Context,
                intent: Intent,
            ) {
                if (intent.action != ACTION_NAV_SHOWN) return
                val by = intent.getStringExtra(EXTRA_PACKAGE) ?: "an app"
                main.post {
                    val was = appDraws()
                    shownAt = SystemClock.elapsedRealtime()
                    shownBy = by
                    main.removeCallbacks(expire)
                    main.postDelayed(expire, SHOWN_MS + 100)
                    if (!was) {
                        Log.i(TAG, "nav: $by draws the hints, the proxy's overlay is off")
                        NavHud.refresh()
                    }
                }
            }
        }

    // Diagnostics: the last state logged by the test receiver
    private var testLogged: String? = null

    /**
     * Diagnostics ([Prefs.navAppTest]): acts as an app that draws the hints itself. Logs what [ACTION_NAV] brings and
     * answers it, so the proxy's overlay goes off; checks both directions without Fermata.
     */
    val testReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                ctx: Context,
                intent: Intent,
            ) {
                if (intent.action != ACTION_NAV || !Prefs(ctx).navAppTest) return
                val active = intent.getBooleanExtra("active", false)
                val image = intent.getByteArrayExtra(Overlay.EXTRA_IMAGE)
                val s =
                    if (active) {
                        "near=${intent.getBooleanExtra("near", false)} maneuver=${intent.getIntExtra("maneuver", 0)} " +
                            "distance=${intent.getStringExtra("distance")} stale=${intent.getBooleanExtra("stale", false)} " +
                            "lanes=${intent.getIntArrayExtra("lanes")?.size ?: 0}"
                    } else {
                        "inactive"
                    }
                if (s != testLogged || image != null) {
                    testLogged = s
                    Log.i(TAG, "nav app (test): $s${image?.let { " image=${it.size}B" } ?: ""}")
                }
                if (active) {
                    ctx.sendBroadcast(
                        Intent(ACTION_NAV_SHOWN).setPackage(ctx.packageName).putExtra(EXTRA_PACKAGE, "test"),
                        Overlay.PERMISSION,
                    )
                }
            }
        }
}
