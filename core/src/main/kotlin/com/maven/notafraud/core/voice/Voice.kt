package com.maven.notafraud.core.voice

import com.maven.notafraud.core.model.AppData
import com.maven.notafraud.core.model.Horizon
import com.maven.notafraud.core.model.newId
import com.maven.notafraud.core.store.Actions
import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.LocalDate

/**
 * Voice assistant (STATE.md § 29): the glasses' (or any headset's) assistant button opens Not a Fraud's listener,
 * speech becomes text on the phone, and the text is routed. For now two commands: a to-do task, or a prompt for
 * Claude. Pure parsing and bookkeeping live here; recording, speech recognition and the Claude call are Android.
 */
@Serializable
enum class VoiceKind { TASK, CLAUDE }

@Serializable
enum class VoiceStatus { DONE, WAITING, FAILED }

/** One thing said and what came of it. [answer] = Claude's reply; [taskId] = the to-do it made. */
@Serializable
data class VoiceEntry(
    val id: String = newId(),
    val at: Long,
    val heard: String,
    val kind: VoiceKind,
    val text: String,
    val status: VoiceStatus = VoiceStatus.DONE,
    val taskId: String? = null,
    val answer: String? = null,
    val error: String? = null,
    val answeredAt: Long? = null,
)

/** What the words asked for. */
sealed interface VoiceIntent {
    data class AddTask(val title: String, val horizon: Horizon, val day: LocalDate? = null, val from: LocalDate? = null, val to: LocalDate? = null) : VoiceIntent
    data class AskClaude(val prompt: String) : VoiceIntent
    /** No command word: ask "task or Claude?" with [text] kept. */
    data class Unclear(val text: String) : VoiceIntent
    data object Empty : VoiceIntent
}

object VoiceCommand {

    private val FILLER = listOf("hey", "ok", "okay", "um", "uh", "so", "please")

    /** Longest first, so "add a task" wins over "add". */
    private val TASK_WORDS = listOf(
        "add to my to do list", "add to my todo list", "add to the to do list", "add to to do list",
        "add a task", "add task", "new task", "make a task", "create a task", "remind me to",
        "to do", "todo", "task", "add",
    )
    private val CLAUDE_WORDS = listOf(
        "hey claude", "ask claude", "claude", "clod", "cloud", "prompt", "question", "ask",
    )
    private val TASK_SUFFIXES = listOf(
        "to my to do list", "on my to do list", "to the to do list", "on the to do list", "to my list", "to the list",
        "to my todo list", "on my todo list", "to my tasks",
    )

