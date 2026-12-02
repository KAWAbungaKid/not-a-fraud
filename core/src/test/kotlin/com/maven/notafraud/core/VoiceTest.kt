package com.maven.notafraud.core

import com.maven.notafraud.core.model.AppData
import com.maven.notafraud.core.model.Horizon
import com.maven.notafraud.core.voice.VoiceCommand
import com.maven.notafraud.core.voice.VoiceIntent
import com.maven.notafraud.core.voice.VoiceKind
import com.maven.notafraud.core.voice.VoiceLog
import com.maven.notafraud.core.voice.VoiceStatus
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class VoiceTest {
    // A Tuesday.
    private val today = LocalDate.of(2026, 12, 1)

    private fun task(s: String) = assertIs<VoiceIntent.AddTask>(VoiceCommand.parse(s, today))

    @Test fun plainTask() {
        val t = task("Task, finish the thermo homework.")
        assertEquals("Finish the thermo homework", t.title)
        assertEquals(Horizon.ASAP, t.horizon)
    }

    @Test fun taskWords() {
        assertEquals("Buy creatine", task("add buy creatine").title)
        assertEquals("Call the dentist", task("Remind me to call the dentist").title)
        assertEquals("Email professor", task("To-do: email professor").title)
        assertEquals("Wash the car", task("Okay, add a task to wash the car").title)
        assertEquals("Wash the car", task("wash the car, add to my to do list").title)
    }

    @Test fun byADay() {
        val t = task("task finish lab memo by Friday")
        assertEquals("Finish lab memo", t.title)
        assertEquals(Horizon.WITHIN, t.horizon)
        assertEquals(today, t.from)
        assertEquals(LocalDate.of(2026, 12, 4), t.to)
    }

    @Test fun onADay() {
        val t = task("task call mom tomorrow")
        assertEquals("Call mom", t.title)
        assertEquals(Horizon.ON_DAY, t.horizon)
        assertEquals(today.plusDays(1), t.day)
        val s = task("add tomorrow pick up the package")
        assertEquals("Pick up the package", s.title)
        assertEquals(today.plusDays(1), s.day)
        assertEquals(today, task("task study heat transfer today").day)
        assertEquals(today.plusDays(7), task("task review notes next tuesday").day)
        assertEquals(today, task("task review notes on tuesday").day)
    }

    @Test fun someday() {
        val t = task("add learn the piano someday")
        assertEquals("Learn the piano", t.title)
        assertEquals(Horizon.SOMEDAY, t.horizon)
    }

    @Test fun claude() {
        val c = assertIs<VoiceIntent.AskClaude>(VoiceCommand.parse("Claude, what's the Biot number for a thin fin?", today))
        assertEquals("what's the Biot number for a thin fin?", c.prompt)
        assertIs<VoiceIntent.AskClaude>(VoiceCommand.parse("Hey Claude how long do I boil an egg", today))
        assertIs<VoiceIntent.AskClaude>(VoiceCommand.parse("ask Claude how long do I boil an egg", today))
        assertEquals(VoiceIntent.Empty, VoiceCommand.parse("Claude", today))
    }

    @Test fun unclearAndEmpty() {
        assertIs<VoiceIntent.Unclear>(VoiceCommand.parse("what time is the game", today))
        assertEquals(VoiceIntent.Empty, VoiceCommand.parse("  ", today))
        assertEquals(VoiceIntent.Empty, VoiceCommand.parse("task", today))
    }

    @Test fun pickKind() {
        assertEquals(VoiceKind.CLAUDE, VoiceCommand.pickKind("Claude"))
        assertEquals(VoiceKind.TASK, VoiceCommand.pickKind("a task"))
        assertEquals(VoiceKind.TASK, VoiceCommand.pickKind("to do"))
        assertNull(VoiceCommand.pickKind("banana"))
    }

    @Test fun confirm() {
        assertEquals("Added: Finish lab memo, by Friday.", VoiceCommand.confirmText(task("task finish lab memo by friday"), today))
        assertEquals("Added: Call mom, for tomorrow.", VoiceCommand.confirmText(task("task call mom tomorrow"), today))
    }

    @Test fun logAddsTaskAndKeepsHistory() {
        val i = task("task finish lab memo by friday")
        val (d, id) = VoiceLog.addTask(AppData(), "task finish lab memo by friday", i, 30, 1000)
        assertEquals(id, d.tasks.single().id)
        assertEquals(Horizon.WITHIN, d.tasks.single().horizon)
        assertEquals(id, d.voice.single().taskId)

        val (d2, qid) = VoiceLog.ask(d, "claude hi", "hi", 2000)
        assertEquals(VoiceStatus.WAITING, d2.voice.last().status)
        val d3 = VoiceLog.answered(d2, qid, "Hello!", 3000)
        assertEquals("Hello!", d3.voice.last().answer)
        assertEquals(VoiceStatus.DONE, d3.voice.last().status)

        var big = d3
        repeat(120) { big = VoiceLog.ask(big, "q", "q$it", it.toLong()).first }
        assertEquals(VoiceLog.KEEP, big.voice.size)
    }

    @Test fun handsFree() {
        assertEquals(VoiceCommand.Answer.YES, VoiceCommand.answer("Yes."))
        assertEquals(VoiceCommand.Answer.YES, VoiceCommand.answer("yeah send it"))
        assertEquals(VoiceCommand.Answer.NO, VoiceCommand.answer("No, that's wrong"))
        assertEquals(VoiceCommand.Answer.CANCEL, VoiceCommand.answer("never mind"))
        assertNull(VoiceCommand.answer("banana"))
        assertNull(VoiceCommand.answer("now"))
        assertEquals("Task: Finish lab memo, by Friday.", VoiceCommand.readBack(task("task finish lab memo by friday"), today))
        val p = VoiceCommand.parse("prompt what's a Biot number?", today)
        assertEquals("Prompt: what's a Biot number.", VoiceCommand.readBack(p, today))
        assertEquals(VoiceKind.CLAUDE, VoiceCommand.pickKind("prompt"))
        assertEquals(VoiceKind.TASK, VoiceCommand.bareKind("Task."))
        assertEquals(VoiceKind.CLAUDE, VoiceCommand.bareKind("prompt"))
    }
}
