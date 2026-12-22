package app.resound.link

import app.resound.net.defaultAndroidHttp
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

    private fun request(ticket: LinkTicket, path: String) = Request.Builder().url(ticket.relay + path)
        .header("Authorization", "Bearer " + ticket.token).header("Cache-Control", "no-store")

    private suspend fun <T> execute(request: Request, read: (Response) -> T): T = suspendCancellableCoroutine { cont ->
        val call = http.newCall(request)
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
        execute(request(ticket, "/stream").header("Accept", "text/event-stream").build()) { response ->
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

    suspend fun upload(ticket: LinkTicket, job: String, file: File, offset: Long, progress: (Long, Long) -> Unit) {
        val total = file.length()
        require(offset in 0 until total)
        val body = object : RequestBody() {
            override fun isOneShot() = true
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = total - offset
            override fun writeTo(sink: BufferedSink) {
                copyRange(file, offset, total, progress) { bytes, n -> sink.write(bytes, 0, n) }
            }
        }
        execute(request(ticket, "/jobs/$job").header("X-Link-Total", total.toString())
            .header("X-Link-Offset", offset.toString()).post(body).build()) { }
    }
}

internal fun copyRange(file: File, offset: Long, total: Long, progress: (Long, Long) -> Unit,
                       send: (ByteArray, Int) -> Unit) {
    RandomAccessFile(file, "r").use { input ->
        input.seek(offset)
        val buffer = ByteArray(32768)
        while (input.filePointer < total) {
            progress(input.filePointer, total)
            val count = input.read(buffer)
            if (count <= 0) throw IOException()
            send(buffer, count)
        }
    }
}
