package me.aap.aaproxy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.util.Log
import java.util.Date

/**
 * Turn-by-turn hints over the car's video. The core declares a navigation status channel to Android Auto
 * on the car's behalf (`FLAG_NAV_HUD`) and hands every change here; shown near a maneuver, when enabled.
 */
object NavHud {
    // NavigationManeuver.NavigationType
    private const val TYPE_DEPART = 1
    private const val TYPE_NAME_CHANGE = 2
    private const val TYPE_STRAIGHT = 36
    private const val TYPE_DESTINATION = 39
    private const val TYPE_DESTINATION_STRAIGHT = 40

    // NavigationDistance.DistanceUnits
    private const val UNIT_METERS = 1
    private const val UNIT_KM = 2
    private const val UNIT_KM_P1 = 3
    private const val UNIT_MILES = 4
    private const val UNIT_MILES_P1 = 5
    private const val UNIT_FEET = 6
    private const val UNIT_YARDS = 7

    // Hidden if no update arrives for this long (a stalled or ended route)
    private const val TIMEOUT_MS = 60_000L

    private class State(
        val active: Boolean,
        val maneuver: Int,
        val exit: Int,
        val road: String,
        val meters: Int,
        val seconds: Int,
        val value: String,
        val unit: Int,
        val image: ByteArray,
        val arrivalSeconds: Int,
        val eta: String,
        // When this state arrived, for an arrival time computed from arrivalSeconds
        val at: Long = System.currentTimeMillis(),
    )

    private val main = Handler(Looper.getMainLooper())

    // Main thread
    private var state: State? = null
    private var turn: Bitmap? = null
    private var turnBytes: ByteArray? = null
    private var shown: Overlay.Image? = null
    private var key: String? = null

    /** Session thread (JNI upcall through [Overlay.nav]). */
    internal fun update(
        active: Boolean,
        maneuver: Int,
        exit: Int,
        road: String,
        meters: Int,
        seconds: Int,
        value: String,
        unit: Int,
        image: ByteArray,
        arrivalSeconds: Int,
        eta: String,
    ) {
        val s = State(active, maneuver, exit, road, meters, seconds, value, unit, image, arrivalSeconds, eta)
        main.post {
            state = s
            refresh()
        }
    }

    /** Main thread: the session ended. */
    fun reset() {
        state = null
        turn = null
        turnBytes = null
        hide()
    }

    /** Main thread: re-evaluates after a state or settings change. */
    fun refresh() {
        val app = Overlay.app ?: return
        val prefs = Prefs(app)
        val s = state
        val want =
            prefs.navHud && prefs.navHudShow && s != null && s.active &&
                s.meters in 0..prefs.navHudDistance
        if (!want || s == null) return hide()
        val street = prefs.navHudStreet
        val eta = if (prefs.navHudEta) eta(app, s) else ""
        val k = "${s.maneuver}|${s.exit}|${s.value}|${s.unit}|${s.meters}|${if (street) s.road else ""}|$eta|${s.image.size}"
        // Unchanged picture: keep it (its countdown restarts only on a change)
        if (k == key && Overlay.image === shown && shown != null) return
        val b = render(app, s, street, eta) ?: return hide()
        key = k
        shown = Overlay.show(b, 0f, 0f, TIMEOUT_MS)
    }

    private fun hide() {
        key = null
        // Only ours: another app may be showing its own image
        if (shown != null && Overlay.image === shown) Overlay.hide()
        shown = null
    }

    private fun turnImage(s: State): Bitmap? {
        if (s.image.isEmpty()) return null
        if (s.image !== turnBytes) {
            turnBytes = s.image
            turn =
                try {
                    BitmapFactory.decodeByteArray(s.image, 0, s.image.size)
                } catch (e: Exception) {
                    Log.w(TAG, "HUD: turn image not decoded", e)
                    null
                }
        }
        return turn
    }

    /** Fallback when the phone sends no turn image. */
    private fun glyph(s: State): String {
        val t = s.maneuver
        return when {
            t == TYPE_DESTINATION || t in TYPE_DESTINATION_STRAIGHT..42 -> "⚑"
            t == TYPE_STRAIGHT || t == TYPE_DEPART || t == TYPE_NAME_CHANGE -> "↑"
            t in 30..35 -> (if (t == 32 || t == 33) "↻" else "↺") + (if (s.exit > 0) s.exit else "")
            t == 11 || t == 19 -> "↶"
            t == 12 || t == 20 -> "↷"
            // KEEP_LEFT, *_LEFT: odd values from 3 to 27
            t in 3..27 && t % 2 == 1 -> "↰"
            t in 4..28 && t % 2 == 0 -> "↱"
            else -> "↑"
        }
    }

