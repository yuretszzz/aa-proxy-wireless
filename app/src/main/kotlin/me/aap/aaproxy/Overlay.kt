package me.aap.aaproxy

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer

/** Bitmap overlay over the car's video: the public broadcast API and the transcoder upcalls of libaaproxy. */
object Overlay {
    const val ACTION = "me.aap.aaproxy.action.OVERLAY"
    const val PERMISSION = "me.aap.aaproxy.permission.OVERLAY"

    // Encoded image (PNG, WebP, JPEG): a raw Bitmap exceeds the broadcast Binder limit and gets the receiver killed
    const val EXTRA_IMAGE = "image"
    const val EXTRA_X = "x"
    const val EXTRA_Y = "y"
    const val EXTRA_TIMEOUT = "timeout"

    // Sent with PERMISSION: the car's video geometry is known (again on change), in video pixels
    const val ACTION_STARTED = "me.aap.aaproxy.action.STARTED"
    const val EXTRA_WIDTH = "width"
    const val EXTRA_HEIGHT = "height"
    const val EXTRA_VIEW_X = "view_x"
    const val EXTRA_VIEW_Y = "view_y"
    const val EXTRA_VIEW_WIDTH = "view_width"
    const val EXTRA_VIEW_HEIGHT = "view_height"
    const val EXTRA_DPI = "dpi"

    // Sent with PERMISSION when the proxy stops
    const val ACTION_STOPPED = "me.aap.aaproxy.action.STOPPED"

    @Volatile
    internal var app: Application? = null

    // Hide an image that was not composited in time
    private const val DRAW_WAIT_MS = 5_000L
    private const val MAX_SIDE = 4096

    internal class Image(
        val bitmap: Bitmap,
        val x: Float,
        val y: Float,
        val timeout: Long,
    )

    @Volatile
    internal var image: Image? = null
        private set

    // When another app (Fermata) last put an overlay up: used to show the nav HUD only over Fermata
    @Volatile
    private var appOverlayAt = 0L

    /** True if an app overlay is up now or was within [windowMs] (Fermata is the foreground app). */
    internal fun appOverlayActive(windowMs: Long) =
        image != null || SystemClock.elapsedRealtime() - appOverlayAt < windowMs

    private val main = Handler(Looper.getMainLooper())
    private val timer = Runnable(::hide)

    // Main thread: the image whose countdown runs
    private var shown: Image? = null

    // Set on the session thread
    @Volatile
    private var tc: Transcoder? = null

