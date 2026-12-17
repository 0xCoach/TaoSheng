package app.resound.push

import android.content.SharedPreferences
import app.resound.backup.NutstoreRequests

import app.resound.review.DailyReview

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal class PushFailure(
    message: String,
    val location: PushExceptionLocation? = null,
    val retryAt: Long? = null,
    val responseProblem: PushResponseProblem? = null,
    val reach: PushReach? = null,
) : IOException(message)

/** 没拿到回复时，请求走到了哪一步；对方明确答复过的失败不带这个值。 */
internal enum class PushReach {
    /** 没连上，内容一定没有送到 */
    Unreached,
    /** 连上了但没等到完整回复，内容可能已经送到 */
    Uncertain,
}

/** [connectMillis] 管到能发请求为止（域名、连接、代理、证书）；[replyMillis] 管连上以后的上传和等待回复。 */
internal data class PushLimits(val connectMillis: Long, val replyMillis: Long) {
    companion object {
        fun of(kind: PushKind?) = PushLimits(10_000, when (kind) {
            // 只发一条短消息。等太短会把已经送到的当成失败，重试后收到两条。
            PushKind.PushPlus, PushKind.WeCom, PushKind.ServerChan, PushKind.Feishu, PushKind.DingTalk -> 30_000
            // 要传长文档或文件，或者由对方的程序处理完才回复。
            else -> 60_000
        })
    }
}
internal data class PushMessage(val title: String, val body: String, val topic: PushTopic?, val deepLink: String?, val at: Long,
    val review: DailyReview? = null, val memory: JSONObject? = null,
    val memoryDate: String? = null, val memoryWithLines: Boolean = false,
    /** 每日足迹的结构化数据（Webhook / JSON 才会带出去） */
    val footprint: JSONObject? = null,
    /** 每日屏幕时间的结构化数据（Webhook / JSON 才会带出去） */
    val screenTime: JSONObject? = null) {
    fun rendered(format: PushFormat): String = review?.pushBody(format) ?: PushTransport.renderedBody(body, format)
    // 内部重试快照与对外协议分开；旧日文档可从快照取回日期，投递时按当前订阅重新生成。
    fun json() = JSONObject().put("title", title).put("body", body).put("topic", topic?.name ?: JSONObject.NULL)
        .put("deepLink", deepLink ?: JSONObject.NULL).put("at", at).apply {
            review?.let { put("review", it.pushJson()) }; memory?.let { put("memory", it) }
            memoryDate?.let { put("memoryDate", it).put("memoryWithLines", memoryWithLines) }
            footprint?.let { put("footprint", it) }
            screenTime?.let { put("screenTime", it) }
        }
    fun envelope(format: PushFormat): JSONObject = memory?.let { JSONObject(it.toString()) } ?: json().put("body", rendered(format))
        .put("type", when (topic) {
            PushTopic.DailyReview -> "daily_review"; PushTopic.TodoReminder -> "todo_reminder"
            PushTopic.NewEvent -> "new_event"; PushTopic.SkillCard -> "skill_card"
            PushTopic.DailyMemory -> "daily_memory"; PushTopic.Footprint -> "footprint"
            PushTopic.ScreenTime -> "screen_time"; PushTopic.WeeklyReview -> "weekly_review"; null -> "test"
        }).put("version", 1).put("app", "resound")
    companion object {
        fun from(json: JSONObject) = PushMessage(json.getString("title"), json.getString("body"),
            PushTopic.entries.find { it.name == json.optString("topic") },
            if (json.isNull("deepLink")) null else json.getString("deepLink"), json.getLong("at"),
            json.optJSONObject("review")?.let(::reviewFromPushJson), json.optJSONObject("memory"),
            if (json.isNull("memoryDate")) null else json.getString("memoryDate"), json.optBoolean("memoryWithLines", false),
            json.optJSONObject("footprint"), json.optJSONObject("screenTime"))
    }
}

/** 不跟随跳转，不保留原始异常及响应。所有多步骤请求也走同一安全 HTTP 层。 */
internal interface SubscriptionDelivery {
    suspend fun send(kind: PushKind, format: PushFormat, values: Map<String, String>, message: PushMessage): Result<Unit>
    suspend fun send(channel: PushChannel, values: Map<String, String>, message: PushMessage): Result<Unit> =
        send(channel.kind, channel.format, values, message)
    fun syncFolder(values: Map<String, String>, state: PushSyncState, files: Map<String, String>, category: Boolean,
                   now: Long, limit: Int = 20, deleteWithin: Set<String>? = null): SyncBatch
    fun deleteNotionDay(values: Map<String, String>, date: String)
}

