package me.aap.aaproxy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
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

    // Hidden if not refreshed for this long (the proxy stopped, a stalled route)
    private const val TIMEOUT_MS = 60_000L

    // Re-shows the current image before TIMEOUT_MS runs out while the route is active
    private const val KEEP_ALIVE_MS = 30_000L
    private const val BLANK = "blank"
    private val blank: Bitmap by lazy { Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888) }
    private val keepAlive =
        Runnable {
            key = null
            refresh()
        }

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
        val then: Int,
        val thenExit: Int,
        val lanes: IntArray,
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
        then: Int,
        thenExit: Int,
        lanes: IntArray,
    ) {
        val s = State(active, maneuver, exit, road, meters, seconds, value, unit, image, arrivalSeconds, eta, then, thenExit, lanes)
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
        main.removeCallbacks(keepAlive)
        val app = Overlay.app ?: return
        val prefs = Prefs(app)
        val s = state
        if (!prefs.navHud || !prefs.navHudShow || s == null || !s.active) return hide()
        if (s.meters !in 0..prefs.navHudDistance) {
            if (!prefs.navHudKeep) return hide()
            // Every switch of the overlay makes Android Auto flash its navigation full screen, so between maneuvers
            // the transcoder keeps running with a blank image until the route ends
            if (key != BLANK || Overlay.image !== shown || shown == null) {
                key = BLANK
                shown = Overlay.show(blank, 0f, 0f, TIMEOUT_MS)
            }
            main.postDelayed(keepAlive, KEEP_ALIVE_MS)
            return
        }
        val street = prefs.navHudStreet
        val eta = if (prefs.navHudEta) eta(app, s) else ""
        val k = "${s.maneuver}|${s.exit}|${s.value}|${s.unit}|${s.meters}|${if (street) s.road else ""}|$eta|${s.then}|${s.thenExit}|${s.lanes.contentToString()}|${s.image.size}"
        // Unchanged picture: keep it (its countdown restarts only on a change)
        if (k == key && Overlay.image === shown && shown != null) {
            main.postDelayed(keepAlive, KEEP_ALIVE_MS)
            return
        }
        val b = render(app, s, street, eta) ?: return hide()
        key = k
        shown = Overlay.show(b, 0f, 0f, TIMEOUT_MS)
        // An unchanged hint (e.g. standing at a light) must outlive the overlay's timeout too
        main.postDelayed(keepAlive, KEEP_ALIVE_MS)
    }

    private fun hide() {
        main.removeCallbacks(keepAlive)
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
    private fun glyph(s: State): String = glyph(s.maneuver, s.exit)

    private fun glyph(
        t: Int,
        exit: Int,
    ): String =
        when {
            t == TYPE_DESTINATION || t in TYPE_DESTINATION_STRAIGHT..42 -> "⚑"
            t == TYPE_STRAIGHT || t == TYPE_DEPART || t == TYPE_NAME_CHANGE -> "↑"
            t in 30..35 -> (if (t == 32 || t == 33) "↻" else "↺") + (if (exit > 0) exit else "")
            t == 11 || t == 19 -> "↶"
            t == 12 || t == 20 -> "↷"
            // KEEP_LEFT, *_LEFT: odd values from 3 to 27
            t in 3..27 && t % 2 == 1 -> "↰"
            t in 4..28 && t % 2 == 0 -> "↱"
            else -> "↑"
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

    /**
     * A narrow card at the left edge, nearest the driver, in tiers: turn + distance, "then", lanes, street (up to two lines),
     * arrival time. Width is bounded so it never runs across the screen.
     */
    private fun render(
        ctx: Context,
        s: State,
        street: Boolean,
        eta: String,
    ): Bitmap? {
        // Car video geometry from Overlay.screen; before it is known, a 720p guess
        val viewH = Overlay.viewHeight.takeIf { it > 0 } ?: 720
        val u = (viewH * 0.16f).coerceIn(64f, 260f) // the turn row's height
        val pad = u * 0.12f
        val margin = u * 0.15f
        val maxW = u * 2.6f
        val big =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = u * 0.42f
                typeface = Typeface.DEFAULT_BOLD
            }
        val small =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(230, 255, 255, 255)
                textSize = u * 0.22f
            }
        val icon = u - 2 * pad
        val dist = distance(ctx, s)
        val then = if (s.then > 0) ctx.getString(R.string.hud_then, glyph(s.then, s.thenExit)) else ""
        val roadLines = if (street) wrap(s.road.trim(), small, maxW - 2 * pad, 2) else emptyList()
        val lanes = s.lanes.filter { it and 0xffff != 0 }
        val laneH = u * 0.38f
        val lineH = small.fontSpacing
        val textRows = (if (then.isEmpty()) 0 else 1) + roadLines.size + (if (eta.isEmpty()) 0 else 1)
        val w =
            minOf(
                maxW,
                maxOf(
                    pad + icon + pad + big.measureText(dist) + pad,
                    lanes.size * laneH * 0.8f + 2 * pad,
                    (listOf(then, eta) + roadLines).maxOfOrNull { small.measureText(it) + 2 * pad } ?: 0f,
                ),
            )
        val h = u + (if (lanes.isEmpty()) 0f else laneH + pad) + textRows * lineH + (if (textRows > 0) pad else 0f)
        val bmp = Bitmap.createBitmap((margin + w).toInt() + 1, (margin + h).toInt() + 1, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val box = RectF(margin, margin, margin + w, margin + h)
        c.drawRoundRect(box, u * 0.18f, u * 0.18f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 0, 0, 0) })

        // Tier 1: the turn and its distance
        val iconBox = RectF(box.left + pad, box.top + pad, box.left + pad + icon, box.top + pad + icon)
        val img = turnImage(s)
        if (img != null) {
            c.drawBitmap(img, null, iconBox, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        } else {
            val gp =
                Paint(big).apply {
                    textSize = icon * 0.85f
                    textAlign = Paint.Align.CENTER
                }
            val fm = gp.fontMetrics
            c.drawText(glyph(s), iconBox.centerX(), iconBox.centerY() - (fm.ascent + fm.descent) / 2, gp)
        }
        val bfm = big.fontMetrics
        val distX = iconBox.right + pad
        c.drawText(ellipsize(dist, big, box.right - pad - distX), distX, box.top + u / 2 - (bfm.ascent + bfm.descent) / 2, big)
        var y = box.top + u

        // Tier 2: lanes, the recommended ones bright
        if (lanes.isNotEmpty()) {
            val lw = minOf(laneH * 0.8f, (w - 2 * pad) / lanes.size)
            var x = box.left + pad
            for (l in lanes) {
                drawLane(c, RectF(x, y, x + lw, y + laneH), l)
                x += lw
            }
            y += laneH + pad
        }

        // Tiers 3+: then, street, arrival
        val sfm = small.fontMetrics
        for (t in listOf(then) + roadLines + listOf(eta)) {
            if (t.isEmpty()) continue
            c.drawText(ellipsize(t, small, w - 2 * pad), box.left + pad, y - sfm.ascent, small)
            y += lineH
        }
        return bmp
    }

    /** One lane: every allowed direction dim, the recommended ones white. */
    private fun drawLane(
        c: Canvas,
        r: RectF,
        lane: Int,
    ) {
        val hl = lane ushr 16
        val p =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = r.width() * 0.11f
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
        // Dim first, so recommended arrows are drawn on top
        for (pass in 0..1) {
            for (shape in 1..9) {
                if (lane and (1 shl shape) == 0) continue
                val on = hl and (1 shl shape) != 0
                if (on != (pass == 1)) continue
                p.color = if (on) Color.WHITE else Color.argb(110, 255, 255, 255)
                c.drawPath(arrow(r, shape), p)
            }
        }
    }

    /** `LaneDirection.Shape` as a stroked arrow in [r]: a stem from the bottom, bent by the shape's angle. */
    private fun arrow(
        r: RectF,
        shape: Int,
    ): Path {
        // Degrees from straight ahead; negative to the left. U-turns are drawn as a hook.
        val deg =
            when (shape) {
                2 -> -45f
                3 -> 45f
                4 -> -90f
                5 -> 90f
                6 -> -135f
                7 -> 135f
                8 -> -180f
                9 -> 180f
                else -> 0f
            }
        val cx = r.centerX()
        val bottom = r.bottom - r.height() * 0.08f
        val mid = r.top + r.height() * 0.55f
        val len = r.height() * 0.4f
        val rad = Math.toRadians(deg.toDouble())
        val ex = cx + (len * kotlin.math.sin(rad)).toFloat() * 0.6f
        val ey = mid - (len * kotlin.math.cos(rad)).toFloat()
        val path = Path()
        path.moveTo(cx, bottom)
        path.lineTo(cx, mid)
        path.lineTo(ex, ey)
        // Arrowhead along the last segment
        val ang = kotlin.math.atan2((ey - mid).toDouble(), (ex - cx).toDouble())
        val head = r.height() * 0.17f
        for (side in listOf(-1, 1)) {
            val a = ang + Math.PI + side * Math.PI / 5
            path.moveTo(ex, ey)
            path.lineTo(ex + (head * kotlin.math.cos(a)).toFloat(), ey + (head * kotlin.math.sin(a)).toFloat())
        }
        return path
    }

    /** Up to [maxLines] lines of [text] within [max] px; the last one ellipsized. */
    private fun wrap(
        text: String,
        p: Paint,
        max: Float,
        maxLines: Int,
    ): List<String> {
        if (text.isEmpty()) return emptyList()
        val lines = ArrayList<String>()
        var rest = text
        while (rest.isNotEmpty() && lines.size < maxLines - 1) {
            val n = p.breakText(rest, true, max, null)
            if (n >= rest.length) break
            // Break at the last space that fits, else mid-word
            val cut = rest.lastIndexOf(' ', n).takeIf { it > 0 } ?: n
            lines += rest.substring(0, cut).trim()
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) lines += ellipsize(rest, p, max)
        return lines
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
