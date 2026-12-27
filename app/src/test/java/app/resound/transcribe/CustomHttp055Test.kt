package app.resound.transcribe

import app.resound.testing.takeRequestOrFail
import android.content.Context
import app.resound.digest.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.ConnectException
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = android.app.Application::class)
class CustomHttp055Test {
    @Test fun httpsKind() { assertEquals(EndpointKind.Https, OpenAiEndpoint.kind("https://example.com")) }
    @Test fun lanKind() { assertEquals(EndpointKind.LocalHttp, OpenAiEndpoint.kind("http://192.168.1.5:11434")) }
    @Test fun publicHttpKind() { assertEquals(EndpointKind.PublicHttp, OpenAiEndpoint.kind("http://example.com")) }
    @Test fun localBaseAddsVersion() { assertEquals(listOf("http://192.168.1.5:11434/v1", "http://192.168.1.5:11434"), OpenAiEndpoint.bases("http://192.168.1.5:11434")) }
    @Test fun customSettingsWithoutKeysAreReadyAfterReload() {
        val context = RuntimeEnvironment.getApplication() as Context
        val asr = AndroidTranscribeSettings(context)
        asr.setSource(TranscribeSource.Custom)
        asr.saveCustomAll("http://192.168.1.5:11434", "whisper", "")
        assertTrue(asr.ready.value); assertTrue(asr.hasKey.value)
        assertTrue(AndroidTranscribeSettings(context).ready.value)
        val digest = AndroidDigestSettings(context, LlmClient())
        digest.setPreset("custom")
        digest.saveCustomAll("http://192.168.1.5:11434", "qwen", "")
        assertTrue(digest.hasKey.value)
        assertTrue(AndroidDigestSettings(context, LlmClient()).hasKey.value)
        digest.setPreset("deepseek"); asr.setSource(TranscribeSource.Doubao)
        assertFalse(digest.hasKey.value); assertFalse(asr.ready.value)
    }
    @Test fun digestOmitsAuthorization() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"{}"}}]}"""))
            val reply = LlmClient().chatJson(LlmPreset("custom", "自定义", server.url("/").toString(), "qwen"), "", "JSON", "hello")
            assertEquals("{}", reply.content)
            val request = server.takeRequestOrFail()
            assertNull(request.getHeader("Authorization")); assertEquals("/v1/chat/completions", request.path)
        }
    }
    @Test fun transcriptionOmitsAuthorization() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"你好"}"""))
            val settings = AndroidTranscribeSettings(context)
            settings.setSource(TranscribeSource.Custom)
            settings.saveCustomAll(server.url("/").toString(), "whisper", "")
            val file = java.io.File.createTempFile("audio", ".wav", context.cacheDir).apply { writeBytes(byteArrayOf(1,2)) }
            try {
                val reply = CustomAsrProvider(settings).recognize(AsrAudio(file,"wav",1000), "") {}
                assertEquals("你好", reply.sentences.single().text)
                val request = server.takeRequestOrFail()
                assertNull(request.getHeader("Authorization")); assertEquals("/v1/audio/transcriptions", request.path)
            } finally { file.delete() }
        }
    }
    @Test fun closedPortIsReportedAsUnsent() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        val server = MockWebServer().apply { start() }
        val url = server.url("/").toString()
        server.shutdown()
        val settings = AndroidTranscribeSettings(context)
        settings.setSource(TranscribeSource.Custom)
        settings.saveCustomAll(url, "whisper", "")
        val file = java.io.File.createTempFile("audio", ".wav", context.cacheDir).apply { writeBytes(byteArrayOf(1,2)) }
        try {
            val failure = runCatching { CustomAsrProvider(settings).recognize(AsrAudio(file,"wav",1000), "") {} }
                .exceptionOrNull() as AsrException
            assertEquals(AsrError.Network, failure.type)
            assertTrue(failure.unsent)
        } finally { file.delete() }
    }
    @Test fun stalledCustomAttemptTimesOut() =
        assertAttemptTimeout(MockResponse().setResponseCode(404), MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

    @Test fun changingEndpointDoesNotResetDeadline() =
        assertAttemptTimeout(MockResponse().setResponseCode(404).setHeadersDelay(1100, TimeUnit.MILLISECONDS),
            MockResponse().setBody("""{"text":"迟到"}""").setHeadersDelay(1300, TimeUnit.MILLISECONDS))

    @Test fun streamingBodyCannotExtendDeadline() =
        assertAttemptTimeout(MockResponse().setResponseCode(404),
            MockResponse().setBody("""{"text":"迟到"}""").setBodyDelay(3, TimeUnit.SECONDS))

    private fun assertAttemptTimeout(first: MockResponse, second: MockResponse) = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        MockWebServer().use { server ->
            server.enqueue(first)
            server.enqueue(second)
            val settings = AndroidTranscribeSettings(context).apply {
                setSource(TranscribeSource.Custom)
                saveCustomAll(server.url("/").toString(), "whisper", "")
            }
            val file = java.io.File.createTempFile("audio", ".wav", context.cacheDir).apply { writeBytes(byteArrayOf(1, 2)) }
            try {
                val provider = CustomAsrProvider(settings, attemptTimeoutMillis = 2_000)
                val failure = runCatching {
                    withTimeout(6_000) { provider.recognize(AsrAudio(file, "wav", 1000), "") {} }
                }.exceptionOrNull()
                assertEquals(failure.toString(), 2, server.requestCount)
                assertEquals(failure.toString(), AsrError.Timeout, (failure as? AsrException)?.type)
            } finally { file.delete() }
        }
    }
    @Test fun refusedConnectionHasSafeActionableMessage() {
        assertEquals("连不上 192.168.1.5:11434：确认服务已启动，手机和它在同一网络。Ollama 需在电脑上设置 OLLAMA_HOST=0.0.0.0 才能被局域网访问",
            modelServiceError("http://192.168.1.5:11434/v1", ConnectException("secret"), "失败"))
    }
}
