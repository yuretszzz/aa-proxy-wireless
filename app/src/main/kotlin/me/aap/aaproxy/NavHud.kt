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
import android.os.SystemClock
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

    // When the current HUD image was last (re)shown: re-show every KEEP_ALIVE_MS so the overlay timer never expires
    // (frequent nav updates would otherwise keep deferring keepAlive forever, letting the image time out at TIMEOUT_MS)
    private var shownAt = 0L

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
        val night: Boolean,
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
        night: Boolean,
    ) {
        val s = State(active, maneuver, exit, road, meters, seconds, value, unit, image, arrivalSeconds, eta, then, thenExit, lanes, night)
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
        if (!prefs.navHud || !prefs.navHudShow || s == null || !s.active) return hide()
        // Only over chosen apps: hide unless the car screen shows one of them. Falls open if the service is off.
        if (prefs.navHudOnlyApps && WindowProbe.connected) {
            val car = Overlay.carApp
            if (car != null && car !in prefs.navHudApps) return hide()
        }
        // Primary: time to the maneuver (adapts to speed, so it warns earlier on the highway). Distance is a floor:
        // the hint always appears near the turn, even when stopped (large time) or when the car sends no time.
        val near = s.seconds in 1..prefs.navHudSeconds || s.meters in 0..prefs.navHudDistance
        if (!near) {
            if (!prefs.navHudKeep) return hide()
            // Every switch of the overlay makes Android Auto flash its navigation full screen, so between maneuvers
            // the transcoder keeps running with a blank image until the route ends
            val stale = SystemClock.elapsedRealtime() - shownAt >= KEEP_ALIVE_MS
            if (key != BLANK || Overlay.hud !== shown || shown == null || stale) {
                key = BLANK
                showHud(blank, 0f, 0f)
            }
            return
        }
        val street = prefs.navHudStreet
        val eta = if (prefs.navHudEta) eta(app, s) else ""
        val k = "${s.maneuver}|${s.exit}|${s.value}|${s.unit}|${s.meters}|${if (street) s.road else ""}|$eta|${s.then}|${s.thenExit}|${s.lanes.contentToString()}|${s.image.size}|${prefs.navHudBar}|${prefs.navHudGreen}|${s.night}|${prefs.navHudX}|${prefs.navHudY}"
        // Unchanged picture: keep it, but re-show every KEEP_ALIVE_MS so its overlay countdown never expires
        if (k == key && Overlay.hud === shown && shown != null) {
            if (SystemClock.elapsedRealtime() - shownAt >= KEEP_ALIVE_MS) {
                shown = shown?.let { Overlay.showHud(it.bitmap, it.x, it.y, TIMEOUT_MS) }
                shownAt = SystemClock.elapsedRealtime()
                main.removeCallbacks(keepAlive)
                main.postDelayed(keepAlive, KEEP_ALIVE_MS)
            }
            return
        }
        val green = prefs.navHudGreen
        // Google Maps' colors, but swapped: Google darkens its card by day for contrast with the bright map; over video
        // a light card at night glares, so here the teal card is for day and the near-black one for night
        card = if (!green) GREY else if (s.night) GREEN else TEAL
        chipColor = if (!green) GREEN_CHIP else if (s.night) GREEN_CHIP else TEAL_CHIP
        secondary = if (!green) SECONDARY else if (s.night) SECONDARY_ON_GREEN else SECONDARY_ON_TEAL
        fonts(app)
        val b = render(app, s, street, eta, prefs.navHudBar) ?: return hide()
        key = k
        showHud(b, prefs.navHudX / 100f, prefs.navHudY / 100f)
    }

    /** Shows [b] on the HUD layer, records the time, and arms the keep-alive re-show (fallback when nav updates pause). */
    private fun showHud(
        b: android.graphics.Bitmap,
        x: Float,
        y: Float,
    ) {
        shown = Overlay.showHud(b, x, y, TIMEOUT_MS)
        shownAt = SystemClock.elapsedRealtime()
        main.removeCallbacks(keepAlive)
        main.postDelayed(keepAlive, KEEP_ALIVE_MS)
    }

    private fun hide() {
        main.removeCallbacks(keepAlive)
        key = null
        // Only ours: the layer may hold nothing else, but a stale image must not hide a newer one
        if (shown != null && Overlay.hud === shown) Overlay.hideHud()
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

    // Google Maps in Android Auto, sampled from its screens (2026-12): by day a near-black green card #011B17 with a
    // teal "then" chip #0E574E, at night a teal card #0A786E. Or a neutral dark grey card.
    private val GREEN = Color.argb(185, 1, 27, 23)
    private val GREEN_CHIP = Color.argb(215, 14, 87, 78)
    private val TEAL = Color.argb(185, 10, 120, 110)
    private val TEAL_CHIP = Color.argb(215, 6, 84, 77)
    private val SECONDARY_ON_TEAL = Color.rgb(200, 232, 228)
    private val GREY = Color.argb(165, 32, 33, 36)
    private val SECONDARY = Color.rgb(189, 193, 198)
    private val SECONDARY_ON_GREEN = Color.rgb(178, 214, 206)

    // Set per render from Prefs.navHudGreen
    private var card = GREEN
    private var chipColor = GREEN_CHIP
    private var secondary = SECONDARY_ON_GREEN
    // Google Sans from the installed Google Maps (GoogleFonts), else the system font; set per render
    private var bold: Typeface = Typeface.DEFAULT_BOLD
    private var medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private var regular: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)

    private fun fonts(ctx: Context) {
        bold = GoogleFonts.get(ctx, "Google Sans Medium") ?: Typeface.DEFAULT_BOLD
        medium = GoogleFonts.get(ctx, "Google Sans Medium") ?: Typeface.create("sans-serif-medium", Typeface.NORMAL)
        regular = GoogleFonts.get(ctx, "Google Sans Text") ?: Typeface.create("sans-serif", Typeface.NORMAL)
    }

    private fun paint(
        size: Float,
        face: Typeface,
        color: Int = Color.WHITE,
    ) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        typeface = face
        this.color = color
    }

    private fun fill(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

    /** The turn: the phone's image if any, else a glyph, centered in [r]. */
    private fun drawTurn(
        c: Canvas,
        s: State,
        r: RectF,
    ) {
        val img = turnImage(s)
        if (img != null) {
            c.drawBitmap(img, null, r, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            return
        }
        // Google Maps' own maneuver icon, white
        val app = Overlay.app
        val icon = app?.let { a -> GoogleFonts.maneuverName(s.maneuver)?.let { GoogleFonts.icon(a, it) } }
        if (icon != null) {
            icon.setTint(Color.WHITE)
            icon.setBounds(r.left.toInt(), r.top.toInt(), r.right.toInt(), r.bottom.toInt())
            icon.draw(c)
            return
        }
        // Arrows: the system font has the glyphs
        val gp = paint(r.height() * 0.85f, Typeface.DEFAULT_BOLD).apply { textAlign = Paint.Align.CENTER }
        val fm = gp.fontMetrics
        c.drawText(glyph(s), r.centerX(), r.centerY() - (fm.ascent + fm.descent) / 2, gp)
    }

    /** Text whose vertical center is at [cy]. */
    private fun Canvas.drawCentered(
        t: String,
        x: Float,
        cy: Float,
        p: Paint,
    ) {
        val fm = p.fontMetrics
        drawText(t, x, cy - (fm.ascent + fm.descent) / 2, p)
    }

    private fun render(
        ctx: Context,
        s: State,
        street: Boolean,
        eta: String,
        bar: Boolean,
    ): Bitmap? {
        // Car video geometry from Overlay.screen; before it is known, a 720p guess
        val viewH = Overlay.viewHeight.takeIf { it > 0 } ?: 720
        val viewW = Overlay.viewWidth.takeIf { it > 0 } ?: 1280
        val dist = distance(ctx, s)
        val then = if (s.then > 0) ctx.getString(R.string.hud_then, glyph(s.then, s.thenExit)) else ""
        val road = if (street) s.road.trim() else ""
        val lanes = s.lanes.filter { it and 0xffff != 0 }
        return if (bar) {
            renderBar(viewW, viewH, s, dist, then, road, eta, lanes)
        } else {
            renderColumn(viewH, s, dist, then, road, eta, lanes)
        }
    }

    /**
     * A narrow card at the left edge, nearest the driver, in tiers: turn + distance, lanes, street (up to two lines),
     * arrival time; the "then" chip below it, as in Google Maps.
     */
    private fun renderColumn(
        viewH: Int,
        s: State,
        dist: String,
        then: String,
        road: String,
        eta: String,
        lanes: List<Int>,
    ): Bitmap {
        val u = (viewH * 0.16f).coerceIn(64f, 260f) // the turn row's height
        val pad = u * 0.12f
        val margin = u * 0.15f
        val maxW = u * 2.6f
        val big = paint(u * 0.42f, bold)
        val roadP = paint(u * 0.22f, medium)
        val etaP = paint(u * 0.2f, regular, secondary)
        val chipP = paint(u * 0.22f, medium)
        val icon = u - 2 * pad
        val roadLines = wrap(road, roadP, maxW - 2 * pad, 2)
        val laneH = u * 0.38f
        val w =
            minOf(
                maxW,
                maxOf(
                    // +2: the distance is then never ellipsized by a float rounding when this row sets the width
                    pad + icon + pad + big.measureText(dist) + pad + 2f,
                    lanes.size * laneH * 0.8f + 2 * pad,
                    roadLines.maxOfOrNull { roadP.measureText(it) + 2 * pad } ?: 0f,
                    if (eta.isEmpty()) 0f else etaP.measureText(eta) + 2 * pad,
                ),
            )
        val textH = roadLines.size * roadP.fontSpacing + (if (eta.isEmpty()) 0f else etaP.fontSpacing)
        val h = u + (if (lanes.isEmpty()) 0f else laneH + pad) + textH + (if (textH > 0) pad else 0f)
        val chipH = if (then.isEmpty()) 0f else chipP.fontSpacing + pad
        val chipW = if (then.isEmpty()) 0f else chipP.measureText(then) + 2 * pad
        // A margin on every side: the card keeps off the screen's edges wherever it is placed
        val bmp =
            Bitmap.createBitmap(
                (2 * margin + maxOf(w, chipW)).toInt() + 1,
                (2 * margin + h + (if (chipH > 0) pad * 0.5f + chipH else 0f)).toInt() + 1,
                Bitmap.Config.ARGB_8888,
            )
        val c = Canvas(bmp)
        val box = RectF(margin, margin, margin + w, margin + h)
        val radius = u * 0.18f
        c.drawRoundRect(box, radius, radius, fill(card))

        // Tier 1: the turn and its distance
        drawTurn(c, s, RectF(box.left + pad, box.top + pad, box.left + pad + icon, box.top + pad + icon))
        val distX = box.left + pad + icon + pad
        c.drawCentered(ellipsize(dist, big, box.right - pad - distX), distX, box.top + u / 2, big)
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

        // Tiers 3+: street, arrival
        for (t in roadLines) {
            c.drawText(t, box.left + pad, y - roadP.fontMetrics.ascent, roadP)
            y += roadP.fontSpacing
        }
        if (eta.isNotEmpty()) c.drawText(ellipsize(eta, etaP, w - 2 * pad), box.left + pad, y - etaP.fontMetrics.ascent, etaP)

        // The "then" chip under the card
        if (then.isNotEmpty()) {
            val chip = RectF(margin, box.bottom + pad * 0.5f, margin + chipW, box.bottom + pad * 0.5f + chipH)
            c.drawRoundRect(chip, radius, radius, fill(chipColor))
            c.drawCentered(then, chip.left + pad, chip.centerY(), chipP)
        }
        return bmp
    }

    /** A thin full-width strip at the top, like a status bar: turn, distance, lanes, then, street ... arrival. */
    private fun renderBar(
        viewW: Int,
        viewH: Int,
        s: State,
        dist: String,
        then: String,
        road: String,
        eta: String,
        lanes: List<Int>,
    ): Bitmap {
        val hb = (viewH * 0.085f).coerceIn(40f, 140f)
        val pad = hb * 0.22f
        val bmp = Bitmap.createBitmap(viewW, hb.toInt() + 1, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawRect(0f, 0f, viewW.toFloat(), hb, fill(card))
        val cy = hb / 2
        val icon = hb * 0.8f
        var x = pad
        drawTurn(c, s, RectF(x, cy - icon / 2, x + icon, cy + icon / 2))
        x += icon + pad
        val big = paint(hb * 0.58f, bold)
        // All text sits on one baseline, the distance's (centered): mixed sizes would otherwise end at different heights
        val base = cy - (big.fontMetrics.ascent + big.fontMetrics.descent) / 2
        c.drawText(dist, x, base, big)
        x += big.measureText(dist) + pad * 1.5f
        if (lanes.isNotEmpty()) {
            val laneH = hb * 0.78f
            val lw = laneH * 0.8f
            for (l in lanes) {
                drawLane(c, RectF(x, cy - laneH / 2, x + lw, cy + laneH / 2), l)
                x += lw
            }
            x += pad
        }
        if (then.isNotEmpty()) {
            val chipP = paint(hb * 0.36f, medium)
            val cw = chipP.measureText(then) + 2 * pad
            // The chip wraps its text, which is on the shared baseline
            val fm = chipP.fontMetrics
            val chip = RectF(x, base + fm.ascent - pad * 0.45f, x + cw, base + fm.descent + pad * 0.45f)
            c.drawRoundRect(chip, hb * 0.16f, hb * 0.16f, fill(chipColor))
            c.drawText(then, x + pad, base, chipP)
            x += cw + pad * 1.5f
        }
        val etaP = paint(hb * 0.36f, regular, secondary)
        val etaW = if (eta.isEmpty()) 0f else etaP.measureText(eta)
        if (eta.isNotEmpty()) c.drawText(eta, viewW - pad - etaW, base, etaP)
        if (road.isNotEmpty()) {
            val roadP = paint(hb * 0.38f, medium)
            val room = viewW - pad - etaW - pad * 2 - x
            if (room > hb) c.drawText(ellipsize(road, roadP, room), x, base, roadP)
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
        val app = Overlay.app
        // Dim first, so recommended arrows are drawn on top
        for (pass in 0..1) {
            for (shape in 1..9) {
                if (lane and (1 shl shape) == 0) continue
                val on = hl and (1 shl shape) != 0
                if (on != (pass == 1)) continue
                val color = if (on) Color.WHITE else Color.argb(110, 255, 255, 255)
                // Google Maps' lane icon if available, else a drawn arrow
                val g = GoogleFonts.laneName(shape)
                val icon = if (app != null && g != null) GoogleFonts.icon(app, g.first) else null
                if (icon != null && g != null) {
                    icon.setTint(color)
                    val side = minOf(r.width(), r.height())
                    val l = r.centerX() - side / 2
                    val t = r.centerY() - side / 2
                    icon.setBounds(l.toInt(), t.toInt(), (l + side).toInt(), (t + side).toInt())
                    c.save()
                    if (g.second) c.scale(-1f, 1f, r.centerX(), r.centerY())
                    icon.draw(c)
                    c.restore()
                } else {
                    p.color = color
                    c.drawPath(arrow(r, shape), p)
                }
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
        if (p.measureText(text) <= max + 0.5f) return text
        var n = text.length
        while (n > 1 && p.measureText(text, 0, n) + p.measureText("…") > max) n--
        return text.substring(0, n) + "…"
    }
}
