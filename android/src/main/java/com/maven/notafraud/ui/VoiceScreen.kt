package com.maven.notafraud.ui

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.maven.notafraud.Graph
import com.maven.notafraud.core.model.AppData
import com.maven.notafraud.core.plan.Time
import com.maven.notafraud.core.voice.VoiceKind
import com.maven.notafraud.core.voice.VoiceLog
import com.maven.notafraud.core.voice.VoiceStatus
import com.maven.notafraud.voice.AudioRoutes
import com.maven.notafraud.voice.ClaudeWorker
import com.maven.notafraud.voice.ListenActivity
import com.maven.notafraud.voice.Speaker
import com.maven.notafraud.voice.VoicePrefs
import kotlinx.coroutines.launch

/** More → Voice assistant: set up, test the headsets, and read what was said and what Claude answered. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun VoiceScreen(data: AppData) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val s = data.settings
    var refresh by remember { mutableIntStateOf(0) }
    val micOk = remember(refresh) { ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED }
    val isAssistant = remember(refresh) {
        runCatching { ctx.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_ASSISTANT) }.getOrDefault(false)
    }
    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }
    val textPerms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh++ }
    val contactsOk = remember(refresh) { ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED }
    val smsOk = remember(refresh) { ctx.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED }
    var keySaved by remember { mutableStateOf(VoicePrefs.apiKey(ctx)) }
    var keyField by remember { mutableStateOf("") }
    var modelField by remember(s.voiceModel) { mutableStateOf(s.voiceModel) }
    var testResult by remember { mutableStateOf<String?>(null) }

    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) { refresh++; onPauseOrDispose { } }

    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Spacer(Modifier.height(4.dp)) }
        item {
            Panel(highlight = true) {
                Text("Talk to Not a Fraud", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Hold the glasses' touch pad (their assistant button). After \"Go ahead\", say \"task …\" or \"prompt …\" (or just talk and answer \"task or prompt?\").\n" +
                        "• To-do: \"send a task to…\", \"remind me to…\", \"I need to…\", \"don't forget to…\" — with a day (\"tomorrow\", \"by Friday\"), a time (\"at 3:30\" puts it in the plan right then, \"by 5 pm\", \"in 20 minutes\") and a length (\"for 45 minutes\")\n" +
                        "• Claude: \"ask Claude…\", \"send a prompt…\", \"quick question…\", or any question (\"what's…\", \"how do…\") → answer as a notification\n" +
                        "• Text: \"text Mom I'm running late\", \"tell Bob that…\", \"let Sarah know…\" (SMS to a contact), \"reply on my way\" / \"reply to Bob…\" (answers their message in whatever app it came from, Snapchat included)\n" +
                        "Before anything is sent it reads it back and asks \"Send it?\", so it works without looking at the phone.",
                    style = MaterialTheme.typography.bodySmall, color = Palette.textDim,
                )
                Button(onClick = { ListenActivity.open(ctx) }, modifier = Modifier.padding(top = 8.dp)) { Text("Listen now") }
            }
        }

        item { SectionLabel("Setup") }
        item {
            Panel {
                StatusRow("Microphone", micOk) { micPerm.launch(Manifest.permission.RECORD_AUDIO) }
                StatusRow("Contacts (for texting)", contactsOk) { textPerms.launch(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.SEND_SMS)) }
                StatusRow("Send SMS", smsOk) { textPerms.launch(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.SEND_SMS)) }
                StatusRow("Default assistant", isAssistant, fix = "Choose") {
                    ctx.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                if (!isAssistant) Text(
                    "Default apps → Digital assistant app → Not a Fraud. This replaces Gemini for the assistant gesture and headset buttons. " +
                        "Without it: the \"Listen\" Quick Settings tile, or Listen now above.",
                    style = MaterialTheme.typography.bodySmall, color = Palette.textDim,
                )
                StatusRow("Claude API key", keySaved != null, fix = null) {}
                Text(
                    "From console.anthropic.com → API keys. Billed per use there, separate from a Claude subscription. Stored only on this phone, never in backups.",
                    style = MaterialTheme.typography.bodySmall, color = Palette.textDim,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        keyField, { keyField = it }, Modifier.weight(1f), singleLine = true,
                        label = { Text(if (keySaved != null) "Saved …${keySaved!!.takeLast(4)}" else "sk-ant-…") },
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    TextButton(enabled = keyField.isNotBlank(), onClick = {
                        VoicePrefs.setApiKey(ctx, keyField); keySaved = VoicePrefs.apiKey(ctx); keyField = ""
                    }) { Text("Save") }
                }
                if (keySaved != null) TextButton(onClick = { Confirm.ask("Remove the Claude API key?") { VoicePrefs.setApiKey(ctx, null); keySaved = null } }) { Text("Remove key") }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(modelField, { modelField = it }, Modifier.weight(1f), singleLine = true, label = { Text("Model") })
                    TextButton(enabled = modelField.isNotBlank() && modelField.trim() != s.voiceModel, onClick = {
                        Confirm.change("Claude model", s.voiceModel, modelField.trim()) { Graph.update { it.copy(settings = it.settings.copy(voiceModel = modelField.trim())) } }
                    }) { Text("Save") }
                }
                Toggle("Hands-free: read it back, ask \"Send it?\"", s.voiceConfirm) { v -> Graph.update { it.copy(settings = it.settings.copy(voiceConfirm = v)) } }
                Text(
                    "\"Go ahead\" → you talk → \"Task or prompt?\" (if you didn't say) → \"Task: …, by Friday. Send task?\" → yes / no (say it again) / cancel.",
                    style = MaterialTheme.typography.bodySmall, color = Palette.textDim,
                )
                Toggle("Say \"Added …\" / \"Sent to Claude\"", s.voiceSpeak) { v -> Graph.update { it.copy(settings = it.settings.copy(voiceSpeak = v)) } }
                Toggle("Read Claude's answers aloud too", s.voiceReadAnswers) { v -> Graph.update { it.copy(settings = it.settings.copy(voiceReadAnswers = v)) } }
            }
        }

        item { SectionLabel("Headsets") }
        item {
            val mics = remember(refresh) { AudioRoutes.micChoices(ctx).map(AudioRoutes::name) }
            val speakers = remember(refresh) { AudioRoutes.speakerChoices(ctx).map(AudioRoutes::name) }
            val listening = remember(refresh, s) { AudioRoutes.pickMic(ctx, s)?.let(AudioRoutes::name) ?: "Phone mic" }
            Panel {
                Text("Listen with", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(s.voiceMicName.isBlank(), { setMic("") }, { Text("Auto") })
                    val names = (mics + listOfNotNull(s.voiceMicName.ifBlank { null })).distinct()
                    for (n in names) FilterChip(s.voiceMicName == n, { setMic(n) }, { Text(if (n in mics) n else "$n (not connected)") })
                }
                Text("Right now: $listening", style = MaterialTheme.typography.bodySmall, color = Palette.textDim)

                Text("Speak through (when connected)", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 10.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(s.voiceSpeakerName.isBlank(), { setSpeaker("") }, { Text("Wherever media plays") })
                    val names = (speakers + listOfNotNull(s.voiceSpeakerName.ifBlank { null })).distinct()
                    for (n in names) FilterChip(s.voiceSpeakerName == n, { setSpeaker(n) }, { Text(if (n in speakers) n else "$n (not connected)") })
                }
                Text(
                    "Pick the earbuds once while they're connected; after that, replies go to them whenever they're on and to the glasses otherwise.",
                    style = MaterialTheme.typography.bodySmall, color = Palette.textDim,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                    OutlinedButton(onClick = {
                        testResult = "Playing…"
                        scope.launch {
                            val where = Speaker.say(ctx, "This is where answers will play.", Graph.data.settings)
                            testResult = where?.let { "Played on: $it" } ?: "Couldn't play (text-to-speech not ready?)"
                        }
                    }) { Text("Test sound") }
                    TextButton(onClick = { refresh++ }) { Text("Refresh devices") }
                }
                testResult?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.amber) }
                Text(
                    "Android lists: mic ${mics.ifEmpty { listOf("none") }.joinToString()} · sound ${speakers.ifEmpty { listOf("none") }.joinToString()}",
                    style = MaterialTheme.typography.bodySmall, color = Palette.textDim, modifier = Modifier.padding(top = 4.dp),
                )
            }
        }

        item { SectionLabel("History") }
        val zone = Time.zone(s.zoneId)
        val entries = data.voice.asReversed().take(40)
        if (entries.isEmpty()) item { Text("Nothing yet.", color = Palette.textDim) }
        items(entries, key = { it.id }) { e ->
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        (when (e.kind) { VoiceKind.TASK -> "To-do"; VoiceKind.CLAUDE -> "Claude"; VoiceKind.TEXT -> "Text" }) + " · " + Time.clockAmPm(e.at, zone) + " " + Time.dateOf(e.at, zone),
                        style = MaterialTheme.typography.labelSmall, color = Palette.textDim, modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { Graph.update { VoiceLog.delete(it, e.id) } }) { Text("Delete") }
                }
                Text(e.text, fontWeight = FontWeight.SemiBold)
                if (e.heard != e.text) Text("Heard: \"${e.heard}\"", style = MaterialTheme.typography.bodySmall, color = Palette.textDim)
                when {
                    e.kind == VoiceKind.TASK -> {
                        val t = data.tasks.firstOrNull { it.id == e.taskId }
                        Text(
                            when { t == null -> "Task deleted"; t.doneAt != null -> "Done ✓"; else -> "On the to-do list" },
                            style = MaterialTheme.typography.bodySmall, color = Palette.green,
                        )
                    }
                    e.status == VoiceStatus.WAITING -> Text("Waiting for Claude…", color = Palette.amber, style = MaterialTheme.typography.bodySmall)
                    e.status == VoiceStatus.FAILED && e.kind == VoiceKind.TEXT -> Text(e.error ?: "Failed", color = Palette.red, style = MaterialTheme.typography.bodySmall)
                    e.status == VoiceStatus.FAILED -> {
                        Text(e.error ?: "Failed", color = Palette.red, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { Graph.update { VoiceLog.retrying(it, e.id) }; ClaudeWorker.enqueue(ctx, e.id) }) { Text("Retry") }
                    }
                    else -> SelectionContainer { Text(e.answer.orEmpty(), style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

private fun setMic(name: String) {
    val from = Graph.data.settings.voiceMicName.ifBlank { "Auto" }
    Confirm.change("Listen with", from, name.ifBlank { "Auto" }) { Graph.update { it.copy(settings = it.settings.copy(voiceMicName = name)) } }
}

private fun setSpeaker(name: String) {
    val from = Graph.data.settings.voiceSpeakerName.ifBlank { "Wherever media plays" }
    Confirm.change("Speak through", from, name.ifBlank { "Wherever media plays" }) { Graph.update { it.copy(settings = it.settings.copy(voiceSpeakerName = name)) } }
}

@Composable
private fun StatusRow(label: String, ok: Boolean, fix: String? = "Allow", onFix: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(if (ok) "✓" else "✗", color = if (ok) Palette.green else Palette.red, modifier = Modifier.padding(end = 8.dp))
        Text(label, Modifier.weight(1f))
        if (!ok && fix != null) TextButton(onClick = onFix) { Text(fix) }
    }
}

@Composable
private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = value, onCheckedChange = { v -> Confirm.switch(label, v) { onChange(v) } })
    }
}
