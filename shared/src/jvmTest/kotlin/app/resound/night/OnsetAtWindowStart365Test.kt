package app.resound.night

import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.Assert.*
import org.junit.Test

class OnsetAtWindowStart365Test {
    private val start = SleepWindow("night", SleepWindowKind.Night, "夜里", true, false, 0, 420)
        .bounds(LocalDate(2026, 12, 23), TimeZone.of("Asia/Shanghai")).start
    private val wake = start + 7 * 3_600_000L
    private fun times(screenOff: Long, vararg signals: NightSignal) = SleepEstimate.calculate(
        NightSession(screenOff, start + 10_000, lastAt = wake, signals = signals.toList()), emptyList(), wake).times

    @Test fun flagsOnlyNightsAlreadyQuietWhenWindowOpens() {
        assertTrue(times(start).onsetAtWindowStart)
        // 时段里才关屏：时刻带秒和毫秒
        assertFalse(times(start + 1_234_567).onsetAtWindowStart)
        // 开头还在用手机，过了一个多小时才安静
        val use = NightSignal(start + 600_000, start + 4_200_000, "screen")
        assertFalse(times(start, use).onsetAtWindowStart)
    }

    @Test fun userEditsAreTrusted() {
        assertFalse(times(start).copy(editedOnset = true).onsetAtWindowStart)
        assertFalse(times(start).copy(editedBedtime = true).onsetAtWindowStart)
    }
}
