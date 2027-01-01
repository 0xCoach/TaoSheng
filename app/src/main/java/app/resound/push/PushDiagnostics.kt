package app.resound.push

import app.resound.diagnostics.FailureNotes

import android.content.SharedPreferences
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant

/** 只保存运行时位置，异常消息及其原因可能带上用户数据。 */
internal class PushExceptionLocation(error: Throwable) {
    val type = error.javaClass.simpleName.ifEmpty { error.javaClass.name }
    val stack = error.stackTrace.take(5)

    fun internalMessage(): String {
        val frame = stack.firstOrNull { it.className.startsWith("app.resound.") } ?: stack.firstOrNull()
        val location = frame?.let { "${it.fileName ?: it.className.substringAfterLast('.')}:${it.lineNumber.takeIf { line -> line > 0 } ?: "?"}" } ?: "位置未知"
        return "程序内部出错（$type @ $location）"
    }
}

/** 每次推送独立，随协程切线程传播；仅收集类别和数量，不保存内容。 */
internal class PushTrace {
    var stage = "打包本地数据"
    /** 最后一次请求是哪一步，如 notion/create_page */
    var step = ""
    var exception: PushExceptionLocation? = null
    var responseProblem: PushResponseProblem? = null
    val skipped = linkedSetOf<String>()
    val notices = linkedSetOf<String>()
    private val deliveryNotices = linkedSetOf<String>()
    fun deliveryNotice(text: String) {
        notices += text
        deliveryNotices += text
    }
    fun withDeliveryNotices(text: String) = (listOf(text) + deliveryNotices).joinToString("；")
    fun success(text: String) = withDeliveryNotices(if (skipped.isEmpty()) text else "已推送；有 ${skipped.size} 条记录格式异常，已跳过")
    fun requireContent(count: Int) {
        if (count == 0 && skipped.isNotEmpty()) throw PushFailure("本地有 ${skipped.size} 条记录格式异常，无法生成推送内容")
    }
    companion object {
        val local = ThreadLocal<PushTrace?>()
        fun current() = local.get()
        suspend fun <T> run(block: suspend (PushTrace) -> T): T {
            val trace = PushTrace()
            return withContext(local.asContextElement(trace)) { block(trace) }
        }
    }
}

internal inline fun <T> localRecord(kind: String, id: Long, block: () -> T): T? = try { block() }
catch (e: kotlinx.coroutines.CancellationException) { throw e }
catch (e: Exception) {
    if (e !is org.json.JSONException && e !is IllegalArgumentException && e !is ClassCastException && e !is java.time.DateTimeException) throw e
    PushTrace.current()?.apply { skipped += "$kind:$id"; exception = PushExceptionLocation(e) }
    null
}

internal data class PushResponseProblem(val code: String, val endpoint: String, val bytes: Long, val atLeast: Boolean) {
    fun json() = JSONObject().put("code", code).put("endpoint", endpoint).put("bytes", bytes).put("atLeast", atLeast)
}

internal class PushResponseSource(private val endpoint: String, private val subject: String?) {
    fun tooLarge(bytes: Long, atLeast: Boolean) = failure(1, bytes, atLeast,
        subject?.let { "${it}太大，涛声没能读完" } ?: "推送服务响应过大")

    fun invalid(bytes: Long, error: JSONException) = failure(2, bytes, false,
        subject?.let { "${it}格式异常，涛声没能读懂" } ?: PushErrors.INVALID_RESPONSE, PushExceptionLocation(error))

    private fun failure(category: Int, bytes: Long, atLeast: Boolean, text: String, location: PushExceptionLocation? = null): PushFailure {
        val code = "P$category-%04X".format(endpoint.hashCode() and 0xFFFF)
        val problem = PushResponseProblem(code, endpoint, bytes, atLeast)
        PushTrace.current()?.responseProblem = problem
        return PushFailure("$text（错误码 $code）", location, responseProblem = problem)
    }
}

