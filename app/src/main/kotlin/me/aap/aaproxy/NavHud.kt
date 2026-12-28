package me.aap.aaproxy

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.icu.text.MeasureFormat
import android.icu.text.NumberFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.os.Handler
import android.os.Looper
import android.text.TextPaint
import android.text.TextUtils
import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import me.aap.aaproxy.proto.NavEvents.NavigationDistance.DistanceUnits
import me.aap.aaproxy.proto.NavEvents.NavigationManeuver.NavigationType

private const val NEAR_METERS = 500
private const val NEAR_SECONDS = 60L

/** What the card shows; equal hints look the same. */
internal data class Hint(
	/** A [NavigationType] number. */
	val maneuver: Int,
	val exit: Int?,
	/** In [unit]s, a [DistanceUnits] number; null if none to show. */
	val distance: Double?,
	val unit: Int,
	val road: String?
)

/** The hint for [g]; null if its maneuver is not near, by time (earlier at speed) or by distance (also when stopped). */
internal fun hint(g: Guidance): Hint? {
	val t = g.turn
	val p = g.progress
	if (g.rerouting || t == null) return null
	val road = t.road ?: t.cue
	// The start of the route: Google Maps sends it with a distance of 0 until the car moves, only the way is of use
	if (t.maneuver == NavigationType.DEPART_VALUE) return road?.let { Hint(t.maneuver, null, null, 0, it) }
	if (p == null) return null
	val m = p.meters
	val s = p.seconds
	// Without either the distance is only text for the driver to judge
	val near = (m == null && s == null) || (m != null && m <= NEAR_METERS) || (s != null && s in 1..NEAR_SECONDS)
	if (!near) return null
	val shown = p.display?.replace(',', '.')?.toDoubleOrNull()?.takeIf {
		p.unit != DistanceUnits.UNKNOWN_DISTANCE_UNIT_VALUE
	}
	return when {
		shown != null -> Hint(t.maneuver, t.exit, shown, p.unit, road)
		m == null -> null
		m < 1000 -> Hint(t.maneuver, t.exit, m.toDouble(), DistanceUnits.METERS_VALUE, road)
		else -> Hint(t.maneuver, t.exit, m / 1000.0, DistanceUnits.KILOMETERS_P1_VALUE, road)
	}
}

/** Where a turn leads, in degrees from straight ahead, negative to the left; null if [maneuver] is not a plain turn. */
internal fun turnAngle(maneuver: Int): Int? {
	// From KEEP_LEFT to MERGE_RIGHT each left maneuver is odd and its right one follows
	val right = maneuver % 2 == 0
	val angle =
		when (if (right) maneuver - 1 else maneuver) {
			NavigationType.KEEP_LEFT_VALUE, NavigationType.TURN_SLIGHT_LEFT_VALUE, NavigationType.ON_RAMP_SLIGHT_LEFT_VALUE,
			NavigationType.OFF_RAMP_SLIGHT_LEFT_VALUE, NavigationType.FORK_LEFT_VALUE, NavigationType.MERGE_LEFT_VALUE -> 45

			NavigationType.TURN_NORMAL_LEFT_VALUE, NavigationType.ON_RAMP_NORMAL_LEFT_VALUE,
			NavigationType.OFF_RAMP_NORMAL_LEFT_VALUE -> 90

			NavigationType.TURN_SHARP_LEFT_VALUE, NavigationType.ON_RAMP_SHARP_LEFT_VALUE -> 135

			NavigationType.U_TURN_LEFT_VALUE, NavigationType.ON_RAMP_U_TURN_LEFT_VALUE -> 180

			else -> return when (maneuver) {
				NavigationType.DEPART_VALUE, NavigationType.NAME_CHANGE_VALUE, NavigationType.STRAIGHT_VALUE,
				NavigationType.MERGE_SIDE_UNSPECIFIED_VALUE -> 0

				else -> null
			}
		}
	return if (right) angle else -angle
}

/** Draws the next maneuver over the car's video when it is near, from the session's [NavReceiver]. Main thread. */
internal object NavHud {
	// After this long without a message (Google Maps sends one every second, changed or not) the card would be stale
	private const val SILENT_MS = 15_000L
	private const val CHECK_MS = 5_000L

