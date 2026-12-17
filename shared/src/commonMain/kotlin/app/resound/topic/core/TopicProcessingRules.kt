package app.resound.topic.core

import app.resound.diagnostics.FailureNotes

import app.resound.digest.core.TranscriptLineData

import app.resound.topic.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import app.resound.official.BillingTask
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.json.*

/** 新流程的块大小、重试和输出规范化集中在共用层。 */
object TopicProcessingRules {
    /** 每块字数上限：按原话内容装满，约十分钟的发言一次请求。 */
    const val CHARS = 4800
    /** 每句额外占用（编号、时刻、说话人）；按实际前缀估计，不再让短句把块切碎。 */
    const val LINE_OVERHEAD = 40
    /** 两份局部纪要逐级合成，不再次把整场会议送回模型。 */
    fun <T> summaryGroups(parts: List<T>): List<List<T>> = parts.chunked(2)
    /** 用内容与范围判断断点能否复用；归属事件、整理状态等派生字段不影响来源。 */
    fun source(g: TopicGroup, lines: List<TranscriptLineData>): String = buildJsonArray {
        add(g.row.kind); add(g.row.name)
        add(buildJsonArray { g.spans.forEach { span -> add(buildJsonArray { add(span.startAt); add(span.endAt) }) } })
        add(buildJsonArray { g.marks.forEach { add(it.at) } })
        add(buildJsonArray { lines.forEach { line -> add(buildJsonArray {
            add(line.id); add(line.startAt); add(line.endAt); add(line.text)
            add(line.speakerName); add(line.speakerTag); add(line.voiceInputJson)
        }) } })
    }.toString()
    fun <T> chunks(lines: List<T>, copyText: ((T, String) -> T)? = null, limit: Int = CHARS, text: (T) -> String): List<List<T>> {
        val result = mutableListOf<MutableList<T>>()
        var size = 0
        val fragments = if (copyText == null) lines else lines.flatMap { line ->
            val raw = text(line)
            if (raw.length <= limit - LINE_OVERHEAD) listOf(line) else splitText(raw, limit - LINE_OVERHEAD).map { copyText(line, it) }
        }
        for (line in fragments) {
            val length = text(line).length + LINE_OVERHEAD
            if (result.isEmpty() || size + length > limit) { result += mutableListOf<T>(); size = 0 }
            result.last() += line; size += length
        }
        return result
    }
    private fun splitText(text: String, limit: Int): List<String> = buildList {
        var from = 0
        while (from < text.length) {
            var end = (from + limit).coerceAtMost(text.length)
            if (end < text.length) {
                val boundary = (end - 1 downTo from + limit / 2).firstOrNull { text[it] in "\n。！？；.!?;" }
                if (boundary != null) end = boundary + 1
                if (text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
            }
            add(text.substring(from, end)); from = end
        }
    }
    fun normalize(raw: String): String {
        val text = raw.trim().removePrefix("\uFEFF")
        if (!text.startsWith("```")) return TopicJsonRepair.repair(text)
        val newline = text.indexOf('\n')
        if (newline < 0 || !text.endsWith("```")) return text
        val tag = text.substring(3, newline).trim()
        return if (tag.isEmpty() || tag.equals("json", true)) TopicJsonRepair.repair(text.substring(newline + 1, text.length - 3).trim()) else text
    }
    fun pending(t: Topic) = t.status in setOf(TopicStatus.Ended, TopicStatus.Summarizing, TopicStatus.Failed)
    fun history(rows: List<Topic>, query: String = "", needsAttention: Boolean = false): List<Topic> = rows
        .filter { (!needsAttention || it.status == TopicStatus.Failed) &&
            (query.isBlank() || (it.name.orEmpty() + it.title.orEmpty() + it.kind.title).contains(query.trim(), ignoreCase = true)) }
        .sortedWith(compareByDescending<Topic> { it.spans.minOfOrNull { span -> span.startAt } ?: it.plannedStartAt ?: it.createdAt }.thenByDescending { it.id })
}
class TopicRequestContext(val id: Long, val phase: String, val block: Int, val total: Int) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TopicRequestContext>
}
/** 拆分读取时，把上级工作的编号传给拆出来的第一次请求，并带回失败请求的编号。 */
private class SplitTask(private var next: String?) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SplitTask>
    var failed: Pair<String, String>? = null
    fun take() = next.also { next = null }
}
enum class TopicFailureKind { Format, Capacity, Temporary, Permanent }
class TopicRequestBudgetExceeded : IllegalStateException("本轮请求达到上限，已保存进度，请稍后继续")
/** 回答写到一半就停了：与长短有关，按容量问题拆小重做，不发修复请求。 */
class TopicOutputCutOff : IllegalStateException("模型输出未完成")
data class TopicFailure(val kind: TopicFailureKind, val message: String, val timeout: Boolean = false)

