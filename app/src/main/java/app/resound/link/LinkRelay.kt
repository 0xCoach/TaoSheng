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
import java.net.Inet6Address
import java.net.InetAddress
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

/** 传的过程中用户改了范围或结束了开放 */
internal class LinkChanged : IOException()

/** 告诉转发服务大概是哪一类原因，只有固定的几个词，不含地址、内容或报错原文 */
internal fun failureReason(e: Exception): String = when (e) {
    is RelayFailure -> "http${e.status}"
    is LinkChanged -> "changed"
    is LinkException -> if (e.error == LinkError.StorageFull) "storage" else "pack"
    is java.net.UnknownHostException -> "dns"
    is java.net.ConnectException, is java.net.NoRouteToHostException -> "connect"
    is javax.net.ssl.SSLException -> "tls"
    is java.io.InterruptedIOException -> "timeout"
    is IOException -> "reset"
    else -> "pack"
}

/** 开始发送后不自动重发：只在连接还没建成时换地址，带签名或会改状态的请求不会被送两次 */
private object SendOnce : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val body = request.body ?: return chain.proceed(request)
        return chain.proceed(request.newBuilder().method(request.method, object : RequestBody() {
            override fun isOneShot() = true
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
        }).build())
    }
}

/** IPv6 与 IPv4 交替排列：一种不通时，下一个就试另一种 */
internal fun interleaved(all: List<InetAddress>): List<InetAddress> {
    val (same, other) = all.partition { it is Inet6Address == (all.first() is Inet6Address) }
    return buildList {
        for (i in 0 until maxOf(same.size, other.size)) {
            same.getOrNull(i)?.let(::add)
            other.getOrNull(i)?.let(::add)
        }
    }
}

/** 连不上一个地址就试下一个。连接池独立，不会用到别处留下的坏连接 */
private fun OkHttpClient.sturdy(): OkHttpClient.Builder {
    val system = dns
    return newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(true)
        .addInterceptor(SendOnce).connectTimeout(4, TimeUnit.SECONDS)
        .connectionPool(ConnectionPool(1, 30, TimeUnit.SECONDS))
        .dns(object : Dns { override fun lookup(hostname: String) = interleaved(system.lookup(hostname)) })
}

/** 备用通路：每次失败后都换新连接，不与平时的连接共用 */
internal fun spareHttp(client: OkHttpClient): OkHttpClient.Builder = client.sturdy().protocols(listOf(Protocol.HTTP_1_1))

private class LinkPath(builder: OkHttpClient.Builder) {
    val stream: OkHttpClient = builder.readTimeout(60, TimeUnit.SECONDS).writeTimeout(30, TimeUnit.SECONDS).build()
    /** 小请求和一段正文都该几秒内完成，卡住就尽早换路 */
    val short: OkHttpClient = stream.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()
    fun drop() = stream.connectionPool.evictAll()
}

/**
 * 两条互不相干的通路：一条复用长连接，一条另建连接。
 * 有的网络只断新建的连接，有的网络切换后旧连接已经死了；哪条不通就换另一条，通了就一直用它。
 */
internal class LinkRelay(private val client: OkHttpClient = defaultAndroidHttp) {
    private fun connect() = listOf(LinkPath(client.sturdy().pingInterval(15, TimeUnit.SECONDS)), LinkPath(spareHttp(client)))
    @Volatile private var paths = connect()
    @Volatile private var controlPath = 0
    @Volatile private var streamPath = 0
    /** 正文先走另建的连接，不拖慢长连接上的控制消息 */
    @Volatile private var uploadPath = 1

    /** 网络变了：旧网络上的连接一律不再用 */
    fun renew() {
        val old = paths
        paths = connect()
        controlPath = 0
        streamPath = 0
        uploadPath = 1
        old.forEach { it.drop() }
    }

    private fun request(ticket: LinkTicket, path: String) = Request.Builder().url(ticket.relay + path)
        .header("Authorization", "Bearer " + ticket.token).header("Cache-Control", "no-store")