    val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                ctx: Context,
                intent: Intent,
            ) {
                try {
                    val data = intent.getByteArrayExtra(EXTRA_IMAGE) ?: return hide()
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(data, 0, data.size, opts)
                    // Bounds a decompression bomb; larger images are scaled down to the visible area anyway
                    if (opts.outWidth !in 1..MAX_SIDE || opts.outHeight !in 1..MAX_SIDE) {
                        Log.e(TAG, "Overlay image rejected: ${opts.outWidth}x${opts.outHeight}")
                        return
                    }
                    opts.inJustDecodeBounds = false
                    opts.inPreferredConfig = Bitmap.Config.ARGB_8888
                    val b =
                        BitmapFactory.decodeByteArray(data, 0, data.size, opts)?.let {
                            if (it.config == Bitmap.Config.ARGB_8888) {
                                it
                            } else {
                                it.copy(
                                    Bitmap.Config.ARGB_8888,
                                    false,
                                )
                            }
                        }
                    if (b == null) {
                        Log.e(TAG, "Overlay image not decoded")
                        return
                    }

                    fun pos(
                        key: String,
                        def: Float,
                    ) = intent.getFloatExtra(key, def).let { if (it.isNaN()) def else it.coerceIn(0f, 1f) }
                    show(b, pos(EXTRA_X, 0.5f), pos(EXTRA_Y, 0f), intent.getLongExtra(EXTRA_TIMEOUT, 5_000L))
                } catch (e: Exception) {
                    Log.e(TAG, "Overlay intent rejected", e)
                }
            }
        }

    /** Main thread: shows [b] at relative ([x], [y]) of the visible area until [timeout] ms after it is drawn. */
    internal fun show(
        b: Bitmap,
        x: Float,
        y: Float,
        timeout: Long,
    ): Image {
        val img = Image(b, x, y, timeout.coerceIn(100L, 60_000L))
        image = img
        appOverlayAt = SystemClock.elapsedRealtime()
        main.removeCallbacks(timer)
        main.postDelayed(timer, DRAW_WAIT_MS)
        tc?.redraw()
        Native.overlay(true)
        NavHud.refresh()
        return img
    }

    /** Main thread. */
    fun hide() {
        image = null
        shown = null
        appOverlayAt = SystemClock.elapsedRealtime()
        main.removeCallbacks(timer)
        tc?.redraw()
        Native.overlay(hud != null)
        NavHud.refresh()
    }

    /** The navigation HUD's own layer (NavHud), under other apps' images: neither replaces the other. */
    @Volatile
    internal var hud: Image? = null
        private set

    // Main thread: the HUD image whose countdown runs
    private var hudShown: Image? = null
    private val hudTimer = Runnable(::hideHud)

    /** Main thread: like [show], on the HUD's layer. */
    internal fun showHud(
        b: Bitmap,
        x: Float,
        y: Float,
        timeout: Long,
    ): Image {
        val img = Image(b, x, y, timeout.coerceIn(100L, 60_000L))
        hud = img
        main.removeCallbacks(hudTimer)
        main.postDelayed(hudTimer, DRAW_WAIT_MS)
        tc?.redraw()
        Native.overlay(true)
        return img
    }

    /** Main thread. */
    fun hideHud() {
        hud = null
        hudShown = null
        main.removeCallbacks(hudTimer)
        tc?.redraw()
        Native.overlay(image != null)
    }

    /** Overlay thread: [img] has been composited into a frame, so its countdown starts. */
    internal fun drawn(img: Image) {
        main.post {
            if (img === image && img !== shown) {
                shown = img
                main.removeCallbacks(timer)
                main.postDelayed(timer, img.timeout)
            }
            if (img === hud && img !== hudShown) {
                hudShown = img
                main.removeCallbacks(hudTimer)
                main.postDelayed(hudTimer, img.timeout)
            }
        }
    }

    @JvmStatic
    fun start(
        gen: Int,
        cfg: ByteArray,
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        vx: Int,
        vy: Int,
        vw: Int,
        vh: Int,
    ): Boolean =
        try {
            stop()
            tc = Transcoder(gen, cfg, width, height, fps, bitrate, vx, vy, vw, vh)
            true
        } catch (e: Throwable) {
            Log.e(TAG, "Overlay start failed", e)
            false
        }

    @Suppress("unused") // JNI upcall
    @JvmStatic
    fun input(
        buf: ByteBuffer,
        ptsUs: Long,
        key: Boolean,
    ) {
        tc?.input(buf, ptsUs, key)
    }

    /** Height of the visible area of the car's video in pixels; 0 until known. */
    @Volatile
    var viewHeight = 0
        private set

    /** Width of the visible area of the car's video in pixels; 0 until known. */
    @Volatile
    var viewWidth = 0
        private set

    @Suppress("unused") // JNI upcall
    @JvmStatic
    fun nav(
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
        lanes: String,
        night: Boolean,
    ) = NavHud.update(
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
        lanes.split(',').mapNotNull { it.toIntOrNull(16) }.toIntArray(),
        night,
    )

    @Suppress("unused") // JNI upcall
    @JvmStatic
    fun screen(
        width: Int,
        height: Int,
        vx: Int,
        vy: Int,
        vw: Int,
        vh: Int,
        dpi: Int,
    ) {
        Log.i(TAG, "Screen ${width}x$height, view $vx,$vy ${vw}x$vh, dpi $dpi")
        viewHeight = vh
        viewWidth = vw
        app?.let {
            broadcast(
                it,
                Intent(ACTION_STARTED)
                    .putExtra(EXTRA_WIDTH, width)
                    .putExtra(EXTRA_HEIGHT, height)
                    .putExtra(EXTRA_VIEW_X, vx)
                    .putExtra(EXTRA_VIEW_Y, vy)
                    .putExtra(EXTRA_VIEW_WIDTH, vw)
                    .putExtra(EXTRA_VIEW_HEIGHT, vh)
                    .putExtra(EXTRA_DPI, dpi),
            )
        }
    }

    /** Implicit for runtime receivers, explicit per package for manifest ones: Android 8+ skips them on implicit. */
    internal fun broadcast(
        ctx: Context,
        intent: Intent,
    ) {
        ctx.sendBroadcast(intent, PERMISSION)
        @Suppress("DEPRECATION")
        ctx.packageManager
            .queryBroadcastReceivers(intent, 0)
            .mapTo(HashSet()) { it.activityInfo.packageName }
            .forEach {
                ctx.sendBroadcast(Intent(intent).setPackage(it), PERMISSION)
            }
    }

    @JvmStatic
    fun stop() {
        tc?.stop()
        tc = null
    }
}
