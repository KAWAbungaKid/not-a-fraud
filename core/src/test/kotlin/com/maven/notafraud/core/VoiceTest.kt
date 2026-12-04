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
        assertIs<VoiceIntent.Unclear>(VoiceCommand.parse("the game tonight", today))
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

    private val clock = java.time.LocalTime.of(0, 44)
    private fun t2(s: String) = assertIs<VoiceIntent.AddTask>(VoiceCommand.parse(s, today, clock))

    @Test fun fluentCues() {
        assertEquals("Do the dishes", t2("Send a task to do the dishes").title)
        assertEquals("Do the dishes", t2("can you add a task to do the dishes").title)
        assertEquals("Call the bank", t2("I need to call the bank").title)
        assertEquals("Take out the trash", t2("Don't forget to take out the trash").title)
        assertEquals("Buy milk", t2("okay so remind me to buy milk").title)
        val p = assertIs<VoiceIntent.AskClaude>(VoiceCommand.parse("Send a prompt asking how heat pipes work", today))
        assertEquals("how heat pipes work", p.prompt)
        assertIs<VoiceIntent.AskClaude>(VoiceCommand.parse("What's the density of aluminum?", today))
        assertIs<VoiceIntent.AskClaude>(VoiceCommand.parse("quick question, is 6061 weldable", today))
        assertIs<VoiceIntent.AskClaude>(VoiceCommand.parse("ask Claude to add up my grades", today))
        assertEquals("explain fin efficiency", assertIs<VoiceIntent.AskClaude>(VoiceCommand.parse("explain fin efficiency", today)).prompt)
    }

    @Test fun times() {
        val a = t2("send a task to do the dishes at 3:30pm")
        assertEquals("Do the dishes", a.title)
        assertEquals(Horizon.ON_DAY, a.horizon)
        assertEquals(today, a.day)
        assertEquals(java.time.LocalTime.of(15, 30), a.at)
        assertEquals("Task: Do the dishes, today at 3:30 PM.", VoiceCommand.readBack(a, today))

        assertEquals(java.time.LocalTime.of(15, 30), t2("Send a task to do the dishes at 3:30 p.m.").at)
        assertEquals(java.time.LocalTime.of(15, 0), t2("task do laundry at 3").at)
        assertEquals(java.time.LocalTime.of(9, 0), t2("task email professor at 9").at)
        assertEquals(java.time.LocalTime.of(20, 0), t2("task call mom tonight at 8").at)
        assertEquals(java.time.LocalTime.of(12, 0), t2("task lunch with Sam at noon").at)

        val b = t2("remind me to call the dentist tomorrow at 10 am")
        assertEquals("Call the dentist", b.title)
        assertEquals(today.plusDays(1), b.day)
        assertEquals(java.time.LocalTime.of(10, 0), b.at)

        val c = t2("task pick up the package at 2 pm on friday")
        assertEquals("Pick up the package", c.title)
        assertEquals(LocalDate.of(2026, 12, 4), c.day)

        val d = t2("task submit the lab memo by 5 pm")
        assertEquals("Submit the lab memo", d.title)
        assertEquals(java.time.LocalTime.of(17, 0), d.dueTime)
        assertNull(d.at)

        val e = t2("task stretch in 20 minutes")
        assertEquals(java.time.LocalTime.of(1, 4), e.at)

        val f = t2("task clean my room at 4 pm for 45 minutes")
        assertEquals("Clean my room", f.title)
        assertEquals(45, f.estMin)
        assertEquals(java.time.LocalTime.of(16, 0), f.at)
        assertEquals(60, t2("task study thermo for an hour").estMin)
        assertEquals("Added: Clean my room, today at 4 PM, 45 minutes.", VoiceCommand.confirmText(f, today))
    }

    @Test fun timedTaskIsPlannedAtItsTime() {
        val i = t2("task do the dishes at 3:30 pm for 20 minutes")
        val (d, id) = VoiceLog.addTask(AppData(), "x", i, 30, 1000)
        val t = d.tasks.single { it.id == id }
        val zone = com.maven.notafraud.core.plan.Time.zone(d.settings.zoneId)
        assertEquals(com.maven.notafraud.core.plan.Time.at(today, 15 * 60 + 30, zone), t.atTime)
        assertEquals(20, t.estMin)
        val plan = com.maven.notafraud.core.plan.DayPlanner().plan(today, d, com.maven.notafraud.core.plan.Time.at(today, 8 * 60, zone))
        val blocks = plan.blocks.filter { it.taskId == id }
        assertEquals(1, blocks.size)
        assertEquals(t.atTime, blocks.single().start)
    }

    private fun txt(s: String, names: List<String> = listOf("Mom", "John Smith", "Bob")) =
        assertIs<VoiceIntent.SendText>(VoiceCommand.parse(s, today, clock, names))

    @Test fun texts() {
        val a = txt("Text mom I'm running late")
        assertEquals("Mom", a.to); assertEquals("I'm running late", a.body)
        val b = txt("send a text to John Smith saying I'll be there at 5")
        assertEquals("John Smith", b.to); assertEquals("I'll be there at 5", b.body)
        val c = txt("let Bob know the lab is cancelled")
        assertEquals("Bob", c.to); assertEquals("the lab is cancelled", c.body)
        val d = txt("tell mom that I love her")
        assertEquals("Mom", d.to); assertEquals("I love her", d.body)
        val e = txt("text Sarah saying hey")  // not a known name: separator
        assertEquals("Sarah", e.to); assertEquals("hey", e.body)
        val f = txt("text Sarah hey what's up")  // unknown name, no separator: first word
        assertEquals("Sarah", f.to); assertEquals("hey what's up", f.body)
        val g = txt("reply on my way")
        assertNull(g.to); assertEquals(true, g.reply); assertEquals("on my way", g.body)
        val h = txt("reply to Bob sounds good")
        assertEquals("Bob", h.to); assertEquals(true, h.reply); assertEquals("sounds good", h.body)
        assertEquals(VoiceIntent.Empty, VoiceCommand.parse("send a text", today))
        val j = txt("text mom")
        assertEquals("Mom", j.to); assertNull(j.body)
        assertIs<VoiceIntent.AskClaude>(VoiceCommand.parse("tell me a joke", today))
        assertIs<VoiceIntent.AskClaude>(VoiceCommand.parse("message Claude what's the weather", today))
        assertEquals("Text to Mom: I'm running late.", VoiceCommand.readBack(a, today))
        assertEquals(VoiceKind.TEXT, VoiceCommand.pickKind("a text"))
        assertEquals(VoiceKind.TEXT, VoiceCommand.bareKind("send a text"))
    }

    @Test fun namesBySound() {
        val names = listOf("Devon Smith", "Sarah Lee", "John Carter", "Dixon", "Mom")
        assertEquals("Devon Smith", com.maven.notafraud.core.voice.Names.best(names, "devin"))
        assertEquals("Sarah Lee", com.maven.notafraud.core.voice.Names.best(names, "sara"))
        assertEquals("John Carter", com.maven.notafraud.core.voice.Names.best(names, "jon"))
        assertEquals("Devon Smith", com.maven.notafraud.core.voice.Names.best(names, "devin smith"))
        assertNull(com.maven.notafraud.core.voice.Names.best(names, "kevin"))
        assertEquals("D150", com.maven.notafraud.core.voice.Names.soundex("Devin"))
        val t = txt("text Devin I'm running late", names)
        assertEquals("Devon Smith", t.to)
        assertEquals("I'm running late", t.body)
        assertEquals("Devon Smith", txt("tell devin that the lab moved", names).to)
    }
}