    private suspend fun <T> execute(request: Request, client: OkHttpClient, read: (Response) -> T): T = suspendCancellableCoroutine { cont ->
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

    /** 这些请求重复一次也是同样的结果，连不上就换一条通路再试 */
    private suspend fun <T> control(request: Request, read: (Response) -> T): T {
        val first = controlPath
        return try { execute(request, paths[first].short, read) }
        catch (e: RelayFailure) { throw e }
        catch (_: IOException) {
            execute(request, paths[1 - first].short, read).also { controlPath = 1 - first }
        }
    }

    private fun posting(ticket: LinkTicket, path: String, body: JSONObject) =
        request(ticket, path).post(body.toString().toRequestBody("application/json".toMediaType())).build()

    suspend fun post(ticket: LinkTicket, path: String, body: JSONObject = JSONObject()) =
        control(posting(ticket, path, body)) { }

    /** 登记重复会被拒绝：没收到回复时先查有没有登记上，再决定要不要重发 */
    suspend fun register(ticket: LinkTicket, id: String, pairHash: String) {
        val request = posting(ticket, "/links", JSONObject().put("id", id).put("pairHash", pairHash))
        try { execute(request, paths[controlPath].short) { } }
        catch (e: RelayFailure) { throw e }
        catch (_: IOException) {
            if (links(ticket).none { it.optString("id") == id }) execute(request, paths[controlPath].short) { }
        }
    }

    suspend fun remove(ticket: LinkTicket, link: String) = control(request(ticket, "/links/$link").delete().build()) { }

    suspend fun links(ticket: LinkTicket) = control(request(ticket, "/links").build()) {
        val rows = JSONObject(it.body!!.string()).getJSONArray("links")
        List(rows.length()) { index -> rows.getJSONObject(index) }
    }

    suspend fun stream(ticket: LinkTicket, connected: () -> Unit, event: (String, JSONObject) -> Unit) {
        val path = streamPath
        var opened = false
        try { execute(request(ticket, "/stream").header("Accept", "text/event-stream").build(), paths[path].stream) { response ->
            val source = response.body!!.source()
            opened = true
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
        } } catch (e: IOException) {
            if (!opened && e !is RelayFailure) streamPath = 1 - path
            throw e
        }
    }

    /**
     * 分段上传。官方入口前面的网络会先收齐整个请求再转交，一次传整包时线路稍慢就等过时限，下次又从头来。
     * 分成几秒能传完的小段，传到哪算哪；线路快时自动加大。一段没传成就换一条通路接着传。
     */
    suspend fun upload(ticket: LinkTicket, job: String, file: File, offset: Long, progress: (Long, Long) -> Unit) {
        val total = file.length()
        require(offset in 0 until total)
        var at = offset
        var size = SEGMENT_FIRST
        var failures = 0
        var path = uploadPath
        progress(at, total)
        while (at < total) {
            val end = minOf(total, at + size)
            val started = System.nanoTime()
            val next = try { segment(ticket, job, file, at, end, total, paths[path].short) }
            catch (e: RelayFailure) {
                // 最后一段其实已经收下、只是回复没回来：任务已结束，不算失败
                if (e.status == 401 && failures > 0 && end == total) { progress(total, total); return }
                // 上一次尝试还在对方那里收尾
                if (e.status != 429 || ++failures > 20) throw e
                delay(400)
                continue
            } catch (e: IOException) {
                if (++failures > 3) throw e
                path = 1 - path
                // 两条都刚试过，稍等再来一轮
                if (failures % 2 == 0) delay(500)
                size = maxOf(SEGMENT_MIN, (end - at) / 2)
                continue
            }
            failures = 0
            uploadPath = path
            val millis = ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(1)
            size = ((end - at) * SEGMENT_TARGET / millis).coerceIn(SEGMENT_MIN, minOf(SEGMENT_MAX, size * 2))
            at = next.coerceIn(at + 1, total)
            progress(at, total)
        }
    }

    /** 返回对方已经连续收到哪里 */
    private suspend fun segment(ticket: LinkTicket, job: String, file: File, from: Long, to: Long, total: Long, client: OkHttpClient): Long {
        val body = object : RequestBody() {
            override fun isOneShot() = true
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = to - from
            override fun writeTo(sink: BufferedSink) = copyRange(file, from, to) { bytes, n -> sink.write(bytes, 0, n) }
        }
        return execute(request(ticket, "/jobs/$job").header("X-Link-Total", total.toString())
            .header("X-Link-Offset", from.toString()).post(body).build(), client) {
            runCatching { JSONObject(it.body!!.string()).getLong("received") }.getOrDefault(to)
        }
    }

    private companion object {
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
