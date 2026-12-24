package app.resound.feedback

import android.os.Build
import android.util.AtomicFile
import androidx.core.util.writeBytes
import app.resound.BuildConfig
import app.resound.diagnostics.validProblemRef
import app.resound.official.OfficialResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

internal enum class FeedbackSource { settings, crash, transcribe, digest, official, recording, other }

internal data class FeedbackDraft(
    val source: FeedbackSource = FeedbackSource.settings,
    val errorRef: String? = null,
    val text: String = "",
    val screenshots: List<String> = emptyList(),
    val diagnostics: String? = null,
    val requestId: String = UUID.randomUUID().toString(),
) {
    val canSubmit get() = (text.isNotBlank() || screenshots.isNotEmpty()) && screenshots.size <= 3

    companion object {
        fun parse(obj: JSONObject): FeedbackDraft {
            val images = obj.optJSONArray("screenshots") ?: JSONArray()
            return FeedbackDraft(FeedbackSource.valueOf(obj.optString("source", "settings")),
                obj.optString("errorRef").ifEmpty { null }, obj.getString("text"),
                List(images.length()) { images.getString(it) }, obj.optString("diagnostics").ifEmpty { null },
                obj.getString("clientRequestId"))
        }
    }

    fun payload(create: Boolean) = JSONObject().apply {
        put("clientRequestId", requestId)
        put("text", text)
        diagnostics?.let { put("diagnostics", it) }
        if (screenshots.isNotEmpty()) put("screenshots", JSONArray(screenshots))
        if (create) {
            put("source", source.name)
            validProblemRef(errorRef)?.let { put("errorRef", it) }
            put("app", JSONObject().put("version", BuildConfig.VERSION_NAME)
                .put("model", Build.MODEL).put("android", Build.VERSION.RELEASE))
        }
    }
}

internal data class FeedbackMessage(
    val id: String, val at: Long, val team: Boolean, val text: String, val hasDiagnostics: Boolean, val screenshots: Int,
) {
    fun json() = JSONObject().put("id", id).put("at", at).put("from", if (team) "team" else "me")
        .put("text", text).put("hasDiagnostics", hasDiagnostics).put("screenshots", screenshots)

    companion object {
        fun parse(obj: JSONObject) = FeedbackMessage(obj.getString("id"), obj.getLong("at"),
            obj.getString("from") == "team", obj.getString("text"), obj.getBoolean("hasDiagnostics"),
            obj.getInt("screenshots"))
    }
}

internal data class FeedbackTicket(
    val id: String, val closed: Boolean, val createdAt: Long, val updatedAt: Long,
    val messages: List<FeedbackMessage>, val readCount: Int = 0,
) {
    val replies get() = messages.count { it.team }
    val unread get() = replies > readCount
    /** 卡 368：涛声团队主动发来的，不是用户提的反馈 */
    val fromTeam get() = messages.firstOrNull()?.team == true

    fun json() = JSONObject().put("id", id).put("status", if (closed) "closed" else "open")
        .put("createdAt", createdAt).put("updatedAt", updatedAt).put("readCount", readCount)
        .put("messages", JSONArray(messages.map { it.json() }))

    companion object {
        fun parse(obj: JSONObject): FeedbackTicket {
            val rows = obj.getJSONArray("messages")
            return FeedbackTicket(obj.getString("id"), obj.getString("status").equals("closed", true),
                obj.getLong("createdAt"), obj.getLong("updatedAt"),
                List(rows.length()) { FeedbackMessage.parse(rows.getJSONObject(it)) }.sortedBy { it.at },
                obj.optInt("readCount"))
        }
    }
}

internal data class FeedbackState(
    val tickets: List<FeedbackTicket> = emptyList(), val since: Long = 0, val checkedAt: Long = 0,
    val pending: Map<String, FeedbackDraft> = emptyMap(),
) {
    val unread get() = tickets.any { it.unread }
    /** 有正在处理的反馈时查得勤一些 */
    fun active(now: Long) = tickets.any { !it.closed || now - it.updatedAt < 30 * 86_400_000L }

    fun merge(changes: List<FeedbackTicket>): FeedbackState {
        val all = tickets.associateByTo(linkedMapOf()) { it.id }
        for (ticket in changes) {
            val old = all[ticket.id]
            // 新建回包没有首条消息编号，首次同步用服务端消息替换临时首条。
            val kept = old?.messages.orEmpty().filterNot { local ->
                local.id.isEmpty() && ticket.messages.any { !it.team && (it.at == local.at || it.text == local.text) }
            }
            val messages = (kept + ticket.messages).associateBy { it.id }.values.sortedBy { it.at }
            all[ticket.id] = ticket.copy(messages = messages, readCount = old?.readCount ?: ticket.readCount)
        }
        return copy(tickets = all.values.sortedByDescending { it.updatedAt })
    }
}

internal class FeedbackFailure(val hint: String) : Exception()
internal const val SEND_FAILED = "没发出去，内容已保留，稍后再试"

