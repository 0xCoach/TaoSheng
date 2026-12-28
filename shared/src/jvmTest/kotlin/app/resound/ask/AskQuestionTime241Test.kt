package app.resound.ask

import app.resound.ask.core.AskKeywords
import app.resound.ask.core.AskQuestionTime
import app.resound.ask.core.AskTime
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.Assert.*
import org.junit.Test

class AskQuestionTime241Test {
    private val today = LocalDate(2026, 12, 2)

    @Test fun wholeWordsAfterWeekRemainInTheQuestion() {
        for (word in listOf("一共","一直","一起","一下","一般","一定","一些","三次","天气","日程")) {
            val parsed = AskQuestionTime.parse("本周${word}讨论",today)
            assertEquals(word,7,parsed.windows.single().days)
            assertTrue(word in parsed.withoutTime)
        }
        assertEquals(1,AskQuestionTime.parse("这周一上午",today).windows.single().days)
        assertEquals("2026-11-30 12:00",AskQuestionTime.parse("这周一下午",today).windows.single().filters().getString("from"))
        val evening = AskQuestionTime.parse("昨晚",today).windows.single()
        assertEquals("2026-12-01",evening.sourceRange("sleep").from)
        assertEquals("2026-12-01 18:00",evening.sourceRange("events").from)
        assertEquals("2026-12-01 22:00",AskQuestionTime.parse("昨晚十点",today).windows.single().sourceRange("sleep").from)
    }

    @Test fun onlyRollingWholeNightsEndYesterday() {
        for ((question, bounds) in mapOf("最近一周" to ("2026-11-25" to "2026-12-01"),
            "最近三天" to ("2026-11-29" to "2026-12-01"), "这周" to ("2026-11-30" to "2026-12-06"),
            "昨晚" to ("2026-12-01" to "2026-12-01"), "11月18日晚上" to ("2026-11-18" to "2026-11-18"))) {
            val window = AskQuestionTime.parse(question,today).windows.single()
            val range = window.sourceRange("sleep")
            assertEquals(question,bounds,range.from to range.to)
        }
    }

    @Test fun relativeDatesAndAliasesUseMondayAndCalendarBoundaries() {
        val cases = listOf(
            Triple("今天", "2026-12-02", "2026-12-02"),
            Triple("昨天", "2026-12-01", "2026-12-01"),
            Triple("前天", "2026-11-30", "2026-11-30"),
            Triple("大前天", "2026-11-29", "2026-11-29"),
            Triple("上周", "2026-11-23", "2026-11-29"),
            Triple("本周", "2026-11-30", "2026-12-06"),
            Triple("这周", "2026-11-30", "2026-12-06"),
            Triple("这个月", "2026-12-01", "2026-12-31"),
            Triple("本月", "2026-12-01", "2026-12-31"),
            Triple("上个月", "2026-11-01", "2026-11-30"),
            Triple("最近三天", "2026-11-30", "2026-12-02"),
            Triple("近一周", "2026-11-26", "2026-12-02"),
            Triple("周一", "2026-11-30", "2026-11-30"),
            Triple("上周三", "2026-11-25", "2026-11-25"),
            Triple("12月1日", "2026-12-01", "2026-12-01"),
            Triple("11/30", "2026-11-30", "2026-11-30"),
            Triple("2025-12-31", "2025-12-31", "2025-12-31"),
        )
        for ((expression, from, to) in cases) {
            val range = AskQuestionTime.parse("聊聊${expression}的事", today).windows.single().filters()
            assertEquals(expression, "$from 00:00", range.getString("from"))
            assertEquals(expression, "$to 23:59", range.getString("to"))
        }
        val previousMonth = AskQuestionTime.parse("上个月", LocalDate(2027, 1, 1)).windows.single().filters()
        assertEquals("2026-12-01 00:00", previousMonth.getString("from"))
        assertEquals("2026-12-31 23:59", previousMonth.getString("to"))
    }

    @Test fun periodsUseLocalHoursIncludingDaylightSaving() {
        val cases = listOf(
            Triple("今天早上", "06:00", "08:59"),
            Triple("早上", "06:00", "08:59"),
            Triple("上午", "06:00", "11:59"),
            Triple("中午", "11:00", "13:59"),
            Triple("下午", "12:00", "17:59"),
            Triple("傍晚", "17:00", "18:59"),
            Triple("晚上", "18:00", "23:59"),
            Triple("凌晨", "00:00", "05:59"),
            Triple("深夜", "23:00", "23:59"),
            Triple("半夜", "00:00", "02:59"),
        )
        for ((expression, from, to) in cases) {
            val range = AskQuestionTime.parse(expression, today).windows.single().filters()
            assertEquals(expression, "$today $from", range.getString("from"))
            assertEquals(expression, "$today $to", range.getString("to"))
        }
        val lastNight = AskQuestionTime.parse("昨晚", LocalDate(2027, 1, 1)).windows.single().filters()
        assertEquals("2026-12-31 18:00", lastNight.getString("from"))
        assertEquals("2026-12-31 23:59", lastNight.getString("to"))

        val dst = AskQuestionTime.parse("2026-03-08凌晨", today).windows.single().filters()
        val zone = TimeZone.of("America/New_York")
        val from = AskTime.timestamp(dst.getString("from"), false, zone)
        val until = AskTime.timestamp(dst.getString("to"), true, zone)
        assertEquals("2026-03-08 05:00", AskTime.format(from, TimeZone.UTC))
        assertEquals(5 * 3600000L, until - from)
    }

