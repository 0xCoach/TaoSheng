package app.resound.ui.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** 卡 333：跨年日期带年份，导入后告诉用户放到了哪天。 */
class ImportDayLabels333Test {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.of(2026, 12, 17)
    private fun at(y: Int, m: Int, d: Int, h: Int = 14, min: Int = 30) =
        LocalDate.of(y, m, d).atTime(h, min).atZone(zone).toInstant().toEpochMilli()

    @Test fun startLabelAddsYearOnlyOutsideThisYear() {
        assertEquals("今天 14:30", ImportDayLabels.start(at(2026, 12, 17), today, zone))
        assertEquals("前天 14:30", ImportDayLabels.start(at(2026, 12, 15), today, zone))
        assertEquals("5月12日 14:30", ImportDayLabels.start(at(2026, 5, 12), today, zone))
        assertEquals("2023年5月12日 14:30", ImportDayLabels.start(at(2023, 5, 12), today, zone))
    }

    @Test fun placedTellsTheDayUnlessToday() {
        assertNull(ImportDayLabels.placed(listOf(at(2026, 12, 17), at(2026, 12, 17, 9)), today, zone))
        assertEquals("已放到2023年5月12日，在那天的时间线里", ImportDayLabels.placed(listOf(at(2023, 5, 12)), today, zone))
        assertEquals("已放到昨天，在那天的时间线里", ImportDayLabels.placed(listOf(at(2026, 12, 16)), today, zone))
        assertEquals("录音放在各自录制那天的时间线里", ImportDayLabels.placed(listOf(at(2023, 5, 12), at(2026, 12, 17)), today, zone))
    }

    @Test fun customRangeShowsYearWhenNeeded() {
        assertEquals("12/1–12/17", ImportDayLabels.range(LocalDate.of(2026, 12, 1), today, today))
        assertEquals("2023/5/1–5/20", ImportDayLabels.range(LocalDate.of(2023, 5, 1), LocalDate.of(2023, 5, 20), today))
        assertEquals("2023/5/1–2026/1/3", ImportDayLabels.range(LocalDate.of(2023, 5, 1), LocalDate.of(2026, 1, 3), today))
    }
}
