package app.resound.recordings

import app.resound.data.CaptureDatabase
import app.resound.data.RecordingEvent
import app.resound.data.SegmentEntity
import app.resound.data.SegmentWithLines

interface RecordingSourceFields {
    val row: SegmentWithLines
    val excluded: Boolean
    val eventTitle: String?
}
data class RecordingSourceData(override val row: SegmentWithLines, override val excluded: Boolean, override val eventTitle: String?) : RecordingSourceFields

/** 归档的纯数据展示规则，日期/时区格式仍由平台按旧方式提供。 */
object RecordingTextRules {
    /** 与原话页一致：供应商从 0 起的编号展示为从 1 起，不覆盖已认出的名字。 */
    fun speakerLabel(name: String?, tag: String?): String = name?.takeIf { it.isNotBlank() }
        ?: if (tag?.startsWith("uncertain:") == true) "待确认" else "说话人${tag?.toIntOrNull()?.plus(1) ?: tag ?: "1"}"

    fun duration(source: RecordingSourceFields) = (source.row.segment.endAt - source.row.segment.startAt).coerceAtLeast(0)
    fun durationText(source: RecordingSourceFields) = duration(source).let { "${it / 60000}分${it / 1000 % 60}秒" }
    fun label(source: RecordingSourceFields) = with(source) { (eventTitle?.let { safe(it).take(16) }
        ?: row.lines.sortedBy { it.startAt }.firstOrNull { it.text.isNotBlank() }?.text?.let { safe(it).take(12) })
        ?.trim()?.ifBlank { null } ?: "未转写" }
    private fun safe(t: String) = t.filter { it !in "/\\:*?\"<>|" && !it.isISOControl() }.replace(Regex("[\\s，。！？、；：,.!?;]+$"), "").replace(Regex("\\s+"), " ")
    fun completed(source: RecordingSourceFields) = source.row.segment.status in setOf("Done", "Empty")
    fun text(source: RecordingSourceFields) = with(source) { row.lines.filter { it.text.isNotBlank() }.sortedWith(compareBy({ it.startAt }, { it.id }))
        .joinToString("\n") { "${it.speakerName ?: it.speakerTag ?: "未知说话人"}：${it.text}" }.ifBlank { "（未转写）" } }
    fun speech(source: RecordingSourceFields) = completed(source) && !source.excluded && source.row.lines.any { it.text.isNotBlank() }
}

class RecordingSourceQueries(private val database: CaptureDatabase, private val acceptPaths: () -> (String) -> Boolean) {
    suspend fun load(start: Long, end: Long, extraIds: Set<Long> = emptySet()): List<RecordingSourceData> = loadRows(start, end, true, true, extraIds)
    suspend fun metadata(start: Long, end: Long, exclusions: Boolean): List<RecordingSourceData> = loadRows(start, end, false, exclusions)
    suspend fun loadIds(ids: Set<Long>): List<RecordingSourceData> =
        prepare(ids.chunked(400).flatMap { database.transcribe().segmentsByIds(it) }, text = true, exclusions = true)

    private suspend fun loadRows(start: Long, end: Long, text: Boolean, exclusions: Boolean, extraIds: Set<Long> = emptySet()): List<RecordingSourceData> {
        val dao = database.transcribe()
        val current = dao.recordingRange(start, end)
        val older = if (extraIds.isEmpty() || start == Long.MIN_VALUE) emptyList() else {
            val inRange = current.mapTo(mutableSetOf()) { it.id }
            (extraIds - inRange).chunked(500).flatMap { dao.segmentsByIds(it) }
        }
        return prepare(current + older, text, exclusions)
    }

