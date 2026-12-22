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

    @Test fun uploadUsesOnlyCiphertextSuffix() = runBlocking {
        val file = dir.newFile()
        val data = ByteArray(80000) { it.toByte() }
        file.writeBytes(data)
        val transport = relay { req ->
            assertEquals("/relay/jobs/abc", req.url.encodedPath)
            assertEquals("80000", req.header("X-Link-Total"))
            assertEquals("1777", req.header("X-Link-Offset"))
            assertEquals(78223L, req.body!!.contentLength())
            val buffer = Buffer()
            req.body!!.writeTo(buffer)
            assertArrayEquals(data.copyOfRange(1777, data.size), buffer.readByteArray())
            "{}"
        }
        transport.upload(ticket, "abc", file, 1777) { _, _ -> }
    }
}