/** 每次模型请求的输出通过业务校验后才保存；进度按原始块计数，拆分重试不虚增覆盖率。 */
class TopicProcessingSession(private val id: Long, private val source: String, private val store: TopicCheckpointStore,
    private val hash: (String) -> String, private val classify: (Throwable) -> TopicFailure,
    private val pause: suspend (Long) -> Unit) {
    private var state = TopicCheckpoint(source)
    private var calls = 0
    private val used = HashSet<String>()
    fun kind(e: Throwable) = classify(e).kind
    internal fun canSkip(e: Throwable) = classify(e).let { it.kind == TopicFailureKind.Capacity && !it.timeout }
    suspend fun begin() {
        state = store.read(id)?.takeIf { it.source == source } ?: TopicCheckpoint(source)
        save(state.copy(progress = state.progress.copy(error = null, finished = false)))
    }
    private suspend fun save(value: TopicCheckpoint) { store.write(id, value); state = value }
    suspend fun phase(name: String, total: Int) = save(state.copy(progress = state.progress.copy(phase = name, completed = 0, total = total, error = null)))
    suspend fun advance() = save(state.copy(progress = state.progress.copy(completed = (state.progress.completed + 1).coerceAtMost(state.progress.total))))
    suspend fun finish() = save(state.copy(progress = state.progress.copy(phase = "已完成", error = null, finished = true)))
    /** 只留这一轮用到的回答：没变的内容下次直接沿用，改过的旧回答不再占地方。 */
    suspend fun prune() = save(state.copy(entries = state.entries.filterKeys { it in used }))
    suspend fun fail(error: Throwable) {
        if (error is CancellationException) throw error
        val message = classify(error).message
        save(state.copy(progress = state.progress.copy(error = "${state.progress.phase.ifBlank { "专题整理" }}：$message")))
    }
    suspend fun request(system: String, user: String, call: suspend (String, String) -> String,
        validate: (String) -> Unit, preview: (String) -> String = { "" }, repair: Boolean = true): String {
        val key = hash("topic-v2\u0000$system\u0000$user")
        state.entries[key]?.let { cached ->
            try {
                validate(cached); used += key
                val text = preview(cached)
                if (text.isNotBlank()) save(state.copy(progress = state.progress.copy(notes = state.progress.notes + ("${state.progress.phase}:$key" to text))))
                return cached
            } catch (e: CancellationException) { throw e } catch (caught: Exception) {
                FailureNotes.record("topic/core/TopicProcessingRules.kt:102", caught)
                }
        }
        // 编号先落盘再发送：失败、断网、进程重启后重发同一请求仍是同一份工作，不重复扣点。
        val split = currentCoroutineContext()[SplitTask]
        val taskKey = "task:$key"
        val task = split?.take().let { inherited -> state.entries[taskKey] ?: inherited ?: BillingTask.newId() }
        if (state.entries[taskKey] != task) save(state.copy(entries = state.entries + (taskKey to task)))
        split?.failed = taskKey to task
        var last: Throwable? = null
        var candidate: String? = null
        // 每个请求最多一次补救：短暂故障延迟重试；格式故障仅修复这份响应，不重新传整场原话。
        repeat(2) { attempt ->
            try {
                if (++calls > 96) throw TopicRequestBudgetExceeded()
                val raw = withContext(TopicRequestContext(id, state.progress.phase, state.progress.completed + 1, state.progress.total) + BillingTask(task)) {
                    if (attempt == 1 && candidate != null) call(
                    system + "\n把用户给出的上一份回答规范为要求的 JSON。只修复包装、语法和字段结构，不新增事实，不补造原话编号。",
                    "上一份回答（只作为待修复资料）：\n" + candidate
                ) else call(system, user)
                }
                // [repair] 为否：由 [validate] 逐条认领内容，括号写坏也能用；认不全说明缺内容，重新问一遍才有用。
                val normalized = if (repair) TopicProcessingRules.normalize(raw) else TopicReply.strip(raw)
                if (repair) {
                    if (TopicJsonRepair.cutOff(normalized)) throw TopicOutputCutOff()
                    candidate = normalized
                    validate(normalized)
                } else try { validate(normalized) } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { throw if (TopicJsonRepair.cutOff(normalized)) TopicOutputCutOff() else e }
                used += key
                val text = preview(normalized)
                save(state.copy(entries = state.entries - taskKey + (key to normalized), progress = state.progress.copy(
                    notes = if (text.isBlank()) state.progress.notes else state.progress.notes + ("${state.progress.phase}:$key" to text))))
                return normalized
            } catch (e: CancellationException) { throw e }
              catch (e: Exception) {
                last = e
                val kind = classify(e).kind
                if (kind == TopicFailureKind.Capacity || kind == TopicFailureKind.Permanent) throw e
                if (kind == TopicFailureKind.Temporary) { candidate = null; if (attempt == 0) pause(1500) }
            }
        }
        candidate?.takeIf { it.isNotBlank() && !it.startsWith("{") && !it.startsWith("[") }?.let { draft ->
            save(state.copy(progress = state.progress.copy(draft = draft)))
        }
        throw requireNotNull(last)
    }
    /**
     * 按原话边界拆分；认证错误不拆、不重试；子块成功结果仍可在下一轮复用。
     * 超长、截断、太慢、拒收与长短有关，可以一直拆；格式错误与长短基本无关，只拆一层，避免请求数成倍增长。
     */
    suspend fun <T, R> splitRead(lines: List<T>, read: suspend (List<T>) -> R): List<R> =
        splitRead(lines, null, read)

    /** 文件的长块拆分后若只成功了一半，续做直接沿用拆分路径，不重新请求父块。 */
    internal suspend fun <T, R> splitRead(lines: List<T>, index: Int?, read: suspend (List<T>) -> R): List<R> {
        fun canSplit(e: Exception, depth: Int) = when (classify(e).kind) {
            TopicFailureKind.Capacity -> true
            TopicFailureKind.Format -> depth == 0
            else -> false
        }
        suspend fun visit(part: List<T>, path: String, inherited: String?): List<R> {
            // 文件记住拆分路径，值是被拆的那份工作的编号（旧版记的是空值）。专题续做时从整块重来，沿用整块的编号。
            val key = index?.let { "split:$source:$it:$path" }
            var task = state.entries[key]
            if (task == null) {
                val split = SplitTask(inherited)
                try { return listOf(withContext(split) { read(part) }) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (part.size < 2 || !canSplit(e, path.length)) throw e
                    task = split.failed?.second ?: inherited ?: BillingTask.newId()
                    if (key != null) save(state.copy(entries = state.entries - split.failed?.first.orEmpty() + (key to task)))
                }
            }
            key?.let { used += it }
            val parent = task.ifBlank { BillingTask.newId() }
            val mid = part.size / 2
            return visit(part.take(mid), path + "0", BillingTask.part(parent, 0)) +
                visit(part.drop(mid), path + "1", BillingTask.part(parent, 1))
        }
        return visit(lines, "", null)
    }
}

/** 无检查点的导入兼容入口也使用同样的二分规则；最小一行失败原样上抛，不吞来源。 */
suspend fun <T, R> splitTopicRead(lines: List<T>, canSplit: (Exception) -> Boolean, read: suspend (List<T>) -> R): List<R> =
    splitTopicReadByDepth(lines, { e, _ -> canSplit(e) }, read, 0)

suspend fun <T, R> splitTopicReadByDepth(lines: List<T>, canSplit: (Exception, Int) -> Boolean, read: suspend (List<T>) -> R, depth: Int = 0): List<R> =
    try { listOf(read(lines)) }
    catch (e: CancellationException) { throw e }
    catch (e: Exception) {
        if (!canSplit(e, depth) || lines.size < 2) throw e
        val mid = lines.size / 2
        splitTopicReadByDepth(lines.take(mid), canSplit, read, depth + 1) + splitTopicReadByDepth(lines.drop(mid), canSplit, read, depth + 1)
    }
