package me.aap.aaproxy

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Verbose logging and the shareable diagnostic report, both driven by [Prefs.diag]. */
object Diag {
    @Volatile
    var on = false
        private set
    private var logcat: Process? = null

    // Android lacks ProcessBuilder.Redirect.DISCARD
    private val DEV_NULL = File("/dev/null")

    /** Syncs with [Prefs.diag]: while on, this app's logcat is captured to rotating files in `filesDir/logs`. */
    @Synchronized
    fun update(ctx: Context) {
        on = Prefs(ctx).diag
        if (!on) {
            stopLogcat()
        } else if (logcat?.isAlive != true) {
            val log = logs(ctx).apply { mkdirs() }.resolve("aaproxy.log")
            // Resume after the last captured line: a process restart neither duplicates nor loses lines
            val since = log.lastModified().takeIf { it > 0 } ?: System.currentTimeMillis()
            // Only this process: with READ_LOGS (granted for the report) logcat would capture the whole device
            // and the rotating 8 MB would hold under a minute
            logcat =
                ProcessBuilder(
                    "logcat",
                    "--pid",
                    android.os.Process.myPid().toString(),
                    "-v",
                    "threadtime",
                    "-T",
                    "%d.%03d".format(Locale.ROOT, since / 1000, since % 1000),
                    "-r",
                    "1024",
                    "-n",
                    "8",
                    "-f",
                    log.path,
                    // The platform video codec logs this for every frame while transcoding (~30 lines/s): it pushed
                    // everything else out of the 8 MB
                    "PipelineWatcher:S",
                    "*:V",
                ).redirectOutput(DEV_NULL).redirectError(DEV_NULL).start()
        }
    }

    internal inline fun log(msg: () -> String) {
        if (on) Log.d(TAG, msg())
    }

    @Synchronized
    fun clearLogs(ctx: Context) {
        stopLogcat()
        logs(ctx).deleteRecursively()
        report(ctx).delete()
        update(ctx)
    }

