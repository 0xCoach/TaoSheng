@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package app.resound.net

import app.resound.digest.LlmPreset
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** 卡 226：超时时区分"一个字都没输出"（silent）和"在输出但太慢"。 */
class SilentTimeout226Test {
    private fun TestScope.mock(handler: MockRequestHandler) = MockEngine(MockEngineConfig().apply {
        dispatcher = StandardTestDispatcher(testScheduler)
        addHandler(handler)
    })
    private val preset = LlmPreset("synthetic", "合成", "https://synthetic.invalid/v1", "model")
    private fun core(client: HttpClient) = NetLlmClient(client, listOf(preset.baseUrl), 200_000, null) { "网络失败" }
    private suspend fun chat(core: NetLlmClient) = core.chat(preset, "", emptyList(), "合成提示", "合成原话", false, null)
    private fun event(delta: String) = "data: {\"choices\":[{\"index\":0,\"delta\":$delta,\"finish_reason\":null}]}\n\n"
    private val sseHeaders = headersOf(HttpHeaders.ContentType, "text/event-stream; charset=utf-8")
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
    private suspend fun TestScope.timeout(client: HttpClient): NetLlmException =
        try { chat(core(client)); fail(); throw AssertionError() } catch (e: NetLlmException) { e }

    @Test fun noBytesAfterHeadersIsSilent() = runTest {
        val client = HttpClient(mock { respond(ByteChannel(autoFlush = true), headers = sseHeaders) })
        try {
            val e = timeout(client)
            assertEquals(NetLlmError.TooSlow, e.type); assertTrue(e.silent); assertEquals(90_000L, currentTime)
        } finally { client.close() }
    }

    @Test fun heartbeatsWithoutOutputUntilTotalDeadlineAreSilent() = runTest {
        val channel = ByteChannel(autoFlush = true)
        val client = HttpClient(mock { respond(channel, headers = sseHeaders) })
        val pings = launch { while (true) { channel.writeStringUtf8(": ping\n\n"); delay(60_000) } }
        try {
            val e = timeout(client)
            assertEquals(NetLlmError.TooSlow, e.type); assertTrue(e.silent); assertEquals(600_000L, currentTime)
        } finally { pings.cancel(); client.close() }
    }

    @Test fun reasoningThenStallIsNotSilent() = runTest {
        val channel = ByteChannel(autoFlush = true)
        val client = HttpClient(mock { respond(channel, headers = sseHeaders) })
        val writer = launch { channel.writeStringUtf8(event("""{"reasoning_content":"想"}""")) }
        try {
            val e = timeout(client)
            assertEquals(NetLlmError.TooSlow, e.type); assertFalse(e.silent)
        } finally { writer.cancel(); client.close() }
    }

    @Test fun contentThenStallIsNotSilent() = runTest {
        val channel = ByteChannel(autoFlush = true)
        val client = HttpClient(mock { respond(channel, headers = sseHeaders) })
        val writer = launch { channel.writeStringUtf8(event("""{"content":"{\"a\""}""")) }
        try {
            val e = timeout(client)
            assertEquals(NetLlmError.TooSlow, e.type); assertFalse(e.silent)
        } finally { writer.cancel(); client.close() }
    }

    @Test fun mislabeledStreamCompletesOnEitherEndMarkerWhileConnectionStaysOpen() = runTest {
        for (finish in listOf(
            event("""{"content":"{}"}""").replace("\"finish_reason\":null", "\"finish_reason\":\"stop\""),
            event("""{"content":"{}"}""") + "data: [DONE]\n\n",
        )) {
            val channel = ByteChannel(autoFlush = true)
            val client = HttpClient(mock { respond(channel, headers = jsonHeaders) })
            val writer = launch {
                channel.writeStringUtf8(" \r\n")
                for (part in listOf("d", "a", "t", "a", ":")) {
                    channel.writeStringUtf8(part)
                    delay(1)
                }
                channel.writeStringUtf8(finish.removePrefix("data:"))
            }
            try {
                val before = currentTime
                assertEquals("{}", chat(core(client)).content)
                assertTrue(currentTime - before < 90_000L)
            } finally { writer.cancel(); client.close() }
        }
    }

    @Test fun reasoningOnMislabeledStreamCountsBeforeTheIdleDeadline() = runTest {
        val channel = ByteChannel(autoFlush = true)
        val client = HttpClient(mock { respond(channel, headers = jsonHeaders) })
        val writer = launch { channel.writeStringUtf8(event("""{"reasoning_content":"abc"}""")) }
        var progress = 0 to 0
        try {
            val e = withContext(LlmReceiveProgress { r, c -> progress = r to c }) { timeout(client) }
            assertEquals(NetLlmError.TooSlow, e.type)
            assertFalse(e.silent)
            assertEquals(3 to 0, progress)
            assertEquals(90_000L, currentTime)
        } finally { writer.cancel(); client.close() }
    }
}
