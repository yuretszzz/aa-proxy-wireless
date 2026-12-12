package me.aap.aaproxy

import android.content.Context
import android.content.Intent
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
import android.os.SystemClock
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

    // The rendering goes to apps again after this long even if unchanged
    private const val IMAGE_REPEAT_MS = 10_000L

    // No state from the core for this long (it sends one at least every 5 s while the phone does): the data is stale
    private const val STALE_MS = 15_000L

    // Re-evaluates staleness while a route is active
    private const val TICK_MS = 5_000L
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
        val cue: String,
        val rerouting: Boolean,
        val angle: Int,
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

    // Main thread: the current rendering (for the overlay and for apps), and the one last sent to apps as PNG, when
    private var picture: Bitmap? = null
    private var sentPicture: Bitmap? = null
    private var sentAt = 0L
    private var sentActive = false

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
        cue: String,
        rerouting: Boolean,
        angle: Int,
    ) {
        val s =
            State(
                active,
                maneuver,
                exit,
                road,
                meters,
                seconds,
                value,
                unit,
                image,
                arrivalSeconds,
                eta,
                then,
                thenExit,
                lanes,
                night,
                cue,
                rerouting,
                angle,
            )
        main.post {
            state = s
            updatedAt = SystemClock.elapsedRealtime()
            refresh()
            main.removeCallbacks(tick)
            if (s.active) main.postDelayed(tick, TICK_MS)
        }
    }

    // Main thread: when the core last sent a state; the maneuver the sound last played for
    private var updatedAt = 0L
    private var soundFor: String? = null
    private val tick: Runnable =
        Runnable {
            refresh()
            if (state?.active == true) main.postDelayed(tick, TICK_MS)
        }

    /** Main thread: the session ended. */
    fun reset() {
        main.removeCallbacks(tick)
        soundFor = null
        Overlay.app?.let { if (sentActive) share(it, Prefs(it), null, false, false, null) }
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
        if (!prefs.navHud || !prefs.navHudShow || s == null || !s.active) {
            soundFor = null
            if (sentActive) share(app, prefs, null, false, false, null)
            return hide()
        }
        // Stale: the phone stopped sending (navigation crashed, the session stalls); the chip says so instead of a card
        val stale = SystemClock.elapsedRealtime() - updatedAt > STALE_MS
        // Primary: time to the maneuver (adapts to speed, so it warns earlier on the highway). Distance is a floor:
        // the hint always appears near the turn, even when stopped (large time) or when the car sends no time.
        val near =
            !stale && !s.rerouting && (s.seconds in 1..prefs.navHudSeconds || s.meters in 0..prefs.navHudDistance)
        if (near) chime(app, prefs, s)
        // Drawn over the car's video by the proxy, unless an app on the car screen draws it itself (Fermata) or the user
        // leaves it to such apps
        var own = !prefs.navHudNoOverlay && !NavShare.appDraws()
        // Only over chosen apps: none unless the car screen shows one of them. Falls open if the service is off.
        if (own && prefs.navHudOnlyApps && WindowProbe.connected) {
            val car = Overlay.carApp
            if (car != null && car !in prefs.navHudApps) own = false
        }
        if (!near && !prefs.navHudMini) {
            share(app, prefs, s, false, stale, null)
            if (!own || !prefs.navHudKeep) return hideOwn()
            // Every switch of the overlay makes Android Auto flash its navigation full screen, so between maneuvers
            // the transcoder keeps running with a blank image until the route ends
            val old = SystemClock.elapsedRealtime() - shownAt >= KEEP_ALIVE_MS
            if (key != BLANK || Overlay.hud !== shown || shown == null || old) {
                key = BLANK
                picture = null
                showHud(blank, 0f, 0f)
            }
            return
        }
        val street = prefs.navHudStreet
        val eta = if (near) (if (prefs.navHudEta) eta(app, s) else "") else (if (prefs.navHudMiniEta) etaTime(app, s) else "")
        val k =
            "${if (near) "card" else "chip"}|$stale|${s.rerouting}|${s.maneuver}|${s.exit}|${s.angle}|${distance(app, s)}|" +
                "${if (street) s.road + "|" + s.cue else ""}|$eta|${s.then}|${s.thenExit}|${s.lanes.contentToString()}|" +
                "${s.image.size}|${prefs.navHudBar}|${prefs.navHudGreen}|${s.night}|${prefs.navHudX}|${prefs.navHudY}"
        val b = (if (k == key) picture else null) ?: draw(app, prefs, s, near, stale, street, eta) ?: return hide()
        key = k
        picture = b
        share(app, prefs, s, near, stale, b)
        if (!own) return hideOwn()
        // Unchanged picture: keep it, but re-show every KEEP_ALIVE_MS so its overlay countdown never expires
        if (shown != null && Overlay.hud === shown && shown?.bitmap === b) {
            if (SystemClock.elapsedRealtime() - shownAt >= KEEP_ALIVE_MS) {
                shown = shown?.let { Overlay.showHud(it.bitmap, it.x, it.y, TIMEOUT_MS) }
                shownAt = SystemClock.elapsedRealtime()
                main.removeCallbacks(keepAlive)
                main.postDelayed(keepAlive, KEEP_ALIVE_MS)
            }
            return
        }
        showHud(b, prefs.navHudX / 100f, prefs.navHudY / 100f)
    }

    /** Renders the card (near the maneuver) or the chip in the current colors. */
    private fun draw(
        app: Context,
        prefs: Prefs,
        s: State,
        near: Boolean,
        stale: Boolean,
        street: Boolean,
        eta: String,
    ): Bitmap? {
        val green = prefs.navHudGreen
        // Google Maps' colors, but swapped: Google darkens its card by day for contrast with the bright map; over video
        // a light card at night glares, so here the teal card is for day and the near-black one for night
        card =
            if (!green) {
                GREY
            } else if (s.night) {
                GREEN
            } else {
                TEAL
            }
        chipColor =
            if (!green) {
                GREEN_CHIP
            } else if (s.night) {
                GREEN_CHIP
            } else {
                TEAL_CHIP
            }
        secondary =
            if (!green) {
                SECONDARY
            } else if (s.night) {
                SECONDARY_ON_GREEN
            } else {
                SECONDARY_ON_TEAL
            }
        fonts(app)
        return if (near) {
            render(app, s, street, eta, prefs.navHudBar)
        } else {
            renderChip(app, s, stale, eta, street, prefs.navHudBar)
        }
    }

    /**
     * Sends [NavShare.ACTION_NAV] to apps that draw the hint themselves: [s] (null: the route ended), and [b] as PNG when
     * it changes or every [IMAGE_REPEAT_MS] (an app that comes in front later gets it too).
     */
    private fun share(
        app: Context,
        prefs: Prefs,
        s: State?,
        near: Boolean,
        stale: Boolean,
        b: Bitmap?,
    ) {
        val i = Intent(NavShare.ACTION_NAV).putExtra("active", s != null)
        sentActive = s != null
        if (s != null) {
            i
                .putExtra("near", near)
                .putExtra("stale", stale)
                .putExtra("rerouting", s.rerouting)
                .putExtra("maneuver", s.maneuver)
                .putExtra("exit", s.exit)
                .putExtra("angle", s.angle)
                .putExtra("meters", s.meters)
                .putExtra("seconds", s.seconds)
                .putExtra("distance", distance(app, s))
                .putExtra("road", s.road)
                .putExtra("cue", s.cue)
                .putExtra("lanes", s.lanes.filter { it and 0xffff != 0 }.toIntArray())
                .putExtra("then", s.then)
                .putExtra("then_exit", s.thenExit)
                .putExtra("eta", etaTime(app, s))
                .putExtra("arrival_seconds", s.arrivalSeconds)
                .putExtra("night", s.night)
            val now = SystemClock.elapsedRealtime()
            if (b != null && (b !== sentPicture || now - sentAt >= IMAGE_REPEAT_MS)) {
                val png = java.io.ByteArrayOutputStream()
                b.compress(Bitmap.CompressFormat.PNG, 100, png)
                i
                    .putExtra(Overlay.EXTRA_IMAGE, png.toByteArray())
                    .putExtra(Overlay.EXTRA_X, prefs.navHudX / 100f)
                    .putExtra(Overlay.EXTRA_Y, prefs.navHudY / 100f)
                sentPicture = b
                sentAt = now
            }
        } else {
            sentPicture = null
        }
        Overlay.broadcast(app, i)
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
        key = null
        picture = null
        hideOwn()
    }

    /** Takes the proxy's own overlay off (an app draws the hint), keeping the rendering for apps. */
    private fun hideOwn() {
        main.removeCallbacks(keepAlive)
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
            t == TYPE_DESTINATION || t in TYPE_DESTINATION_STRAIGHT..42 -> {
                "⚑"
            }

            t == TYPE_STRAIGHT || t == TYPE_DEPART || t == TYPE_NAME_CHANGE -> {
                "↑"
            }

            t in 30..35 || t in 43..46 -> {
                (if (t == 32 || t == 33 || t == 43 || t == 44) "↻" else "↺") + (if (exit > 0) exit else "")
            }

            t == 11 || t == 19 -> {
                "↶"
            }

            t == 12 || t == 20 -> {
                "↷"
            }

            // KEEP_LEFT, *_LEFT: odd values from 3 to 27
            t in 3..27 && t % 2 == 1 -> {
                "↰"
            }

            t in 4..28 && t % 2 == 0 -> {
                "↱"
            }

            else -> {
                "↑"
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

    /** Plays the chosen Google Maps sound once per maneuver, when its card first appears (if enabled). */
    private fun chime(
        ctx: Context,
        prefs: Prefs,
        s: State,
    ) {
        val step = "${s.maneuver}|${s.exit}|${s.road}"
        if (step == soundFor) return
        soundFor = step
        if (prefs.navHudSound) NavSound.play(ctx, prefs.navHudSoundName)
    }

    /** The bare arrival time ("19:09") for the chip; empty if unknown. */
    private fun etaTime(
        ctx: Context,
        s: State,
    ): String =
        if (s.arrivalSeconds > 0) {
            DateFormat.getTimeFormat(ctx).format(Date(s.at + s.arrivalSeconds * 1000L))
        } else {
            s.eta.trim()
        }

    private fun distance(
        ctx: Context,
        s: State,
    ): String {
        val v =
            s.value.ifEmpty {
                return if (s.meters < 0) {
                    // Unknown yet
                    "—"
                } else if (s.meters >= 1000) {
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
        val icon = app?.let { a -> GoogleFonts.maneuverName(s.maneuver, s.angle)?.let { GoogleFonts.icon(a, it) } }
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
        // The cue often repeats the road and adds where it leads ("... Toward DN2 E60 ..."): only that rest, as Maps shows
        val cue = if (street) cueRest(s.road.trim(), s.cue.trim()) else ""
        val lanes = s.lanes.filter { it and 0xffff != 0 }
        return if (bar) {
            renderBar(viewW, viewH, s, dist, then, road, eta, lanes)
        } else {
            renderColumn(viewH, s, dist, if (s.then > 0) ctx.getString(R.string.hud_next) else "", road, cue, eta, lanes)
        }
    }

    /** What [cue] adds to [road]: empty if it only repeats it. */
    private fun cueRest(
        road: String,
        cue: String,
    ): String =
        when {
            cue.isEmpty() || cue == road -> ""
            road.isNotEmpty() && cue.startsWith(road) -> cue.substring(road.length).trim()
            else -> cue
        }

    /**
     * The card near a maneuver, laid out like Google Maps' own: lanes in a row across the top, then the turn on the left
     * and, beside it, the distance, the street (up to two lines), where it leads (road numbers as shields) and the arrival
     * time; below it, as Maps does, a darker tab "Then" with the next maneuver's icon.
     */
    private fun renderColumn(
        viewH: Int,
        s: State,
        dist: String,
        then: String,
        road: String,
        cue: String,
        eta: String,
        lanes: List<Int>,
    ): Bitmap {
        val u = (viewH * 0.16f).coerceIn(64f, 260f) // the turn row's height
        val pad = u * 0.12f
        val margin = u * 0.15f
        val maxW = u * 3.2f
        val big = paint(u * 0.42f, bold)
        val roadP = paint(u * 0.24f, medium)
        val cueP = paint(u * 0.2f, regular, secondary)
        val etaP = paint(u * 0.2f, regular, secondary)
        val chipP = paint(u * 0.22f, medium)
        val icon = u - 2 * pad
        val textX = pad + icon + pad
        val textMax = maxW - textX - pad
        val roadLines = wrapRich(road, roadP, textMax, 2)
        val laneH = u * 0.42f
        val laneW = laneH * 1.15f
        val w =
            minOf(
                maxW,
                maxOf(
                    // +2: the distance is then never ellipsized by a float rounding when this row sets the width
                    textX + big.measureText(dist) + pad + 2f,
                    lanes.size * laneW + 2 * pad,
                    roadLines.maxOfOrNull { textX + minOf(richWidth(it, roadP), textMax) + pad } ?: 0f,
                    if (cue.isEmpty()) 0f else textX + richWidth(cue, cueP) + pad,
                    if (eta.isEmpty()) 0f else textX + etaP.measureText(eta) + pad,
                ),
            )
        val lanesH = if (lanes.isEmpty()) 0f else laneH + pad
        val textH =
            big.fontSpacing + roadLines.size * roadP.fontSpacing + (if (cue.isEmpty()) 0f else cueP.fontSpacing) +
                (if (eta.isEmpty()) 0f else etaP.fontSpacing)
        val bodyH = maxOf(u, textH + 2 * pad)
        val h = lanesH + bodyH
        val chipH = if (then.isEmpty()) 0f else chipP.fontSpacing + pad
        val chipIcon = chipP.textSize * 1.15f
        val chipW = if (then.isEmpty()) 0f else pad + chipP.measureText(then) + pad * 0.6f + chipIcon + pad
        // A margin on every side: the card keeps off the screen's edges wherever it is placed
        val bmp =
            Bitmap.createBitmap(
                (2 * margin + maxOf(w, chipW)).toInt() + 1,
                (2 * margin + h + chipH).toInt() + 1,
                Bitmap.Config.ARGB_8888,
            )
        val c = Canvas(bmp)
        val box = RectF(margin, margin, margin + w, margin + h)
        val radius = u * 0.18f
        // With the tab, the card's bottom left corner is square: the tab continues it
        val r = radius
        val bl = if (then.isEmpty()) r else 0f
        c.drawPath(Path().apply { addRoundRect(box, floatArrayOf(r, r, r, r, r, r, bl, bl), Path.Direction.CW) }, fill(card))

        // Lanes across the top, evenly spread, the recommended ones bright
        if (lanes.isNotEmpty()) {
            val slot = minOf(laneW * 1.4f, (w - 2 * pad) / lanes.size)
            var x = box.left + (w - slot * lanes.size) / 2
            for (l in lanes) {
                drawLane(c, RectF(x, box.top + pad, x + slot, box.top + pad + laneH), l)
                x += slot
            }
        }

        // The turn, centered on the body; the text beside it
        val bodyTop = box.top + lanesH
        drawTurn(c, s, RectF(box.left + pad, bodyTop + (bodyH - icon) / 2, box.left + pad + icon, bodyTop + (bodyH + icon) / 2))
        val tx = box.left + textX
        val tw = box.right - pad - tx
        var y = bodyTop + (bodyH - textH) / 2
        c.drawText(ellipsize(dist, big, tw), tx, y - big.fontMetrics.ascent, big)
        y += big.fontSpacing
        for (t in roadLines) {
            drawRich(c, t, tx, y - roadP.fontMetrics.ascent, roadP, tw)
            y += roadP.fontSpacing
        }
        if (cue.isNotEmpty()) {
            drawRich(c, cue, tx, y - cueP.fontMetrics.ascent, cueP, tw)
            y += cueP.fontSpacing
        }
        if (eta.isNotEmpty()) c.drawText(ellipsize(eta, etaP, tw), tx, y - etaP.fontMetrics.ascent, etaP)

        // The "Then" tab under the card: the word and the next maneuver's icon (Maps' own, else a glyph)
        if (then.isNotEmpty()) {
            val chip = RectF(box.left, box.bottom, box.left + chipW, box.bottom + chipH)
            c.drawPath(Path().apply { addRoundRect(chip, floatArrayOf(0f, 0f, 0f, 0f, r, r, r, r), Path.Direction.CW) }, fill(chipColor))
            val base = chip.centerY() - (chipP.fontMetrics.ascent + chipP.fontMetrics.descent) / 2
            c.drawText(then, chip.left + pad, base, chipP)
            val ix = chip.left + pad + chipP.measureText(then) + pad * 0.6f
            val ir = RectF(ix, chip.centerY() - chipIcon / 2, ix + chipIcon, chip.centerY() + chipIcon / 2)
            val app = Overlay.app
            val next = app?.let { a -> GoogleFonts.maneuverName(s.then)?.let { GoogleFonts.icon(a, it) } }
            if (next != null) {
                next.setTint(Color.WHITE)
                next.setBounds(ir.left.toInt(), ir.top.toInt(), ir.right.toInt(), ir.bottom.toInt())
                next.draw(c)
            } else {
                c.drawCentered(glyph(s.then, s.thenExit), ir.left, ir.centerY(), chipP)
            }
        }
        return bmp
    }

    /**
     * The chip between maneuvers: the next turn small and its distance (and the arrival time, if chosen), at the card's
     * place, so the card grows out of it. Stale data dims it and adds a "!"; while rerouting it says so.
     */
    private fun renderChip(
        ctx: Context,
        s: State,
        stale: Boolean,
        eta: String,
        street: Boolean,
        bar: Boolean,
    ): Bitmap {
        val viewH = Overlay.viewHeight.takeIf { it > 0 } ?: 720
        val u = (viewH * 0.16f).coerceIn(64f, 260f)
        val hm = if (bar) (viewH * 0.085f).coerceIn(40f, 140f) else u * 0.5f
        val pad = hm * 0.18f
        // The card's margin, so both line up at the same edge
        val margin = if (bar) 0f else u * 0.15f
        val icon = hm - 2 * pad
        val text = if (s.rerouting) ctx.getString(R.string.hud_rerouting) else distance(ctx, s)
        val dim = stale || s.rerouting
        val big = paint(hm * 0.5f, bold, if (dim) secondary else Color.WHITE)
        val etaP = paint(hm * 0.38f, regular, secondary)
        // The road's number as a shield, as Maps' "45 km to [A7]": where the next maneuver leads
        val roadNo = if (street && !s.rerouting) s.road.split(' ').firstOrNull { shield(it) != null } ?: "" else ""
        val shP = paint(hm * 0.4f, medium)
        val roadW = if (roadNo.isEmpty()) 0f else richWidth(roadNo, shP)
        val warnW = if (stale) hm * 0.62f else 0f
        val turnW = if (s.rerouting) 0f else icon + pad
        val w =
            pad + turnW + big.measureText(text) + (if (roadNo.isEmpty()) 0f else pad + roadW) +
                (if (eta.isEmpty()) 0f else pad + etaP.measureText(eta)) +
                (if (stale) pad * 0.6f + warnW else 0f) + pad
        val bmp = Bitmap.createBitmap((2 * margin + w).toInt() + 1, (2 * margin + hm).toInt() + 1, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val box = RectF(margin, margin, margin + w, margin + hm)
        val bg = if (dim) Color.argb(Color.alpha(card) * 2 / 3, Color.red(card), Color.green(card), Color.blue(card)) else card
        c.drawRoundRect(box, hm * 0.3f, hm * 0.3f, fill(bg))
        var x = box.left + pad
        if (!s.rerouting) {
            val r = RectF(x, box.top + pad, x + icon, box.top + pad + icon)
            if (dim) c.saveLayerAlpha(r, 150)
            drawTurn(c, s, r)
            if (dim) c.restore()
            x += icon + pad
        }
        // One baseline for both, the distance's (centered): centering each by its own size would misalign them
        val base = box.centerY() - (big.fontMetrics.ascent + big.fontMetrics.descent) / 2
        c.drawText(text, x, base, big)
        x += big.measureText(text)
        if (roadNo.isNotEmpty()) {
            x += pad
            drawRich(c, roadNo, x, base, shP, roadW + 1f)
            x += roadW
        }
        if (eta.isNotEmpty()) {
            x += pad
            c.drawText(eta, x, base, etaP)
            x += etaP.measureText(eta)
        }
        if (stale) {
            // An amber disc with "!": the phone stopped sending navigation data
            x += pad * 0.6f
            val r = warnW / 2
            c.drawCircle(x + r, box.centerY(), r, fill(Color.rgb(251, 188, 4)))
            val wp = paint(warnW * 0.8f, bold, Color.BLACK).apply { textAlign = Paint.Align.CENTER }
            c.drawCentered("!", x + r, box.centerY(), wp)
        }
        return bmp
    }

    // Road numbers drawn as shields, like Google Maps: E-roads and motorways (A3) green, Romanian national roads (DN) red
    // with the number.
    // Others stay text until seen how Maps shows them.
    private val ROAD_E = Regex("E\\d{1,3}")
    private val ROAD_A = Regex("A\\d{1,3}")
    private val ROAD_DN = Regex("DN(\\d{1,3}[A-Z]?)")

    private class Shield(
        val label: String,
        val color: Int,
        // A shield's outline (flat top, rounded bottom), as Maps draws national roads; else a rounded rectangle
        val badge: Boolean = false,
    )

    private fun shield(word: String): Shield? =
        when {
            ROAD_E.matches(word) || ROAD_A.matches(word) -> Shield(word, Color.rgb(30, 123, 58))
            ROAD_DN.matches(word) -> Shield(ROAD_DN.matchEntire(word)!!.groupValues[1], Color.rgb(198, 40, 40), badge = true)
            else -> null
        }

    private fun shieldWidth(
        sh: Shield,
        p: Paint,
    ) = p.measureText(sh.label) + p.textSize * 0.5f

    private fun richWidth(
        text: String,
        p: Paint,
    ): Float {
        val space = p.measureText(" ")
        return text
            .split(' ')
            .filter { it.isNotEmpty() }
            .sumOf { w ->
                (shield(w)?.let { shieldWidth(it, p) } ?: p.measureText(w)).toDouble()
            }.toFloat() + space * (text.split(' ').count { it.isNotEmpty() } - 1).coerceAtLeast(0)
    }

    /** Up to [maxLines] lines of [text] by words, measured with shields; the last one takes the rest (drawn ellipsized). */
    private fun wrapRich(
        text: String,
        p: Paint,
        max: Float,
        maxLines: Int,
    ): List<String> {
        val lines = ArrayList<String>()
        var cur = ""
        for (w in text.split(' ').filter { it.isNotEmpty() }) {
            val cand = if (cur.isEmpty()) w else "$cur $w"
            if (cur.isEmpty() || lines.size == maxLines - 1 || richWidth(cand, p) <= max) {
                cur = cand
            } else {
                lines += cur
                cur = w
            }
        }
        if (cur.isNotEmpty()) lines += cur
        return lines
    }

    /** One line of [text] at [baseline], road numbers as shields, ellipsized within [max]. */
    private fun drawRich(
        c: Canvas,
        text: String,
        x0: Float,
        baseline: Float,
        p: Paint,
        max: Float,
    ) {
        val space = p.measureText(" ")
        val ell = p.measureText("…")
        val fm = p.fontMetrics
        var x = x0
        val words = text.split(' ').filter { it.isNotEmpty() }
        for (word in words) {
            val sh = shield(word)
            val ww = sh?.let { shieldWidth(it, p) } ?: p.measureText(word)
            if (x + ww > x0 + max) {
                // No room for this word: what fits of it, else just the ellipsis
                val room = x0 + max - x
                if (sh == null && room > ell * 2) c.drawText(ellipsize(word, p, room), x, baseline, p) else c.drawText("…", x, baseline, p)
                return
            }
            if (sh != null) {
                val r = RectF(x, baseline + fm.ascent * 0.9f, x + ww, baseline + fm.descent * 0.9f)
                val rad = p.textSize * 0.18f
                val outline =
                    Path().apply {
                        if (sh.badge) {
                            // Flat top with rounded corners, straight sides, then curving in to a point at the bottom
                            val side = r.top + r.height() * 0.55f
                            moveTo(r.left, r.top + rad)
                            quadTo(r.left, r.top, r.left + rad, r.top)
                            lineTo(r.right - rad, r.top)
                            quadTo(r.right, r.top, r.right, r.top + rad)
                            lineTo(r.right, side)
                            quadTo(r.right, r.bottom - r.height() * 0.1f, r.centerX(), r.bottom)
                            quadTo(r.left, r.bottom - r.height() * 0.1f, r.left, side)
                            close()
                        } else {
                            addRoundRect(r, rad, rad, Path.Direction.CW)
                        }
                    }
                c.drawPath(outline, fill(sh.color))
                c.drawPath(
                    outline,
                    fill(Color.argb(170, 255, 255, 255)).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = p.textSize * 0.06f
                    },
                )
                val sp =
                    Paint(p).apply {
                        color = Color.WHITE
                        typeface = medium
                    }
                c.drawText(sh.label, x + p.textSize * 0.25f, baseline, sp)
            } else {
                c.drawText(word, x, baseline, p)
            }
            x += ww + space
        }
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
            val lw = laneH * 1.15f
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

    /**
     * Google Maps' lane icon for a direction: alone a lane gets the full icon; with others, straight and slight ones are
     * tall and turns short, so that all of them branch off one stem. [Pair.second]: where the icon's stem is, as a share
     * of its width (the icons point right; left ones are mirrored).
     */
    private fun laneIcon(
        shape: Int,
        combined: Boolean,
    ): Pair<String, Float>? =
        when (shape) {
            // Straight is always the tall one: as in Maps, every straight arrow of the row has one height
            1 -> "lane_straight_tall" to 0.5f

            2, 3 -> (if (combined) "lane_slight_tall" else "lane_slight") to 0.25f

            4, 5 -> (if (combined) "lane_normal_short" else "lane_normal") to 0.25f

            6, 7 -> if (combined) "lane_sharp_short" to 0.375f else "lane_sharp" to 0.25f

            8, 9 -> if (combined) "lane_uturn_short" to 0.375f else "lane_uturn" to 0.25f

            else -> null
        }

    /** One lane, its directions branching off one stem at [r]'s center: every allowed one dim, the recommended white. */
    private fun drawLane(
        c: Canvas,
        r: RectF,
        lane: Int,
    ) {
        val hl = lane ushr 16
        val shapes = (1..9).filter { lane and (1 shl it) != 0 }
        val combined = shapes.size > 1
        val p =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = r.height() * 0.09f
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
        val app = Overlay.app
        // Dim first, so recommended arrows are drawn on top
        for (pass in 0..1) {
            for (shape in shapes) {
                val on = hl and (1 shl shape) != 0
                if (on != (pass == 1)) continue
                val color = if (on) Color.WHITE else Color.argb(110, 255, 255, 255)
                // Google Maps' lane icon if available, else a drawn arrow
                val g = laneIcon(shape, combined)
                val icon = if (app != null && g != null) GoogleFonts.icon(app, g.first) else null
                if (icon != null && g != null && icon.intrinsicWidth > 0 && icon.intrinsicHeight > 0) {
                    icon.setTint(color)
                    val ih = r.height()
                    val iw = ih * icon.intrinsicWidth / icon.intrinsicHeight
                    // Left directions (even shapes) are the right-pointing icons mirrored: their stem moves to 1 - share
                    val mirror = shape % 2 == 0
                    val stem = (if (mirror) 1 - g.second else g.second) * iw
                    val left = r.centerX() - stem
                    icon.setBounds(left.toInt(), r.top.toInt(), (left + iw).toInt(), r.bottom.toInt())
                    c.save()
                    if (mirror) c.scale(-1f, 1f, left + iw / 2, r.centerY())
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
