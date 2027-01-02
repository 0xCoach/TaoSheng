package app.resound.transcribe

import app.resound.testing.takeRequestOrFail
import android.content.Context
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 自定义转写：完整地址模式（MiniMax 这类不是 OpenAI 兼容的服务）。
 * 只测最关键的几条：地址原样使用、热词默认不发、响应能读懂、错误能说清楚。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = android.app.Application::class)
class CustomFullEndpointTest {
    private fun context(): Context = RuntimeEnvironment.getApplication() as Context

    private fun settings(mode: CustomEndpointMode, endpoint: String, model: String = "asr-1.0"): AndroidTranscribeSettings {
        val s = AndroidTranscribeSettings(context())
        s.setSource(TranscribeSource.Custom)
        s.saveCustomAll(endpoint, model, "", mode)
        return s
    }

    private fun audio(context: Context) = java.io.File.createTempFile("audio", ".ogg", context.cacheDir).apply { writeBytes(byteArrayOf(1, 2)) }

    @Test fun draftTestUsesEnteredAddressModelKeyAndModeWithoutSaving() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"你好"}"""))
            val saved = server.url("/saved").toString()
            val s = settings(CustomEndpointMode.Auto, saved)
            var changed = 0
            s.onChanged = { changed++ }
            s.testCustomInput(CustomAsrApi.OpenAi, server.url("/draft").toString(), "draft-model",
                "draft-key", CustomEndpointMode.Full).getOrThrow()
            val request = server.takeRequestOrFail()
            assertEquals("/draft", request.path)
            assertEquals("Bearer draft-key", request.getHeader("Authorization"))
            assertTrue(request.body.readUtf8().contains("draft-model"))
            assertEquals(0, changed)
            assertEquals(saved, s.customEndpoint)
            assertEquals("asr-1.0", s.customModel)
            assertEquals(CustomEndpointMode.Auto, s.customEndpointMode)
            assertEquals(CustomKeyState.None, s.customKeyState.value)
            assertNull(s.customCapability.value)
        }
    }

    @Test fun draftModelListSuccessDoesNotMaskTranscriptionRejection() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"data":[{"id":"draft"}]}"""))
            server.enqueue(MockResponse().setResponseCode(403).setBody("{}"))
            val s = settings(CustomEndpointMode.Full, server.url("/saved").toString())
            val models = s.fetchModels(server.url("/v1").toString(), "draft-key")
            val result = s.testCustomInput(CustomAsrApi.OpenAi, models.base, models.ids.single(),
                "draft-key", CustomEndpointMode.Auto)
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("403"))
            val list = server.takeRequestOrFail()
            val sample = server.takeRequestOrFail()
            assertEquals("/v1/models", list.path)
            assertEquals("/v1/audio/transcriptions", sample.path)
            assertEquals(list.getHeader("Authorization"), sample.getHeader("Authorization"))
            assertNull(s.latestConclusion(TranscribeSource.Custom))
        }
    }

    @Test fun changingServiceCannotSilentlyCarrySavedCredentials() {
        val headers = mutableMapOf<String, String>()
        val s = AndroidTranscribeSettings(context(), app.resound.digest.ServiceHeaders(
            { headers[it].orEmpty() }, { k, v -> headers[k] = v }, { headers.remove(it) }))
        s.setSource(TranscribeSource.Custom)
        val source = "https://first.invalid/v1"
        val target = "https://second.invalid/v1"
        fun save(address: String) = s.saveCustomAll(address, "speech", "", CustomEndpointMode.Auto)
        save(source)
        val prefs = context().getSharedPreferences("transcribe", 0)
        prefs.edit().putString(CustomAsrSettings.keyField(CustomAsrApi.OpenAi), "opaque").commit()
        save("$source/")
        var changes = 0
        s.onChanged = { changes++ }
        val error = assertThrows(IllegalArgumentException::class.java) { save(target) }
        assertTrue(error.message.orEmpty().contains("新密钥"))
        assertFalse(error.message.orEmpty().contains(target))
        assertTrue(s.hasCustomKey)
        assertEquals(0, changes)
        s.clearKey()
        s.saveHeaders("Custom", listOf(app.resound.digest.HeaderEntry("X-Test", "example")))
        val headerError = assertThrows(IllegalArgumentException::class.java) { save(target) }
        assertTrue(headerError.message.orEmpty().contains("请求头"))
        assertFalse(headerError.message.orEmpty().contains("example"))
        assertEquals("$source/", s.customEndpoint)
        s.saveHeaders("Custom", emptyList())
        save(target)
        assertEquals(target, s.customEndpoint)
        assertFalse(s.hasCustomKey)
    }

    @Test fun fullEndpointIsRequestedAsIs() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"你好"}"""))
            val context = context()
            val s = settings(CustomEndpointMode.Full, server.url("/v1/speech_to_text").toString())
            val file = audio(context)
            try {
                val reply = CustomAsrProvider(s).recognize(AsrAudio(file, "ogg", 1000), "") {}
                assertEquals("你好", reply.sentences.single().text)
                // 原样请求：不补 /v1，也不补 /audio/transcriptions
                assertEquals("/v1/speech_to_text", server.takeRequestOrFail().path)
            } finally { file.delete() }
        }
    }

    @Test fun autoModeStillAppendsOpenAiPath() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"你好"}"""))
            val context = context()
            val s = settings(CustomEndpointMode.Auto, server.url("/").toString(), "whisper")
            val file = audio(context)
            try {
                CustomAsrProvider(s).recognize(AsrAudio(file, "ogg", 1000), "") {}
                assertEquals("/v1/audio/transcriptions", server.takeRequestOrFail().path)
            } finally { file.delete() }
        }
    }

    @Test fun fullModeSkipsHotwordPromptUnlessEnabled() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"你好"}"""))
            val context = context()
            val s = settings(CustomEndpointMode.Full, server.url("/v1/speech_to_text").toString())
            val file = audio(context)
            try {
                val provider = CustomAsrProvider(s) { listOf("涛声") }
                provider.recognize(AsrAudio(file, "ogg", 1000), "") {}
                assertFalse(server.takeRequestOrFail().body.readUtf8().contains("name=\"prompt\""))
                server.enqueue(MockResponse().setBody("""{"text":"你好"}"""))
                s.setCustomPrompt(true)
                CustomAsrProvider(s) { listOf("涛声") }.recognize(AsrAudio(file, "ogg", 1000), "") {}
                assertTrue(server.takeRequestOrFail().body.readUtf8().contains("name=\"prompt\""))
            } finally { file.delete() }
        }
    }

    @Test fun minimaxStyleResponseIsRead() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"今天天气不错","duration":26.325,"trace_id":"0217852"}"""))
            val context = context()
            val s = settings(CustomEndpointMode.Full, server.url("/v1/speech_to_text").toString())
            val file = audio(context)
            try {
                val reply = CustomAsrProvider(s).recognize(AsrAudio(file, "ogg", 1000), "") {}
                assertEquals("今天天气不错", reply.sentences.single().text)
            } finally { file.delete() }
        }
    }

    @Test fun serviceErrorCodeBecomesFixedHint() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"base_resp":{"status_code":1004,"status_msg":"invalid api key"},"trace_id":"x"}"""))
            val context = context()
            val s = settings(CustomEndpointMode.Full, server.url("/v1/speech_to_text").toString())
            val file = audio(context)
            try {
                val e = runCatching { CustomAsrProvider(s).recognize(AsrAudio(file, "ogg", 1000), "") {} }.exceptionOrNull()
                assertTrue(e is AsrException)
                assertEquals(AsrError.Auth, (e as AsrException).type)
                // 不回显服务端原文
                assertFalse(e.detail.contains("invalid api key"))
            } finally { file.delete() }
        }
    }

    @Test fun fullEndpointRejectsUnsafeUrl() {
        assertTrue(runCatching { fullEndpoint("ftp://example.com/x") }.isFailure)
        assertTrue(runCatching { fullEndpoint("https://user@example.com/x") }.isFailure)
        assertTrue(runCatching { fullEndpoint("https://example.com/x#片段") }.isFailure)
        assertEquals("https://example.com/v1/speech_to_text", fullEndpoint("https://example.com/v1/speech_to_text"))
        assertEquals("https://example.com/v1/speech_to_text", fullEndpoint("https://example.com/v1/speech_to_text/"))
    }

    @Test fun modeSurvivesRestartAndMarksReady() {
        val context = context()
        settings(CustomEndpointMode.Full, "https://api.minimax.cn/v1/speech_to_text")
        val again = AndroidTranscribeSettings(context)
        assertEquals(CustomEndpointMode.Full, again.customEndpointMode)
        assertTrue(again.ready.value)
        assertTrue(again.identity().contains("Full"))
    }
}