internal object PushDiagnostics {
    @Synchronized fun record(prefs: SharedPreferences, channel: PushChannel, topic: PushTopic?, result: Result<*>, trace: PushTrace) {
        // 不导出远端自定义原因（可能回显请求内容），仅导出固定错误及异常类型。
        val failure = result.exceptionOrNull()
        val responseProblem = (failure as? PushFailure)?.responseProblem
        val error = failure?.message.orEmpty()
        val fixed = (listOf(PushErrors.INVALID_URL, PushErrors.TIMEOUT, PushErrors.CONNECT_TIMEOUT, PushErrors.REPLY_TIMEOUT, PushErrors.NETWORK) +
            (300..599).map { PushErrors.status(it, channel.kind == PushKind.MarkdownFolder) })
            .firstOrNull { error == it || error.startsWith("$it；") }
        val safe = when {
            fixed != null -> fixed
            responseProblem != null -> error
            error == PushErrors.INVALID_RESPONSE -> error
            error == trace.exception?.internalMessage() -> error
            error.matches(Regex("本地有 [0-9]+ 条记录格式异常，无法生成推送内容")) -> error
            channel.kind == PushKind.Ima && error.startsWith(IMA_TOO_LARGE) -> IMA_TOO_LARGE
            result.isFailure -> "推送失败（详细原因请在本机推送日志查看）"
            else -> trace.success("已推送")
        }
        val entry = JSONObject().put("at", Instant.now().toString()).put("kind", channel.kind.name)
            .put("channelId", channel.id).put("topic", topic?.name ?: "Test").put("ok", result.isSuccess)
            .put("result", safe).put("stage", trace.stage).put("step", trace.step).put("exception", trace.exception?.type.orEmpty())
            .put("stack", JSONArray(trace.exception?.stack.orEmpty().map { frame ->
                JSONObject().put("class", frame.className).put("method", frame.methodName).put("line", frame.lineNumber)
            }))
            .put("skipped", trace.skipped.size).put("categories", JSONObject(trace.skipped.groupingBy { it.substringBefore(':') }.eachCount()))
            .put("notices", JSONArray(trace.notices.toList()))
        (responseProblem ?: trace.responseProblem)?.let { entry.put("responseProblem", it.json()) }
        val old = runCatching { JSONArray(prefs.getString("diagnostics", "[]")) }.onFailure {
            FailureNotes.record("push/PushDiagnostics.kt:68", it)
        }.getOrDefault(JSONArray())
        val ring = JSONArray().put(entry)
        repeat(minOf(29, old.length())) { old.optJSONObject(it)?.let(ring::put) }
        check(prefs.edit().putString("diagnostics", ring.toString()).commit())
    }
    fun dump(prefs: SharedPreferences): String = buildString {
        val logs = runCatching { JSONArray(prefs.getString("diagnostics", "[]")) }.onFailure {
            FailureNotes.record("push/PushDiagnostics.kt:74", it)
        }.getOrDefault(JSONArray())
        val channels = runCatching { JSONArray(prefs.getString("channels", "[]")) }.onFailure {
            FailureNotes.record("push/PushDiagnostics.kt:75", it)
        }.getOrDefault(JSONArray())
        appendLine("推送通道（仅配置类型，不含地址或凭据）")
        repeat(channels.length()) { i ->
            val row = channels.optJSONObject(i) ?: return@repeat
            val kind = PushKind.entries.find { it.name == row.optString("kind") } ?: return@repeat
            val format = PushFormat.entries.find { it.name == row.optString("format") }
            val s = runCatching { Subscriptions.read(row.getJSONObject("subscription")) }.onFailure {
                FailureNotes.record("push/PushDiagnostics.kt:81", it)
            }.getOrNull()
            val last = (0 until logs.length()).mapNotNull { logs.optJSONObject(it) }.firstOrNull { it.optLong("channelId") == row.optLong("id") }
            appendLine("录音通道ID=${row.optLong("id")} 开启=${row.optBoolean("enabled") && s?.audio != null && s.audio != AudioPush.Off} 模式=${s?.audio} ${prefs.getString(
                "audio-diagnostic-${row.optLong("id")}", "尚未统计")} ")
            appendLine("类型=${kind.name} 格式=$format 记录=${s?.records} 摘要=${s?.summaries} 提醒=${s?.reminders} 文本模式=${s?.lines} 范围天数=${s?.rangeDays ?: "不限"} 上次结果=${last?.optString("result") ?: "暂无诊断"}")
        }
        appendLine("最近 30 次推送日志")
        repeat(minOf(30, logs.length())) { logs.optJSONObject(it)?.let { appendLine(it.toString()) } }
    }
}
