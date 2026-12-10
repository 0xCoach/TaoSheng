@file:OptIn(kotlin.time.ExperimentalTime::class)
package app.resound.todo

import app.resound.digest.ItemStatus
import app.resound.digest.MemoryItem
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus

/**
 * 卡 296：待办批量加入手机日历的纯规则（哪些能加、为什么跳过、写日历数据库用的时间、默认用哪个日历）。
 * 只往日历里加，之后待办改了时间、完成或删除，日历里那条不跟着变。
 */
object CalendarBatchRules {
    private val TASKS = setOf("待办", "约定", "备忘")

    /** 跳过的原因；[NoDate] 可以在面板里“定个日子”后再加 */
    enum class Skip(val label: String) {
        NoDate("没定日子"), Done("已完成"), Added("已在日历"), Past("时间已过"), Ignored("已忽略"), NotTask("不是待办")
    }

    /** 面板里的一行：能加的有 [draft]；跳过的有 [skip] */
    data class Entry(val item: MemoryItem, val draft: CalendarDraft?, val skip: Skip?)

    /** 写日历数据库用的时间：全天日程按 UTC 的整天写（安卓日历约定，否则会差一天），定时日程用手机时区 */
    data class ProviderTimes(val begin: Long, val end: Long, val allDay: Boolean, val timeZone: String)

    fun providerTimes(d: CalendarDraft, zone: TimeZone): ProviderTimes {
        if (!d.allDay) return ProviderTimes(d.begin, d.end, false, zone.id)
        val day = d.day ?: TodoAgendaRules.day(d.begin, zone)
        return ProviderTimes(day.atStartOfDayIn(TimeZone.UTC).toEpochMilliseconds(),
            day.plus(1, DateTimeUnit.DAY).atStartOfDayIn(TimeZone.UTC).toEpochMilliseconds(), true, "UTC")
    }

    /**
     * 确认面板的清单：按时间排，没定日子的排最后。[added] 是已经由涛声写进日历的条目；
     * [picked] 是用户在面板里给没定日子的待办选的日子。
     */
    fun plan(items: List<MemoryItem>, added: Set<Long>, now: Long, zone: TimeZone, picked: Map<Long, LocalDate> = emptyMap()): List<Entry> {
        val today = TodoAgendaRules.day(now, zone)
        return items.distinctBy { it.id }
            .sortedWith(compareBy<MemoryItem, Long?>(nullsLast()) { it.dueAt ?: picked[it.id]?.atStartOfDayIn(zone)?.toEpochMilliseconds() }.thenBy { it.id })
            .map { item ->
                val skip = when {
                    item.category !in TASKS -> Skip.NotTask
                    item.status == ItemStatus.Done -> Skip.Done
                    item.status == ItemStatus.Ignored -> Skip.Ignored
                    item.id in added -> Skip.Added
                    else -> null
                }
                if (skip != null) return@map Entry(item, null, skip)
                val draft = CalendarDraftRules.from(item, zone) ?: picked[item.id]?.let { CalendarDraftRules.forDay(item, it, zone) }
                    ?: return@map Entry(item, null, Skip.NoDate)
                val past = if (draft.allDay) (draft.day ?: TodoAgendaRules.day(draft.begin, zone)) < today else draft.end <= now
                if (past) Entry(item, null, Skip.Past) else Entry(item, draft, null)
            }
    }

    /** 手机上一个可写的日历 */
    data class PhoneCalendar(val id: Long, val name: String, val account: String, val primary: Boolean, val visible: Boolean,
                             val local: Boolean, val recentEvents: Int)

    /**
     * 默认写到哪个日历：上次选过且还在的 → 用户真正在用的（近期日程最多）→ 主日历 → 跟账号同步的 → 第一个。
     * 只在显示中的日历里挑；都不显示时才从全部里挑。
     */
    fun pickCalendar(list: List<PhoneCalendar>, savedId: Long?): PhoneCalendar? {
        list.firstOrNull { it.id == savedId }?.let { return it }
        val pool = list.filter { it.visible }.ifEmpty { list }
        return pool.sortedWith(compareByDescending<PhoneCalendar> { it.recentEvents }.thenByDescending { it.primary }.thenByDescending { !it.local })
            .firstOrNull()
    }

    /**
     * 给人看的日历名和账号。有的手机在日历数据库里存的是内部代号（如小米的 calendar_displayname_local、account_name_local），
     * 自己界面上才翻译成“本地日历”；邮箱同步来的日历常叫 INBOX。代号翻成人话，INBOX 用账号名，账号是代号时不显示。
     */
    fun displayName(name: String?, account: String?): Pair<String, String> {
        fun code(s: String) = Regex("[a-z]+(_[a-z]+)+").matches(s)
        val acc = account?.trim().orEmpty().takeUnless { code(it) }.orEmpty()
        val raw = name?.trim().orEmpty()
        val shown = when {
            code(raw) -> if ("local" in raw) "本地日历" else "手机日历"
            raw.isEmpty() || raw.equals("INBOX", ignoreCase = true) -> acc.ifEmpty { "手机日历" }
            else -> raw
        }
        return shown to acc.takeUnless { it == shown }.orEmpty()
    }

    /** 日历里已有一条同标题、同开始时间的日程：多半是以前一条条加过的，面板里默认不勾 */
    fun looksAdded(draft: CalendarDraft, zone: TimeZone, existing: List<Pair<String, Long>>): Boolean {
        val t = providerTimes(draft, zone)
        return existing.any { (title, begin) -> title.trim() == draft.title.trim() && begin == t.begin }
    }
}
