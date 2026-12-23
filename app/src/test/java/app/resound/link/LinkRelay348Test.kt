package app.resound.link

import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.EOFException

class LinkRelay348Test {
    @get:Rule val dir = TemporaryFolder()
    private val ticket = LinkTicket(JSONObject().put("access", "member").put("ticket", "synthetic")
        .put("relay", "https://example.invalid/relay").put("public", "https://example.invalid/c"))

    private fun relay(handle: (Request) -> String) = LinkRelay(OkHttpClient.Builder().addInterceptor {
        Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(handle(it.request()).toResponseBody()).build()
    }.build())

    @Test fun heartbeatAndEvents() = runBlocking {
        val events = mutableListOf<String>()
        val transport = relay { req ->
            assertEquals("Bearer synthetic", req.header("Authorization"))
            assertEquals("/relay/stream", req.url.encodedPath)
            ": connected\n\nevent: paired\ndata: {\"name\":\"助手\"}\n\n:\n\n" +
                "event: job\ndata: {\"job\":\"abc\"}\n\nevent: cancel\ndata: {\"job\":\"abc\"}\n\n"
        }
        try {
            transport.stream(ticket, { events.add("connected") }) { type, fields ->
                events.add(type + fields.optString("name", fields.optString("job")))
            }
            fail("流结束必须触发重连")
        } catch (_: EOFException) { }
        assertEquals(listOf("connected", "paired助手", "jobabc", "cancelabc"), events)
    }

    /** 模拟转发服务收段；[drop] 返回 true 时当作线路卡住 */
    private class Receiver(val start: Long, val drop: (Int) -> Boolean = { false }) {
        val got = java.io.ByteArrayOutputStream()
        val sizes = mutableListOf<Long>()
        var calls = 0
        fun take(req: Request): String {
            val from = req.header("X-Link-Offset")!!.toLong()
            val buffer = Buffer().also { req.body!!.writeTo(it) }
            assertEquals(req.body!!.contentLength(), buffer.size)
            sizes += buffer.size
            val lost = drop(calls++)
            val next = start + got.size()
            if (from == next) got.write(buffer.readByteArray()) else assertTrue("不能跳段", from < next)
            if (lost) throw java.io.InterruptedIOException("timeout")
            return JSONObject().put("received", start + got.size()).toString()
        }
    }

    @Test fun uploadsInSegmentsFromOffset() = runBlocking {
        val file = dir.newFile()
        val data = ByteArray(900000) { (it * 31).toByte() }
        file.writeBytes(data)
        val receiver = Receiver(1777)
        val transport = relay { req ->
            assertEquals("/relay/jobs/abc", req.url.encodedPath)
            assertEquals("900000", req.header("X-Link-Total"))
            receiver.take(req)
        }
        val seen = mutableListOf<Long>()
        transport.upload(ticket, "abc", file, 1777) { at, _ -> seen += at }
        assertArrayEquals(data.copyOfRange(1777, data.size), receiver.got.toByteArray())
        assertEquals("第一段要小，慢线路也能很快见到数据", 65536L, receiver.sizes.first())
        assertTrue("线路快时加大", receiver.sizes[1] > 65536)
        assertEquals(1777L, seen.first()); assertEquals(900000L, seen.last())
    }

    /** 段已收下但回复丢了、或整段没到：都从对方实际收到的位置接着传 */
    @Test fun stalledSegmentIsRetriedWithoutGapsOrRepeats() = runBlocking {
        val file = dir.newFile()
        val data = ByteArray(300000) { (it * 17).toByte() }
        file.writeBytes(data)
        val receiver = Receiver(0) { it == 1 || it == 2 }
        relay(receiver::take).upload(ticket, "abc", file, 0) { _, _ -> }
        assertArrayEquals(data, receiver.got.toByteArray())
        assertTrue("重试时缩小", receiver.sizes[2] < receiver.sizes[1])
    }

    @Test fun givesUpWhenTheLineStaysDead() = runBlocking {
        val file = dir.newFile().apply { writeBytes(ByteArray(100000)) }
        var calls = 0
        val result = runCatching { relay { calls++; throw java.io.IOException() }.upload(ticket, "abc", file, 0) { _, _ -> } }
        assertTrue(result.exceptionOrNull() is java.io.IOException)
        assertEquals(4, calls)
    }
}