    /** Speech recognizers write "to-do", "To Do", "todo,": compare on lower case with punctuation as spaces. */
    fun norm(s: String): String = s.lowercase()
        .replace(Regex("[^a-z0-9' ]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    fun parse(raw: String, today: LocalDate): VoiceIntent {
        val words = norm(raw)
        if (words.isBlank()) return VoiceIntent.Empty
        var w = words
        // Drop leading filler ("hey", "okay so").
        while (true) {
            val f = FILLER.firstOrNull { w == it || w.startsWith("$it ") } ?: break
            w = w.removePrefix(f).trim()
        }
        if (w.isBlank() || w in CLAUDE_WORDS || w in TASK_WORDS) return VoiceIntent.Empty
        // "cloud" / "clod" only count as Claude when they open the sentence and something follows.
        CLAUDE_WORDS.firstOrNull { w.startsWith("$it ") }?.let { c ->
            val rest = cutPrefix(raw, w.removePrefix(c).trim())
            return if (rest.isBlank()) VoiceIntent.Empty else VoiceIntent.AskClaude(rest)
        }
        TASK_WORDS.firstOrNull { w.startsWith("$it ") }?.let { t ->
            return task(w.removePrefix(t).trim(), today)
        }
        // "Finish the lab memo, add to my to do list"
        TASK_SUFFIXES.firstOrNull { w.endsWith(" $it") }?.let { s ->
            var body = w.removeSuffix(s).trim()
            for (verb in listOf("add", "put")) {
                if (body.startsWith("$verb ")) body = body.removePrefix(verb).trim()
                if (body.endsWith(" $verb")) body = body.removeSuffix(verb).trim()
            }
            return task(body, today)
        }
        return VoiceIntent.Unclear(raw.trim())
    }

    /**
     * The prompt for Claude keeps the recognizer's own capitals and punctuation: take the original text from the
     * point where the normalized remainder starts (same words, so match on the first remaining word).
     */
    private fun cutPrefix(raw: String, restNorm: String): String {
        if (restNorm.isBlank()) return ""
        val first = restNorm.substringBefore(' ')
        val idx = Regex("(?i)\\b" + Regex.escape(first) + "\\b").find(raw)?.range?.first ?: return restNorm
        return raw.substring(idx).trim()
    }

    /** Answer to "task or Claude?". */
    fun pickKind(raw: String): VoiceKind? {
        val w = norm(raw)
        return when {
            listOf("claude", "clod", "cloud", "ask", "question", "prompt").any { w == it || w.startsWith("$it ") || w.endsWith(" $it") } -> VoiceKind.CLAUDE
            listOf("task", "to do", "todo", "list", "add").any { w == it || w.contains(it) } -> VoiceKind.TASK
            else -> null
        }
    }

    private val DAYS = mapOf(
        "monday" to DayOfWeek.MONDAY, "tuesday" to DayOfWeek.TUESDAY, "wednesday" to DayOfWeek.WEDNESDAY,
        "thursday" to DayOfWeek.THURSDAY, "friday" to DayOfWeek.FRIDAY, "saturday" to DayOfWeek.SATURDAY, "sunday" to DayOfWeek.SUNDAY,
    )

    /** Next [dow] on or after [today]. */
    private fun next(today: LocalDate, dow: DayOfWeek): LocalDate {
        val diff = (dow.value - today.dayOfWeek.value + 7) % 7
        return today.plusDays(diff.toLong())
    }

    /** "finish thermo homework by friday" → title + horizon. Date words come off the end (or the start). */
    fun task(body: String, today: LocalDate): VoiceIntent {
        var t = norm(body)
        if (t.isBlank()) return VoiceIntent.Empty
        for (p in listOf("a task to ", "task to ", "to ")) if (t.startsWith(p) && t.length > p.length + 3) { t = t.removePrefix(p); break }
        for (s in TASK_SUFFIXES) if (t.endsWith(" $s")) t = t.removeSuffix(s).trim()

        var horizon = Horizon.ASAP
        var day: LocalDate? = null
        var from: LocalDate? = null
        var to: LocalDate? = null

        fun dateWord(x: String): LocalDate? = when (x) {
            "today", "tonight" -> today
            "tomorrow" -> today.plusDays(1)
            "this weekend", "the weekend", "weekend" -> next(today, DayOfWeek.SATURDAY)
            "next week" -> next(today.plusDays(1), DayOfWeek.MONDAY)
            else -> DAYS[x.removePrefix("this ").removePrefix("next ")]?.let { dow ->
                val d = next(today, dow)
                if (x.startsWith("next ") && d == today) d.plusDays(7) else d
            }
        }

        val dateWords = listOf("today", "tonight", "tomorrow", "this weekend", "the weekend", "weekend", "next week") +
            DAYS.keys.flatMap { listOf("next $it", "this $it", it) }

        // Someday / eventually / sometime.
        for (s in listOf("someday", "some day", "eventually", "sometime", "at some point")) {
            if (t.endsWith(" $s") || t.startsWith("$s ")) {
                t = t.removeSuffix(" $s").removePrefix("$s ").trim()
                return done(t, Horizon.SOMEDAY, null, null, null)
            }
        }
        // "... by friday", "... before tomorrow", "... due monday" → any time from today until then.
        for (prep in listOf("by", "before", "due", "until")) for (dw in dateWords) {
            val tail = " $prep $dw"
            if (t.endsWith(tail)) {
                val d = dateWord(dw) ?: continue
                t = t.removeSuffix(tail).trim()
                return done(t, if (d == today) Horizon.ON_DAY else Horizon.WITHIN, if (d == today) d else null, today, d)
            }
        }
        // "... on friday", "... tomorrow", "tomorrow ..." → that day.
        for (dw in dateWords) {
            val d = dateWord(dw) ?: continue
            for (tail in listOf(" on $dw", " for $dw", " $dw")) if (t.endsWith(tail)) {
                t = t.removeSuffix(tail).trim()
                return done(t, Horizon.ON_DAY, d, null, null)
            }
            if (t.startsWith("$dw ")) {
                t = t.removePrefix("$dw ").trim()
                return done(t, Horizon.ON_DAY, d, null, null)
            }
        }
        return done(t, horizon, day, from, to)
    }

    private fun done(t: String, h: Horizon, day: LocalDate?, from: LocalDate?, to: LocalDate?): VoiceIntent {
        if (t.isBlank()) return VoiceIntent.Empty
        val title = t.replaceFirstChar { it.uppercase() }
        return VoiceIntent.AddTask(title, h, day, from ?: day, to ?: day)
    }

    /** Hands-free confirm: what the user said to "Send it?". */
    enum class Answer { YES, NO, CANCEL }

    fun answer(raw: String): Answer? {
        val w = " " + norm(raw) + " "
        fun has(vararg xs: String) = xs.any { w.contains(" $it ") }
        return when {
            has("cancel", "stop", "never mind", "nevermind", "forget it", "forget about it") -> Answer.CANCEL
            has("no", "nope", "nah", "wrong", "redo", "again", "try again", "not right") -> Answer.NO
            has("yes", "yeah", "yep", "yup", "ya", "sure", "send", "send it", "do it", "correct", "right", "ok", "okay", "confirm", "go", "affirmative") -> Answer.YES
            else -> null
        }
    }

    /** "Task: Finish lab memo, by Friday." / "Prompt: what's a Biot number?" — read back before sending. */
    fun readBack(i: VoiceIntent, today: LocalDate): String = when (i) {
        is VoiceIntent.AddTask -> "Task: " + confirmText(i, today).removePrefix("Added: ")
        is VoiceIntent.AskClaude -> "Prompt: " + i.prompt.trimEnd('.', '?', '!') + "."
        else -> ""
    }

    /** The command word alone ("task", "Claude") said with nothing after it. */
    fun bareKind(raw: String): VoiceKind? {
        val w = norm(raw)
        return when (w) {
            in TASK_WORDS -> VoiceKind.TASK
            in CLAUDE_WORDS -> VoiceKind.CLAUDE
            else -> null
        }
    }

    /** "Added: finish thermo homework, by Friday." */
    fun confirmText(i: VoiceIntent.AddTask, today: LocalDate): String {
        fun name(d: LocalDate) = when (d) {
            today -> "today"
            today.plusDays(1) -> "tomorrow"
            else -> d.dayOfWeek.name.lowercase().replaceFirstChar { it.uppercase() }
        }
        val whenText = when (i.horizon) {
            Horizon.ON_DAY -> ", for ${name(i.day!!)}"
            Horizon.WITHIN -> ", by ${name(i.to!!)}"
            Horizon.SOMEDAY -> ", someday"
            Horizon.ASAP -> ""
        }
        return "Added: ${i.title}$whenText."
    }
}

object VoiceLog {
    const val KEEP = 100

