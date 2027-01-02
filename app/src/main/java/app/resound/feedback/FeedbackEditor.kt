package app.resound.feedback

import android.content.ContentResolver
import android.net.Uri
import app.resound.diagnostics.ProblemReports
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID

/** 编辑区正在做的事，界面据此显示对应的文字 */
internal enum class FeedbackTask { Images, Record, Send, Discard }

/** 只读附件自身的头部。升级后继续发送旧草稿时，不能拿当前版本和时间代替。 */
internal data class FeedbackRecordInfo(val version: String, val at: Instant)

internal fun feedbackRecordInfo(record: String): FeedbackRecordInfo? {
    val header = record.lineSequence().take(6).toList()
    val version = header.firstOrNull { it.startsWith("版本名=") }
        ?.substringAfter('=')?.substringBefore(' ')?.takeIf { it.isNotBlank() } ?: return null
    val time = header.firstOrNull { it.startsWith("生成时间=") }?.substringAfter('=') ?: return null
    return runCatching { FeedbackRecordInfo(version, Instant.parse(time)) }.getOrNull()
}

internal data class FeedbackInput(
    val draft: FeedbackDraft,
    val attach: Boolean,
    val task: FeedbackTask? = null,
    val hint: String? = null,
) {
    val busy get() = task != null
    val canSubmit get() = !busy && draft.canSubmit
}

/** 每个编辑区一个实例。预览与提交共用同一份快照，修改正文或附件后才换请求编号。 */
internal class FeedbackEditor(
    private val repository: FeedbackRepository,
    private val ticketId: String? = null,
    source: FeedbackSource = FeedbackSource.settings,
    errorRef: String? = null,
    private val report: suspend () -> String,
) {
    private val initial = FeedbackDraft(source, errorRef)
    private val pending = repository.state.value.pending[ticketId.orEmpty()]
    private val input = MutableStateFlow(FeedbackInput(pending ?: initial,
        if (pending != null) pending.diagnostics != null else ticketId == null))
    val state = input.asStateFlow()
    private val lock = Mutex()

    private fun replace(draft: FeedbackDraft, attach: Boolean = input.value.attach) {
        input.value = FeedbackInput(draft.copy(requestId = UUID.randomUUID().toString()), attach)
    }

    fun text(value: String) {
        if (!input.value.busy && value != input.value.draft.text) replace(input.value.draft.copy(text = value))
    }

    fun attach(value: Boolean) {
        if (!input.value.busy && value != input.value.attach) {
            val draft = input.value.draft
            replace(if (value) draft else draft.copy(diagnostics = null), value)
        }
    }

    fun removeImage(index: Int) {
        val draft = input.value.draft
        if (!input.value.busy && index in draft.screenshots.indices)
            replace(draft.copy(screenshots = draft.screenshots.filterIndexed { i, _ -> i != index }))
    }

    private suspend fun <T> perform(task: FeedbackTask, failure: String, action: suspend () -> T): T? {
        if (!lock.tryLock()) return null
        input.value = input.value.copy(task = task, hint = null)
        return try { action() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            input.value = input.value.copy(hint = (e as? FeedbackFailure)?.hint ?: failure)
            null
        } finally {
            input.value = input.value.copy(task = null)
            lock.unlock()
        }
    }

    suspend fun addImages(resolver: ContentResolver, uris: List<Uri>) = perform(FeedbackTask.Images, "截图读取失败，请重新选择") {
        val draft = input.value.draft
        val images = withContext(Dispatchers.IO) {
            uris.take(3 - draft.screenshots.size).map { feedbackImage(resolver, it) }
        }
        if (images.isNotEmpty()) replace(draft.copy(screenshots = draft.screenshots + images))
    }

    private suspend fun snapshot(): String = input.value.draft.diagnostics ?: report().also {
        input.value = input.value.copy(draft = input.value.draft.copy(diagnostics = it))
    }

    suspend fun preview() = perform(FeedbackTask.Record, "没能生成问题记录，请稍后再试") { snapshot() }

    /** 刷新属于主动更换附件。生成失败仍能按原编号重发原记录。 */
    suspend fun refreshRecord() = perform(FeedbackTask.Record, "没能更新问题记录，已保留原记录") {
        val record = report()
        val draft = input.value.draft
        if (record != draft.diagnostics) replace(draft.copy(diagnostics = record))
    }

    suspend fun submit(): String? {
        if (!input.value.canSubmit) return null
        return perform(FeedbackTask.Send, SEND_FAILED) {
            val record = if (input.value.attach) snapshot() else null
            val id = repository.submit(ticketId, input.value.draft.copy(diagnostics = record))
            input.value = FeedbackInput(FeedbackDraft(), ticketId == null,
                hint = if (ticketId == null) "已收到，单号 $id，回复会显示在这里" else "已补充")
            id
        }
    }

    suspend fun discard() = perform(FeedbackTask.Discard, "没能清除草稿，请稍后再试") {
        repository.discard(ticketId)
        replace(initial, ticketId == null)
    }
}

internal suspend fun ProblemReports.feedbackSnapshot(): String = withContext(Dispatchers.IO) {
    val file = export()
    try { file.readText() } finally { file.delete() }
}
