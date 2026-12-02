package app.resound.marks

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.digest.core.TranscriptLineData
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.Serializable

/** 所有时刻均为 Unix 毫秒；区间采用左闭右开。范围只在创建时取设置快照。 */
data class MarkRange(val beforeMillis: Long = 120_000, val afterMillis: Long = 60_000) {
    init { require(beforeMillis in 30_000..600_000 && afterMillis in 30_000..600_000) }
}
object MarkRules {
    fun overlaps(start: Long, end: Long, from: Long, until: Long) = start < until && end > from
    fun playbackAt(sourceStartAt: Long, positionMillis: Long, durationMillis: Long): Long {
        require(durationMillis >= 0 && positionMillis in 0..durationMillis)
        require(sourceStartAt <= Long.MAX_VALUE - positionMillis)
        return sourceStartAt + positionMillis
    }
    fun create(at: Long, range: MarkRange, label: String?, source: String, createdAt: Long): MarkRow {
        require(source in setOf("Recording", "Playback", "Topic"))
        require(at >= Long.MIN_VALUE + range.beforeMillis && at <= Long.MAX_VALUE - range.afterMillis)
        require(label == null || label.length <= 80)
        return MarkRow(at = at, beforeMillis = range.beforeMillis, afterMillis = range.afterMillis,
            label = label?.trim()?.takeIf { it.isNotEmpty() }, source = source, createdAt = createdAt)
    }
}
object MarkPrompt {
    val RULE get() = BuiltinPromptTemplates.render("digest.mark_rule")
    @Serializable private data class Region(val from: Long, val until: Long, val label: String?, val lineNumbers: List<String>)
    fun context(marks: List<MarkRow>, lines: List<TranscriptLineData>, topic: Boolean = false): String {
        if (lines.isEmpty()) return ""
        val from = lines.minOf { it.startAt }; val until = lines.maxOf { it.endAt }
        val regions = marks.filter { MarkRules.overlaps(it.startAt, it.endAt, from, until) }.map { mark ->
            Region(maxOf(from, mark.startAt), minOf(until, mark.endAt), mark.label,
                lines.mapIndexedNotNull { index, line ->
                    if (MarkRules.overlaps(mark.startAt, mark.endAt, line.startAt, line.endAt))
                        if (topic) "L${line.id}" else "${index + 1}" else null
                })
        }
        if (regions.isEmpty()) return ""
        return BuiltinPromptTemplates.render("digest.mark_context_user", "MARKS_JSON" to Json.encodeToString(regions), "RULE" to RULE) +
            if (topic) BuiltinPromptTemplates.render("topic.mark_context_user") else ""
    }
}