    private fun add(d: AppData, e: VoiceEntry) = d.copy(voice = (d.voice + e).takeLast(KEEP))

    /** Puts the task on the to-do list and logs it. Returns the data and the new task's id. */
    fun addTask(d: AppData, heard: String, i: VoiceIntent.AddTask, estMin: Int, now: Long): Pair<AppData, String> {
        val withTask = Actions.addTodo(d, i.title, i.horizon, i.day, i.from, i.to, estMin, now)
        val id = withTask.tasks.last().id
        return add(withTask, VoiceEntry(at = now, heard = heard, kind = VoiceKind.TASK, text = i.title, taskId = id)) to id
    }

    /** Logs a prompt waiting for Claude; the Android worker fills in the answer. */
    fun ask(d: AppData, heard: String, prompt: String, now: Long): Pair<AppData, String> {
        val e = VoiceEntry(at = now, heard = heard, kind = VoiceKind.CLAUDE, text = prompt, status = VoiceStatus.WAITING)
        return add(d, e) to e.id
    }

    fun answered(d: AppData, id: String, answer: String, now: Long) = edit(d, id) { it.copy(status = VoiceStatus.DONE, answer = answer, error = null, answeredAt = now) }

    fun failed(d: AppData, id: String, error: String, now: Long) = edit(d, id) { it.copy(status = VoiceStatus.FAILED, error = error, answeredAt = now) }

    fun retrying(d: AppData, id: String) = edit(d, id) { it.copy(status = VoiceStatus.WAITING, error = null) }

    fun delete(d: AppData, id: String) = d.copy(voice = d.voice.filterNot { it.id == id })

    private fun edit(d: AppData, id: String, fn: (VoiceEntry) -> VoiceEntry) = d.copy(voice = d.voice.map { if (it.id == id) fn(it) else it })
}
