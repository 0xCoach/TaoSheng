package app.resound.ask

import app.resound.ask.core.AskQuestionTime
import kotlinx.datetime.LocalDate
import org.junit.Assert.*
import org.junit.Test

/** 「起点到终点」跨过午夜时，终点落在下一天，而不是起点当天的凌晨。 */
class AskQuestionTimeOvernightTest {
    private val today = LocalDate(2026, 12, 2)

    @Test fun connectedEndBeforeStartRollsOverToNextDay() {
        val parsed = AskQuestionTime.parse("昨晚十一点到凌晨两点说了什么", today)
        val window = parsed.windows.single().filters()
        assertEquals("2026-12-01 23:00", window.getString("from"))
        assertEquals("2026-12-02 02:00", window.getString("to"))
        assertEquals(2, parsed.windows.single().days)
        assertEquals("说了什么", parsed.withoutTime.trim())
    }

    @Test fun midnightAfterElevenIsTheNextDay() {
        val window = AskQuestionTime.parse("昨天晚上十一点到半夜十二点说了什么", today).windows.single().filters()
        assertEquals("2026-12-01 23:00", window.getString("from"))
        assertEquals("2026-12-02 00:00", window.getString("to"))
    }
}
