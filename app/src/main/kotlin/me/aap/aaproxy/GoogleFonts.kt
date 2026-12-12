package me.aap.aaproxy

import android.content.Context
import android.content.res.Resources
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.ZipFile

/**
 * Google Sans and Google Maps' maneuver/lane icons, as Maps draws its navigation cards: read at run time from the
 * Google Maps installed on the phone
 * (its APK carries Google Sans, Google Sans Medium, Google Sans Text ... under obfuscated names, so they are found by
 * their name table). Nothing is bundled: without Google Maps the HUD falls back to the system font.
 */
object GoogleFonts {
    private const val MAPS = "com.google.android.apps.maps"
    private const val MAX_FONT = 4 shl 20

    @Volatile private var cache: Map<String, Typeface>? = null

    /** The family (e.g. "Google Sans Medium"), or null if unavailable. */
    fun get(
        ctx: Context,
        family: String,
    ): Typeface? = (cache ?: load(ctx).also { cache = it })[family]

    private fun load(ctx: Context): Map<String, Typeface> =
        try {
            val app = ctx.packageManager.getApplicationInfo(MAPS, 0)
            val dir = File(ctx.cacheDir, "google-fonts").apply { mkdirs() }
            val out = HashMap<String, Typeface>()
            ZipFile(app.sourceDir).use { z ->
                for (e in z.entries()) {
                    if (!e.name.endsWith(".ttf") || e.size !in 1..MAX_FONT.toLong()) continue
                    val bytes = z.getInputStream(e).use { it.readBytes() }
                    val family = family(bytes) ?: continue
                    if (!family.startsWith("Google Sans") || family in out) continue
                    val f = File(dir, family.replace(' ', '_') + ".ttf")
                    f.writeBytes(bytes)
                    out[family] = Typeface.createFromFile(f)
                }
            }
            Log.i(TAG, "HUD fonts from Google Maps: ${out.keys.sorted()}")
            out
        } catch (e: Exception) {
            Log.w(TAG, "HUD: Google Sans unavailable, using the system font", e)
            emptyMap()
        }

    // Maps' own resources, for its maneuver and lane icons (plain black vectors, no theme attributes)
    @Volatile private var res: Resources? = null
    private val icons = HashMap<String, Drawable.ConstantState?>()

    /** A Google Maps drawable by name (e.g. "maneuver_turn_normal_left"), new and mutable; null if unavailable. */
    fun icon(
        ctx: Context,
        name: String,
    ): Drawable? {
        val state =
            synchronized(icons) {
                icons.getOrPut(name) {
                    try {
                        val r = res ?: ctx.packageManager.getResourcesForApplication(MAPS).also { res = it }
                        val id = r.getIdentifier(name, "drawable", MAPS)
                        if (id == 0) null else r.getDrawable(id, null)?.constantState
                    } catch (e: Exception) {
                        Log.w(TAG, "HUD: Google Maps icon $name unavailable", e)
                        null
                    }
                }
            }
        return state?.newDrawable()?.mutate()
    }

    /** Google Maps' icon for a `NavigationManeuver.NavigationType`; null for types it has none for (ferries). */
    fun maneuverName(
        type: Int,
        angle: Int = 0,
    ): String? {
        val side = if (type % 2 == 1) "left" else "right"
        return when (type) {
            1 -> "maneuver_depart"

            2 -> "maneuver_name_change"

            3, 4 -> "maneuver_keep_$side"

            5, 6 -> "maneuver_turn_slight_$side"

            7, 8 -> "maneuver_turn_normal_$side"

            9, 10 -> "maneuver_turn_sharp_$side"

            11, 12 -> "maneuver_u_turn_$side"

            13, 14 -> "maneuver_on_ramp_slight_$side"

            15, 16 -> "maneuver_on_ramp_normal_$side"

            17, 18 -> "maneuver_on_ramp_sharp_$side"

            19, 20 -> "maneuver_on_ramp_u_turn_$side"

            21, 22 -> "maneuver_off_ramp_slight_$side"

            23, 24 -> "maneuver_off_ramp_normal_$side"

            25, 26 -> "maneuver_fork_$side"

            27, 28 -> "maneuver_merge_$side"

            29 -> "maneuver_merge"

            // Right-hand traffic: counterclockwise
            30 -> "maneuver_roundabout_enter_ccw"

            31 -> "maneuver_roundabout_exit_ccw"

            32 -> "maneuver_roundabout_enter_and_exit_cw"

            33 -> roundaboutByAngle("cw", angle)

            34 -> "maneuver_roundabout_enter_and_exit_ccw"

            35 -> roundaboutByAngle("ccw", angle)

            // androidx.car.app numbering past 42
            43 -> "maneuver_roundabout_enter_cw"

            44 -> "maneuver_roundabout_exit_cw"

            45 -> "maneuver_roundabout_enter_ccw"

            46 -> "maneuver_roundabout_exit_ccw"

            36 -> "maneuver_straight"

            39 -> "maneuver_destination"

            40 -> "maneuver_destination_straight"

            41 -> "maneuver_destination_left"

            42 -> "maneuver_destination_right"

            else -> null
        }
    }

    /**
     * Maps' roundabout icon for the exit [angle] (degrees travelled around it): in 45° steps from a sharp turn just after
     * the entry, through straight at 180°, to a U-turn at 360°; counterclockwise ([dir] "ccw", right-hand traffic) the
     * early exits are on the right, clockwise on the left. No angle: the generic icon.
     */
    private fun roundaboutByAngle(
        dir: String,
        angle: Int,
    ): String {
        val base = "maneuver_roundabout_enter_and_exit_$dir"
        if (angle <= 0) return base
        val near = if (dir == "ccw") "right" else "left"
        val far = if (dir == "ccw") "left" else "right"
        val turn =
            when (((angle + 22) / 45).coerceIn(1, 8)) {
                1 -> "sharp_$near"
                2 -> "normal_$near"
                3 -> "slight_$near"
                4 -> "straight"
                5 -> "slight_$far"
                6 -> "normal_$far"
                7 -> "sharp_$far"
                else -> "u_turn"
            }
        return "${base}_$turn"
    }

    /** Family name (name ID 1, Windows platform) from a TrueType/OpenType font; null if not found. */
    private fun family(font: ByteArray): String? {
        val b = ByteBuffer.wrap(font)
        if (font.size < 12) return null
        val tables = b.getShort(4).toInt() and 0xffff
        for (i in 0 until tables) {
            val rec = 12 + 16 * i
            if (rec + 16 > font.size) return null
            if (String(font, rec, 4, Charsets.US_ASCII) != "name") continue
            val off = b.getInt(rec + 8)
            if (off < 0 || off + 6 > font.size) return null
            val count = b.getShort(off + 2).toInt() and 0xffff
            val strings = off + (b.getShort(off + 4).toInt() and 0xffff)
            for (j in 0 until count) {
                val r = off + 6 + 12 * j
                if (r + 12 > font.size) return null
                val platform = b.getShort(r).toInt()
                val nameId = b.getShort(r + 6).toInt()
                if (platform != 3 || nameId != 1) continue
                val len = b.getShort(r + 8).toInt() and 0xffff
                val at = strings + (b.getShort(r + 10).toInt() and 0xffff)
                if (at + len > font.size) return null
                return String(font, at, len, Charsets.UTF_16BE)
            }
        }
        return null
    }
}