    /** Arrival time: computed from the seconds left in the phone's time zone, else as the phone formats it. */
    private fun eta(
        ctx: Context,
        s: State,
    ): String {
        val t =
            if (s.arrivalSeconds > 0) {
                DateFormat.getTimeFormat(ctx).format(Date(s.at + s.arrivalSeconds * 1000L))
            } else {
                s.eta.trim()
            }
        return if (t.isEmpty()) "" else ctx.getString(R.string.hud_eta, t)
    }

    private fun distance(
        ctx: Context,
        s: State,
    ): String {
        val v =
            s.value.ifEmpty {
                return if (s.meters >= 1000) {
                    ctx.getString(R.string.hud_km, "%.1f".format(s.meters / 1000.0))
                } else {
                    ctx.getString(R.string.hud_m, s.meters.toString())
                }
            }
        val res =
            when (s.unit) {
                UNIT_KM, UNIT_KM_P1 -> R.string.hud_km
                UNIT_MILES, UNIT_MILES_P1 -> R.string.hud_mi
                UNIT_FEET -> R.string.hud_ft
                UNIT_YARDS -> R.string.hud_yd
                UNIT_METERS -> R.string.hud_m
                else -> R.string.hud_m
            }
        return ctx.getString(res, v)
    }

    private fun render(
        ctx: Context,
        s: State,
        street: Boolean,
        eta: String,
    ): Bitmap? {
        // Car video geometry from Overlay.screen; before it is known, a 720p guess
        val viewH = Overlay.viewHeight.takeIf { it > 0 } ?: 720
        val h = (viewH * 0.16f).coerceIn(64f, 260f)
        val pad = h * 0.12f
        val margin = h * 0.15f
        val dist = distance(ctx, s)
        val big =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = h * 0.42f
                typeface = Typeface.DEFAULT_BOLD
            }
        val small =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(230, 255, 255, 255)
                textSize = h * 0.22f
            }
        val icon = h - 2 * pad
        // Second line: the street (shortened if long) and/or the arrival time
        val road = if (street) s.road.trim() else ""
        val roadText =
            listOf(if (road.isEmpty()) "" else ellipsize(road, small, h * 3.5f), eta)
                .filter { it.isNotEmpty() }
                .joinToString("  ·  ")
        val textW = maxOf(big.measureText(dist), if (roadText.isEmpty()) 0f else small.measureText(roadText))
        val w = margin + pad + icon + pad + textW + pad
        val bmp = Bitmap.createBitmap(w.toInt() + 1, (margin + h).toInt() + 1, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val box = RectF(margin, margin, w, margin + h)
        c.drawRoundRect(box, h * 0.18f, h * 0.18f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 0, 0, 0) })
        val iconBox = RectF(box.left + pad, box.top + pad, box.left + pad + icon, box.top + pad + icon)
        val img = turnImage(s)
        if (img != null) {
            c.drawBitmap(img, null, iconBox, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        } else {
            val g = glyph(s)
            val gp =
                Paint(big).apply {
                    textSize = icon * 0.85f
                    textAlign = Paint.Align.CENTER
                }
            val fm = gp.fontMetrics
            c.drawText(g, iconBox.centerX(), iconBox.centerY() - (fm.ascent + fm.descent) / 2, gp)
        }
        val x = iconBox.right + pad
        if (roadText.isEmpty()) {
            val fm = big.fontMetrics
            c.drawText(dist, x, box.centerY() - (fm.ascent + fm.descent) / 2, big)
        } else {
            c.drawText(dist, x, box.top + pad - big.fontMetrics.ascent, big)
            c.drawText(roadText, x, box.bottom - pad - small.fontMetrics.descent, small)
        }
        return bmp
    }

    private fun ellipsize(
        text: String,
        p: Paint,
        max: Float,
    ): String {
        if (p.measureText(text) <= max) return text
        var n = text.length
        while (n > 1 && p.measureText(text, 0, n) + p.measureText("…") > max) n--
        return text.substring(0, n) + "…"
    }
}
