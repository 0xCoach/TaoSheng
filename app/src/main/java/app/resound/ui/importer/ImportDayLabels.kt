package app.resound.ui.importer

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** 卡 333：日期不在今年时带上年份，免得老录音看着像今年的。 */
internal object ImportDayLabels {
    fun day(date: LocalDate, today: LocalDate): String = when (ChronoUnit.DAYS.between(date, today)) {
        0L -> "今天"; 1L -> "昨天"; 2L -> "前天"
        else -> date.format(DateTimeFormatter.ofPattern(if (date.year == today.year) "M月d日" else "yyyy年M月d日"))
    }

    fun start(at: Long, today: LocalDate, zone: ZoneId): String {
        val t = Instant.ofEpochMilli(at).atZone(zone)
        return "${day(t.toLocalDate(), today)} ${t.format(DateTimeFormatter.ofPattern("HH:mm"))}"
    }

    /** 点“开始导入”后：录音不在今天的，告诉用户放到了哪天；都在今天时不提示。 */
    fun placed(starts: List<Long>, today: LocalDate, zone: ZoneId): String? {
        val days = starts.map { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }.distinct()
        if (days.isEmpty() || days == listOf(today)) return null
        val only = days.singleOrNull() ?: return "录音放在各自录制那天的时间线里"
        return "已放到${day(only, today)}，在那天的时间线里"
    }

    /** 搜索的自选时间段：都在今年写 12/1–12/17，否则带年份。 */
    fun range(from: LocalDate, to: LocalDate, today: LocalDate): String {
        val short = DateTimeFormatter.ofPattern("M/d")
        val long = DateTimeFormatter.ofPattern("yyyy/M/d")
        return when {
            from.year == today.year && to.year == today.year -> "${from.format(short)}–${to.format(short)}"
            from.year == to.year -> "${from.format(long)}–${to.format(short)}"
            else -> "${from.format(long)}–${to.format(long)}"
        }
    }
}
