package com.maven.notafraud.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.maven.notafraud.Graph
import com.maven.notafraud.core.voice.VoiceCommand
import com.maven.notafraud.core.voice.VoiceIntent
import com.maven.notafraud.core.voice.VoiceKind
import com.maven.notafraud.core.voice.VoiceLog
import com.maven.notafraud.ui.MainActivity
import com.maven.notafraud.ui.NafTheme
import com.maven.notafraud.ui.Palette
import com.maven.notafraud.ui.Panel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The listener. Opened by the phone's assistant gesture (Not a Fraud set as the default digital assistant: a headset's
 * assistant button, holding the side key, the Quick Settings tile, or "Listen now"). Shows over the lock screen.
 *
 *   mic up (glasses) → beep → speech to text → "task …" goes on the to-do list / "Claude …" goes to Claude in the
 *   background (answer arrives as a notification) / anything else: "Task or Claude?" (spoken answer or a tap).
 */
class ListenActivity : ComponentActivity() {

    private var phase by mutableStateOf("Getting ready…")
    private var heard by mutableStateOf("")
    private var result by mutableStateOf<String?>(null)
    private var mic by mutableStateOf<String?>(null)
    /** Waiting for "task or Claude?" for this text. */
    private var unclear by mutableStateOf<String?>(null)
    private var busy by mutableStateOf(false)
    private var job: Job? = null