internal class PushTransport(private val client: OkHttpClient = OkHttpClient(), private val smtp: SmtpSender = SmtpSender(),
    private val now: () -> Long = System::currentTimeMillis,
    /** 只留在本机的小记录：ima 笔记本编号、ima 和 Notion 没写完的进度。 */
    localPrefs: SharedPreferences? = null,
    private val localFolder: (Map<String, String>) -> LocalFolderStorage = { throw PushFailure("文件夹不可用，请重新选择") },
    nutstore: (HttpUrl, String) -> NutstoreRequests.Account? = { _, _ -> null },
    limits: (PushKind?) -> PushLimits = PushLimits::of) : SubscriptionDelivery {
    private val http = PushHttp(client, nutstore = nutstore, limits = limits)
    private val notion = NotionPush(http, localPrefs)
    private val ima = ImaPush(http, localPrefs)
    fun forgetImaNotebook(channelId: Long) = ima.forgetNotebook(channelId)
    /** 通道删除后清掉没写完的进度。 */
    fun forgetProgress(channelId: Long) { ima.forgetPending(channelId); notion.forgetPending(channelId) }
    private val folder = MarkdownFolderPush(http)
    override fun syncFolder(values: Map<String, String>, state: PushSyncState, files: Map<String, String>, category: Boolean,
                            now: Long, limit: Int, deleteWithin: Set<String>?): SyncBatch {
        return classified(values) {
            val local = values["treeUri"] != null
            PushFields.validate(if (local) PushKind.LocalFolder else PushKind.MarkdownFolder, values)
            val remote = if (local) localFolder(values) else linkedS3(values, client)?.let { S3FolderRemote(it, values.getValue("folder")) } ?: FolderRemote(values, http)
            FolderSync(remote, state).run(files, category, now, limit, deleteWithin)
        }
    }
    internal fun checkLocalFolder(values: Map<String, String>) { classified(values) { localFolder(values).probe() } }
    override fun deleteNotionDay(values: Map<String, String>, date: String) {
        classified(values) {
            notion.send(values, PushFormat.Markdown, PushMessage("", "", PushTopic.DailyMemory, null, now(),
                memory = JSONObject().put("date", date).put("markdown", "")), archiveOnly = true)
        }
    }
    private fun <T> classified(values: Map<String, String>, block: () -> T): T = try { block() }
    catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (e: Exception) { throw PushErrors.failure(e, values) }

    internal fun request(kind: PushKind, format: PushFormat, values: Map<String, String>, message: PushMessage): Request {
        PushFields.validate(kind, values)
        val builder = Request.Builder()
        val markdown = format != PushFormat.Text
        val textFormat = if (markdown) PushFormat.Markdown else PushFormat.Text
        fun layout(content: String, actualFormat: PushFormat = textFormat) = PushBodyLayout.convert(kind, actualFormat, content)
        val body: RequestBody = when (kind) {
            PushKind.PushPlus -> {
                builder.url("https://www.pushplus.plus/send")
                JSONObject().put("token", values.getValue("token")).put("title", message.title)
                    .put("content", layout(if (format == PushFormat.Json) message.envelope(format).toString() else message.rendered(format), format))
                    .put("template", when (format) { PushFormat.Text -> "txt"; PushFormat.Markdown -> "markdown"; PushFormat.Json -> "json" })
                    .apply { values["topic"]?.takeIf(String::isNotBlank)?.let { put("topic", it) } }.body()
            }
            PushKind.WeCom -> {
                builder.url(values.getValue("webhook"))
                val type = if (markdown) "markdown" else "text"
                JSONObject().put("msgtype", type).put(type, JSONObject().put("content", layout("${message.title}\n${message.rendered(textFormat)}"))).body()
            }
            PushKind.ServerChan -> {
                builder.url("https://sctapi.ftqq.com/${values.getValue("sendKey")}.send")
                FormBody.Builder().add("title", message.title).add("desp", layout(message.rendered(textFormat))).build()
            }
            PushKind.Webhook -> {
                builder.url(values.getValue("url"))
                values["authorization"]?.takeIf(String::isNotBlank)?.let { builder.header("Authorization", it) }
                PushFields.headers(values["headers"].orEmpty()).forEach { (key, value) -> builder.header(key, value) }
                val envelope = message.envelope(PushFormat.Json)
                val content = layout(when (format) {
                    PushFormat.Json -> envelope.toString()
                    PushFormat.Markdown -> message.memory?.getString("markdown")
                        ?: "# ${message.title}\n\n${message.rendered(PushFormat.Markdown)}"
                    PushFormat.Text -> renderedBody(message.memory?.getString("markdown")
                        ?: "${message.title}\n${message.rendered(PushFormat.Text)}", PushFormat.Text)
                }, format)
                val date = message.review?.date?.toString() ?: message.memoryDate
                    ?: message.screenTime?.optString("date")?.takeIf(String::isNotBlank)
                    ?: message.memory?.optString("date")?.takeIf(String::isNotBlank)
                    ?: Instant.ofEpochMilli(now()).atZone(ZoneId.systemDefault()).toLocalDate().toString()
                builder.header("X-Resound-Type", envelope.getString("type"))
                    .header("X-Resound-Date", date)
                    .header("X-Resound-Title", URLEncoder.encode(message.title, "UTF-8"))
                values["signSecret"]?.takeIf(String::isNotBlank)?.let {
                    val timestamp = (now() / 1000).toString()
                    builder.header("X-Resound-Timestamp", timestamp).header("X-Resound-Signature", "sha256=" + hmac(it, "$timestamp.$content").joinToString(
                        "") { b -> "%02x".format(b.toInt() and 255) })
                }
                content.toRequestBody(when (format) {
                    PushFormat.Json -> "application/json; charset=utf-8"
                    PushFormat.Markdown -> "text/markdown; charset=utf-8"
                    PushFormat.Text -> "text/plain; charset=utf-8"
                }.toMediaType())
            }
            PushKind.Feishu -> {
                builder.url(values.getValue("webhook"))
                val json = if (!markdown) JSONObject().put("msg_type", "text").put("content", JSONObject().put("text", layout("${message.title}\n${message.rendered(format)}")))
                else JSONObject().put("msg_type", "interactive").put("card", JSONObject()
                    .put("header", JSONObject().put("title", JSONObject().put("tag", "plain_text").put("content", message.title)))
                    .put("elements", JSONArray().put(JSONObject().put("tag", "markdown").put("content", layout(message.rendered(PushFormat.Markdown))))))
                values["signSecret"]?.takeIf(String::isNotBlank)?.let { secret ->
                    val timestamp = now() / 1000
                    json.put("timestamp", timestamp.toString()).put("sign", feishuSign(timestamp, secret))
                }
                json.body()
            }
            PushKind.DingTalk -> {
                val url = values.getValue("webhook").toHttpUrl().newBuilder()
                values["signSecret"]?.takeIf(String::isNotBlank)?.let { secret ->
                    val timestamp = now()
                    url.setQueryParameter("timestamp", timestamp.toString()).setQueryParameter("sign", dingTalkSign(timestamp, secret))
                }
                builder.url(url.build())
                if (markdown) JSONObject().put("msgtype", "markdown").put("markdown", JSONObject().put("title", message.title).put("text", layout("## ${message
                    .title}\n\n${message.rendered(PushFormat.Markdown)}"))).body()
                else JSONObject().put("msgtype", "text").put("text", JSONObject().put("content", layout("${message.title}\n${message.rendered(format)}"))).body()
            }
            PushKind.Telegram -> {
                val base = PushFields.default(values, "baseUrl", "https://api.telegram.org").trimEnd('/')
                if (message.memory != null) {
                    builder.url("$base/bot${values.getValue("token")}/sendDocument")
                    MultipartBody.Builder().setType(MultipartBody.FORM).addFormDataPart("chat_id", values.getValue("chatId"))
                        .addFormDataPart("caption", truncate(message.body, 1000))
                        .addFormDataPart("document", message.memory.optString("fileName").ifBlank { "记忆-${message.memory.getString("date")}.md" }, message.memory.getString("markdown").toRequestBody(
                            "text/markdown; charset=utf-8".toMediaType())).build()
                } else {
                    builder.url("$base/bot${values.getValue("token")}/sendMessage")
                    // 先限制可见字符，再转义，保证不会截断 HTML 实体或标签。
                    val title = truncate(message.title, 1000)
                    val text = truncate(layout(message.rendered(textFormat)), 4000 - title.length - 1)
                    JSONObject().put("chat_id", values.getValue("chatId"))
                        .put("text", if (markdown) "<b>${html(title)}</b>\n${html(text)}" else "$title\n$text")
                        .apply { if (markdown) put("parse_mode", "HTML") }.body()
                }
            }
            PushKind.Email, PushKind.Notion, PushKind.Ima, PushKind.MarkdownFolder, PushKind.LocalFolder -> throw PushFailure("该通道需要多步发送")
        }
        return builder.post(body).build()
    }
    override suspend fun send(channel: PushChannel, values: Map<String, String>, message: PushMessage): Result<Unit> =
        send(channel.kind, channel.format, values, message, channel.id)

    override suspend fun send(kind: PushKind, format: PushFormat, values: Map<String, String>, message: PushMessage): Result<Unit> =
        send(kind, format, values, message, null)

    private suspend fun send(kind: PushKind, format: PushFormat, values: Map<String, String>, message: PushMessage, channelId: Long?): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            PushFields.validate(kind, values)
            when (kind) {
                PushKind.Email -> { PushTrace.current()?.stage = "发送"; smtp.send(values, format, message) }
                PushKind.Notion -> notion.send(values, format, message, channelId = channelId)
                PushKind.Ima -> ima.send(values, format, message, channelId)
                PushKind.LocalFolder -> localFolder(values).send(format, message)
                PushKind.MarkdownFolder -> linkedS3(values, client)?.let { S3FolderRemote(it, values.getValue("folder")).send(format, message) } ?: folder.send(values, format, message)
                else -> {
                    val response = http.context(kind, values).execute(request(kind, format, values, message), readBody = kind != PushKind.Webhook)
                    if (kind != PushKind.Webhook) {
                        val json = response.json()
                        if (kind == PushKind.Telegram) {
                            if (json.opt("ok") != true) throw PushFailure(PushErrors.refused(kind, json, values))
                        } else {
                            val field = if (kind in setOf(PushKind.WeCom, PushKind.DingTalk)) "errcode" else "code"
                            val expected = if (kind == PushKind.PushPlus) 200.0 else 0.0
                            if (json.opt(field) !is Number || json.getDouble(field) != expected) throw PushFailure(PushErrors.refused(kind, json, values))
                        }
                    }
                }
            }
            Result.success(Unit)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { Result.failure(PushErrors.failure(e, values)) }
    }
    companion object {
        internal fun feishuSign(timestamp: Long, secret: String) = Base64.getEncoder().encodeToString(hmac("$timestamp\n$secret", ""))
        internal fun dingTalkSign(timestamp: Long, secret: String) = Base64.getEncoder().encodeToString(hmac(secret, "$timestamp\n$secret"))
        internal fun renderedBody(body: String, format: PushFormat) = PushBodyRules.renderedBody(body, format)
    }
}
internal fun hmac(secret: String, text: String): ByteArray = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256")); doFinal(text.toByteArray(Charsets.UTF_8))
}
internal fun String.jsonBody() = toRequestBody("application/json; charset=utf-8".toMediaType())
internal fun JSONObject.body() = toString().jsonBody()
internal fun html(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
internal fun truncate(text: String, limit: Int): String {
    if (text.length <= limit) return text
    val suffix = "\n（已截断）"
    var end = (limit - suffix.length).coerceAtLeast(0)
    if (end > 0 && text[end - 1].isHighSurrogate()) end--
    return text.take(end) + suffix
}
internal class PushResponse(val code: Int, val text: String, val etag: String?, private val bytes: Long, private val source: PushResponseSource) {
    fun json(): JSONObject = json { it }

    fun <T> json(block: (JSONObject) -> T): T {
        val trace = PushTrace.current()
        val previous = trace?.stage
        trace?.stage = "解析回复"
        return try { block(JSONObject(text)).also { if (previous != null) trace.stage = previous } }
        catch (e: JSONException) { throw source.invalid(bytes, e) }
    }
}
internal class PushHttp(client: OkHttpClient, private val kind: PushKind? = null,
    private val values: Map<String, String> = emptyMap(),
    private val nutstore: (HttpUrl, String) -> NutstoreRequests.Account? = { _, _ -> null },
    private val combineFolder: Boolean = false,
    private val limits: (PushKind?) -> PushLimits = PushLimits::of) {
    fun context(kind: PushKind, values: Map<String, String>, combineFolder: Boolean = false) =
        PushHttp(client, kind, values, nutstore, combineFolder, limits)
    private val limit = limits(kind)
    private var folderStarted = false
    private val budget by lazy {
        if (kind == PushKind.MarkdownFolder) nutstore(
            PushFields.default(values, "url", "https://${NutstoreRequests.HOST}/dav/").toHttpUrl(), values.getValue("account"),
        ) else null
    }
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(limit.connectMillis + limit.replyMillis, TimeUnit.MILLISECONDS).connectTimeout(limit.connectMillis, TimeUnit.MILLISECONDS)
        .readTimeout(limit.replyMillis, TimeUnit.MILLISECONDS).writeTimeout(limit.replyMillis, TimeUnit.MILLISECONDS)
        .apply { if (MarkConnected !in networkInterceptors()) addNetworkInterceptor(MarkConnected) }.build()
    fun execute(request: Request, allowed: Set<Int> = emptySet(), readBody: Boolean = true, api: PushDocumentApi? = null): PushResponse {
        val dial = Dial()
        return try {
            PushTrace.current()?.apply { stage = "发送"; step = "${kind?.name?.lowercase() ?: "http"}/${api?.step ?: request.method.lowercase()}" }
            executeRaw(request, allowed, readBody, api, dial)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            val reach = if (e is PushFailure) e.reach else if (dial.connected) PushReach.Uncertain else PushReach.Unreached
            throw PushErrors.failure(if (dial.expired) java.net.SocketTimeoutException() else e, values, request.url.toString(), reach)
        }
    }

    /** 一次请求的连接阶段。OkHttp 的连接超时不含域名解析和证书握手，所以另外计时。 */
    private class Dial {
        private val state = java.util.concurrent.atomic.AtomicInteger(0)
        val connected get() = state.get() == 1
        val expired get() = state.get() == 2
        fun connect() { state.compareAndSet(0, 1) }
        fun expire() = state.compareAndSet(0, 2)
    }
    /** 网络拦截器在连接（含代理和证书）就绪之后、发出请求之前执行。 */
    private object MarkConnected : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            chain.request().tag(Dial::class.java)?.connect()
            return chain.proceed(chain.request())
        }
    }
    private companion object {
        val dialTimer: java.util.concurrent.ScheduledExecutorService = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "push-dial-timeout").apply { isDaemon = true }
        }
    }

    private fun executeRaw(request: Request, allowed: Set<Int>, readBody: Boolean, api: PushDocumentApi?, dial: Dial): PushResponse {
        val budget = budget
        budget?.request(firstFolderRequest = combineFolder && !folderStarted)
        folderStarted = true
        val step = api?.step ?: if (kind == PushKind.MarkdownFolder) request.method.lowercase() else "send"
        val source = PushResponseSource("${kind?.name?.lowercase() ?: "http"}/$step", api?.subject)
        // 通用响应仍在达到 64 KiB 时拒绝。文档接口最多可读满 2 MiB。
        val maxBytes = if (api == null) 64 * 1024 - 1 else 2 * 1024 * 1024
        val call = client.newCall(request.newBuilder().tag(Dial::class.java, dial).build())
        val watch = dialTimer.schedule({ if (dial.expire()) call.cancel() }, limit.connectMillis, TimeUnit.MILLISECONDS)
        return try { call.execute() } finally { watch.cancel(false) }.use { response ->
            if (budget != null && (response.code == 429 || response.code == 503)) throw budget.rejected()
            fun read(includeBody: Boolean) = readResponse(response, includeBody, maxBytes, source)
            if (!response.isSuccessful && response.code !in allowed) {
                val conclusion = PushErrors.status(response.code, kind == PushKind.MarkdownFolder)
                val reason = if (kind == null || kind == PushKind.Webhook || kind == PushKind.MarkdownFolder) null else try {
                    // HTTP 状态是主错误。服务原因仅从完整且未超限的 JSON 提取。
                    PushErrors.refused(kind, read(true).json(), values)
                } catch (e: PushFailure) { e.message.takeIf { api != null } }
                catch (_: IOException) { null }
                throw PushFailure(conclusion + (reason?.let { "；$it" } ?: ""))
            }
            read(readBody)
        }
    }

    private fun readResponse(response: Response, includeBody: Boolean, maxBytes: Int, source: PushResponseSource): PushResponse {
        val etag = response.header("ETag")
        val body = response.body?.takeIf { includeBody } ?: return PushResponse(response.code, "", etag, 0, source)
        val length = body.contentLength()
        if (length > maxBytes) throw source.tooLarge(length, atLeast = false)
        val output = ByteArrayOutputStream()
        val input = body.byteStream()
        val buffer = ByteArray(4096)
        while (true) {
            val n = input.read(buffer, 0, minOf(buffer.size, maxBytes + 1 - output.size()))
            if (n < 0) return PushResponse(response.code, output.toString("UTF-8"), etag, output.size().toLong(), source)
            val received = output.size() + n
            if (received > maxBytes) throw source.tooLarge(received.toLong(), atLeast = true)
            output.write(buffer, 0, n)
        }
    }
}