    private suspend fun prepare(input: List<SegmentEntity>, text: Boolean, exclusions: Boolean): List<RecordingSourceData> {
        val accept = acceptPaths()
        val segments = input.filter { accept(it.path) }
        val batches = segments.map { it.id }.chunked(400)
        val dao = database.transcribe()
        val excluded = if (exclusions) batches.flatMap { database.envSound().excludedRecordingIds(it) }.toSet() else emptySet()
        val rows = if (text) batches.flatMap { dao.exportSegments(it) }
            else segments.map { SegmentWithLines(it, emptyList()) }
        val events = if (text || exclusions) eventsFor(rows, text) else emptyMap()
        return rows.map { row ->
            val s = row.segment
            val event = events[s.id]
            RecordingSourceData(row, s.status == "SkippedEnv" || s.id in excluded || (exclusions && event?.media == true),
                event?.first?.title)
        }.sortedWith(compareBy({ it.row.segment.startAt }, { it.row.segment.id }))
    }

    private data class Events(val first: RecordingEvent?, val media: Boolean)

    private suspend fun eventsFor(rows: List<SegmentWithLines>, withLines: Boolean): Map<Long, Events> {
        val dao = database.transcribe()
        val links = if (withLines) rows.associate { row -> row.segment.id to row.lines.mapNotNull { it.eventId }.distinct() }
            else rows.map { it.segment.id }.chunked(400).flatMap { dao.recordingEventLinks(it) }
                .groupBy({ it.segmentId }, { it.eventId })
        // 历史补推可能只带回少数相距很远的旧段。时间窗分组，跨日事件仍按实际交叠匹配。
        val windows = rows.groupBy { it.segment.startAt.floorDiv(7 * 86_400_000L) }.values.map { group ->
            group to dao.recordingEvents(group.minOf { it.segment.startAt }, group.maxOf { it.segment.endAt })
        }
        val byId = windows.flatMap { it.second }.associateBy { it.id }.toMutableMap()
        for (ids in links.values.flatten().toSet().minus(byId.keys).chunked(400)) {
            for (event in dao.recordingEventsByIds(ids)) byId[event.id] = event
        }
        return buildMap {
            for ((group, ordered) in windows) {
                val active = mutableListOf<RecordingEvent>()
                var next = 0
                for (row in group.sortedBy { it.segment.startAt }) {
                    val s = row.segment
                    while (next < ordered.size && ordered[next].startAt < s.endAt) active += ordered[next++]
                    active.removeAll { it.endAt <= s.startAt }
                    val linked = links[s.id].orEmpty().mapNotNull(byId::get)
                    val overlapping = active.asSequence().filter { it.startAt < s.endAt }
                    val matches = overlapping + linked.asSequence().sortedBy { it.id }
                    var first: RecordingEvent? = null
                    var media = false
                    for (event in matches) {
                        if (first == null || event.startAt < first.startAt) first = event
                        if (event.scene == "媒体") media = true
                    }
                    put(s.id, Events(first, media))
                }
            }
        }
    }
}

object RecordingSelection {
    fun <T : RecordingSourceFields> select(all: List<T>, start: Long, end: Long, skipMedia: Boolean, isFile: (T) -> Boolean): List<T> =
        all.filter { it.row.segment.startAt in start..end && isFile(it) && !(skipMedia && it.excluded) }
            .sortedWith(compareBy({ it.row.segment.startAt }, { it.row.segment.id }))
    fun <T : RecordingSourceFields> estimate(rows: List<T>, day: (T) -> String, size: (T) -> Long) = RecordingEstimateData(
        rows.map(day).distinct().size, rows.size, rows.sumOf(size), rows.sumOf { RecordingTextRules.duration(it) })
    fun name(from: String, to: String, wholeDays: Boolean, fromTime: () -> String, toTime: () -> String) =
        if (wholeDays) "涛声录音 $from" + (if (from == to) "" else " 至 $to") + ".zip"
        else "涛声录音 $from ${fromTime()} 至 " + (if (from == to) "" else "$to ") + toTime() + ".zip"
}
data class RecordingEstimateData(val days: Int, val count: Int, val bytes: Long, val millis: Long)
