package me.aap.aaproxy

import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import android.content.Context
import androidx.core.content.edit
import java.io.File
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** Copies the certificates bundled in `assets/certs` into `filesDir/certs`; the core reads them from disk. */
fun Context.installCerts(): File =
    File(filesDir, "certs").apply {
        deleteRecursively()
        mkdirs()
        assets.list("certs")?.forEach { n ->
            assets.open("certs/$n").use { i -> File(this, n).outputStream().use { i.copyTo(it) } }
        }
    }

fun Context.carAssociation(mac: String): AssociationInfo? =
    getSystemService(CompanionDeviceManager::class.java)
        .myAssociations
        .find { mac.equals(it.deviceMacAddress?.toString(), true) }

class Prefs(
    ctx: Context,
) {
    private val sp = ctx.getSharedPreferences("aaproxy", Context.MODE_PRIVATE)

    var carAddress: String?
        get() = sp.getString("carAddress", null)
        set(v) = sp.edit { putString("carAddress", v) }

    // host:port of the test head unit (Diagnostics); used only by "Start test session"
    var testHeadUnit: String
        get() = sp.getString("testHeadUnit", null) ?: "127.0.0.1:5000"
        set(v) = sp.edit { putString("testHeadUnit", v) }

    // Who a test session presents the head unit as (core PRESETS): 0 as is, 1 RAV4, 2 RAV4 car only, 3 RAV4 head unit only
    var testIdentity: Int
        get() = sp.getInt("testIdentity", 0)
        set(v) = sp.edit { putInt("testIdentity", v) }
    var dpi: Int
        get() = sp.getInt("dpi", 0)
        set(v) = sp.edit { putInt("dpi", v) }
    var noTapRestriction by flag()
    var videoInMotion by flag()
    var developerMode by flag(true)
    var proto17 by flag()

    // When the car vanishes, press its Navigation key before the goodbye: a session ending on Fermata's full-screen display
    // crashes Android Auto's next session
    var leaveToMap by flag(true)

    // While the car shows its own screen (reverse camera), keep it from the phone: a full-screen app (Fermata) plays on
    var keepScreen by flag()

    // Experiment: when the car vanishes, take the screen instead of pressing Navigation, so Android Auto keeps the app in
    // front as the last one (does its next session restore it, and without the crash?)
    var leaveBlind by flag()

    // Navigation hints over the car's video (NavHud): the channel (settings), whether shown now (the notification's
    // Show/Hide hints; set on when the feature is turned on), and how
    var navHud by flag()
    var navHudShow by flag()
    var navHudStreet by flag()
    var navHudEta by flag(true)
    var navHudKeep by flag(true)
    var navHudBar by flag()
    var navHudGreen by flag(true)

    // Between maneuvers a small chip (turn + distance) shows the route is alive; the card grows from it near a maneuver
    var navHudMini by flag(true)
    var navHudMiniEta by flag()

    // Leave the hints to apps that draw them themselves (NavShare): the proxy never draws over the video
    var navHudNoOverlay by flag()

    // Diagnostics: act as such an app (NavShare.testReceiver)
    var navAppTest by flag()

    // A Google Maps sound (res/raw name) when the card appears for a maneuver
    var navHudSound by flag()
    var navHudSoundName: String
        get() = sp.getString("navHudSoundName", null) ?: "da_traffic_report_ding_dong"
        set(v) = sp.edit { putString("navHudSoundName", v) }
    var navHudDistance: Int
        get() = sp.getInt("navHudDistance", 500)
        set(v) = sp.edit { putInt("navHudDistance", v) }
    var navHudSeconds: Int
        get() = sp.getInt("navHudSeconds", 60)
        set(v) = sp.edit { putInt("navHudSeconds", v) }

    // Show the HUD only while the car screen shows one of these apps (needs the WindowProbe accessibility service)
    var navHudOnlyApps by flag()
    var navHudApps: Set<String>
        get() = sp.getStringSet("navHudApps", setOf("me.aap.fermata.companion"))!!
        set(v) = sp.edit { putStringSet("navHudApps", v) }

    // Apps the accessibility service has seen foreground on the car screen (to offer them in settings)
    var navHudSeenApps: Set<String>
        get() = sp.getStringSet("navHudSeenApps", emptySet())!!
        set(v) = sp.edit { putStringSet("navHudSeenApps", v) }

    // Where the hint sits, in percent of the free space: 0/0 is the top left corner (nearest a left-hand drive's driver)
    var navHudX: Int
        get() = sp.getInt("navHudX", 0)
        set(v) = sp.edit { putInt("navHudX", v.coerceIn(0, 100)) }
    var navHudY: Int
        get() = sp.getInt("navHudY", 0)
        set(v) = sp.edit { putInt("navHudY", v.coerceIn(0, 100)) }
    var diag by flag()
    var autoUpdate by flag()

    val flags: Int
        get() =
            (if (noTapRestriction) Native.FLAG_NO_TAP_RESTRICTION else 0) or
                (if (videoInMotion) Native.FLAG_VIDEO_IN_MOTION else 0) or
                (if (developerMode) Native.FLAG_DEVELOPER_MODE else 0) or
                (if (proto17) Native.FLAG_PROTO_17 else 0) or
                (if (leaveToMap) Native.FLAG_LEAVE_TO_MAP else 0) or
                (if (keepScreen) Native.FLAG_KEEP_SCREEN else 0) or
                (if (leaveBlind) Native.FLAG_LEAVE_BLIND else 0) or
                (if (navHud) Native.FLAG_NAV_HUD else 0)

    private fun flag(default: Boolean = false) =
        object : ReadWriteProperty<Any?, Boolean> {
            override fun getValue(
                thisRef: Any?,
                property: KProperty<*>,
            ) = sp.getBoolean(property.name, default)

            override fun setValue(
                thisRef: Any?,
                property: KProperty<*>,
                value: Boolean,
            ) = sp.edit { putBoolean(property.name, value) }
        }
}
