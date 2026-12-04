package com.maven.notafraud.core.voice

import com.maven.notafraud.core.model.AppData
import com.maven.notafraud.core.model.Horizon
import com.maven.notafraud.core.model.newId
import com.maven.notafraud.core.store.Actions
import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime

/**
 * Voice assistant (STATE.md § 29): the glasses' (or any headset's) assistant button opens Not a Fraud's listener,
 * speech becomes text on the phone, and the text is routed. For now two commands: a to-do task, or a prompt for
 * Claude. Pure parsing and bookkeeping live here; recording, speech recognition and the Claude call are Android.
 */
@Serializable
enum class VoiceKind { TASK, CLAUDE, TEXT }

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
    /**
     * [at]: plan it at exactly this time on [day] ("at 3:30 pm"). [dueTime]: finish by this time on [day] ("by 5").
     * [estMin]: "for 20 minutes"; null = the setting's default.
     */
    data class AddTask(
        val title: String,
        val horizon: Horizon,
        val day: LocalDate? = null,
        val from: LocalDate? = null,
        val to: LocalDate? = null,
        val at: LocalTime? = null,
        val dueTime: LocalTime? = null,
        val estMin: Int? = null,
    ) : VoiceIntent
    data class AskClaude(val prompt: String) : VoiceIntent
    /**
     * A text to a person. [to] null = ask who ("reply" with no name = whoever messaged last, [reply] true);
     * [body] null = ask what it should say.
     */
    data class SendText(val to: String?, val body: String?, val reply: Boolean = false) : VoiceIntent
    /** No command word: ask "task or prompt?" with [text] kept. */
    data class Unclear(val text: String) : VoiceIntent
    data object Empty : VoiceIntent
}

/**
 * Turns what was said into a command. Fluent on purpose: cue words anywhere near the start ("send a task to…",
 * "I need to…", "remind me to…", "ask Claude…", "quick question…"), a question with no cue goes to Claude, and a task
 * can carry its day, time and length ("…tomorrow at 3:30 pm for 20 minutes"). Anything it gets wrong is caught by the
 * hands-free read-back.
 */
object VoiceCommand {

    /** Said before the real start; dropped, repeatedly ("okay so can you …"). */
    private val FILLER = listOf(
        "hey not a fraud", "hey", "ok", "okay", "um", "uh", "so", "please", "alright", "all right", "yo",
        "can you", "could you", "would you", "will you", "i want you to", "i'd like you to", "id like you to",
        "i want to", "i'd like to", "id like to", "go ahead and", "let's", "lets", "just",
    )

    /** Longest first. Whatever follows is the task. */
    private val TASK_CUES = listOf(
        "send a task to my to do list to", "send a task to the to do list to", "send a task to", "send a task for",
        "send a task saying", "send a task that says", "send a task", "send task to", "send task",
        "add a task to", "add a task for", "add a task", "add task to", "add task", "add to my to do list",
        "add to my todo list", "add to the to do list", "add to my list", "add to the list",
        "put on my to do list", "put on my list", "make a task to", "make a task for", "make a task", "create a task to",
        "create a task", "set a task to", "set a task", "new task to", "new task", "a task to", "task to", "task for", "task",
        "make a to do to", "make a to do", "new to do", "to do item", "to do", "todo",
        "remind me to", "remind me", "don't forget to", "dont forget to", "make sure i", "make sure to",
        "i need to", "i have to", "i gotta", "i've got to", "ive got to", "i got to", "i should",
        "need to", "have to", "gotta", "schedule", "add",
    )

    /** Longest first. Whatever follows is the prompt. */
    private val CLAUDE_CUES = listOf(
        "send a prompt to claude saying", "send a prompt to claude asking", "send a prompt to claude",
        "send a prompt saying", "send a prompt asking", "send a prompt about", "send a prompt", "send prompt",
        "send claude", "send to claude", "send a question", "send a message to claude", "message claude", "prompt claude",
        "a prompt", "prompt", "hey claude", "ask claude to", "ask claude", "claude",
        "i have a question for claude", "i have a question", "question for claude", "quick question", "question",
        "ask", "look up", "look it up", "tell me", "explain", "define", "help me understand",
    )

