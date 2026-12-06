package app.resound.digest.core

import app.resound.digest.*
import app.resound.digest.core.AnonSpeakers.withoutAnonSpeakers
import app.resound.net.Obj as JSONObject
import app.resound.net.Arr as JSONArray
import kotlin.coroutines.cancellation.CancellationException

/**
 * 整理结果的兜底合并：模型（尤其轻量模型）常按话题把一场连续的对话切成好几段。
 * 相邻、间隔很短、场合相同的事件合成一件：优先请模型按合并提示词重写标题摘要，失败或超出次数时机械拼接。
 * 提取项改挂到合并后的事件上，同一项优先保留归属明确的依据。纯逻辑，便于单元测试。
 */
object DigestCoalesce {
    /** 两件事之间停不到这么久，才可能是同一件事；与“停多久算说完了”的默认值一致，调用方可按用户设置传入 */
    const val MAX_GAP_MS = 10 * 60_000L
    /** 合并后的一件事最长 45 分钟，避免整个下午并成一件 */
    const val MAX_SPAN_MS = 45 * 60_000L
    /** 一批最多请模型重写几组，其余机械拼接 */
    const val MAX_MERGE_CALLS = 8
    /** 只有 1～2 句、或不到 2 分钟的碎片，场景不同也并进紧挨着的事（媒体除外）：碎不碎由程序保证，不靠模型守规矩 */
    private const val FRAGMENT_LINES = 2
    private const val FRAGMENT_MS = 2 * 60_000L
    private fun DigestPrompt.ParsedEvent.fragment() = lineIds.size <= FRAGMENT_LINES || endAt - startAt < FRAGMENT_MS
    private const val MEDIA = "媒体"
    private const val SELF = "我"

    data class Limits(val gap: Long = MAX_GAP_MS, val span: Long = MAX_SPAN_MS, val calls: Int = MAX_MERGE_CALLS)

    /** 场景可由用户在提示词里自定义，这里只把空值记为“其他” */
    fun scene(raw: String?): String = raw?.trim()?.takeIf { it.isNotEmpty() } ?: "其他"

    /** 按时间顺序把可以合并的相邻事件分组，返回每组的下标 */
    fun groups(events: List<DigestPrompt.ParsedEvent>): List<List<Int>> {
        val out = mutableListOf<MutableList<Int>>()
        val limits = Limits()
        events.forEachIndexed { index, event ->
            val group = out.lastOrNull()
            if (group != null && joins(events[group.first()], events[group.last()], event, limits)) group += index
            else out += mutableListOf(index)
        }
        return out
    }

    private fun joins(first: DigestPrompt.ParsedEvent, previous: DigestPrompt.ParsedEvent, next: DigestPrompt.ParsedEvent, limits: Limits): Boolean {
        if (next.startAt - previous.endAt >= limits.gap || next.endAt - first.startAt > limits.span) return false
        if ((previous.scene == MEDIA) != (next.scene == MEDIA)) return false
        // 两边都叫得出人、却没有一个共同的人：换了一拨人，不合并
        val a = previous.people.filter { it != SELF }.toSet(); val b = next.people.filter { it != SELF }.toSet()
        if (a.isNotEmpty() && b.isNotEmpty() && a.intersect(b).isEmpty()) return false
        return previous.scene == next.scene || previous.fragment() || next.fragment()
    }

    /** 不请模型时的拼接：标题、场景、情绪取句子最多的那件，摘要与要点按时间合并去重 */
    fun mechanical(parts: List<DigestPrompt.ParsedEvent>): DigestPrompt.ParsedEvent {
        val main = parts.maxBy { it.lineIds.size }
        val points = parts.flatMap { part -> part.points.ifEmpty { if (part === main) emptyList() else listOf(part.title) } }
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(6)
        val summary = parts.map { it.summary.trim() }.filter { it.isNotEmpty() }.distinct().take(3).joinToString("")
        return DigestPrompt.ParsedEvent(
            lineIds = parts.flatMap { it.lineIds }, startAt = parts.first().startAt, endAt = parts.maxOf { it.endAt },
            scene = main.scene, title = main.title, summary = summary, points = points,
            people = parts.flatMap { it.people }.distinct(), place = main.place ?: parts.firstNotNullOfOrNull { it.place },
            emotion = main.emotion, intensity = parts.mapNotNull { it.intensity }.maxOrNull(), important = parts.any { it.important },
        )
    }