/** 单进程串行提交与拉取。游标、已读位置和消息同时落盘，不保存附件到历史记录。 */
internal class FeedbackRepository(
    file: File,
    private val schedule: (Boolean) -> Unit,
    private val notifyReply: (FeedbackTicket) -> Unit,
    /** 开通过官方服务才查：没开通的不为此注册身份、不联网 */
    private val registered: () -> Boolean,
    private val request: suspend (String, String?) -> OfficialResponse,
) {
    private val disk = AtomicFile(file)
    private val lock = Mutex()
    private val current = MutableStateFlow(FeedbackState())
    val state = current.asStateFlow()
    private var loaded = false

    private suspend fun <T> serialized(action: suspend () -> T) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!loaded) {
                val data = try { JSONObject(disk.readFully().decodeToString()) } catch (_: FileNotFoundException) { null }
                if (data != null) {
                    val pending = data.optJSONObject("pending") ?: JSONObject()
                    current.value = FeedbackState(data.tickets(), data.getLong("serverTime"), data.optLong("checkedAt"),
                        pending.keys().asSequence().associateWith { FeedbackDraft.parse(pending.getJSONObject(it)) })
                }
                loaded = true
            }
            action()
        }
    }

    private fun JSONObject.tickets(): List<FeedbackTicket> {
        val items = getJSONArray("tickets")
        return List(items.length()) { FeedbackTicket.parse(items.getJSONObject(it)) }
    }

    private fun save(next: FeedbackState) {
        disk.writeBytes(JSONObject().put("tickets", JSONArray(next.tickets.map { it.json() }))
            .put("pending", JSONObject().apply {
                next.pending.forEach { (key, draft) -> put(key, draft.payload(key.isEmpty())) }
            })
            .put("serverTime", next.since).put("checkedAt", next.checkedAt).toString().encodeToByteArray())
        current.value = next
    }

    suspend fun start() = serialized {
        schedule(registered())
    }

    suspend fun editor(ticketId: String? = null, source: FeedbackSource = FeedbackSource.settings, errorRef: String? = null) =
        serialized {
            FeedbackEditor(this, ticketId, source, errorRef) { app.resound.AppGraph.problemReports.feedbackSnapshot() }
        }

    suspend fun read(id: String) = serialized {
        val old = current.value
        if (old.tickets.any { it.id == id && it.unread }) save(old.copy(tickets = old.tickets.map {
            if (it.id == id) it.copy(readCount = it.replies) else it
        }))
    }

    private suspend fun call(path: String, body: String? = null): JSONObject {
        val response = request(path, body)
        val data = runCatching { JSONObject(response.body) }.getOrNull()
        val code = data?.optJSONObject("error")?.optString("code")
        if (response.status !in 200..299 || code != null) throw FeedbackFailure(when {
            response.status == 429 || code == "RATE_LIMITED" -> "提交太频繁了，过一会儿再试"
            response.status == 413 || code == "REQUEST_TOO_LARGE" -> "内容太大，请减少文字或截图后再试"
            response.status == 404 || code == "NOT_FOUND" -> "找不到这条反馈，内容已保留"
            response.status == 400 || code == "INVALID_REQUEST" -> "请检查反馈内容后再试"
            else -> SEND_FAILED
        })
        return checkNotNull(data)
    }

    suspend fun discard(ticketId: String?) = serialized {
        val old = current.value
        if (ticketId.orEmpty() in old.pending) save(old.copy(pending = old.pending - ticketId.orEmpty()))
    }

    /** 服务端删完才删本机；没成功就原样保留，可以再试。 */
    suspend fun delete(id: String) = serialized {
        call("/v1/feedback/$id/delete", "{}")
        val old = current.value
        val next = old.copy(tickets = old.tickets.filter { it.id != id }, pending = old.pending - id)
        save(next)
    }

    suspend fun submit(ticketId: String?, draft: FeedbackDraft): String = serialized {
        require(draft.canSubmit)
        val key = ticketId.orEmpty()
        // 请求结果不明时，下次打开可恢复原文、附件和同一个编号。只在用户点击时重发。
        val before = current.value
        if (before.pending[key] != draft) save(before.copy(pending = before.pending + (key to draft)))
        val create = ticketId == null
        val result = call(if (create) "/v1/feedback" else "/v1/feedback/$ticketId/messages", draft.payload(create).toString())
        val id = ticketId ?: result.getString("ticketId")
        val at = result.getLong(if (create) "createdAt" else "at")
        val message = FeedbackMessage(if (create) "" else result.getString("messageId"), at, false,
            draft.text, draft.diagnostics != null, draft.screenshots.size)
        val old = current.value.tickets.find { it.id == id }
        val done = current.value.copy(pending = current.value.pending - key)
        save(if (create && old != null) done else
            done.merge(listOf(FeedbackTicket(id, false, old?.createdAt ?: at, at, listOf(message)))))
        runCatching { schedule(true) }
        id
    }

    /** 卡 368：没提过反馈也查，涛声团队可以主动留言 */
    suspend fun refresh(foreground: Boolean = false) = serialized {
        val old = current.value
        val now = System.currentTimeMillis()
        if (!registered()) { schedule(false); return@serialized }
        if (foreground && now - old.checkedAt in 0 until (if (old.active(now)) 600_000L else 3_600_000L)) return@serialized
        // 断网时同样限制回前台触发频率。
        if (foreground) save(old.copy(checkedAt = now))
        val data = call("/v1/feedback?since=${old.since}")
        // 重装后第一次同步会取回以前的反馈，早就回复过的不再当成新消息提醒
        val first = old.since == 0L && old.tickets.isEmpty()
        val changes = data.tickets().map { if (first && now - it.updatedAt > 7 * 86_400_000L) it.copy(readCount = it.replies) else it }
        val next = old.merge(changes).copy(since = data.getLong("serverTime"), checkedAt = now)
        save(next)
        next.tickets.filter { ticket -> ticket.unread && ticket.replies > (old.tickets.find { it.id == ticket.id }?.replies ?: 0) }
            .forEach(notifyReply)
        schedule(true)
    }
}
