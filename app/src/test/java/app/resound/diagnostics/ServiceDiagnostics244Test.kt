package app.resound.diagnostics

import app.resound.testing.takeRequestOrFail
import android.app.Application
import app.resound.digest.AndroidLlmProviders
import app.resound.digest.LlmClient
import app.resound.digest.LlmPreset
import app.resound.digest.ProviderKeys
import app.resound.net.ServiceErrorKind
import app.resound.transcribe.AndroidTranscribeSettings
import app.resound.transcribe.AsrAudioReader
import app.resound.transcribe.ConfiguredAsrProvider
import app.resound.transcribe.CustomAsrApi
import app.resound.transcribe.CustomEndpointMode
import app.resound.transcribe.DoubaoAsrProvider
import app.resound.transcribe.DoubaoConfig
import app.resound.transcribe.TranscribeSource
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
class ServiceDiagnostics244Test {
    private val context get() = RuntimeEnvironment.getApplication()
    private val secret = "synthetic-secret-244"
    private val privateAddress = "https://private.invalid/asr"

    private fun assertSafe(result: Result<String>, kind: ServiceErrorKind, status: Int? = null) {
        val error = result.exceptionOrNull() ?: error("预期连接失败")
        assertEquals(ServiceFailure(kind, status).conclusion.text, error.message)
        assertNull(error.cause)
        assertFalse(error.toString().contains(secret))
        assertFalse(error.toString().contains(privateAddress))
    }

    @Test fun httpFailuresUseOnlyFixedConclusionsAndStatus() = runBlocking {
        MockWebServer().use { server ->
            val client = LlmClient()
            val preset = LlmPreset("fixture", "测试", server.url("/v1").toString(), "model")
            val cases = listOf(
                Triple(401, "unknown", ServiceErrorKind.Auth),
                Triple(403, "unknown", ServiceErrorKind.Auth),
                Triple(402, "unknown", ServiceErrorKind.Quota),
                Triple(429, "insufficient_quota", ServiceErrorKind.Quota),
                Triple(429, "unknown", ServiceErrorKind.RateLimit),
                Triple(404, "model_not_found", ServiceErrorKind.Model),
                Triple(400, "InvalidModel", ServiceErrorKind.Model),
                Triple(504, "unknown", ServiceErrorKind.Timeout),
                Triple(503, "unknown", ServiceErrorKind.Other),
            )
            for ((status, code, kind) in cases) {
                server.enqueue(MockResponse().setResponseCode(status)
                    .setBody("""{"error":{"code":"$code","message":"$secret $privateAddress"}}"""))
                assertSafe(connectionResult { client.testConnection(preset, secret, emptyList()) }, kind, status)
            }
        }
    }

    @Test fun transportFailuresAndTimeoutsUseFixedConclusions() = runBlocking {
        val cases = listOf(
            UnknownHostException(privateAddress) to ServiceErrorKind.Network,
            SSLHandshakeException("$secret $privateAddress") to ServiceErrorKind.Network,
            SocketTimeoutException("$secret $privateAddress") to ServiceErrorKind.Timeout,
        )
        for ((error, kind) in cases) {
            val client = LlmClient(OkHttpClient.Builder().addInterceptor { throw error }.build())
            val preset = LlmPreset("fixture", "测试", "https://example.invalid/v1", "model")
            assertSafe(connectionResult { client.testConnection(preset, secret, emptyList()) }, kind)
        }
    }

    @Test fun recentConclusionIsIsolatedAndExpiresAfter24Hours() {
        var now = 100_000_000L
        val store = ServiceDiagnostics(context.getSharedPreferences("service-diagnostics", 0)) { now }
        val primary = DiagnosticService.llm("primary")
        val backup = DiagnosticService.llm("backup")
        store.record(primary, ServiceFailure(ServiceErrorKind.Auth))
        store.record(backup, ServiceFailure(ServiceErrorKind.Timeout))
        now += 24 * 60 * 60 * 1_000L - 1
        assertEquals(ServiceFailure(ServiceErrorKind.Auth).conclusion, store.latestConclusion(primary))
        store.clear(primary)
        assertNull(store.latestConclusion(primary))
        assertNotNull(store.latestConclusion(backup))
        now++
        assertNull(store.latestConclusion(backup))
    }

