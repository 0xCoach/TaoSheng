package app.resound.night

import app.resound.capture.QuietRule
import org.junit.Assert.*
import org.junit.Test

class QuietOverlap331Test {
    private val night = SleepWindow("night", SleepWindowKind.Night, "夜里", true, false, 22 * 60 + 30, 7 * 60)
    private val nap = SleepWindow("nap", SleepWindowKind.Nap, "午睡", false, false, 12 * 60, 15 * 60)
    private fun settings(vararg windows: SleepWindow) = NightSettings(enabled = true, windows = windows.toList())
    private fun rule(start: Int, end: Int, enabled: Boolean = true) = QuietRule("q", "停录", start, end, enabled = enabled)

    @Test fun onlyEnabledOverlapsCount() {
        val quiet = rule(23 * 60, 7 * 60)
        assertEquals("night", QuietOverlaps.find(settings(night, nap), listOf(quiet)).single().window.id)
        assertTrue(QuietOverlaps.find(settings(night, nap), listOf(quiet.copy(enabled = false))).isEmpty())
        assertTrue(QuietOverlaps.find(settings(night, nap).copy(enabled = false), listOf(quiet)).isEmpty())
        assertTrue(QuietOverlaps.find(settings(night, nap), listOf(rule(12 * 60 + 30, 14 * 60))).isEmpty())
        assertEquals("nap", QuietOverlaps.find(settings(night, nap.copy(enabled = true)), listOf(rule(12 * 60 + 30, 14 * 60))).single().window.id)
        // 首尾相接不算；全天停录（开始等于结束）算
        assertTrue(QuietOverlaps.find(settings(night, nap), listOf(rule(7 * 60, 9 * 60))).isEmpty())
        assertEquals(1, QuietOverlaps.find(settings(night, nap), listOf(rule(0, 0))).size)
    }

    @Test fun automaticWindowIgnoresItsMargin() {
        val auto = settings(night.copy(auto = true), nap)
        // 默认 20:00–次日 12:00，去掉余量是 22:00–8:00
        assertTrue(QuietOverlaps.find(auto, listOf(rule(9 * 60, 11 * 60))).isEmpty())
        assertTrue(QuietOverlaps.find(auto, listOf(rule(20 * 60, 21 * 60))).isEmpty())
        assertEquals(1, QuietOverlaps.find(auto, listOf(rule(18 * 60, 9 * 60))).size)
    }

    @Test fun asksOnlyForNewOverlaps() {
        val before = QuietOverlaps.find(settings(night, nap), listOf(rule(23 * 60, 7 * 60)))
        val renamed = QuietOverlaps.find(settings(night, nap), listOf(rule(0 * 60, 6 * 60).copy(name = "改名")))
        assertTrue(QuietOverlaps.added(before, renamed).isEmpty())
        assertEquals(renamed, QuietOverlaps.added(emptyList(), renamed))
    }

    @Test fun reportTellsPlannedQuietFromInterruption() {
        fun session(text: String) = NightSession(0, 0, 0, 4_000_000, signals = listOf(NightSignal(0, 2_400_000, "gap", text = text)))
        assertEquals(listOf("停录时段没有录音"), NightPresentation.confidence(session(NightPresentation.QUIET_GAP), listOf(-60)).second)
        assertEquals(listOf("记录有中断"), NightPresentation.confidence(session("没有记录"), listOf(-60)).second)
        assertTrue(NightPresentation.quietedLong(session(NightPresentation.QUIET_GAP)))
        assertFalse(NightPresentation.quietedLong(session("没有记录")))
    }
}
