package app.resound.digest

import android.app.Application
import app.resound.official.AndroidOfficialSettings
import app.resound.official.OfficialClient
import app.resound.official.OfficialConfig
import app.resound.official.OfficialDiscovery
import app.resound.official.OfficialError
import app.resound.official.OfficialFeature
import app.resound.official.OfficialIdentity
import app.resound.official.OfficialLlm
import app.resound.official.OfficialRequests
import app.resound.official.OfficialResponse
import app.resound.official.OfficialTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
class OfficialLlmA3Test {
    private class Fixture(disable: OfficialFeature? = null) {
        val context = RuntimeEnvironment.getApplication()
        val settings = AndroidOfficialSettings(context.getSharedPreferences("official-settings", 0))
        val requestsSeen = mutableListOf<String>()
        val processorHeaders = mutableListOf<String?>()
        var code: OfficialError? = null
        val seen = mutableListOf<String>()
        val base = "https://fixture.invalid"
        private val success = """{"choices":[{"message":{"content":"{}"}}]}"""
        private val wallet = """{"trialMillicredits":1000,"paidMillicredits":0,"revision":1,"trialClaimed":true}"""
        val sent = mutableListOf<org.json.JSONObject>()
        private val transport = OfficialTransport { url, headers, body ->
            val path = url.removePrefix(base)
            requestsSeen += path
            when (path) {
                "/v1/trial/claim" -> OfficialResponse(200, wallet)
                "/v1/chat/completions" -> {
                    sent += org.json.JSONObject(requireNotNull(body).decodeToString())
                    processorHeaders += headers.toMap()["X-TaoEcho-Processors-Revision"]
                    code?.let { OfficialResponse(409, """{"error":{"code":"${it.wire}"}}""") } ?: OfficialResponse(200, success)
                }
                else -> throw AssertionError("意外请求 $path")
            }
        }
        private val requests = OfficialRequests(transport, object : OfficialIdentity {
            override fun registeredId() = "phone"
            override fun registration(challenge: String): JsonObject = error("意外注册")
            override fun remember(deviceId: String) = Unit
            override fun nonce() = "nonce"
            override fun sha256(bytes: ByteArray) = byteArrayOf()
            override fun sign(bytes: ByteArray) = "signature"
        }, { 1000L }, { settings.consentedProcessorsRevision.value })
        private val config = OfficialConfig.direct(base).let { direct ->
            if (disable == null) direct else direct.copy(switches = direct.switches + (disable.wire to false))
        }
        private val discovery = OfficialDiscovery(emptyList(), { error("意外发现") }, { _, _ -> false }, { null }, {}, config)
        val official = OfficialClient(discovery, requests, Dispatchers.Unconfined, 10) { 0L }
        val llm = OfficialLlm(official, requests, settings, Dispatchers.Unconfined, { 1000L }) { "ask-id" }
        val client = LlmClient(officialLlm = llm)
        private val keys = object : ProviderKeys {
            val values = mutableMapOf<String, String>()
            override fun has(id: String) = id in values
            override fun read(id: String) = values[id].orEmpty()
            override fun write(id: String, key: String) { values[id] = key }
            override fun remove(id: String) { values.remove(id) }
        }
        val providers = AndroidLlmProviders(context, client, keys)
        val digest = AndroidDigestSettings(context, client, providers)
        private val byok = providers.saveNow(null, null, "自带密钥", base, "byok", "key", "", "")
        var byokFails = false

        init {
            assertEquals(byok, providers.activeId.value)
            assertFalse(providers.saved.value.single { it.id == OfficialLlmProvider.ID }.hasKey)
        }

        fun selectOfficial() = providers.activate(OfficialLlmProvider.ID)
        suspend fun run(): LlmReply {
            val (preset, key) = providers.credentials()
            return digest.failover.chat("整理", preset, key, "system", "user", request = { p, secret, system, user ->
                seen += p.id
                if (p.id == OfficialLlmProvider.ID) client.chatJson(p, secret, system, user)
                else if (byokFails) throw LlmException(LlmError.Auth)
                else LlmReply("{}", 0, 0)
            })
        }
    }

