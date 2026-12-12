package me.aap.aaproxy

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File

/**
 * Navigation sounds (diagnostic for now). [play] plays one of Google Maps' own sounds, read at run time from the
 * installed Maps like its fonts, as a navigation prompt: Android Auto captures the phone's guidance audio and sends it
 * to the car, ducking media. [watch] logs which players are active and what for, to see whether Maps' prompts can be
 * told apart (a guidance player starting per prompt).
 */
object NavSound {
    private const val MAPS = "com.google.android.apps.maps"

    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var focus: AudioFocusRequest? = null

    private val attrs =
        AudioAttributes
            .Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

    /** Main thread: plays Google Maps' raw sound [name] (e.g. "da_traffic_report_ding_dong"); false if unavailable. */
    fun play(
        ctx: Context,
        name: String,
    ): Boolean {
        stop(ctx)
        val file =
            try {
                val maps = ctx.createPackageContext(MAPS, 0)
                val id = maps.resources.getIdentifier(name, "raw", MAPS)
                if (id == 0) {
                    Log.w(TAG, "sound: Google Maps has no raw/$name")
                    return false
                }
                // Copied out: a raw resource of another package cannot be opened as a descriptor if it is compressed
                File(ctx.cacheDir, "maps-$name").also { f ->
                    if (!f.exists()) maps.resources.openRawResource(id).use { i -> f.outputStream().use { i.copyTo(it) } }
                }
            } catch (e: Exception) {
                Log.w(TAG, "sound: Google Maps sound $name unavailable", e)
                return false
            }
        val am = ctx.getSystemService(AudioManager::class.java)
        val req =
            AudioFocusRequest
                .Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attrs)
                .build()
        val granted = am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        focus = req
        return try {
            player =
                MediaPlayer().apply {
                    setAudioAttributes(attrs)
                    setDataSource(file.path)
                    setOnCompletionListener { main.post { stop(ctx) } }
                    prepare()
                    start()
                }
            Log.i(TAG, "sound: playing Google Maps $name, focus ${if (granted) "granted" else "denied"}")
            true
        } catch (e: Exception) {
            Log.w(TAG, "sound: playing $name failed", e)
            stop(ctx)
            false
        }
    }

    private fun stop(ctx: Context) {
        player?.release()
        player = null
        focus?.let { ctx.getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) }
        focus = null
    }

    private var watcher: AudioManager.AudioPlaybackCallback? = null
    private var lastPlayers: String? = null

    /** Logs the active players while [on] (diagnostic), e.g. for the length of a session. */
    fun watch(
        ctx: Context,
        on: Boolean,
    ) = main.post {
        val am = ctx.getSystemService(AudioManager::class.java)
        watcher?.let { am.unregisterAudioPlaybackCallback(it) }
        watcher = null
        lastPlayers = null
        if (!on) return@post
        val cb =
            object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) = log(configs)
            }
        am.registerAudioPlaybackCallback(cb, main)
        watcher = cb
        log(am.activePlaybackConfigurations)
    }

    private fun log(configs: List<AudioPlaybackConfiguration>) {
        val s =
            configs
                .map { usage(it.audioAttributes.usage) + "/" + content(it.audioAttributes.contentType) }
                .sorted()
                .joinToString(" ")
        if (s == lastPlayers) return
        lastPlayers = s
        Log.i(TAG, "sound: players [$s]")
    }

    private fun usage(u: Int) =
        when (u) {
            AudioAttributes.USAGE_MEDIA -> "media"
            AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE -> "guidance"
            AudioAttributes.USAGE_ASSISTANCE_SONIFICATION -> "sonification"
            AudioAttributes.USAGE_ASSISTANT -> "assistant"
            AudioAttributes.USAGE_NOTIFICATION -> "notification"
            AudioAttributes.USAGE_NOTIFICATION_EVENT -> "notification_event"
            AudioAttributes.USAGE_ALARM -> "alarm"
            AudioAttributes.USAGE_VOICE_COMMUNICATION -> "voice_call"
            AudioAttributes.USAGE_NOTIFICATION_RINGTONE -> "ringtone"
            AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY -> "accessibility"
            AudioAttributes.USAGE_GAME -> "game"
            else -> "usage$u"
        }

    private fun content(c: Int) =
        when (c) {
            AudioAttributes.CONTENT_TYPE_SPEECH -> "speech"
            AudioAttributes.CONTENT_TYPE_MUSIC -> "music"
            AudioAttributes.CONTENT_TYPE_MOVIE -> "movie"
            AudioAttributes.CONTENT_TYPE_SONIFICATION -> "sonification"
            else -> "content$c"
        }
}
