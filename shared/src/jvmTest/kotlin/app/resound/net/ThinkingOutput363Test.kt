@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package app.resound.net

import app.resound.digest.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.request.HttpResponseData
import io.ktor.http.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** 卡 363：服务自己思考、把输出上限用完时，放宽一次；放宽不能带来新的失败。 */
class ThinkingOutput363Test {
    private val preset = LlmPreset("synthetic", "合成", "https://synthetic.invalid/v1", "model")
    private val roomy = mutableSetOf<String>()
    private val support = object : JsonStreamSupport {
        override fun nonStreaming(preset: LlmPreset) = false
        override fun rememberNonStreaming(preset: LlmPreset) {}
        override fun roomyOutput(preset: LlmPreset) = llmModelKey(preset) in roomy
        override fun rememberRoomyOutput(preset: LlmPreset, roomy: Boolean) {
            llmModelKey(preset).let { if (roomy) this@ThinkingOutput363Test.roomy += it else this@ThinkingOutput363Test.roomy -= it }
        }
    }
    private fun event(delta: String, finish: String = "null") = "data: {\"choices\":[{\"index\":0,\"delta\":$delta,\"finish_reason\":$finish}]}\n\n"
    private fun usage(tokens: Int) = "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":$tokens}}\n\ndata: [DONE]\n\n"
    private val thought = event("""{"reasoning_content":"想"}""")
    private fun cut(delta: String = thought) = delta + event("{}", "\"length\"") + usage(8192)
    private val good = thought + event("""{"content":"{}"}""") + event("{}", "\"stop\"") + usage(9000)

    /** 每次请求按上限决定回什么；返回实际发出的上限 */
    private suspend fun TestScope.run(times: Int = 1, thinking: Boolean = true, of: LlmPreset = preset,
        reply: MockRequestHandleScope.(Int) -> HttpResponseData): Pair<List<Int>, List<Result<NetReply>>> {
        val sent = mutableListOf<Int>()
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { request ->
                val limit = Obj(request.body.toByteArray().decodeToString()).getInt("max_tokens")
                sent += limit; reply(limit)
            }
        }))
        try {
            val core = NetLlmClient(client, listOf(of.baseUrl), 200_000, support) { "网络失败" }
            return sent to List(times) { runCatching { core.chat(of, "", emptyList(), "提示", "原话", thinking, null) } }
        } finally { client.close() }
    }
    private fun MockRequestHandleScope.sse(text: String) = respond(text, headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
    private fun MockRequestHandleScope.refuse() = respond("""{"error":{"message":"max_tokens exceeds the maximum"}}""", HttpStatusCode.BadRequest)

    @Test fun roomyOnlyAfterRunningOutWhileThinkingThenRemembered() = runTest {
        for (thinking in listOf(true, false)) {
            roomy.clear()
            val (sent, replies) = run(2, thinking) { if (it == 8192) sse(cut()) else sse(good) }
            assertEquals("先按原上限，放宽成功后下次直接用", listOf(8192, 32768, 32768), sent)
            assertEquals("截断的那次也花了钱", NetReply("{}", 20, 17192), replies[0].getOrThrow())
            assertEquals(NetReply("{}", 10, 9000), replies[1].getOrThrow())
        }
    }

    @Test fun servicesThatFitTheUsualLimitNeverSeeTheBiggerOne() = runTest {
        val (sent, replies) = run(2) { if (it > 8192) refuse() else sse(good) }
        assertEquals(listOf(8192, 8192), sent); assertTrue(replies.all { it.isSuccess })
    }

    /** 放宽被拒不能变成“拒收”：上层会以为内容被拒，切到最小后跳过原话 */
    @Test fun refusedBiggerLimitStaysTruncated() = runTest {
        val (sent, replies) = run { if (it > 8192) refuse() else sse(cut()) }
        assertEquals(listOf(8192, 32768), sent)
        val e = replies.single().exceptionOrNull() as NetLlmException
        assertEquals(NetLlmError.Truncated, e.type); assertTrue(e.truncated); assertEquals(0, e.status)
        assertTrue(roomy.isEmpty())
    }

    @Test fun rememberedLimitRefusedLaterFallsBackAndIsForgotten() = runTest {
        roomy += llmModelKey(preset)
        val (sent, replies) = run(2) { if (it > 8192) refuse() else sse(good) }
        assertEquals(listOf(32768, 8192, 8192), sent); assertTrue(replies.all { it.isSuccess })
    }

    @Test fun refusedContentIsStillReportedAsRefused() = runTest {
        roomy += llmModelKey(preset)
        val (_, replies) = run { refuse() }
        assertEquals(400, (replies.single().exceptionOrNull() as NetLlmException).status)
        assertTrue("内容被拒说明不了上限有问题", roomy.isNotEmpty())
    }

    @Test fun hiddenOrInlineThinkingCountsButPlainLongAnswersDoNot() = runTest {
        for (delta in listOf("", event("""{"content":"<think>想"}"""))) {
            roomy.clear(); assertEquals(listOf(8192, 32768), run { if (it == 8192) sse(cut(delta)) else sse(good) }.first)
        }
        roomy.clear()
        val (sent, replies) = run { sse(cut(event("""{"content":"{\"events\":["}"""))) }
        assertEquals("没在思考，照旧缩小内容", listOf(8192), sent); assertTrue(replies.single().isFailure)
    }

    @Test fun alreadyRoomyServicesAreNotResent() = runTest {
        val ark = preset.copy(baseUrl = "https://ark.cn-beijing.volces.com/v3")
        assertEquals(listOf(32768), run(of = ark) { sse(cut()) }.first)
    }
}
