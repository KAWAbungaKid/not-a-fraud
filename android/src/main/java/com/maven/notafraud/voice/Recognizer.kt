package com.maven.notafraud.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.resume

/** Speech to text with the phone's own recognizer: on-device first (fast, offline, free), the regular one as fallback. */
object Recognizer {
    sealed interface Heard {
        data class Text(val text: String) : Heard
        data class Error(val code: Int) : Heard {
            /** Nothing said / nothing understood: not worth a second engine. */
            val quiet get() = code == SpeechRecognizer.ERROR_NO_MATCH || code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
        }
    }

    fun available(ctx: Context) = SpeechRecognizer.isRecognitionAvailable(ctx) || SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)

    suspend fun listen(ctx: Context, onPartial: (String) -> Unit): Heard {
        if (SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)) {
            val r = once(ctx, onDevice = true, onPartial)
            if (r is Heard.Text || (r is Heard.Error && r.quiet) || !SpeechRecognizer.isRecognitionAvailable(ctx)) return r
        }
        return once(ctx, onDevice = false, onPartial)
    }

    fun errorText(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't catch that"
        SpeechRecognizer.ERROR_AUDIO -> "Couldn't read the mic"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is off"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER,
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "Speech service unreachable"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Language pack missing"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "Speech service busy"
        else -> "Speech error $code"
    }

    private suspend fun once(ctx: Context, onDevice: Boolean, onPartial: (String) -> Unit): Heard = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine<Heard> { cont ->
            val main = Handler(Looper.getMainLooper())
            val sr = if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx) else SpeechRecognizer.createSpeechRecognizer(ctx)
            fun finish(h: Heard) {
                main.post { runCatching { sr.destroy() } }
                if (cont.isActive) cont.resume(h)
            }
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onPartialResults(partialResults: Bundle?) {
                    partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { if (it.isNotBlank()) onPartial(it) }
                }
                override fun onResults(results: Bundle?) {
                    val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    finish(if (t.isBlank()) Heard.Error(SpeechRecognizer.ERROR_NO_MATCH) else Heard.Text(t))
                }
                override fun onError(error: Int) = finish(Heard.Error(error))
            })
            cont.invokeOnCancellation { main.post { runCatching { sr.cancel(); sr.destroy() } } }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, onDevice)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            runCatching { sr.startListening(intent) }.onFailure { finish(Heard.Error(SpeechRecognizer.ERROR_CLIENT)) }
        }
    }
}
