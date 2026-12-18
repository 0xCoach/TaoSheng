package app.resound.importer

import java.time.ZoneId
import kotlinx.datetime.TimeZone

internal fun fileStart(name: String, zone: ZoneId = ZoneId.systemDefault()): Long? =
    RecordingFileTime.start(name, TimeZone.of(zone.id))

internal fun importInfo(name: String, duration: Long, recorded: Long?, modified: Long?, call: Boolean,
                        fallback: Long? = null, zone: ZoneId = ZoneId.systemDefault()): ImportInfo {
    val clock = modified?.takeIf { it > duration }
    val saved = fallback?.takeUnless { it == 0L }
    // 确认时也可能读到升级前队列里保存的时间。
    val recording = validRecordingTime(recorded)
    if (call) {
        val parsed = CallFileNames.forImport(name, clock, recording, duration, TimeZone.of(zone.id))
        val estimated = when (parsed.timeSource) {
            CallTimeSource.FileName -> false
            CallTimeSource.FileClock -> recording == null
            CallTimeSource.FileNameTimeOnly, CallTimeSource.Unknown -> true
        }
        return ImportInfo(name, duration, parsed.startAt?.takeUnless { it == 0L } ?: saved, estimated)
    }
    val exact = recording ?: fileStart(name, zone)
    return ImportInfo(name, duration, exact ?: saved ?: clock?.minus(duration), exact == null)
}

/** 在接收边界补一次建议值。单独解析原始时间时仍可返回空值。 */
internal fun ImportInfo.atReception(receivedAt: Long): ImportInfo =
    if (suggestedStartAt != null && suggestedStartAt != 0L) this
    else copy(suggestedStartAt = importTimeStart(receivedAt, durationMillis), startEstimated = true, importTime = true)