    /** Zips info.txt and the captured logs into cacheDir and offers it via ACTION_SEND. */
    fun shareReport(activity: ComponentActivity) {
        val ctx = activity.applicationContext
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val chooser =
                try {
                    val zip = report(ctx)
                    // Outside the lock: Android 13+ asks the user before handing over the device log
                    val device = runCatching { deviceLog(ctx) }.getOrElse { "failed: $it" }
                    val apps = runCatching { appsLog(ctx) }.getOrElse { "failed: $it" }
                    synchronized(this@Diag) {
                        val tmp = File(zip.parentFile!!.apply { mkdirs() }, "${zip.name}.tmp")
                        ZipOutputStream(tmp.outputStream()).use { z ->
                            z.putNextEntry(ZipEntry("info.txt"))
                            z.write(info(ctx).encodeToByteArray())
                            if (!apps.isNullOrEmpty()) z.write("fermata log: device/fermata.txt\n".encodeToByteArray())
                            if (device == null) {
                                z.write(
                                    ("device log: not included; to add Android Auto's lines and crashes, once: " +
                                        "adb shell pm grant ${ctx.packageName} android.permission.READ_LOGS\n").encodeToByteArray(),
                                )
                            } else {
                                z.write("device log: device/android_auto.txt\n".encodeToByteArray())
                                z.putNextEntry(ZipEntry("device/android_auto.txt"))
                                z.write(device.encodeToByteArray())
                            }
                            if (!apps.isNullOrEmpty()) {
                                z.putNextEntry(ZipEntry("device/fermata.txt"))
                                z.write(apps.encodeToByteArray())
                            }
                            logs(ctx).listFiles()?.forEach { f ->
                                z.putNextEntry(ZipEntry("logs/${f.name}"))
                                f.inputStream().use { it.copyTo(z) }
                            }
                        }
                        if (!tmp.renameTo(zip)) throw IOException("cannot rename $tmp")
                    }
                    val send =
                        Intent(Intent.ACTION_SEND)
                            .setType("application/zip")
                            .putExtra(Intent.EXTRA_STREAM, FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", zip))
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    Intent.createChooser(send, null)
                } catch (e: Exception) {
                    Log.e(TAG, "Diagnostic report failed", e)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(ctx, "Diagnostic report failed: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }
            withContext(Dispatchers.Main) {
                if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) activity.startActivity(chooser)
            }
        }
    }

    private fun stopLogcat() {
        logcat?.run {
            destroy()
            waitFor(1, TimeUnit.SECONDS)
        }
        logcat = null
    }

    private fun logs(ctx: Context) = File(ctx.filesDir, "logs")

    // Android Auto's own tags and any line naming its processes (crashes, process starts and deaths)
    private val AA_LINE = Regex("""^\S+ \S+\s+\d+\s+\d+ [VDIWEF] (GH|CAR)\.|gearhead""")

    /**
     * With READ_LOGS: from the device's log buffers, the crash buffer whole (it outlives the ~8 minutes of the main one)
     * and Android Auto's lines from the rest. Null without the permission. Android 13+ asks the user each time;
     * declined, logcat yields only this app's lines and the result is nearly empty.
     */
    private fun deviceLog(ctx: Context): String? {
        if (ctx.checkSelfPermission(Manifest.permission.READ_LOGS) != PackageManager.PERMISSION_GRANTED) return null
        var crash = false
        return dump(ctx, "main,system,crash") { l ->
            // "--------- beginning of crash", "--------- switch to main"
            if (l.startsWith("--------- ")) {
                crash = l.endsWith(" crash")
                true
            } else {
                crash || AA_LINE.containsMatchIn(l)
            }
        }
    }

    // Fermata's player and its car screen: what they do when the car takes the screen (reverse camera) and gives it back
    private val APPS = listOf("me.aap.fermata.aa", "me.aap.fermata.companion")

    /**
     * With READ_LOGS: every line of the processes of [APPS] that are installed, null if none is. A second logcat
     * right after [deviceLog]: by uid, since the pids of other apps are hidden from this one.
     */
    private fun appsLog(ctx: Context): String? {
        if (ctx.checkSelfPermission(Manifest.permission.READ_LOGS) != PackageManager.PERMISSION_GRANTED) return null
        val uids =
            APPS.mapNotNull { runCatching { ctx.packageManager.getApplicationInfo(it, 0).uid }.getOrNull() }.distinct()
        if (uids.isEmpty()) return null
        return dump(ctx, "main,system,crash", "--uid=${uids.joinToString(",")}") { true }
    }

    /** The device's log [buffers] dumped once (threadtime), with the lines [keep] accepts. */
    private fun dump(
        ctx: Context,
        buffers: String,
        vararg filter: String,
        keep: (String) -> Boolean,
    ): String {
        val raw = File(ctx.cacheDir, "reports/device.log").apply { parentFile!!.mkdirs() }
        try {
            val p =
                ProcessBuilder("logcat", "-d", "-b", buffers, "-v", "threadtime", *filter)
                    .redirectOutput(raw)
                    .redirectError(DEV_NULL)
                    .start()
            if (!p.waitFor(2, TimeUnit.MINUTES)) p.destroy()
            return buildString { raw.forEachLine { if (keep(it)) appendLine(it) } }
        } finally {
            raw.delete()
        }
    }

    private fun report(ctx: Context) = File(ctx.cacheDir, "reports/aaproxy-report.zip")

    @SuppressLint("MissingPermission")
    private fun info(ctx: Context) =
        buildString {
            val prefs = Prefs(ctx)
            val pkg = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val bt = ctx.getSystemService(BluetoothManager::class.java).adapter
            appendLine("app: ${pkg.versionName} (${pkg.longVersionCode})")
            appendLine("android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            appendLine("verbose logging: ${if (prefs.diag) "on" else "off (logs are captured only while Diagnostics is on)"}")
            appendLine("status: ${ProxyService.status.value}")
            appendLine("dpi: ${prefs.dpi}, flags: ${prefs.flags}")
            appendLine("bluetooth: ${bt?.run { if (isEnabled) "on" else "off" } ?: "unavailable"}")
            appendLine("wifi: ${if (ctx.getSystemService(WifiManager::class.java).isWifiEnabled) "on" else "off"}")
            prefs.carAddress?.let { mac ->
                val car = ctx.carAssociation(mac)
                appendLine("car: ${car?.displayName ?: "unknown"} (**:**:**:**:${mac.takeLast(5)})")
                // Presence is observed exactly while the car is associated (auto-start)
                appendLine("presence observed: ${car != null}")
                if (bt != null) {
                    appendLine(
                        runCatching {
                            "bond: ${bt.getRemoteDevice(mac).bondState}, " +
                                "hfp: ${bt.getProfileConnectionState(BluetoothProfile.HEADSET)}, " +
                                "a2dp: ${bt.getProfileConnectionState(BluetoothProfile.A2DP)}"
                        }.getOrElse { "bond: unknown ($it)" },
                    )
                }
            } ?: appendLine("car: none selected")
            val x509 = CertificateFactory.getInstance("X.509")
            listOf("md", "hu").forEach { who ->
                appendLine(
                    "$who cert: " +
                        runCatching {
                            val c = ctx.assets.open("certs/${who}_cert.pem").use(x509::generateCertificate) as X509Certificate
                            "${c.subjectX500Principal} serial=${c.serialNumber.toString(16)} notAfter=${c.notAfter.toInstant()}"
                        }.getOrElse { "unreadable ($it)" },
                )
            }
        }
}
