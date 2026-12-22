package app.resound.digest

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelCheckTest {
    private val okJson: suspend (String, String) -> LlmReply = { _, _ -> LlmReply("{\"ok\":true}", 1, 1) }
    private fun result(items: List<ModelCheckItem>) = items.associate { it.feature to (it.ok to it.detail) }

    @Test fun fullySupportedModelPassesEveryFeature() = runBlocking {
        val items = ModelCheck(okJson) { messages, tools ->
            when {
                tools.length() == 0 -> LlmStreamReply("好", emptyList())
                messages.toString().contains("\"tool\"") -> LlmStreamReply("暗号是蓝鲸[^1]", emptyList())
                else -> LlmStreamReply("", listOf(LlmToolCall("a", "search_notes", "{\"keywords\":[\"暗号\"]}")))
            }
        }.run()
        assertEquals(5, items.size)
        assertEquals(listOf(true, true, true, true, true), items.map { it.ok })
    }

    @Test fun modelIgnoringToolsIsReportedAsNoToolSupport() = runBlocking {
        val r = result(ModelCheck(okJson) { _, _ -> LlmStreamReply("暗号是芝麻开门", emptyList()) }.run())
        assertEquals(true, r[ModelCheck.TOOLS]!!.first)
        assertEquals(true, r[ModelCheck.TOOLS]!!.second.startsWith("不会自己查记录"))
        assertEquals(false, r[ModelCheck.CITE]!!.first)
    }

    @Test fun serverRejectingToolsIsReportedAsNoToolSupport() = runBlocking {
        val r = result(ModelCheck(okJson) { _, tools ->
            if (tools.length() > 0) throw LlmException(LlmError.Server, 400) else LlmStreamReply("好", emptyList())
        }.run())
        assertEquals(true to "不会自己查记录，问问将改用程序先查（可用）", r[ModelCheck.TOOLS])
    }

    @Test fun answerWithoutMarkerFailsCitation() = runBlocking {
        val r = result(ModelCheck(okJson) { messages, tools ->
            if (tools.length() > 0 && !messages.toString().contains("\"tool\"")) LlmStreamReply("", listOf(LlmToolCall("a", "search_notes", "{}")))
            else LlmStreamReply("暗号是蓝鲸", emptyList())
        }.run())
        assertEquals(true, r[ModelCheck.TOOLS]!!.first)
        assertEquals(false to "模型不会按要求标注出处，问问会提示缺少出处", r[ModelCheck.CITE])
    }

    @Test fun badKeyStopsAtConnection() = runBlocking {
        val items = ModelCheck(okJson) { _, _ -> throw LlmException(LlmError.Auth, 401) }.run()
        assertEquals(false to "密钥无效或没开通", items.first().ok to items.first().detail)
        assertEquals(listOf(null, null, null, null), items.drop(1).map { it.ok })
    }

    @Test fun noStreamingButJsonWorks() = runBlocking {
        val r = result(ModelCheck(okJson) { _, _ -> throw LlmException(LlmError.Format) }.run())
        assertEquals(true, r[ModelCheck.CONNECT]!!.first)
        assertEquals(true, r[ModelCheck.JSON]!!.first)
        assertEquals(false to "模型不支持流式输出，问问没法用", r[ModelCheck.STREAM])
        assertEquals(null, r[ModelCheck.TOOLS]!!.first)
    }

    // 卡 358：服务回的是普通文字时，把它说了什么摘给用户看；密钥遮掉
    @Test fun plainTextReplyIsQuotedWithoutKeys() = runBlocking {
        val said = "余额不足，\n请充值。密钥 sk-abcdefghijklmnopqrstuvwxyz"
        val r = result(ModelCheck({ _, _ -> LlmReply(said, 1, 1) }) { _, _ -> LlmStreamReply("好", emptyList()) }.run())
        assertEquals(false to "模型没按格式回答，整理、回顾、技能会失败\n服务返回：“余额不足， 请充值。密钥 ***”", r[ModelCheck.JSON])
        assertEquals("服务返回了空内容", ModelCheckRules.replyExcerpt(" \n"))
        assertEquals(80, ModelCheckRules.replyExcerpt("字".repeat(500)).count { it == '字' })
    }

    /** 整个响应都不是接口格式：只有检测能拿到原文，错误信息里没有；正常整理的请求不带。 */
    @Test fun bodyOutsideTheProtocolReachesOnlyTheCheck() = runBlocking {
        val raw = "该令牌额度已用尽"
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(okhttp3.ResponseBody.create(null, raw)).build()
        }.build()
        val client = LlmClient(http)
        val preset = LlmPreset("custom", "合成", "https://synthetic.invalid/v1", "synthetic")
        val probe = runCatching { client.probeJson(preset, "fake", "s", "u") }.exceptionOrNull() as LlmException
        assertEquals(LlmError.Format, probe.type); assertEquals(raw, probe.received)
        assertEquals(false, probe.toString().contains(raw))
        val real = runCatching { client.chatJson(preset, "fake", "s", "u") }.exceptionOrNull() as LlmException
        assertEquals(null, real.received); assertEquals(false, real.toString().contains(raw))
        val r = result(ModelCheck({ s, u -> client.probeJson(preset, "fake", s, u) }) { _, _ -> LlmStreamReply("好", emptyList()) }.run())
        assertEquals("模型没按格式回答，整理、回顾、技能会失败\n服务返回：“$raw”", r[ModelCheck.JSON]!!.second)
    }

    @Test fun jsonModeRejected() = runBlocking {
        val r = result(ModelCheck({ _, _ -> throw LlmException(LlmError.Server, 400) }) { _, _ -> LlmStreamReply("好", emptyList()) }.run())
        assertEquals(false to "模型不支持按格式输出（JSON），整理、回顾、技能会失败", r[ModelCheck.JSON])
    }
}
