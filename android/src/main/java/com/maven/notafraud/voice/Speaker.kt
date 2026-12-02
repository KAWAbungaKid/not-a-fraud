package com.maven.notafraud.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.maven.notafraud.core.model.Settings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Spoken replies. Text-to-speech is rendered to a file first and played with a MediaPlayer, because only a player
 * can be pointed at a particular output (the earbuds) — the TTS engine always plays wherever media goes.
 */
object Speaker {
    private var tts: TextToSpeech? = null
    private var ready = CompletableDeferred<Boolean>()

    fun warm(ctx: Context) {
        if (tts != null) return
        val d = CompletableDeferred<Boolean>()
        ready = d
        tts = TextToSpeech(ctx.applicationContext) { d.complete(it == TextToSpeech.SUCCESS) }
    }

    /** "Ready" beep on the listening headset (call stream, so it goes where the mic is). */
    fun beep() {
        runCatching {
            val t = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 70)
            t.startTone(ToneGenerator.TONE_PROP_BEEP, 140)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ t.release() }, 400)
        }
    }

    /**
     * Speaks [text]. Returns the name of the device it actually played on, or null if it couldn't speak.
     * [onCall]: play on the call link (the headset that's listening) instead of the speaker choice — used for the
     * back-and-forth while the mic is open, so prompts come out where the user is talking.
     */
    suspend fun say(ctx: Context, text: String, s: Settings, onCall: Boolean = false): String? {
        warm(ctx)
        if (withTimeoutOrNull(4000) { ready.await() } != true) return null
        val engine = tts ?: return null
        val file = File(ctx.cacheDir, "say-${UUID.randomUUID()}.wav")
        val id = UUID.randomUUID().toString()
        val done = CompletableDeferred<Boolean>()
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { if (utteranceId == id) done.complete(true) }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { if (utteranceId == id) done.complete(false) }
            override fun onError(utteranceId: String?, errorCode: Int) { if (utteranceId == id) done.complete(false) }
        })
        if (engine.synthesizeToFile(text, Bundle(), file, id) != TextToSpeech.SUCCESS) return null
        if (withTimeoutOrNull(15_000) { done.await() } != true) { file.delete(); return null }
        return try { play(ctx, file, if (onCall) null else AudioRoutes.pickSpeaker(ctx, s), onCall) } finally { file.delete() }
    }

    private suspend fun play(ctx: Context, file: File, dev: AudioDeviceInfo?, onCall: Boolean): String? = withContext(Dispatchers.Main) {
        val am = ctx.getSystemService(AudioManager::class.java)
        val attrs = AudioAttributes.Builder()
            .setUsage(if (onCall) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        // Music ducks while it talks.
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build()
        runCatching { am.requestAudioFocus(focus) }
        try {
            suspendCancellableCoroutine<String?> { cont ->
                val mp = MediaPlayer()
                var routed: String? = null
                fun finish(v: String?) {
                    runCatching { mp.release() }
                    if (cont.isActive) cont.resume(v)
                }
                try {
                    mp.setAudioAttributes(attrs)
                    mp.setDataSource(file.path)
                    dev?.let { mp.setPreferredDevice(it) }
                    mp.setOnCompletionListener { finish(routed ?: dev?.let(AudioRoutes::name) ?: "media output") }
                    mp.setOnErrorListener { _, _, _ -> finish(null); true }
                    mp.prepare()
                    mp.start()
                    routed = mp.routedDevice?.let(AudioRoutes::name)
                } catch (e: Exception) {
                    finish(null)
                }
                cont.invokeOnCancellation { runCatching { mp.release() } }
            }
        } finally {
            runCatching { am.abandonAudioFocusRequest(focus) }
        }
    }
}
