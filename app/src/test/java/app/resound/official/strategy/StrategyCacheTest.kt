package app.resound.official.strategy

import app.resound.official.StrategyResponse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class StrategyCacheTest {
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val signature = StrategySignature(Base64.getEncoder().encodeToString(keys.public.encoded))
    private var disk: String? = null
    private var manifest = StrategyResponse(503, byteArrayOf())
    private val files = mutableMapOf<String, ByteArray>()
    private var gets = 0
    private var tag: String? = null
    private var cache = restart()

    private fun restart() = StrategyCache(signature::verify, { "install-test" }, {
        it.schema == 1 && it.minApp <= 100 && it.locale == "zh-CN"
    }, { disk }, { disk = it }, { path, etag ->
        if (path.endsWith("/manifest")) { tag = etag; manifest }
        else { gets++; StrategyResponse(200, files.getValue(path.substringAfterLast('/'))) }
    })

    private fun body(version: String, params: String = """{"historyTurns":2}""") =
        """{"schema":1,"version":"$version","prompts":{"answer":"日期 {{TODAY}}"},"params":$params,"switches":{}}""".encodeToByteArray()

    private fun metadata(version: String): JsonObject = buildJsonObject {
        put("schema", 1)
        put("version", version)
        put("minApp", 1)
        put("locale", "zh-CN")
        put("sha256", files.getValue(version).sha256().toHexString())
    }

    private fun publish(number: Int, version: String, percent: Int = 100, fallback: String? = null, killed: Boolean = false, module: String = "ask") {
        val raw = buildJsonObject {
            put("manifestVersion", number)
            put("issuedAt", "2026-01-01T00:00:00Z")
            put("killSwitch", killed)
            putJsonObject("modules") {
                putJsonObject(module) {
                    metadata(version).forEach { (k, v) -> put(k, v) }
                    putJsonObject("rollout") {
                        put("salt", "ask-v1")
                        put("percent", percent)
                        put("fallbackVersion", fallback?.let(::JsonPrimitive) ?: JsonNull)
                    }
                    put("fallback", fallback?.let(::metadata) ?: JsonNull)
                }
            }
        }.toString().encodeToByteArray()
        val signed = Signature.getInstance("Ed25519").run { initSign(keys.private); update(raw); sign() }
        manifest = StrategyResponse(200, raw, "\"$number\"", Base64.getEncoder().encodeToString(signed))
    }

    @Test fun ownerRollbackUsesVerifiedManifestOrModuleAcrossRestart() = runBlocking {
        assertTrue(cache.ownerRecognitionEnabled())
        files["v1"] = """{"schema":1,"version":"v1","prompts":{},"params":{},"switches":{"improveOwner":false}}""".encodeToByteArray()
        publish(1, "v1", module = "voiceprint")
        cache.refresh()
        assertFalse(restart().ownerRecognitionEnabled())
        files["v2"] = body("v2")
        publish(2, "v2", killed = true)
        cache.refresh()
        assertFalse(restart().ownerRecognitionEnabled())
        publish(3, "v2")
        cache.refresh()
        assertTrue(cache.ownerRecognitionEnabled())
    }

    @Test fun signedRawManifestAnd304ReuseVerifiedDiskCache() = runBlocking {
        files["v1"] = body("v1")
        publish(1, "v1")
        cache.refresh()
        assertEquals("v1", cache.active()["ask"]?.version)
        cache = restart()
        manifest = manifest.copy(status = 304, bytes = byteArrayOf())
        cache.refresh()
        assertEquals("\"1\"", tag)
        assertEquals(1, gets)
        assertEquals("v1", cache.active()["ask"]?.version)
    }

    @Test fun placeholderOrRotatedKeyCannotActivateVerifiedCache() = runBlocking {
        files["v1"] = body("v1")
        publish(1, "v1")
        cache.refresh()
        val other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        for (spki in listOf("", Base64.getEncoder().encodeToString(other.public.encoded))) {
            val verifier = StrategySignature(spki)
            assertEquals(spki.isNotEmpty(), verifier.configured)
            val cold = StrategyCache(verifier::verify, { "install-test" }, { true }, { disk }, {}, { _, _ -> manifest })
            assertTrue(cold.active().isEmpty())
            assertTrue(runCatching { cold.refresh() }.isFailure)
        }
    }

    @Test fun alteredManifestCannotEnableKillOrReplaceEtag() = runBlocking {
        files["v1"] = body("v1")
        publish(1, "v1")
        cache.refresh()
        publish(2, "v1", killed = true)
        manifest = manifest.copy(bytes = manifest.bytes + 10.toByte())
        assertTrue(runCatching { cache.refresh() }.isFailure)
        assertEquals("v1", cache.active()["ask"]?.version)
        assertEquals(1L, restart().manifestVersion)
    }

    @Test fun hashFailureKeepsPreviousAnd304RepairsMissingBody() = runBlocking {
        files["v1"] = body("v1")
        publish(1, "v1")
        cache.refresh()
        files["v2"] = body("v2")
        publish(2, "v2")
        files["v2"] = body("v2") + 32.toByte()
        cache.refresh()
        cache = restart()
        assertEquals("v1", cache.active()["ask"]?.version)
        files["v2"] = body("v2")
        manifest = manifest.copy(status = 304, bytes = byteArrayOf())
        cache.refresh()
        assertEquals("v2", cache.active()["ask"]?.version)
        assertEquals(2, Json.parseToJsonElement(disk!!).jsonObject["bodies"]!!.jsonObject["ask"]!!.jsonArray.size)
    }

    @Test fun signedButUnknownOrMistypedParameterKeepsLastValid() = runBlocking {
        files["v1"] = body("v1")
        publish(1, "v1")
        cache.refresh()
        for ((i, params) in listOf("""{"historyTurns":"3"}""", """{"secret":1}""", """{"historyTurns":13}""").withIndex()) {
            files["bad"] = body("bad", params)
            publish(i + 2, "bad")
            cache.refresh()
            assertEquals("v1", cache.active()["ask"]?.version)
        }
    }

    @Test fun protocolBucketChoosesControlOrBuiltinAndKillSurvivesRestart() = runBlocking {
        assertEquals(31, bucket("install-test", "ask-v1"))
        files["v1"] = body("v1")
        files["v2"] = body("v2")
        publish(1, "v2", percent = 25)
        cache.refresh()
        assertEquals("builtin", cache.active()["ask"]?.version)
        publish(2, "v2", percent = 31, fallback = "v1")
        cache.refresh()
        assertEquals("v1", cache.active()["ask"]?.version)
        assertEquals("fallback", cache.active()["ask"]?.group)
        publish(3, "v2", percent = 32, fallback = "v1")
        cache.refresh()
        assertEquals("v2", cache.active()["ask"]?.version)
        publish(4, "v2", killed = true)
        cache.refresh()
        assertTrue(restart().active().isEmpty())
        assertEquals(2, gets)
    }
}