    @Test fun disjointPeriodsKeepTheirGapsAndInvalidDatesDoNotCrash() {
        val parsed = AskQuestionTime.parse("周一和上周三上午开会说了什么", today)
        assertEquals(listOf("2026-11-25 06:00", "2026-11-30 00:00"), parsed.windows.map { it.filters().getString("from") })
        assertEquals("2026-11-25 11:59", parsed.windows.first().filters().getString("to"))
        assertEquals(3, AskQuestionTime.parse("周一到周三", today).windows.single().days)
        assertTrue(AskQuestionTime.parse("2月30日的方案", today).windows.isEmpty())
        assertTrue(AskQuestionTime.parse("我的方案", today).windows.isEmpty())
    }

    @Test fun localClockUsesMinutePrecisionAndInheritsRangeContext() {
        val cases = listOf(
            Triple("下午两点", "14:00", "14:00"), Triple("下午三点多", "15:00", "15:59"),
            Triple("09:42前后", "09:37", "09:47"), Triple("上午十点半左右", "10:25", "10:35"),
            Triple("傍晚五点前后", "16:55", "17:05"), Triple("中午一点零二分到零八分", "13:02", "13:08"),
            Triple("下午四点到五点", "16:00", "17:00"),
        )
        for ((text, from, to) in cases) {
            val parsed = AskQuestionTime.parse("昨天${text}样机", today)
            assertEquals("样机", parsed.withoutTime.trim())
            val range = parsed.windows.single().filters()
            assertEquals(text, "2026-12-01 $from", range.getString("from"))
            assertEquals(text, "2026-12-01 $to", range.getString("to"))
        }
        val midnight = AskQuestionTime.parse("今天00:02前后", today).windows.single().filters()
        assertEquals("2026-12-01 23:57", midnight.getString("from"))
        assertEquals("2026-12-02 00:07", midnight.getString("to"))
        assertEquals(3, AskQuestionTime.parse("近三天傍晚", today).windows.size)
    }

    @Test fun overnightQueriesUseOneContinuousCalendarRange() {
        val january = LocalDate(2027, 1, 1)
        for ((text, end) in mapOf("昨晚十一点到凌晨两点" to "02:00", "昨天23:00-01:10" to "01:10",
            "昨晚十一点至两点半" to "02:30", "昨天晚上十一点到半夜十二点" to "00:00",
            "昨晚23:00到07:45" to "07:45", "昨天23:00到00:02左右" to "00:07")) {
            val parsed = AskQuestionTime.parse(text + "讨论", january)
            val range = parsed.windows.single().sourceRange("events")
            assertEquals(text, "2026-12-31 23:00", range.from)
            assertEquals(text, "2027-01-01 " + end, range.to)
            assertEquals(text, "讨论", parsed.withoutTime.trim())
        }
    }

    @Test fun explicitDatesSeparateClocksAndDaytimeKeepTheirMeaning() {
        for (text in listOf("今天23:00到昨天02:00", "昨晚十一点和凌晨两点", "下午五点到三点")) {
            assertEquals(text, 2, AskQuestionTime.parse(text, today).windows.size)
        }
        val range = AskQuestionTime.parse("昨晚八点到十点", today).windows.single().sourceRange("events")
        assertEquals("2026-12-01 22:00", range.to)
        val nearMidnight = AskQuestionTime.parse("昨天23:57左右至23:59", today).windows.single().sourceRange("events")
        assertEquals("2026-12-02 00:02", nearMidnight.to)
    }

    @Test fun keywordsPreserveTermsAndAddShortHanFragmentsWithinToolLimit() {
        fun words(question: String) = AskKeywords.from(listOf(AskQuestionTime.parse(question, today).withoutTime))
        val destination = words("我想了解一下目的地")
        assertTrue(destination.containsAll(listOf("了解", "目的地")))
        assertEquals(listOf("抖音"), words("昨天刷了多久抖音"))
        assertEquals(listOf("小说"), words("小说看了多少"))
        assertEquals(listOf("自我", "Android", "241"), words("自我 Android 241"))
        val long = words("会议讨论财务报销流程")
        assertEquals("会议讨论财务报销流程", long.first())
        assertTrue("报销" in long)
        assertTrue(long.size <= 8)
    }
}
