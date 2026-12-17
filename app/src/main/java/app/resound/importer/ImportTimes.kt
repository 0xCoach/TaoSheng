package app.resound.importer

import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.datetime.TimeZone

/** 年月日和时分必须齐全。只认四位年份，不猜时间戳、电话或缺失的年月日。 */
private val fullDateTime = Regex(
    """(?<![0-9])((?:19|20)[0-9]{2})(?:([0-9]{2})([0-9]{2})|[-_.年]([0-9]{1,2})[-_.月]([0-9]{1,2})日?)""" +
        """[ T_.-]*(?:([0-9]{2})([0-9]{2})([0-9]{2})?|([0-9]{1,2})[:.时点-]([0-9]{2})(?:[:.分-]([0-9]{2})秒?)?)(?![0-9]|[:.-][0-9]{2})"""
)

internal fun fileStart(name: String, zone: ZoneId = ZoneId.systemDefault()): Long? {
    val match = fullDateTime.findAll(name.substringBeforeLast('.')).singleOrNull() ?: return null
    val g = match.groupValues
    val date = if (g[2].isEmpty()) 4 else 2
    val time = if (g[6].isEmpty()) 9 else 6
    return runCatching {
        val local = LocalDateTime.of(g[1].toInt(), g[date].toInt(), g[date+1].toInt(),
            g[time].toInt(), g[time+1].toInt(), g[time+2].toIntOrNull() ?: 0)
        val offset = zone.rules.getValidOffsets(local).single()
        local.toInstant(offset).toEpochMilli()
    }.getOrNull()
}

internal fun importInfo(name: String, duration: Long, recorded: Long?, modified: Long?, call: Boolean,
                        fallback: Long? = null): ImportInfo {
    val clock = modified?.takeIf { it > 0 }
    // 确认时也可能读到升级前队列里保存的时间。
    val recording = validRecordingTime(recorded)
    if (call) {
        val parsed = CallFileNames.parse(name, clock, recording, duration, TimeZone.currentSystemDefault())
        val estimated = when (parsed.timeSource) {
            CallTimeSource.FileName -> false
            CallTimeSource.FileClock -> recording == null
            CallTimeSource.FileNameTimeOnly, CallTimeSource.Unknown -> true
        }
        return ImportInfo(name, duration, parsed.startAt ?: fallback, estimated)
    }
    val exact = recording ?: fileStart(name)
    return ImportInfo(name, duration, exact ?: fallback ?: clock?.minus(duration), exact == null)
}
