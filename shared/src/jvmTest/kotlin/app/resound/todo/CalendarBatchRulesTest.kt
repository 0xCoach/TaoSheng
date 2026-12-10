@file:OptIn(kotlin.time.ExperimentalTime::class)
package app.resound.todo

import app.resound.digest.ItemStatus
import app.resound.digest.MemoryItem
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atTime
import kotlinx.datetime.toInstant
import org.junit.Assert.*
import org.junit.Test

class CalendarBatchRulesTest {
    private val zone = TimeZone.of("Asia/Shanghai")
    private val today = LocalDate(2026, 11, 19)
    private val now = today.atTime(10, 0).toInstant(zone).toEpochMilliseconds()
    private fun at(d: LocalDate, h: Int = 0) = d.atTime(h, 0).toInstant(zone).toEpochMilliseconds()
    private fun utc(y: Int, m: Int, d: Int) = LocalDateTime(y, m, d, 0, 0).toInstant(TimeZone.UTC).toEpochMilliseconds()
    private fun item(id: Long, due: Long?, timed: Boolean, status: ItemStatus = ItemStatus.Accepted, category: String = "待办") =
        MemoryItem(id, null, category, null, "事 $id", due?.let { if (timed) "2026-11-19 15:00" else "2026-11-19" }, due, null, status, null)

    @Test fun allDayIsWrittenAsUtcWholeDay() {
        // 上海 11 月 19 日的全天日程：写成 11-19 00:00Z 到 11-20 00:00Z，时区 UTC，不能用本地午夜（11-18 16:00Z）
        val d = CalendarDraftRules.from(item(1, at(today), false), zone)!!
        val t = CalendarBatchRules.providerTimes(d, zone)
        assertTrue(t.allDay); assertEquals("UTC", t.timeZone)
        assertEquals(utc(2026, 11, 19), t.begin); assertEquals(utc(2026, 11, 20), t.end)
        // 定时日程照原样，用手机时区
        val timed = CalendarDraftRules.from(item(2, at(today, 15), true), zone)!!
        val tt = CalendarBatchRules.providerTimes(timed, zone)
        assertFalse(tt.allDay); assertEquals(at(today, 15), tt.begin); assertEquals("Asia/Shanghai", tt.timeZone)
    }

    @Test fun planSkipsWithReasonsAndSorts() {
        val list = listOf(
            item(1, at(LocalDate(2026, 11, 22)), false),
            item(2, at(today, 15), true),
            item(3, null, false),                                        // 没定日子
            item(4, at(LocalDate(2026, 11, 21)), false, ItemStatus.Done), // 已完成
            item(5, at(LocalDate(2026, 11, 23)), false),                 // 已经加过
            item(6, at(today, 8), true),                                 // 今天 8 点已过
            item(7, at(LocalDate(2026, 11, 18)), false),                 // 昨天
            item(8, at(today), false),                                   // 今天全天：还能加
            item(9, at(today), false, category = "灵感"))
        val plan = CalendarBatchRules.plan(list + list[0], added = setOf(5L), now = now, zone = zone)
        assertEquals(9, plan.size)                                       // 重复的只算一次
        assertEquals(listOf(8L, 2L, 1L), plan.filter { it.draft != null }.map { it.item.id })   // 按时间排
        val skip = plan.filter { it.skip != null }.associate { it.item.id to it.skip }
        assertEquals(CalendarBatchRules.Skip.NoDate, skip[3]); assertEquals(CalendarBatchRules.Skip.Done, skip[4])
        assertEquals(CalendarBatchRules.Skip.Added, skip[5]); assertEquals(CalendarBatchRules.Skip.Past, skip[6])
        assertEquals(CalendarBatchRules.Skip.Past, skip[7]); assertEquals(CalendarBatchRules.Skip.NotTask, skip[9])
        assertEquals(3L, plan.last().item.id)                            // 没定日子的排最后
    }

    @Test fun pickedDayMakesUndatedAddable() {
        val plan = CalendarBatchRules.plan(listOf(item(3, null, false)), emptySet(), now, zone, picked = mapOf(3L to LocalDate(2026, 11, 25)))
        val d = plan.single().draft!!
        assertTrue(d.allDay); assertEquals(LocalDate(2026, 11, 25), d.day)
    }

    @Test fun pickCalendarPrefersSavedThenMostUsed() {
        fun cal(id: Long, recent: Int, primary: Boolean = false, visible: Boolean = true, local: Boolean = false) =
            CalendarBatchRules.PhoneCalendar(id, "日历 $id", "acc", primary, visible, local, recent)
        val list = listOf(cal(1, 0, primary = true), cal(2, 12), cal(3, 40, visible = false), cal(4, 3, local = true))
        assertEquals(2L, CalendarBatchRules.pickCalendar(list, savedId = null)!!.id)   // 显示中的、近期日程最多的
        assertEquals(4L, CalendarBatchRules.pickCalendar(list, savedId = 4L)!!.id)     // 选过的优先
        assertEquals(2L, CalendarBatchRules.pickCalendar(list, savedId = 99L)!!.id)    // 选过的已不在
        assertEquals(1L, CalendarBatchRules.pickCalendar(listOf(cal(5, 0), cal(1, 0, primary = true)), null)!!.id)   // 都没日程时用主日历
        assertNull(CalendarBatchRules.pickCalendar(emptyList(), null))
    }

    @Test fun displayNameTranslatesInternalCodes() {
        assertEquals("本地日历" to "", CalendarBatchRules.displayName("calendar_displayname_local", "account_name_local"))
        assertEquals("a@b.com" to "", CalendarBatchRules.displayName("INBOX", "a@b.com"))
        assertEquals("工作" to "a@b.com", CalendarBatchRules.displayName("工作", "a@b.com"))
        assertEquals("Cherry Studio" to "", CalendarBatchRules.displayName("Cherry Studio", "Cherry Studio"))
    }

    @Test fun looksAddedMatchesSameTitleAndStart() {
        val d = CalendarDraftRules.from(item(1, at(today), false), zone)!!
        assertTrue(CalendarBatchRules.looksAdded(d, zone, listOf("事 1 " to utc(2026, 11, 19))))
        assertFalse(CalendarBatchRules.looksAdded(d, zone, listOf("事 1" to at(today))))           // 本地午夜不算同一条
    }
}