    /** 合并提示词的输入（沿用 [MergePrompt.input] 的排版） */
    fun mergeInput(parts: List<DigestPrompt.ParsedEvent>, zone: kotlinx.datetime.TimeZone): String =
        MergePrompt.input(parts.map {
            MemoryEventData(startAt = it.startAt, endAt = it.endAt, scene = it.scene, title = it.title, summary = it.summary,
                pointsJson = JSONArray(it.points).toString(), peopleJson = JSONArray(it.people).toString(), place = it.place,
                emotion = it.emotion, intensity = it.intensity, important = it.important, createdAt = 0, model = "")
        }, zone)

    /** 解析合并回复；格式不对返回 null，由调用方退回机械拼接 */
    fun parseMerged(content: String, parts: List<DigestPrompt.ParsedEvent>): DigestPrompt.ParsedEvent? = runCatching {
        val detail = JSONObject(content.trim().removePrefix("```json").removePrefix("```").removeSuffix("```")).optJSONObject("merged")
            ?: return null
        val title = detail.optString("title").trim().takeIf { it.isNotEmpty() } ?: return null
        val fallback = mechanical(parts)
        // 只要有一段不是媒体，合并后也不能成媒体（否则提取项会被丢掉）
        val scene = scene(detail.optString("scene")).let { if (it == MEDIA && parts.any { p -> p.scene != MEDIA }) fallback.scene else it }
        fallback.copy(
            scene = scene, title = title.take(30), summary = detail.optString("summary").ifBlank { fallback.summary },
            points = detail.optJSONArray("points").strings().take(6).ifEmpty { fallback.points },
            people = (detail.optJSONArray("people").strings().filterNot { it.startsWith("说话人") } + fallback.people).distinct(),
            place = detail.optStringOrNull("place") ?: fallback.place,
            emotion = detail.optStringOrNull("emotion") ?: fallback.emotion,
            intensity = detail.optInt("intensity", 0).takeIf { it in 1..5 } ?: fallback.intensity,
            important = detail.optBoolean("important", false) || fallback.important,
        ).withoutAnonSpeakers()
    }.getOrNull()

    /**
     * 合并相邻碎事件。[merge] 收到第几组和这组事件，返回模型重写的回复正文；返回 null 或出错时机械拼接。
     * 提取项的 eventIndex 改成合并后的下标。
     */
    suspend fun coalesce(
        events: List<DigestPrompt.ParsedEvent>,
        items: List<DigestPrompt.ParsedItem>,
        merge: (suspend (Int, List<DigestPrompt.ParsedEvent>) -> String?)? = null,
    ): Pair<List<DigestPrompt.ParsedEvent>, List<DigestPrompt.ParsedItem>> = coalesceResolved(events, items, { Limits() }) { index, _, group ->
        val parts = group(Limits())
        val reply = try { merge?.invoke(index, parts) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        MergeResult(parts.size, reply?.let { parseMerged(it, parts) })
    }

    data class MergeResult(val size: Int, val event: DigestPrompt.ParsedEvent?)

    /** 备用服务可以按自己的限制重新选择本组，已处理的组不受影响。 */
    suspend fun coalesceResolved(
        events: List<DigestPrompt.ParsedEvent>,
        items: List<DigestPrompt.ParsedItem>,
        limits: () -> Limits,
        merge: suspend (Int, Int, (Limits) -> List<DigestPrompt.ParsedEvent>) -> MergeResult?,
    ): Pair<List<DigestPrompt.ParsedEvent>, List<DigestPrompt.ParsedItem>> {
        val normalized = events.map { it.copy(scene = scene(it.scene)) }
        val merged = mutableListOf<DigestPrompt.ParsedEvent>()
        val owner = IntArray(normalized.size)
        var start = 0
        var calls = 0
        while (start < normalized.size) {
            fun group(config: Limits): List<DigestPrompt.ParsedEvent> {
                var end = start + 1
                while (end < normalized.size && joins(normalized[start], normalized[end - 1], normalized[end], config)) end++
                return normalized.subList(start, end)
            }
            val config = limits()
            val parts = group(config)
            val rewritten = if (parts.size > 1 && calls < config.calls) merge(merged.size, calls, ::group) else null
            val actual = rewritten?.let { normalized.subList(start, start + it.size) } ?: parts
            if (rewritten != null && actual.size > 1) calls++
            for (index in start until start + actual.size) owner[index] = merged.size
            merged += rewritten?.event ?: if (actual.size == 1) actual.single() else mechanical(actual)
            start += actual.size
        }
        val attached = items.map { it.copy(eventIndex = owner[it.eventIndex]) }
        return merged to if (merged.size == events.size) attached else distinctItems(attached)
    }

    private fun distinctItems(items: List<DigestPrompt.ParsedItem>): List<DigestPrompt.ParsedItem> {
        return items.groupBy { it.copy(lineId = null, attributionUncertain = false) }.values.map { group ->
            group.firstOrNull { !it.attributionUncertain } ?: group.first()
        }
    }
}