    @Test fun providerProbeUsesFiveTokensOmitsUsageAndClearsTheSavedFailure() = runBlocking {
        MockWebServer().use { server ->
            val traces = LlmDiagnostics(context)
            val client = LlmClient(diagnostics = traces)
            val keys = object : ProviderKeys {
                val values = mutableMapOf<String, String>()
                override fun has(id: String) = id in values
                override fun read(id: String) = values[id].orEmpty()
                override fun write(id: String, key: String) { values[id] = key }
                override fun remove(id: String) { values.remove(id) }
            }
            val providers = AndroidLlmProviders(context, client, keys, recordUsage = { error("探针写入用量") })
            val url = server.url("/v1").toString()
            val id = providers.save(null, null, "测试", url, "model", secret, "", "")
            server.enqueue(MockResponse().setResponseCode(401))
            val preset = LlmPreset(id, "测试", url, "model")
            try { client.chatJson(preset, secret, "", "正常请求"); fail("预期鉴权失败") }
            catch (_: app.resound.digest.LlmException) { }
            assertEquals(ServiceFailure(ServiceErrorKind.Auth, 401).conclusion, providers.latestConclusion(id))
            server.takeRequestOrFail()
            val traceCount = traces.rows().size

            server.enqueue(MockResponse().setBody(
                """{"choices":[{"message":{"content":"$secret $privateAddress"},"finish_reason":"length"}],"usage":{"prompt_tokens":2,"completion_tokens":5}}"""))
            val result = providers.test(id, url, "model", null).getOrThrow()
            assertTrue(result.startsWith("连接正常（用时 "))
            val body = JSONObject(server.takeRequestOrFail().body.readUtf8())
            assertEquals(5, body.getInt("max_tokens"))
            assertFalse(body.has("response_format"))
            assertEquals("你好", body.getJSONArray("messages").getJSONObject(0).getString("content"))
            assertEquals(1, body.getJSONArray("messages").length())
            assertEquals(traceCount, traces.rows().size)
            assertNull(providers.latestConclusion(id))
        }
    }

    @Test fun customCloudProbesUseVoiceSampleAndKeepTheRealErrorType() = runBlocking {
        MockWebServer().use { server ->
            val settings = AndroidTranscribeSettings(context)
            val provider = ConfiguredAsrProvider(context, settings, hotwords = { error("探针读取了用户热词") })
            settings.testCloudConnection = provider::testCloudConnection
            settings.setSource(TranscribeSource.Custom)
            val url = server.url("/asr").toString()
            settings.saveCustom(url, "model", CustomEndpointMode.Full)
            server.enqueue(MockResponse().setResponseCode(404).setBody(
                """{"error":{"code":"model_not_found","message":"$secret $privateAddress"}}"""))
            assertSafe(settings.test(), ServiceErrorKind.Model, 404)
            assertNotNull(settings.latestConclusion(TranscribeSource.Custom))
            server.takeRequestOrFail()

            server.enqueue(MockResponse().setBody("""{"text":"$secret $privateAddress"}"""))
            assertTrue(settings.test().getOrThrow().startsWith("连接正常"))
            val bytes = server.takeRequestOrFail().body.readByteArray()
            val riff = bytes.decodeToString().indexOf("RIFF")
            assertTrue(riff >= 0)
            // 卡 332（#113）：发的是内置人声样本，不再是全零静音
            val sample = java.io.File("src/main/assets/asr-test.wav").readBytes()
            assertTrue(bytes.copyOfRange(riff, riff + sample.size).contentEquals(sample))
            assertNull(settings.latestConclusion(TranscribeSource.Custom))

            settings.setCustomApi(CustomAsrApi.Qwen)
            settings.saveCustom(url, "model", CustomEndpointMode.Full)
            server.enqueue(MockResponse().setResponseCode(400).setBody(
                """{"code":"CLIENT_ERROR","message":"ASR_RESPONSE_HAVE_NO_WORDS"}"""))
            assertTrue(settings.test().isSuccess)
            val qwen = JSONObject(server.takeRequestOrFail().body.readUtf8())
            val audio = qwen.getJSONObject("input").getJSONArray("messages").getJSONObject(0)
                .getJSONArray("content").getJSONObject(0).getJSONObject("input_audio").getString("data")
            assertEquals(java.io.File("src/main/assets/asr-test.wav").length().toInt(), java.util.Base64.getDecoder().decode(audio.substringAfter(',')).size)
        }
    }

    @Test fun doubaoProbeUsesWebSocketHandshakeAndClassifiesRejection() = runBlocking {
        MockWebServer().use { server ->
            val provider = DoubaoAsrProvider(AsrAudioReader(context.cacheDir),
                DoubaoConfig(server.url("/api/v3/sauc/test").toString().replace("http://", "ws://"), "fixture"))
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
            assertTrue(connectionResult { provider.testConnection(secret, true) }.isSuccess)
            val request = server.takeRequestOrFail()
            assertEquals("/api/v3/plan/sauc/test", request.path)
            assertEquals(secret, request.getHeader("X-Api-Key"))
            server.enqueue(MockResponse().setResponseCode(403).setBody("$secret $privateAddress"))
            assertSafe(connectionResult { provider.testConnection(secret, false) }, ServiceErrorKind.Auth, 403)
        }
    }
}