    /** Longest first. Whatever follows is "<who> <what>"; "reply" cues mean the last person who wrote. */
    private val TEXT_CUES = listOf(
        "send a text message to", "send a text to", "send a text", "send text to", "send a message to", "send a message",
        "send message to", "text message", "write a text to", "shoot a text to", "text", "texts",
        "message", "tell", "let", "reply back to", "reply to", "reply back", "reply", "respond to", "respond", "write back to", "write back",
    )
    private val REPLY_CUES = setOf("reply back", "reply", "respond", "write back")

    /** Between the person and the message: "text mom saying I'm late". */
    private val TEXT_SEPARATORS = listOf(
        "and tell him", "and tell her", "and tell them", "and let him know", "and let her know", "and let them know",
        "that says", "saying that", "saying", "and say", "to say", "know that", "know", "that",
    )

    /** Kept in the prompt ("explain how fins work" stays whole). */
    private val CLAUDE_KEEP = setOf("tell me", "explain", "define", "help me understand")

    /** Speech recognizers misspell Claude. Checked as whole words at the start. */
    private val CLAUDE_SOUNDALIKES = listOf("clod", "cloud", "clawed", "claud", "klaus", "claude's")

    /** No cue but clearly a question: Claude. ("do" is left out: "do the dishes" is a task.) */
    private val QUESTION_STARTS = listOf(
        "what", "what's", "whats", "how", "how's", "hows", "why", "who", "who's", "whos", "where", "which", "when",
        "is", "are", "was", "were", "does", "did", "should", "could", "would", "can", "will", "whats",
    )

    private val TASK_SUFFIXES = listOf(
        "to my to do list", "on my to do list", "to the to do list", "on the to do list", "to my list", "to the list",
        "to my todo list", "on my todo list", "to my tasks", "as a task", "as a to do",
    )