    @Test fun officialWirePurposeForEveryCallSite() = runBlocking {
        val expected = mapOf("合并事件" to "digest", "回顾" to "review", "夜里周报" to "review", "技能" to "skill",
            "重做技能" to "skill", "导入纪要" to "skill", "技能生成" to "draft", "专题整理" to "topic",
            "手动待办" to "todo", "寻物" to "things", "问答推荐" to "ask")
        val f = Fixture()
        f.selectOfficial()
        f.settings.consentProcessors("p1")
        val db = androidx.room.Room.inMemoryDatabaseBuilder(f.context, app.resound.data.CaptureDatabase::class.java)
            .setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
        try {
            val actual = LlmUse.entries.associate { use ->
                when (use) {
                    LlmUse.Things, LlmUse.Merge, LlmUse.Review, LlmUse.NightWeek ->
                        f.digest.failover.featureChat(use, f.digest.preset, "", db.memory(), prepare = { "s" to "u" }, request = f.client::chatJson)
                    else -> f.digest.failover.request(use, db.memory(), f.client::chatJson)(f.digest.preset, "", "s", "u")
                }
                val body = f.sent.last()
                assertTrue(body.getBoolean("splitPurposes"))
                assertFalse(body.has("top_k") || body.has("temperature"))
                use.label to body.getString("purpose")
            }
            assertEquals(expected, actual)
        } finally { db.close() }
    }

    @Test fun keyFailureSwitchesToOfficialOnlyWhenAllowed() = runBlocking {
        val f = Fixture()
        f.settings.consentProcessors("p1")
        f.byokFails = true
        assertEquals(LlmError.Auth, (runCatching { f.run() }.exceptionOrNull() as LlmException).type)
        assertTrue(f.requestsSeen.isEmpty())
        f.digest.failover.clear(f.providers.activeId.value)
        f.settings.setAllowCreditFallback(true)
        assertEquals("服务端选模", f.run().actualModel)
        assertEquals(listOf("/v1/trial/claim", "/v1/chat/completions"), f.requestsSeen)
    }

    @Test fun officialPrimaryRunsWithoutFallbackPermissionAndInsufficientCreditsTriesNextProvider() = runBlocking {
        val f = Fixture()
        f.settings.consentProcessors("p1")
        f.selectOfficial()
        assertTrue(f.digest.canUseWithoutKey(f.digest.preset))
        assertTrue(f.digest.hasKey.value)
        f.code = OfficialError.InsufficientCredits
        assertEquals("byok", f.run().actualModel)
        assertEquals("暂无", f.digest.failover.coolingDiagnostics())
        f.code = null
        assertEquals("服务端选模", f.run().actualModel)
        assertEquals(1, f.requestsSeen.count { it == "/v1/trial/claim" })
    }

    @Test fun processorsChangeRequiresUserAndBlocksUntilNewConsent() = runBlocking {
        val f = Fixture()
        f.selectOfficial()
        suspend fun blocked(): LlmException = runCatching { f.run() }.exceptionOrNull() as LlmException
        assertEquals(OfficialError.ProcessorsChanged, blocked().officialError)
        assertTrue(f.requestsSeen.isEmpty())
        assertTrue(f.llm.needsProcessorsConsent.first())
        f.settings.consentProcessors("p1")
        f.code = OfficialError.ProcessorsChanged
        val failure = blocked()
        assertEquals(LlmError.OfficialNeedsUser, failure.type)
        assertFalse(failure.type.retryable)
        assertEquals(OfficialError.ProcessorsChanged, failure.officialError)
        assertTrue(f.llm.needsProcessorsConsent.first())
        assertEquals(OfficialError.ProcessorsChanged, blocked().officialError)
        assertEquals(listOf("p1"), f.processorHeaders)
        assertEquals("暂无", f.digest.failover.coolingDiagnostics())
        f.settings.consentProcessors("p2")
        f.code = null
        assertFalse(f.llm.needsProcessorsConsent.first())
        assertEquals("服务端选模", f.run().actualModel)
        assertEquals(listOf("p1", "p2"), f.processorHeaders)
    }

    @Test fun serverDisabledPurposeDoesNotCoolOtherOfficialCalls() = runBlocking {
        val f = Fixture()
        f.selectOfficial()
        f.settings.consentProcessors("p1")
        f.code = OfficialError.FeatureDisabled
        assertEquals("byok", f.run().actualModel)
        assertEquals("暂无", f.digest.failover.coolingDiagnostics())
        f.code = null
        assertEquals("服务端选模", f.run().actualModel)
    }

    @Test fun disabledDigestIsSkippedWithoutAffectingAsk() = runBlocking {
        val f = Fixture(OfficialFeature.Digest)
        f.official.refreshDiscovery()
        assertEquals(mapOf(OfficialFeature.Digest to OfficialError.FeatureDisabled), f.llm.featureBlockers.value)
        f.settings.setAllowCreditFallback(true)
        assertFalse(f.digest.failover.hasBackup(f.digest.preset))
        assertTrue(f.digest.failover.hasBackup(f.digest.preset, OfficialFeature.Ask))
        f.selectOfficial()
        assertEquals("byok", f.run().actualModel)
        assertEquals(1, f.seen.size)
        assertTrue(f.requestsSeen.isEmpty())
    }
}
