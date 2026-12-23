package app.resound.ui.today

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/** 卡 343：自定义暂停“到几点恢复”的规则（纯逻辑，便于单元测试） */
internal object PauseEnd {
    /** 含今天共可选 7 天；与录音服务接受的上限（7 天）一致 */
    const val DAYS = 7L

    /** 先给一小时后的下一个整点或半点 */
    fun initial(now: LocalDateTime): LocalDateTime {
        val at = now.plusHours(1).withSecond(0).withNano(0)
        return at.plusMinutes(((30 - at.minute % 30) % 30).toLong())
    }

    /** 今天选了已经过去的时刻（如 23:00 选 07:00），当作明天 */
    fun pickTime(day: LocalDate, time: LocalTime, now: LocalDateTime): LocalDateTime =
        day.atTime(time).let { if (day == now.toLocalDate() && !it.isAfter(now)) it.plusDays(1) else it }

    fun millis(at: LocalDateTime, zone: ZoneId): Long = at.atZone(zone).toInstant().toEpochMilli()

    /** 选好后下面那行说明；时间已过返回 null */
    fun summary(until: Long, now: Long): String? {
        if (until <= now) return null
        val minutes = (until - now + 59_999) / 60_000
        val days = minutes / 1440
        val hours = minutes % 1440 / 60
        val rest = minutes % 60
        val length = when {
            days > 0 -> "$days 天" + if (hours > 0) " $hours 小时" else ""
            hours > 0 -> "$hours 小时" + if (rest > 0) " $rest 分钟" else ""
            else -> "$rest 分钟"
        }
        return "约 ${length}后自动恢复"
    }
}
