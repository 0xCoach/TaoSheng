@file:OptIn(kotlin.time.ExperimentalTime::class)
package app.resound.envsound

import app.resound.platform.FileRef

import app.resound.data.MemoryEventEntity
import app.resound.data.SegmentEntity
import kotlinx.datetime.*
import kotlin.time.Duration.Companion.hours

// 背景中虽有媒体，但仍有现场说话的可能。保留 Keep，搜索与整理不能因此排除原话。
const val MEDIA_BACKGROUND = "疑似媒体背景"
internal fun EnvSoundRow.mediaHint() = verdict == "Media" || (verdict == "Keep" && reason == MEDIA_BACKGROUND)
internal fun EnvSoundRow.flagged() = verdict != "Keep" || mediaHint()

fun EnvSoundRow.view(isFile: (FileRef) -> Boolean): SegmentSound {
    val visible = labelInterval() != null
    return SegmentSound(segmentId, startAt, endAt, SegmentVerdict.valueOf(verdict), reason,
        if (visible) names(tags) else emptySet(), if (visible) names(sounds) else emptySet(), restored, reportedWrong, isFile(FileRef(path)), untranscribed = skipped && !restored && !reportedWrong)
}
fun mergeSounds(events: List<MemoryEventEntity>, rows: List<EnvSoundRow>): Map<Long, EventSounds> =
    mergeSoundDetails(events, rows) { sound, _, _ -> sound }

/** 在同一次时间范围匹配中生成展示数据。匹配的原始分段只在回调内使用。 */
internal fun <T> mergeSoundDetails(
    events: List<MemoryEventEntity>, rows: List<EnvSoundRow>,
    present: (EventSounds, List<EnvSoundRow>, Int) -> T,
): Map<Long, T> {
    val ordered = rows.sortedBy { it.startAt }
    val intervals = rows.associate { it.segmentId to it.labelInterval() }
    val active = mutableListOf<EnvSoundRow>()
    var next = 0
    return buildMap {
        for (e in events.sortedBy { it.startAt }) {
            while (next < ordered.size && ordered[next].startAt < e.endAt) active += ordered[next++]
            active.removeAll { it.endAt <= e.startAt }
            val matches = active.filter { it.startAt < e.endAt }
            if (matches.isEmpty()) continue
            val minTags = (matches.size - 1) / 10 + 1
            val minSounds = if (matches.size >= 10) 2 else 1
            // 未命中声音的录音也计入原来的展示门槛。媒体提示仍按整段匹配。
            val audible = matches.filter { row ->
                val span = intervals[row.segmentId] ?: return@filter false
                // 用声音中心点归属相邻事件，避免跨边界重复。其他分类器仍沿用原交集规则。
                if (!row.scores.contains("\"_tiny\"")) true
                else (span.first + (span.last - span.first) / 2) in e.startAt until e.endAt
            }
            val summary = EventSounds(e.id,
                audible.flatMap { names<EnvTag>(it.tags) }.groupingBy { it }.eachCount()
                    .filterValues { it >= minTags }.keys,
                audible.flatMap { names<SpecialSound>(it.sounds) }.groupingBy { it }.eachCount()
                    .filterValues { it >= minSounds }.keys,
                matches.any { it.mediaHint() && !it.reportedWrong })
            put(e.id, present(summary, audible, minTags))
        }
    }
}
fun hourlySoundRows(date: LocalDate, segments: List<SegmentEntity>, rows: List<EnvSoundRow>, zone: TimeZone): List<HourSound> {
    val start = date.atStartOfDayIn(zone); val end = date.plus(1, DateTimeUnit.DAY).atStartOfDayIn(zone)
    val bySegment = rows.associateBy { it.segmentId }
    val result = mutableListOf<HourSound>(); var at = start
    while(at < end) {
        val from = at.toEpochMilliseconds(); val to = (at + 1.hours).toEpochMilliseconds()
        val clips = segments.filter { it.sourceId != "voice-input" && it.startAt < to && it.endAt > from }
        if(clips.isNotEmpty()) {
            val matches = clips.mapNotNull { clip ->
                val row = bySegment[clip.id] ?: return@mapNotNull null
                val span = row.labelInterval() ?: return@mapNotNull null
                if (span.first >= to || span.last < from) null
                else row.copy(startAt = span.first, endAt = span.last + 1)
            }
            // 环境按声音落在这小时里的时长算，不按段数，也不是“出现过就算一整小时”
            val tagMs = matches.flatMap { r -> names<EnvTag>(r.tags).map { it to minOf(to,r.endAt)-maxOf(from,r.startAt) } }
                .groupBy({ it.first }, { it.second }).mapValues { it.value.sum() }
            val millis = clips.filter { s -> bySegment[s.id]?.let { !it.skipped || it.restored } ?: true }.sumOf { minOf(to,it.endAt)-maxOf(from,it.startAt) }
            result += HourSound(at.toLocalDateTime(zone).hour, tagMs.maxByOrNull { it.value }?.key, matches.flatMap { names<SpecialSound>(it.sounds) }.toSet(), (millis/60000).toInt(), tagMs)
        }
        at += 1.hours
    }
    return result
}

/** 节奏卡环境图标的门槛：这小时说话至少 5 分钟，某种环境至少 3 分钟、并占说话时间的四分之一 */
const val ENV_SPEECH_MIN_SEC = 5 * 60
const val ENV_TAG_MIN_MS = 3 * 60_000L

/** 一小时里够得上画图标的环境；够不上为 null */
fun hourTag(speechSec: Int, hour: HourSound?): Pair<EnvTag, Long>? {
    if(hour == null || speechSec < ENV_SPEECH_MIN_SEC) return null
    return hour.tagMs.filter { it.value >= ENV_TAG_MIN_MS && it.value * 4 >= speechSec * 1000L }.maxByOrNull { it.value }?.toPair()
}

/** 0～23 点按小时取环境，连着几个小时相同的合成一段 */
fun envSpans(speechSecByHour: List<Int>, hours: Map<Int, HourSound>): List<EnvSpan> {
    val out = mutableListOf<EnvSpan>()
    for(h in 0..23) {
        val (tag, ms) = hourTag(speechSecByHour.getOrElse(h) { 0 }, hours[h]) ?: continue
        val last = out.lastOrNull()
        if(last != null && last.tag == tag && last.to == h - 1) out[out.lastIndex] = last.copy(to = h, ms = last.ms + ms)
        else out += EnvSpan(tag, h, h, ms)
    }
    return out
}