    /** Lower case, "p.m." → "pm", punctuation as spaces (":" kept for times). */
    fun norm(s: String): String = s.lowercase()
        .replace(Regex("""\b([ap])\.\s?m\.?"""), "$1m")
        .replace("’", "'")
        .replace(Regex("[^a-z0-9': ]"), " ")
        .replace(Regex("(?<![0-9]):|:(?![0-9])"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun startsWith(w: String, cue: String) = w == cue || w.startsWith("$cue ")
    private fun cut(w: String, cue: String) = w.removePrefix(cue).trim()

    private fun stripFiller(w0: String): String {
        var w = w0
        while (true) {
            val f = FILLER.firstOrNull { startsWith(w, it) } ?: return w
            w = cut(w, f)
        }
    }

    fun parse(raw: String, today: LocalDate, clock: LocalTime? = null, names: List<String> = emptyList()): VoiceIntent {
        val w = stripFiller(norm(raw))
        if (w.isBlank() || bareKind(w) != null) return VoiceIntent.Empty

        // Prompt cues first: "ask Claude to add up…" is a prompt even though it says "add".
        CLAUDE_CUES.firstOrNull { startsWith(w, it) }?.let { c ->
            var rest = cut(w, c)
            for (p in listOf("to ", "about ", "saying ", "asking ", "that ", "if ")) if (c.endsWith("claude") || c.startsWith("send")) {
                if (rest.startsWith(p) && p != "if " && p != "about ") { rest = rest.removePrefix(p); break }
            }
            if (c in CLAUDE_KEEP) rest = "$c $rest".trim()
            return if (rest.isBlank()) VoiceIntent.Empty else VoiceIntent.AskClaude(original(raw, rest))
        }
        CLAUDE_SOUNDALIKES.firstOrNull { w.startsWith("$it ") }?.let { c ->
            return VoiceIntent.AskClaude(original(raw, cut(w, c)))
        }
        TEXT_CUES.firstOrNull { startsWith(w, it) }?.let { c ->
            text(raw, cut(w, c), c, names)?.let { return it }
        }
        TASK_CUES.firstOrNull { startsWith(w, it) }?.let { t ->
            return task(cut(w, t), today, clock)
        }
        // "Do the dishes at 3, add to my to do list"
        TASK_SUFFIXES.firstOrNull { w.endsWith(" $it") }?.let { s ->
            var body = w.removeSuffix(s).trim()
            for (verb in listOf("add", "put", "send", "and add", "and put")) {
                if (body.endsWith(" $verb")) body = body.removeSuffix(verb).trim()
                if (startsWith(body, verb)) body = cut(body, verb)
            }
            return task(body, today, clock)
        }
        if (QUESTION_STARTS.any { startsWith(w, it) }) return VoiceIntent.AskClaude(raw.trim())
        return VoiceIntent.Unclear(raw.trim())
    }

    /**
     * "mom i'm running late" → (Mom, "I'm running late"). The person is found by a separator word ("saying", "that"),
     * else the longest known name ([names]: contacts and people with messages waiting) the words start with, else
     * the first word. "let" only counts as "let <someone> know". Null = not a text after all ("tell me" is Claude's).
     */
    private fun text(raw: String, rest0: String, cue: String, names: List<String>): VoiceIntent? {
        var rest = rest0
        val reply = cue.startsWith("reply") || cue.startsWith("respond") || cue.startsWith("write back")
        if (cue == "let" && !Regex("""\bknow\b""").containsMatchIn(rest)) return null
        if (cue == "tell" && (startsWith(rest, "me") || rest.isBlank())) return null
        if (cue == "message" && rest.isBlank()) return VoiceIntent.SendText(null, null)
        for (p in listOf("to ", "a text to ", "a message to ")) if (rest.startsWith(p)) rest = rest.removePrefix(p)
        if (rest.isBlank()) return VoiceIntent.SendText(null, null, reply)
        if (cue in REPLY_CUES && !names.any { n -> startsWith(rest, norm(n)) }) {
            // "reply I'll be there in 5" — no name: whoever wrote last.
            var body = rest
            for (sep in TEXT_SEPARATORS) if (startsWith(body, sep)) { body = cut(body, sep); break }
            return VoiceIntent.SendText(null, original(raw, body).ifBlank { null }, reply = true)
        }
        val words = rest.split(' ')
        fun dropSep(b: String): String { for (sep in TEXT_SEPARATORS) if (startsWith(b, sep)) return cut(b, sep); return b }
        // 1. A known name (contacts, people with messages waiting).
        val hit = names.map { it to norm(it) }.filter { (_, n) -> n.isNotBlank() && startsWith(rest, n) }.maxByOrNull { it.second.length }
        if (hit != null) {
            val body = dropSep(cut(rest, hit.second))
            return VoiceIntent.SendText(hit.first, original(raw, body).ifBlank { null }, reply)
        }
        // 1b. A name the recognizer spelled its own way ("Devin" for Devon): the first one or two words, by sound.
        for (k in minOf(2, words.size) downTo 1) {
            val said = words.take(k).joinToString(" ")
            val name = Names.best(names, said) ?: continue
            val body = dropSep(words.drop(k).joinToString(" "))
            return VoiceIntent.SendText(name, original(raw, body).ifBlank { null }, reply)
        }
        // 2. A separator within the first few words: "text John Smith saying …".
        for (i in 1..minOf(3, words.size - 1)) {
            val tail = words.drop(i).joinToString(" ")
            val sep = TEXT_SEPARATORS.firstOrNull { startsWith(tail, it) } ?: continue
            val who = words.take(i).joinToString(" ")
            return VoiceIntent.SendText(pretty(who, names), original(raw, cut(tail, sep)).ifBlank { null }, reply)
        }
        // 3. First word is the person.
        val body = words.drop(1).joinToString(" ")
        return VoiceIntent.SendText(pretty(words[0], names), original(raw, body).ifBlank { null }, reply)
    }

    private fun pretty(who: String, names: List<String>): String =
        names.firstOrNull { norm(it) == who } ?: who.split(' ').joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }

    /**
     * The prompt for Claude keeps the recognizer's own capitals and punctuation: take the original text from the
     * point where the normalized remainder starts (match on its first word, searching from the end of the cue).
     */
    private fun original(raw: String, restNorm: String): String {
        if (restNorm.isBlank()) return ""
        val first = restNorm.substringBefore(' ')
        val words = restNorm.split(' ').size
        // Find the last occurrence of the first word that still leaves enough words after it.
        val matches = Regex("(?i)(?<![a-z0-9'])" + Regex.escape(first) + "(?![a-z0-9'])").findAll(raw).map { it.range.first }.toList()
        val idx = matches.lastOrNull { norm(raw.substring(it)).split(' ').size >= words } ?: return restNorm
        return raw.substring(idx).trim()
    }

    /** Answer to "task or prompt?". */
    fun pickKind(raw: String): VoiceKind? {
        val w = " " + norm(raw) + " "
        fun has(vararg xs: String) = xs.any { w.contains(" $it ") }
        return when {
            has("claude", "clod", "cloud", "ask", "question", "prompt", "prompts") -> VoiceKind.CLAUDE
            has("text", "message", "reply") -> VoiceKind.TEXT
            has("task", "tasks", "to do", "todo", "list", "add") -> VoiceKind.TASK
            else -> null
        }
    }

    /** The command word alone ("task", "send a prompt") said with nothing after it. */
    fun bareKind(raw: String): VoiceKind? {
        val w = stripFiller(norm(raw))
        return when {
            w.isBlank() -> null
            w in CLAUDE_CUES || w in CLAUDE_SOUNDALIKES -> VoiceKind.CLAUDE
            w in TEXT_CUES && w != "let" && w != "tell" -> VoiceKind.TEXT
            w in TASK_CUES -> VoiceKind.TASK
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

    private val NUMBER_WORDS = mapOf(
        "a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7,
        "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12, "fifteen" to 15, "twenty" to 20,
        "thirty" to 30, "forty" to 40, "forty five" to 45, "fifty" to 50, "sixty" to 60, "ninety" to 90, "couple" to 2, "a couple" to 2,
    )

    private fun num(x: String): Int? = x.toIntOrNull() ?: NUMBER_WORDS[x.trim()]

    private const val NUM = """(\d+|a couple|couple|an|a|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|fifteen|twenty|thirty|forty five|forty|fifty|sixty|ninety)"""

    /** Pulls [re] out of [t]; returns the match and what's left (spaces tidied). */
    private fun take(t: String, re: Regex): Pair<MatchResult, String>? {
        val m = re.find(t) ?: return null
        val left = (t.substring(0, m.range.first) + " " + t.substring(m.range.last + 1)).replace(Regex("\\s+"), " ").trim()
        return m to left
    }

    /** "finish thermo homework by friday at 3 pm for 20 minutes" → title + day + time + length. */
    fun task(body: String, today: LocalDate, clock: LocalTime? = null): VoiceIntent {
        var t = norm(body)
        if (t.isBlank()) return VoiceIntent.Empty
        for (p in listOf("a task to ", "task to ", "to ", "for ", "saying ", "that says ")) if (t.startsWith(p) && t.length > p.length + 3) { t = t.removePrefix(p); break }
        for (s in TASK_SUFFIXES) if (t.endsWith(" $s")) t = t.removeSuffix(s).trim()

        // Length: "for 20 minutes", "for an hour", "for half an hour", "for an hour and a half".
        var est: Int? = null
        take(t, Regex("""\bfor (half an hour|an hour and a half|$NUM (minutes?|mins?|hours?|hrs?))\b"""))?.let { (m, left) ->
            est = when (val g = m.groupValues[1]) {
                "half an hour" -> 30
                "an hour and a half" -> 90
                else -> num(m.groupValues[2])?.let { n -> if (m.groupValues[3].startsWith("h")) n * 60 else n }
            }
            if (est != null) t = left
        }

        // Rough part of day.
        var pm: Boolean? = null
        var partDay: LocalDate? = null
        take(t, Regex("""\b(this|in the) (morning|afternoon|evening)\b|\btonight\b"""))?.let { (m, left) ->
            pm = !m.value.endsWith("morning")
            if (m.value.startsWith("this") || m.value == "tonight") partDay = today
            t = left
        }

        // Time: "at 3:30 pm", "at 3 30", "at 3", "at noon", "3:30 pm", "by 5 pm", "in 2 hours", "in 20 minutes".
        var at: LocalTime? = null
        var dueTime: LocalTime? = null
        var dayFromClock: LocalDate? = null
        val timeRe = Regex("""\b(at|by|before|around|for)? ?(\d{1,2})(?::(\d{2})| (\d{2})(?= ?(?:am|pm)\b))? ?(am|pm|o'clock|oclock)\b|\b(at|by|before|around) (\d{1,2})(?::(\d{2})| (\d{2})\b)?\b|\b(at|by|before|around)? ?(noon|midday|midnight)\b""")
        take(t, timeRe)?.let { (m, left) ->
            val g = m.groupValues
            val prep: String
            var h: Int
            var min = 0
            var mer: String? = null
            when {
                g[2].isNotEmpty() -> { prep = g[1]; h = g[2].toInt(); min = (g[3].ifEmpty { g[4] }).toIntOrNull() ?: 0; mer = g[5] }
                g[7].isNotEmpty() -> { prep = g[6]; h = g[7].toInt(); min = (g[8].ifEmpty { g[9] }).toIntOrNull() ?: 0 }
                else -> { prep = g[10]; h = if (g[11] == "midnight") 0 else 12 }
            }
            if (h > 23 || min > 59) return@let
            if (mer == "pm" && h < 12) h += 12
            if (mer == "am" && h == 12) h = 0
            if (mer != "am" && mer != "pm" && h in 1..11 && g[11].isEmpty()) {
                // No am/pm: evening words or 1–6 mean afternoon; otherwise morning.
                h = if (pm == true || (pm == null && h <= 6)) h + 12 else h
            }
            val time = LocalTime.of(h, min)
            if (prep == "by" || prep == "before") dueTime = time else at = time
            t = left
        }
        take(t, Regex("""\bin $NUM (minutes?|mins?|hours?|hrs?)\b"""))?.let { (m, left) ->
            val n = num(m.groupValues[1]) ?: return@let
            val c = clock ?: return@let
            val mins = if (m.groupValues[2].startsWith("h")) n * 60 else n
            val total = c.toSecondOfDay() / 60 + mins
            dayFromClock = today.plusDays((total / (24 * 60)).toLong())
            at = LocalTime.of((total / 60) % 24, total % 60)
            t = left
        }

        // Someday / eventually.
        for (s in listOf("someday", "some day", "eventually", "sometime", "at some point", "whenever")) {
            if (t.endsWith(" $s") || t.startsWith("$s ")) {
                t = t.removeSuffix(" $s").removePrefix("$s ").trim()
                return done(t, Horizon.SOMEDAY, null, null, null, null, null, est)
            }
        }

        fun dateWord(x: String): LocalDate? = when (x) {
            "today" -> today
            "tomorrow" -> today.plusDays(1)
            "the day after tomorrow" -> today.plusDays(2)
            "this weekend", "the weekend", "weekend" -> next(today, DayOfWeek.SATURDAY)
            "next week" -> next(today.plusDays(1), DayOfWeek.MONDAY)
            else -> DAYS[x.removePrefix("this ").removePrefix("next ")]?.let { dow ->
                val d = next(today, dow)
                if (x.startsWith("next ") && d == today) d.plusDays(7) else d
            }
        }
        val dateWords = listOf("the day after tomorrow", "today", "tomorrow", "this weekend", "the weekend", "weekend", "next week") +
            DAYS.keys.flatMap { listOf("next $it", "this $it", it) }

        // "... by friday", "... due monday" → any time from today until then.
        for (prep in listOf("by", "before", "due", "until")) for (dw in dateWords) {
            val tail = " $prep $dw"
            val head = "$prep $dw "
            val hit = when { t.endsWith(tail) -> t.removeSuffix(tail); t.startsWith(head) -> t.removePrefix(head); t.contains("$tail ") -> t.replace("$tail ", " "); else -> null }
            if (hit != null) {
                val d = dateWord(dw) ?: continue
                t = hit.trim()
                return if (d == today || dueTime != null || at != null) done(t, Horizon.ON_DAY, d, null, null, at, dueTime, est)
                else done(t, Horizon.WITHIN, null, today, d, null, null, est)
            }
        }
        // "... on friday", "... tomorrow", "tomorrow ..." → that day.
        for (dw in dateWords) {
            val d = dateWord(dw) ?: continue
            var hit: String? = null
            for (tail in listOf(" on $dw", " for $dw", " $dw")) if (t.endsWith(tail)) { hit = t.removeSuffix(tail); break }
            if (hit == null && t.startsWith("$dw ")) hit = t.removePrefix("$dw ")
            if (hit == null) for (mid in listOf(" on $dw ", " $dw ")) if (t.contains(mid)) { hit = t.replace(mid, " "); break }
            if (hit != null) return done(hit.trim(), Horizon.ON_DAY, d, null, null, at, dueTime, est)
        }
        // A time with no day: today, or tomorrow if that time has already gone.
        val clockTime = at ?: dueTime
        if (clockTime != null || partDay != null || dayFromClock != null) {
            val d = dayFromClock ?: if (clock != null && clockTime != null && clockTime < clock && partDay == null) today.plusDays(1) else today
            return done(t, Horizon.ON_DAY, d, null, null, at, dueTime, est)
        }
        return done(t, Horizon.ASAP, null, null, null, null, null, est)
    }

    private fun done(t0: String, h: Horizon, day: LocalDate?, from: LocalDate?, to: LocalDate?, at: LocalTime?, dueTime: LocalTime?, est: Int?): VoiceIntent {
        var t = t0.trim()
        for (p in listOf("to ", "and ")) if (t.startsWith(p) && t.length > p.length + 3) t = t.removePrefix(p)
        for (sfx in listOf(" at", " on", " by", " for", " and")) if (t.endsWith(sfx)) t = t.removeSuffix(sfx)
        if (t.isBlank()) return VoiceIntent.Empty
        val title = t.replaceFirstChar { it.uppercase() }
        return VoiceIntent.AddTask(title, h, day, from ?: day, to ?: day, at, dueTime, est)
    }

    /** Hands-free confirm: what the user said to "Send it?". */
    enum class Answer { YES, NO, CANCEL }

    fun answer(raw: String): Answer? {
        val w = " " + norm(raw) + " "
        fun has(vararg xs: String) = xs.any { w.contains(" $it ") }
        return when {
            has("cancel", "stop", "never mind", "nevermind", "forget it", "forget about it", "scratch that") -> Answer.CANCEL
            has("no", "nope", "nah", "wrong", "redo", "again", "try again", "not right", "change it") -> Answer.NO
            has("yes", "yeah", "yep", "yup", "ya", "sure", "send", "send it", "do it", "correct", "right", "ok", "okay",
                "confirm", "go", "affirmative", "perfect", "sounds good", "that's right", "thats right", "good") -> Answer.YES
            else -> null
        }
    }

    /** "Task: Do the dishes, today at 3:30 PM." / "Prompt: what's a Biot number." — read back before sending. */
    fun readBack(i: VoiceIntent, today: LocalDate): String = when (i) {
        is VoiceIntent.AddTask -> "Task: " + confirmText(i, today).removePrefix("Added: ")
        is VoiceIntent.AskClaude -> "Prompt: " + i.prompt.trimEnd('.', '?', '!') + "."
        is VoiceIntent.SendText -> (if (i.reply) "Reply to " else "Text to ") + (i.to ?: "the last person who wrote") + ": " + (i.body ?: "").trimEnd('.') + "."
        else -> ""
    }

    fun timeText(t: LocalTime): String = when {
        t.hour == 12 && t.minute == 0 -> "noon"
        t.hour == 0 && t.minute == 0 -> "midnight"
        else -> {
            val h = if (t.hour % 12 == 0) 12 else t.hour % 12
            (if (t.minute == 0) "$h" else "$h:%02d".format(t.minute)) + if (t.hour < 12) " AM" else " PM"
        }
    }

    /** "Added: Do the dishes, today at 3:30 PM, 20 minutes." */
    fun confirmText(i: VoiceIntent.AddTask, today: LocalDate): String {
        fun name(d: LocalDate) = when (d) {
            today -> "today"
            today.plusDays(1) -> "tomorrow"
            else -> d.dayOfWeek.name.lowercase().replaceFirstChar { it.uppercase() }
        }
        val whenText = when (i.horizon) {
            Horizon.ON_DAY -> ", " + (if (i.at == null && i.dueTime == null && i.day != today) "for " else "") + name(i.day!!) +
                (i.at?.let { " at " + timeText(it) } ?: "") + (i.dueTime?.let { " by " + timeText(it) } ?: "")
            Horizon.WITHIN -> ", by ${name(i.to!!)}"
            Horizon.SOMEDAY -> ", someday"
            Horizon.ASAP -> ""
        }
        val len = i.estMin?.let { if (it % 60 == 0) ", ${it / 60} hour" + (if (it > 60) "s" else "") else ", $it minutes" } ?: ""
        return "Added: ${i.title}$whenText$len."
    }
}

object VoiceLog {
    const val KEEP = 100

    private fun add(d: AppData, e: VoiceEntry) = d.copy(voice = (d.voice + e).takeLast(KEEP))

    /** Puts the task on the to-do list and logs it. Returns the data and the new task's id. */
    fun addTask(d: AppData, heard: String, i: VoiceIntent.AddTask, estMin: Int, now: Long): Pair<AppData, String> {
        var withTask = Actions.addTodo(d, i.title, i.horizon, i.day, i.from, i.to, i.estMin ?: estMin, now)
        val id = withTask.tasks.last().id
        val day = i.day
        if (day != null && (i.at != null || i.dueTime != null)) {
            val zone = com.maven.notafraud.core.plan.Time.zone(d.settings.zoneId)
            fun ms(t: LocalTime) = com.maven.notafraud.core.plan.Time.at(day, t.hour * 60 + t.minute, zone)
            withTask = withTask.copy(tasks = withTask.tasks.map { t ->
                if (t.id != id) t else t.copy(
                    atTime = i.at?.let(::ms),
                    dueAt = i.dueTime?.let(::ms) ?: t.dueAt,
                )
            })
        }
        return add(withTask, VoiceEntry(at = now, heard = heard, kind = VoiceKind.TASK, text = i.title, taskId = id)) to id
    }

    /** Logs a prompt waiting for Claude; the Android worker fills in the answer. */
    fun ask(d: AppData, heard: String, prompt: String, now: Long): Pair<AppData, String> {
        val e = VoiceEntry(at = now, heard = heard, kind = VoiceKind.CLAUDE, text = prompt, status = VoiceStatus.WAITING)
        return add(d, e) to e.id
    }

    /** A text that went out (or didn't): [result] e.g. "Sent by SMS" / "Replied on Snapchat". */
    fun texted(d: AppData, heard: String, to: String, body: String, result: String, ok: Boolean, now: Long): AppData =
        add(d, VoiceEntry(
            at = now, heard = heard, kind = VoiceKind.TEXT, text = "To $to: $body",
            status = if (ok) VoiceStatus.DONE else VoiceStatus.FAILED,
            answer = if (ok) result else null, error = if (ok) null else result, answeredAt = now,
        ))

    fun answered(d: AppData, id: String, answer: String, now: Long) = edit(d, id) { it.copy(status = VoiceStatus.DONE, answer = answer, error = null, answeredAt = now) }

    fun failed(d: AppData, id: String, error: String, now: Long) = edit(d, id) { it.copy(status = VoiceStatus.FAILED, error = error, answeredAt = now) }

    fun retrying(d: AppData, id: String) = edit(d, id) { it.copy(status = VoiceStatus.WAITING, error = null) }

    fun delete(d: AppData, id: String) = d.copy(voice = d.voice.filterNot { it.id == id })

    private fun edit(d: AppData, id: String, fn: (VoiceEntry) -> VoiceEntry) = d.copy(voice = d.voice.map { if (it.id == id) fn(it) else it })
}