	// Over video the light card is for the day: at night it would glare
	private val DAY = Color.argb(185, 10, 120, 110)
	private val NIGHT = Color.argb(185, 1, 27, 23)

	private data class Look(val hint: Hint, val night: Boolean, val viewHeight: Int)

	private val main = Handler(Looper.getMainLooper())
	private val refresh = Runnable(::update)

	@Volatile
	private var night = false
	private var look: Look? = null

	/** Any thread: the state may have changed. */
	fun changed() {
		main.post(refresh)
	}

	/** Session thread. */
	fun night(on: Boolean) {
		night = on
		changed()
	}

	/** Session thread: the session ended; the next car may not report its night mode. */
	fun reset() = night(false)

	private fun update() {
		main.removeCallbacks(refresh)
		val nav = Overlay.nav
		val g = nav?.guidance
		if (g != null) main.postDelayed(refresh, CHECK_MS)
		val l = g?.takeIf { nav.silentMs < SILENT_MS }?.let(::hint)?.let { Look(it, night, Overlay.viewHeight) }
		val img =
			when (l) {
				null -> null
				look -> Overlay.hint
				else -> Overlay.Image(draw(l), 0f, 0f, 0)
			}
		look = l
		Overlay.hint(img, g != null)
	}

	private fun text(size: Float, face: Typeface) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
		textSize = size
		typeface = face
		color = Color.WHITE
	}

	private fun draw(l: Look): Bitmap {
		val h = l.hint
		// The icon's side; everything else is relative to it
		val u = (l.viewHeight * 0.12f).coerceIn(48f, 200f)
		val pad = u * 0.2f
		val big = text(u * 0.55f, Typeface.DEFAULT_BOLD)
		val small = text(u * 0.32f, Typeface.DEFAULT)
		val dist = h.distance?.let { distance(it, h.unit) }
		val road = h.road?.let { TextUtils.ellipsize(it, small, u * 5f, TextUtils.TruncateAt.END).toString() }
		val w = 3 * pad + u + maxOf(dist?.let(big::measureText) ?: 0f, road?.let(small::measureText) ?: 0f)
		val distH = if (dist == null) 0f else big.fontSpacing
		val textH = distH + if (road == null) 0f else small.fontSpacing
		val box = RectF(pad, pad, pad + w, pad + 2 * pad + maxOf(u, textH))
		val bmp = Bitmap.createBitmap((box.right + pad).toInt(), (box.bottom + pad).toInt(), Bitmap.Config.ARGB_8888)
		val c = Canvas(bmp)
		c.drawRoundRect(box, pad, pad, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (l.night) NIGHT else DAY })
		val top = box.centerY() - u / 2
		maneuver(c, h, RectF(box.left + pad, top, box.left + pad + u, top + u))
		val x = box.left + 2 * pad + u
		val y = box.centerY() - textH / 2
		if (dist != null) c.drawText(dist, x, y - big.fontMetrics.ascent, big)
		if (road != null) c.drawText(road, x, y + distH - small.fontMetrics.ascent, small)
		return bmp
	}

	private fun distance(value: Double, units: Int): String {
		val unit =
			when (units) {
				DistanceUnits.KILOMETERS_VALUE, DistanceUnits.KILOMETERS_P1_VALUE -> MeasureUnit.KILOMETER
				DistanceUnits.MILES_VALUE, DistanceUnits.MILES_P1_VALUE -> MeasureUnit.MILE
				DistanceUnits.FEET_VALUE -> MeasureUnit.FOOT
				DistanceUnits.YARDS_VALUE -> MeasureUnit.YARD
				else -> MeasureUnit.METER
			}
		val number = NumberFormat.getInstance().apply { maximumFractionDigits = 1 }
		return MeasureFormat
			.getInstance(Locale.getDefault(), MeasureFormat.FormatWidth.SHORT, number)
			.format(Measure(value, unit))
	}

	private fun maneuver(c: Canvas, h: Hint, r: RectF) {
		val u = r.width()
		val cx = r.centerX()
		val cy = r.centerY()
		val line =
			Paint(Paint.ANTI_ALIAS_FLAG).apply {
				color = Color.WHITE
				style = Paint.Style.STROKE
				strokeWidth = u * 0.1f
				strokeCap = Paint.Cap.ROUND
				strokeJoin = Paint.Join.ROUND
			}
		val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
		val path = Path()
		val angle = turnAngle(h.maneuver)
		when {
			angle == 180 || angle == -180 -> {
				val side = if (angle > 0) 1 else -1
				val a = u * 0.2f
				path.moveTo(cx - side * a, r.bottom - u * 0.1f)
				path.lineTo(cx - side * a, cy - u * 0.1f)
				path.arcTo(RectF(cx - a, cy - u * 0.1f - a, cx + a, cy - u * 0.1f + a), if (side > 0) 180f else 0f, side * 180f)
				path.lineTo(cx + side * a, cy + u * 0.2f)
				path.head(cx + side * a, cy + u * 0.2f, PI / 2, u)
			}

			angle != null -> {
				// Clockwise from up to the canvas' clockwise from right
				val dir = Math.toRadians(angle - 90.0)
				// The bend is off the center, so that the turn fills the square
				val bx = cx - (u * 0.2f * cos(dir)).toFloat()
				val by = if (angle in -90..90) cy else cy - u * 0.25f
				val ex = bx + (u * 0.45f * cos(dir)).toFloat()
				val ey = by + (u * 0.4f * sin(dir)).toFloat()
				path.moveTo(bx, r.bottom - u * 0.1f)
				path.lineTo(bx, by)
				path.lineTo(ex, ey)
				path.head(ex, ey, atan2(ey - by, ex - bx).toDouble(), u)
			}

			h.maneuver in
				NavigationType.ROUNDABOUT_ENTER_VALUE..NavigationType.ROUNDABOUT_ENTER_AND_EXIT_CCW_WITH_ANGLE_VALUE -> {
				val a = u * 0.38f
				// From the entry at the bottom around to its side; a full circle if the direction is unknown
				val sweep =
					when (h.maneuver) {
						NavigationType.ROUNDABOUT_ENTER_AND_EXIT_CW_VALUE,
						NavigationType.ROUNDABOUT_ENTER_AND_EXIT_CW_WITH_ANGLE_VALUE -> 270f

						NavigationType.ROUNDABOUT_ENTER_AND_EXIT_CCW_VALUE,
						NavigationType.ROUNDABOUT_ENTER_AND_EXIT_CCW_WITH_ANGLE_VALUE -> -270f

						else -> 360f
					}
				path.addArc(RectF(cx - a, cy - a, cx + a, cy + a), 90f, sweep)
				if (sweep != 360f) path.head(if (sweep > 0) cx + a else cx - a, cy, PI / 2, u * 0.75f)
				h.exit?.let {
					val t = text(u * 0.36f, Typeface.DEFAULT_BOLD).apply { textAlign = Paint.Align.CENTER }
					c.drawText(it.toString(), cx, cy - (t.fontMetrics.ascent + t.fontMetrics.descent) / 2, t)
				}
			}

			h.maneuver in NavigationType.DESTINATION_VALUE..NavigationType.DESTINATION_RIGHT_VALUE -> {
				path.addCircle(cx, cy, u * 0.35f, Path.Direction.CW)
				c.drawCircle(cx, cy, u * 0.15f, dot)
			}

			// Unknown, a ferry, a later one: no direction to show
			else -> c.drawCircle(cx, cy, u * 0.15f, dot)
		}
		c.drawPath(path, line)
	}

	/** An arrowhead at ([x], [y]) pointing to [dir] radians, clockwise from right. */
	private fun Path.head(x: Float, y: Float, dir: Double, u: Float) {
		for (side in intArrayOf(-1, 1)) {
			val a = dir + PI + side * PI / 4
			moveTo(x, y)
			lineTo(x + (u * 0.2f * cos(a)).toFloat(), y + (u * 0.2f * sin(a)).toFloat())
		}
	}
}