    private val micPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) start() else { phase = "Microphone permission is needed"; result = "Allow it, then try again." }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        Graph.init(this)
        Speaker.warm(this)
        setContent {
            val s = Graph.data.settings
            NafTheme(s.accent, s.textContrast) { Sheet() }
        }
        start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Pressed again while open: listen again.
        if (!busy) start()
    }

    override fun onStop() {
        super.onStop()
        // Never leave the phone in call mode.
        AudioRoutes.stopMic(this)
        if (!isChangingConfigurations) { job?.cancel(); finish() }
    }

    private fun start() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPerm.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (!Recognizer.available(this)) {
            phase = "No speech recognizer on this phone"
            result = "Install or enable Google speech services."
            return
        }
        heard = ""; result = null; unclear = null
        job?.cancel()
        job = lifecycleScope.launch {
            busy = true
            try {
                val text = listen() ?: return@launch
                handle(text)
            } finally {
                busy = false
            }
        }
    }

    /** One round of listening. Null = nothing usable (the reason is already on screen). */
    private suspend fun listen(): String? {
        val s = Graph.data.settings
        phase = "Connecting mic…"
        val dev = AudioRoutes.startMic(this, s)
        mic = dev?.let(AudioRoutes::name) ?: "Phone mic"
        Speaker.beep()
        phase = "Listening…"
        var r = Recognizer.listen(this) { heard = it }
        AudioRoutes.stopMic(this)
        // The headset link failed: try once more on the phone's own mic.
        if (r is Recognizer.Heard.Error && !r.quiet && dev != null) {
            mic = "Phone mic (headset failed: ${Recognizer.errorText(r.code)})"
            phase = "Listening…"
            Speaker.beep()
            r = Recognizer.listen(this) { heard = it }
        }
        return when (r) {
            is Recognizer.Heard.Text -> { heard = r.text; r.text }
            is Recognizer.Heard.Error -> {
                phase = Recognizer.errorText(r.code)
                if (r.quiet) say("Didn't catch that.")
                null
            }
        }
    }

    private suspend fun handle(text: String) {
        when (val i = VoiceCommand.parse(text, Graph.today())) {
            is VoiceIntent.AddTask -> addTask(text, i)
            is VoiceIntent.AskClaude -> askClaude(text, i.prompt)
            is VoiceIntent.Unclear -> {
                unclear = text
                phase = "Task or Claude?"
                say("Task, or Claude?")
                val answer = listen()
                val kind = answer?.let(VoiceCommand::pickKind)
                if (kind != null) route(text, kind)
                else { heard = text; phase = "Task or Claude? Tap one." }
            }
            VoiceIntent.Empty -> { phase = "Didn't catch a command"; say("Didn't catch that.") }
        }
    }

    private suspend fun route(text: String, kind: VoiceKind) {
        unclear = null
        heard = text
        when (kind) {
            VoiceKind.TASK -> when (val t = VoiceCommand.task(text, Graph.today())) {
                is VoiceIntent.AddTask -> addTask(text, t)
                else -> phase = "Nothing to add"
            }
            VoiceKind.CLAUDE -> askClaude(text, text)
        }
    }

    private suspend fun addTask(heardText: String, i: VoiceIntent.AddTask) {
        val ctx: Context = this
        withContext(Dispatchers.IO) {
            Graph.changeAndReplan(ctx) { d -> VoiceLog.addTask(d, heardText, i, d.settings.voiceTaskMin, Graph.now()).first }
        }
        val msg = VoiceCommand.confirmText(i, Graph.today())
        phase = "Added to your to-do list"
        result = msg
        say(msg)
        closeSoon()
    }

    private suspend fun askClaude(heardText: String, prompt: String) {
        val id = withContext(Dispatchers.IO) {
            var newId = ""
            Graph.update { d -> VoiceLog.ask(d, heardText, prompt, Graph.now()).also { newId = it.second }.first }
            newId
        }
        if (VoicePrefs.apiKey(this) == null) {
            phase = "No Claude API key yet"
            result = "Saved. Add your key in More → Voice assistant, then tap Retry there."
            Graph.update { VoiceLog.failed(it, id, "No Claude API key yet", Graph.now()) }
            say("Add your Claude key first.")
            return
        }
        ClaudeWorker.enqueue(this, id)
        phase = "Sent to Claude"
        result = "\"$prompt\"\nThe answer comes as a notification."
        say("Sent to Claude.")
        closeSoon()
    }

    private suspend fun say(text: String) {
        if (Graph.data.settings.voiceSpeak) runCatching { Speaker.say(this, text, Graph.data.settings) }
    }

    private suspend fun closeSoon() {
        delay(2500)
        finish()
    }

    @androidx.compose.runtime.Composable
    private fun Sheet() {
        Box(
            Modifier.fillMaxSize().background(Color(0x99000000))
                .clickable(remember { MutableInteractionSource() }, null) { finish() },
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(Modifier.fillMaxWidth().padding(12.dp).navigationBarsPadding().clickable(remember { MutableInteractionSource() }, null) {}) {
                Panel {
                    Text(phase, style = MaterialTheme.typography.titleLarge, color = Palette.green)
                    mic?.let { Text("Mic: $it", style = MaterialTheme.typography.bodySmall, color = Palette.textDim) }
                    if (heard.isNotBlank()) Text("\"$heard\"", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 8.dp))
                    result?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Palette.text, modifier = Modifier.padding(top = 8.dp)) }
                    val u = unclear
                    if (u != null && !busy) Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { lifecycleScope.launch { route(u, VoiceKind.TASK) } }) { Text("To-do") }
                        Button(onClick = { lifecycleScope.launch { route(u, VoiceKind.CLAUDE) } }) { Text("Claude") }
                    }
                    Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (!busy) OutlinedButton(onClick = { start() }) { Text("Again") }
                        TextButton(onClick = {
                            startActivity(Intent(this@ListenActivity, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                .putExtra(MainActivity.EXTRA_TAB, "voice"))
                            finish()
                        }) { Text("Open") }
                        TextButton(onClick = { finish() }) { Text("Close") }
                    }
                    Text(
                        "Say \"task …\" (add \"by Friday\", \"tomorrow\", \"someday\") or \"Claude …\".",
                        style = MaterialTheme.typography.bodySmall, color = Palette.textDim, modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        }
    }

    companion object {
        fun open(ctx: Context) = ctx.startActivity(Intent(ctx, ListenActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
