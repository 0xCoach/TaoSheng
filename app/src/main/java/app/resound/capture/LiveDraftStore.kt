package app.resound.capture

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File

data class LiveDraft(
    val id: Long,
    val startAt: Long,
    val endAt: Long,
    val text: String,
    val speaker: String?,
    val at: Long,
    val replaced: Boolean = false,
)

/** 按写入顺序保留最近的草稿。所有文件操作和发布检查共用同一把锁。 */
class LiveDraftStore internal constructor(
    directory: File,
    enabled: Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val file = File(directory, "live-drafts.jsonl")
    private val temporary = File(directory, "live-drafts.jsonl.tmp")
    private val recent = MutableStateFlow<List<LiveDraft>>(emptyList())
    val drafts: StateFlow<List<LiveDraft>> = recent.asStateFlow()
    private var enabled = enabled
    private var deleting = 0
    @Volatile internal var generation: Any? = if (enabled) Any() else null
        private set

    private data class Marker(val start: Long, val end: Long, val at: Long, val drop: Boolean) {
        fun overlaps(from: Long, until: Long) = start < until && from < end
    }

    private var loaded = false
    private val markers = mutableListOf<Marker>()

    @Synchronized internal fun setEnabled(value: Boolean) {
        enabled = value
        generation = if (value && deleting == 0) Any() else null
        if (!value) clear()
    }

    @Synchronized internal fun beginDeletion() {
        deleting++
        generation = null
    }

    @Synchronized internal fun endDeletion() {
        deleting--
        if (deleting == 0 && enabled) generation = Any()
    }

    /** 返回草稿未发布的原因，供流水线计时使用。 */
    @Synchronized internal fun publish(ticket: Any, start: Long, end: Long, text: String, speaker: String?): String? {
        if (generation !== ticket) return "invalidated"
        load()
        val at = now()
        val marker = markers.lastOrNull { it.at >= at - RETENTION && it.overlaps(start, end) }
        if (marker != null) return if (marker.drop) "privacy" else "replaced"
        val draft = LiveDraft(start, start, end, text, speaker, at)
        append(row("draft", start, end, at).put("id", draft.id).put("text", text).put("speaker", speaker ?: JSONObject.NULL), at)
        recent.value = (recent.value.filter { it.at >= at - RETENTION } + draft).takeLast(50)
        return null
    }

    @Synchronized internal fun finalSaved(segmentId: Long, start: Long, end: Long) {
        if (!enabled) return
        load()
        val at = now()
        val marker = Marker(start, end, at, false)
        append(row("final", start, end, at).put("segmentId", segmentId), at)
        markers += marker
        recent.value = recent.value.map { draft ->
            if (marker.overlaps(draft.startAt, draft.endAt)) draft.copy(replaced = true) else draft
        }
    }

    @Synchronized internal fun drop(ranges: List<Pair<Long, Long>>) {
        if (ranges.isEmpty()) return
        // 隐私擦除不看开关：关闭时如果上次没删掉文件，这里也要删。
        if (!enabled || ranges.any { it.first == Long.MIN_VALUE && it.second == Long.MAX_VALUE }) {
            clear()
            return
        }
        val at = now()
        // 已发布的草稿按完整区间擦（采样时钟可能比墙钟略快，草稿时间会落在「此刻」之后）；
        // 拦后续发布的标记只到此刻，删「今天全天」这类区间不能挡住删除之后新说的话。
        val erased = ranges.distinct().filter { (start, end) -> start < end }
            .map { (start, end) -> Marker(start, end, at, true) }
        if (erased.isEmpty()) return
        val drops = erased.filter { it.start < at }.map { it.copy(end = minOf(it.end, at)) }
        try {
            load()
            val kept = readRows().filter { row ->
                row.getLong("at") >= at - RETENTION && (row.getString("type") != "draft" ||
                    erased.none { it.overlaps(row.getLong("startAt"), row.getLong("endAt")) })
            }
            replace(kept + drops.map { row("drop", it.start, it.end, at) })
            recent.value = recent.value.filter { draft -> erased.none { it.overlaps(draft.startAt, draft.endAt) } }
        } catch (_: Exception) {
            // 替换失败时整份擦除，避免留下已删除区间的文字。
            clear()
        }
        markers += drops
    }

    @Synchronized internal fun trimExpired() {
        if (!enabled) {
            clear()
            return
        }
        if (!loaded) {
            load()
            return
        }
        val cutoff = now() - RETENTION
        val rows = readRows()
        val kept = rows.filter { it.getLong("at") >= cutoff }
        if (kept.size != rows.size) replace(kept)
        recent.value = recent.value.filter { it.at >= cutoff }
        markers.removeAll { it.at < cutoff }
    }

    private fun load() {
        if (loaded) return
        remove(temporary)
        val rows = readRows()
        val cutoff = now() - RETENTION
        val kept = rows.filter { it.getLong("at") >= cutoff }
        // 重启时去掉上次被中断的尾行，之后追加从完整行开始。
        if (file.exists()) replace(kept)
        markers += kept.filter { it.getString("type") in setOf("final", "drop") }.map {
            Marker(it.getLong("startAt"), it.getLong("endAt"), it.getLong("at"), it.getString("type") == "drop")
        }
        recent.value = kept.asSequence().filter { it.getString("type") == "draft" }.mapNotNull {
            val start = it.getLong("startAt")
            val end = it.getLong("endAt")
            if (markers.any { marker -> marker.drop && marker.overlaps(start, end) }) null
            else LiveDraft(it.getLong("id"), start, end, it.getString("text"),
                if (it.isNull("speaker")) null else it.getString("speaker"), it.getLong("at"),
                replaced = markers.any { marker -> !marker.drop && marker.overlaps(start, end) })
        }.toList().takeLast(50)
        loaded = true
    }

    private fun append(value: JSONObject, at: Long) {
        val line = "$value\n"
        if (file.length() + line.toByteArray().size <= MAX_BYTES) file.appendText(line)
        else replace(readRows().filter { it.getLong("at") >= at - RETENTION } + value)
    }

    private fun readRows(): List<JSONObject> = if (file.isFile) file.useLines { lines ->
        lines.mapNotNull { line -> runCatching { JSONObject(line) }.getOrNull() }.toList()
    } else emptyList()

    private fun replace(rows: List<JSONObject>) {
        try {
            temporary.bufferedWriter().use { out -> for (row in rows) out.appendLine(row.toString()) }
            check(temporary.renameTo(file)) { "实时草稿文件替换失败" }
        } finally { remove(temporary) }
    }

    private fun clear() {
        recent.value = emptyList()
        markers.clear()
        loaded = false
        remove(temporary)
        remove(file)
    }

    private fun remove(target: File) {
        check(target.delete() || !target.exists()) { "实时草稿文件删除失败" }
    }

    private companion object {
        const val MAX_BYTES = 256 * 1024
        const val RETENTION = 30 * 60_000L
        fun row(type: String, start: Long, end: Long, at: Long) =
            JSONObject().put("type", type).put("startAt", start).put("endAt", end).put("at", at)
    }
}
