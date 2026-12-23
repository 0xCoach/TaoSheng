package app.resound.link

import app.resound.net.defaultAndroidHttp
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

internal class LinkTicket(json: JSONObject) {
    val access = when (json.getString("access")) {
        "member" -> LinkAccess.Member
        "expired" -> LinkAccess.Expired
        "none" -> LinkAccess.NonMember
        else -> LinkAccess.Unknown
    }
    val token = json.optString("ticket")
    val expires = minOf(json.optLong("expiresAt"), json.optLong("memberUntil", Long.MAX_VALUE))
    val max = json.optInt("maxLinks", AgentLinkState().maxLinks)
    val relay = json.optString("relay").trimEnd('/')
    val public = json.optString("public").trimEnd('/')
    init {
        if (access == LinkAccess.Member) {
            require(token.isNotBlank() && token != "null")
            for (url in listOf(relay, public)) {
                val parsed = url.toHttpUrl()
                require(parsed.isHttps && parsed.username.isEmpty() && parsed.password.isEmpty() &&
                    parsed.query == null && parsed.fragment == null && parsed.toString() == url)
            }
        }
    }
}

internal class RelayFailure(val status: Int) : IOException()

internal class LinkRelay(client: OkHttpClient = defaultAndroidHttp) {
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).readTimeout(60, TimeUnit.SECONDS).writeTimeout(30, TimeUnit.SECONDS).build()

    /** 控制类请求很小，卡住就尽早放弃，别拖住后面的 */
    private val control = http.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()
    /**
     * 正文走单独的 HTTP/1.1 连接：超时或取消会把这条连接一起关掉，重试一定换新的。
     * 共用 HTTP/2 连接时，线路卡住后每次重试都还在同一条坏连接上。
     */
    private val uploads = http.newBuilder().protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(1, 30, TimeUnit.SECONDS)).callTimeout(SEGMENT_TIMEOUT, TimeUnit.MILLISECONDS).build()

    private fun request(ticket: LinkTicket, path: String) = Request.Builder().url(ticket.relay + path)
        .header("Authorization", "Bearer " + ticket.token).header("Cache-Control", "no-store")

    private suspend fun <T> execute(request: Request, client: OkHttpClient = control, read: (Response) -> T): T = suspendCancellableCoroutine { cont ->
        val call = client.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resumeWith(Result.failure(e))
            override fun onResponse(call: Call, response: Response) {
                cont.resumeWith(runCatching {
                    response.use {
                        if (!it.isSuccessful) throw RelayFailure(it.code)
                        read(it)
                    }
                })
            }
        })
    }

    suspend fun post(ticket: LinkTicket, path: String, body: JSONObject = JSONObject()) {
        val payload = body.toString().toRequestBody("application/json".toMediaType())
        execute(request(ticket, path).post(payload).build()) { }
    }

    suspend fun remove(ticket: LinkTicket, link: String) {
        execute(request(ticket, "/links/$link").delete().build()) { }
    }

    suspend fun links(ticket: LinkTicket) = execute(request(ticket, "/links").build()) {
        val rows = JSONObject(it.body!!.string()).getJSONArray("links")
        List(rows.length()) { index -> rows.getJSONObject(index) }
    }

    suspend fun stream(ticket: LinkTicket, connected: () -> Unit, event: (String, JSONObject) -> Unit) {
        execute(request(ticket, "/stream").header("Accept", "text/event-stream").build(), http) { response ->
            val source = response.body!!.source()
            connected()
            var type = ""
            val data = StringBuilder()
            while (true) {
                val line = source.readUtf8LineStrict(16384)
                when {
                    line.startsWith("event:") -> type = line.substringAfter(':').trim()
                    line.startsWith("data:") -> {
                        data.appendLine(line.substringAfter(':').trimStart())
                        if (data.length > 16384) throw IOException()
                    }
                    line.isEmpty() -> {
                        if (data.isNotEmpty()) event(type, JSONObject(data.toString()))
                        type = ""
                        data.clear()
                    }
                }
            }
        }
    }

    /**
     * 分段上传。官方入口前面的网络会先收齐整个请求再转交，一次传整包时线路稍慢就等过时限，下次又从头来。
     * 分成几秒能传完的小段，传到哪算哪；线路快时自动加大。
     */
    suspend fun upload(ticket: LinkTicket, job: String, file: File, offset: Long, progress: (Long, Long) -> Unit) {
        val total = file.length()
        require(offset in 0 until total)
        var at = offset
        var size = SEGMENT_FIRST
        var failures = 0
        progress(at, total)
        while (at < total) {
            val end = minOf(total, at + size)
            val started = System.nanoTime()
            val next = try { segment(ticket, job, file, at, end, total) }
            catch (e: RelayFailure) {
                // 最后一段其实已经收下、只是回复没回来：任务已结束，不算失败
                if (e.status == 401 && failures > 0 && end == total) { progress(total, total); return }
                // 上一次尝试还在对方那里收尾
                if (e.status != 429 || ++failures > 20) throw e
                delay(400)
                continue
            } catch (e: IOException) {
                if (++failures > 3) throw e
                size = maxOf(SEGMENT_MIN, (end - at) / 2)
                continue
            }
            failures = 0
            val millis = ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(1)
            size = ((end - at) * SEGMENT_TARGET / millis).coerceIn(SEGMENT_MIN, minOf(SEGMENT_MAX, size * 2))
            at = next.coerceIn(at + 1, total)
            progress(at, total)
        }
    }

    /** 返回对方已经连续收到哪里 */
    private suspend fun segment(ticket: LinkTicket, job: String, file: File, from: Long, to: Long, total: Long): Long {
        val body = object : RequestBody() {
            override fun isOneShot() = true
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = to - from
            override fun writeTo(sink: BufferedSink) = copyRange(file, from, to) { bytes, n -> sink.write(bytes, 0, n) }
        }
        return execute(request(ticket, "/jobs/$job").header("X-Link-Total", total.toString())
            .header("X-Link-Offset", from.toString()).post(body).build(), uploads) {
            runCatching { JSONObject(it.body!!.string()).getLong("received") }.getOrDefault(to)
        }
    }

    private companion object {
        const val SEGMENT_TIMEOUT = 8000L
        const val SEGMENT_TARGET = 1500L
        const val SEGMENT_MIN = 16 * 1024L
        const val SEGMENT_FIRST = 64 * 1024L
        const val SEGMENT_MAX = 1024 * 1024L
    }
}

internal fun copyRange(file: File, from: Long, to: Long, send: (ByteArray, Int) -> Unit) {
    RandomAccessFile(file, "r").use { input ->
        input.seek(from)
        val buffer = ByteArray(32768)
        var left = to - from
        while (left > 0) {
            val count = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (count <= 0) throw IOException()
            send(buffer, count)
            left -= count
        }
    }
}
