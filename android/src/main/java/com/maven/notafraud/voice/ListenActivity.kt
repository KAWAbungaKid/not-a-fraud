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
        heard = ""; result = null; unclear = null; pending = null
        job?.cancel()
        job = lifecycleScope.launch {
            busy = true
            try {
                conversation()
            } finally {
                AudioRoutes.stopMic(this@ListenActivity)
                headset = null
                busy = false
            }
        }
    }

    /** The headset that's listening (null = phone mic). Kept open for the whole back-and-forth. */
    private var headset: android.media.AudioDeviceInfo? = null
    /** Waiting for "Send it?": what would be sent. Buttons on screen do the same as the spoken answer. */
    private var pending by mutableStateOf<VoiceIntent?>(null)

    private val handsFree get() = Graph.data.settings.voiceConfirm

    private suspend fun openMic() {
        phase = "Connecting mic…"
        headset = AudioRoutes.startMic(this, Graph.data.settings)
        mic = headset?.let(AudioRoutes::name) ?: "Phone mic"
    }

    /** A prompt during the back-and-forth: on the listening headset, so it's heard where you're talking. */
    private suspend fun ask(text: String) {
        phase = text
        runCatching { Speaker.say(this, text, Graph.data.settings, onCall = headset != null) }
        // Let the last word clear the mic before listening.
        delay(250)
    }

    /** One round of listening. Null = nothing usable (the reason is already on screen). */
    private suspend fun hear(): String? {
        phase = "Listening…"
        var r = Recognizer.listen(this) { heard = it }
        // The headset link failed: try once more on the phone's own mic.
        if (r is Recognizer.Heard.Error && !r.quiet && headset != null) {
            AudioRoutes.stopMic(this)
            headset = null
            mic = "Phone mic (headset failed: ${Recognizer.errorText(r.code)})"
            Speaker.beep()
            r = Recognizer.listen(this) { heard = it }
        }
        return when (r) {
            is Recognizer.Heard.Text -> { heard = r.text; r.text }
            is Recognizer.Heard.Error -> { phase = Recognizer.errorText(r.code); null }
        }
    }

    /** Asks [question] up to twice until [parse] gets something. */
    private suspend fun <T : Any> askUntil(question: String, again: String, parse: (String) -> T?): T? {
        ask(question)
        hear()?.let(parse)?.let { return it }
        ask(again)
        return hear()?.let(parse)
    }

    /**
     * Hands-free:  "Go ahead." → (you talk) → "Task or prompt?" if you didn't say → "Task: …, by Friday. Send task?"
     * → yes sends, no asks for it again, cancel drops it. With hands-free off: beep, then straight through.
     */
    private suspend fun conversation() {
        openMic()
        if (handsFree) ask("Go ahead.") else Speaker.beep()
        val first = hear() ?: return endQuietly()
        val today = Graph.today()
        val names = withContext(Dispatchers.IO) { Texting.names(this@ListenActivity) }

        var kind: VoiceKind
        var intent: VoiceIntent = VoiceCommand.parse(first, today, clock(), names)
        when (intent) {
            is VoiceIntent.AddTask -> kind = VoiceKind.TASK
            is VoiceIntent.AskClaude -> kind = VoiceKind.CLAUDE
            is VoiceIntent.SendText -> kind = VoiceKind.TEXT
            is VoiceIntent.Unclear, VoiceIntent.Empty -> {
                val bare = VoiceCommand.bareKind(first)
                unclear = if (bare == null) first else null
                kind = bare ?: askUntil("Task or prompt?", "Say task, prompt, or text.", VoiceCommand::pickKind)
                    ?: run { phase = "Task or prompt? Tap one."; return }
                unclear = null
                intent = if (kind == VoiceKind.TEXT) {
                    if (bare != null) VoiceIntent.SendText(null, null) else build(kind, first, today, names) ?: return
                } else {
                    // Only the command word was said: now the content.
                    val content = if (bare != null) {
                        ask("Go ahead.")
                        hear() ?: return endQuietly()
                    } else first
                    build(kind, content, today, names) ?: run { phase = "Nothing to send"; return }
                }
            }
        }

        // Texts: who and what, then how it goes out (SMS or a reply into their notification).
        if (intent is VoiceIntent.SendText) {
            var t: VoiceIntent.SendText = intent
            if (t.to == null && !t.reply) {
                val who = askUntil("Who to?", "Who should I text?") { it.trim().ifBlank { null } } ?: return endQuietly()
                t = t.copy(to = VoiceCommand.parse("text $who", today, clock(), names).let { (it as? VoiceIntent.SendText)?.to } ?: who)
            }
            val target = withContext(Dispatchers.IO) { Texting.resolve(this@ListenActivity, t.to, t.reply) }
            if (target == null) {
                val why = if (t.to == null) "Nobody's message to reply to" else "Couldn't find ${t.to}" + if (!Texting.canContacts(this)) " (contacts permission is off)" else ""
                phase = why; result = "Contacts and SMS permissions: More → Voice assistant."
                ask("$why.")
                return
            }
            pendingTarget = target
            if (t.body == null) {
                val body = askUntil("What should it say?", "What's the message?") { it.trim().ifBlank { null } } ?: return endQuietly()
                t = t.copy(body = body)
            }
            intent = t
        }

        if (handsFree) {
            var tries = 0
            while (true) {
                pending = intent
                val word = when (kind) { VoiceKind.TASK -> "task"; VoiceKind.CLAUDE -> "prompt"; VoiceKind.TEXT -> "text" }
                val back = readBack(intent, today)
                val answer = askUntil("$back Send $word?", "Send $word? Yes or no.", VoiceCommand::answer)
                when (answer) {
                    VoiceCommand.Answer.YES -> break
                    VoiceCommand.Answer.CANCEL, null -> {
                        if (answer == VoiceCommand.Answer.CANCEL) { pending = null; phase = "Cancelled"; ask("Cancelled."); closeSoon() }
                        else phase = "Send it? Tap one."
                        return
                    }
                    VoiceCommand.Answer.NO -> {
                        if (++tries >= 3) { pending = null; phase = "Cancelled"; ask("Okay, cancelled."); closeSoon(); return }
                        ask(if (kind == VoiceKind.TEXT) "Okay, say the message again." else "Okay, say the $word again.")
                        val again = hear() ?: return endQuietly()
                        intent = if (intent is VoiceIntent.SendText) intent.copy(body = again) else build(kind, again, today, names) ?: continue
                    }
                }
            }
        }
        pending = null
        AudioRoutes.stopMic(this)
        headset = null
        send(intent)
    }

    /** Who a text goes to and how (set once the person is found). */
    private var pendingTarget: Texting.Target? = null

    private fun readBack(i: VoiceIntent, today: java.time.LocalDate): String {
        val t = pendingTarget
        return if (i is VoiceIntent.SendText && t != null) Texting.readBack(t, i.body.orEmpty()) else VoiceCommand.readBack(i, today)
    }

    /** [content] as a task, a prompt or a text, whatever command words it does or doesn't start with. */
    private fun build(kind: VoiceKind, content: String, today: java.time.LocalDate, names: List<String> = emptyList()): VoiceIntent? = when (kind) {
        VoiceKind.TASK -> (VoiceCommand.parse(content, today, clock()) as? VoiceIntent.AddTask) ?: (VoiceCommand.task(content, today, clock()) as? VoiceIntent.AddTask)
        VoiceKind.CLAUDE -> (VoiceCommand.parse(content, today, clock()) as? VoiceIntent.AskClaude) ?: content.trim().ifBlank { null }?.let { VoiceIntent.AskClaude(it) }
        VoiceKind.TEXT -> (VoiceCommand.parse(content, today, clock(), names) as? VoiceIntent.SendText)
            ?: (VoiceCommand.parse("text $content", today, clock(), names) as? VoiceIntent.SendText)
    }

    private fun clock(): java.time.LocalTime = java.time.LocalTime.now(Graph.zone)

    private suspend fun endQuietly() {
        if (phase == Recognizer.errorText(android.speech.SpeechRecognizer.ERROR_NO_MATCH)) ask("Didn't catch that.")
    }

    private suspend fun send(i: VoiceIntent) {
        val heardText = heard
        when (i) {
            is VoiceIntent.AddTask -> addTask(heardText, i)
            is VoiceIntent.AskClaude -> askClaude(heardText, i.prompt)
            is VoiceIntent.SendText -> sendText(heardText, i)
            else -> {}
        }
    }

    private suspend fun sendText(heardText: String, i: VoiceIntent.SendText) {
        val ctx: Context = this
        val target = pendingTarget ?: withContext(Dispatchers.IO) { Texting.resolve(ctx, i.to, i.reply) }
        val body = i.body
        if (target == null || body.isNullOrBlank()) { phase = "Nothing to send"; return }
        val err = withContext(Dispatchers.IO) { Texting.send(ctx, target, body) }
        val how = if (target.action != null) "Replied on ${target.via}" else "Sent by SMS"
        Graph.update { VoiceLog.texted(it, heardText, target.name, body, err ?: how, err == null, Graph.now()) }
        pendingTarget = null
        if (err == null) {
            phase = "$how to ${target.name}"
            result = body
            say("Sent.")
            closeSoon()
        } else {
            phase = "Couldn't send"
            result = err
            say("Couldn't send it.")
        }
    }

    /** A tap on To-do / Claude (after "Task or prompt?") or Send / Redo / Cancel. */
    private fun tap(fn: suspend () -> Unit) {
        job?.cancel()
        AudioRoutes.stopMic(this)
        headset = null
        job = lifecycleScope.launch { busy = true; try { fn() } finally { busy = false } }
    }

    private suspend fun route(text: String, kind: VoiceKind) {
        unclear = null
        heard = text
        build(kind, text, Graph.today())?.let { send(it) } ?: run { phase = "Nothing to send" }
    }

    private suspend fun addTask(heardText: String, i: VoiceIntent.AddTask) {
        val ctx: Context = this
        withContext(Dispatchers.IO) {
            Graph.changeAndReplan(ctx) { d -> VoiceLog.addTask(d, heardText, i, d.settings.voiceTaskMin, Graph.now()).first }
        }
        val msg = VoiceCommand.confirmText(i, Graph.today())
        phase = "Added to your to-do list"
        result = msg
        say(if (handsFree) "Added." else msg)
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

    /** The final word ("Added.", "Sent to Claude."): mic is closed, so this goes to the earbuds when they're on. */
    private suspend fun say(text: String) {
        val s = Graph.data.settings
        if (s.voiceSpeak || s.voiceConfirm) runCatching { Speaker.say(this, text, s) }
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
                    if (u != null) Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { tap { route(u, VoiceKind.TASK) } }) { Text("To-do") }
                        Button(onClick = { tap { route(u, VoiceKind.CLAUDE) } }) { Text("Claude") }
                    }
                    val p = pending
                    if (p != null) {
                        Text(readBack(p, Graph.today()), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
                        Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { pending = null; tap { send(p) } }) { Text("Send") }
                            OutlinedButton(onClick = { pending = null; start() }) { Text("Redo") }
                            TextButton(onClick = { pending = null; tap { phase = "Cancelled"; closeSoon() } }) { Text("Cancel") }
                        }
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
                        "\"Send a task to do the dishes at 3:30\", \"remind me to…\", \"ask Claude…\", or just ask a question.",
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
