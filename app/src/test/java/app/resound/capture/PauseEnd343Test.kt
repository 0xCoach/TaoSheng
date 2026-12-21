package app.resound.capture

import app.resound.ui.today.PauseEnd
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.LocalTime

/** 卡 343：自定义暂停到几点恢复 */
class PauseEnd343Test {
    private val now = LocalDateTime.of(2026, 12, 21, 22, 10, 40)
    private val minute = 60_000L

    @Test fun initialIsNextHalfHourAtLeastAnHourAway() {
        assertEquals(LocalDateTime.of(2026, 12, 21, 23, 30), PauseEnd.initial(now))
        assertEquals(LocalDateTime.of(2026, 12, 21, 23, 0), PauseEnd.initial(now.withMinute(0)))
        assertEquals(LocalDateTime.of(2026, 12, 22, 1, 0), PauseEnd.initial(now.withHour(23).withMinute(45)))
    }
    @Test fun pastTimeTodayMeansTomorrow() {
        val today = now.toLocalDate()
        assertEquals(LocalDateTime.of(2026, 12, 22, 7, 0), PauseEnd.pickTime(today, LocalTime.of(7, 0), now))
        assertEquals(LocalDateTime.of(2026, 12, 21, 23, 0), PauseEnd.pickTime(today, LocalTime.of(23, 0), now))
        assertEquals(LocalDateTime.of(2026, 12, 23, 7, 0), PauseEnd.pickTime(today.plusDays(2), LocalTime.of(7, 0), now))
    }
    @Test fun summaryReadsNaturally() {
        assertEquals("约 45 分钟后自动恢复", PauseEnd.summary(45 * minute, 0))
        assertEquals("约 3 小时 20 分钟后自动恢复", PauseEnd.summary(200 * minute, 0))
        assertEquals("约 2 小时后自动恢复", PauseEnd.summary(120 * minute, 0))
        assertEquals("约 2 天 3 小时后自动恢复", PauseEnd.summary(51 * 60 * minute, 0))
        assertNull(PauseEnd.summary(5, 5))
    }
    @Test fun serviceUsesExactEndAndCapsAtAWeek() {
        val at = 1_000_000L
        assertEquals(at + 30 * minute, manualPauseEnd(at, 30, 0))
        assertEquals(at + 12_345, manualPauseEnd(at, 60, at + 12_345))
        assertEquals(at + 10080 * minute, manualPauseEnd(at, 60, Long.MAX_VALUE))
        assertEquals("过期的时刻不会变成一小时", at, manualPauseEnd(at, 60, at - 1))
    }
    @Test fun tileShowsDateWhenLongerThanADay() {
        val soon = System.currentTimeMillis() + 60 * minute
        val far = System.currentTimeMillis() + 3 * 1440 * minute
        assertFalse(CaptureTilePolicy.subtitle(CaptureStatus(CaptureState.Paused, 0, soon)).contains("月"))
        assertTrue(CaptureTilePolicy.subtitle(CaptureStatus(CaptureState.Paused, 0, far)).contains("月"))
    }
}
