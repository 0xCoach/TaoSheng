package app.resound.skills

import java.time.Instant
import java.time.ZoneId

/** 允许发送手机通知的本地时段。相同起止时间表示全天。 */
data class SkillPushWindow(val startMinute: Int, val endMinute: Int) {
    init {
        require(startMinute in 0..1439 && endMinute in 0..1439) { "时间无效" }
    }

    /** 可以发送时返回 null，否则返回下次开始时间。 */
    internal fun nextOpening(now: Long, zone: ZoneId): Long? {
        if (startMinute == endMinute) return null
        val instant = Instant.ofEpochMilli(now)
        val local = instant.atZone(zone)
        val minute = local.hour * 60 + local.minute
        val allowed = if (startMinute < endMinute) minute in startMinute until endMinute
            else minute >= startMinute || minute < endMinute
        if (allowed) return null
        val date = if (minute < startMinute) local.toLocalDate() else local.toLocalDate().plusDays(1)
        val opening = date.atTime(startMinute / 60, startMinute % 60).atZone(zone)
        val target = if (opening.toInstant().isAfter(instant)) opening else opening.withLaterOffsetAtOverlap()
        // 调钟有可能跳过或重复开窗点，先在变化点用当地时间重新判断。
        val transition = zone.rules.nextTransition(instant)?.instant
        return minOf(target.toInstant(), transition ?: target.toInstant()).toEpochMilli()
    }
}
