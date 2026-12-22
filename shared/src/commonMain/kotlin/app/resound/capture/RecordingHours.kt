package app.resound.capture

import kotlinx.datetime.DayOfWeek

/** 卡 347：“只在这些时间录音”换算成停录时段。 */
object RecordingHours {
    const val NAME = "非录音时间"

    /**
     * [days] 每天 [start]–[end] 录音，其余时间都停。end 小于等于 start 表示录到次日，相等为全天。
     * 每天在录音时间以外停一段；不录的日子再把那一段也停掉，两条合起来就是全部的非录音时间。
     */
    fun quiet(start: Int, end: Int, days: Set<DayOfWeek>, id: String): List<QuietRule> = buildList {
        if (start != end) add(QuietRule("$id-a", NAME, end, start))
        val off = DayOfWeek.entries.toSet() - days
        if (off.isNotEmpty()) add(QuietRule("$id-b", NAME, start, end, off))
    }
}
