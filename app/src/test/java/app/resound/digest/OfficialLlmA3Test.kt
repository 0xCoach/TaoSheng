package app.resound.digest

import app.resound.testing.cancelAndWait
import android.app.Application
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.AppGraph
import app.resound.data.CaptureDatabase
import app.resound.data.MemoryEventEntity
import app.resound.data.SegmentEntity
import app.resound.data.TranscriptLineEntity
import app.resound.digest.core.DigestOutcome
import app.resound.official.AndroidOfficialSettings
import app.resound.official.OfficialClient
import app.resound.official.OfficialConfig
import app.resound.official.OfficialDiscovery
import app.resound.official.OfficialError
import app.resound.official.OfficialFeature
import app.resound.official.OfficialDevice
import app.resound.official.OfficialRegistrar
import app.resound.official.OfficialIdentity
import app.resound.official.OfficialLlm
import app.resound.official.OfficialRequests
import app.resound.official.OfficialResponse
import app.resound.official.OfficialTransport
import app.resound.official.StrategyProvider
import app.resound.official.StrategyValues
import app.resound.official.StrategyVersion
import app.resound.prompts.LocalPromptTemplates
import app.resound.redo.AndroidAsrChooser
import app.resound.redo.RedoRequest
import app.resound.redo.RedoScope
import app.resound.redo.createRedoEngine
import app.resound.skills.SkillFiles
import app.resound.transcribe.AndroidTranscribeSettings
import app.resound.transcribe.AsrAudio
import app.resound.transcribe.AsrResult
import app.resound.transcribe.SourceAsrProvider
import app.resound.transcribe.TranscribeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
class OfficialLlmA3Test {
    private class Fixture(disable: OfficialFeature? = null) {
        val context = RuntimeEnvironment.getApplication()
        val settings = AndroidOfficialSettings(context.getSharedPreferences("official-settings", 0))
        val requestsSeen = mutableListOf<String>()
        val processorHeaders = mutableListOf<String?>()
        var lost = false
        var code: OfficialError? = null
        val seen = mutableListOf<String>()
        val base = "https://fixture.invalid"
        private val wallet = """{"trialMillicredits":1000,"paidMillicredits":0,"revision":1,"trialClaimed":true}"""
        val sent = mutableListOf<JSONObject>()
        val strategyHeaders = mutableListOf<List<String>>()
        val byokHeaders = mutableListOf<List<String>>()
        var response: (List<String>) -> String = { "{}" }
        private fun success(labels: List<String>) = """{"choices":[{"message":{"content":${JSONObject.quote(response(labels))}}}]}"""
        private val transport = OfficialTransport { url, headers, body ->
            val path = url.removePrefix(base)
            requestsSeen += path
            when (path) {
                "/v1/trial/claim" -> OfficialResponse(200, wallet)
                "/v1/chat/completions" -> {
                    sent += org.json.JSONObject(requireNotNull(body).decodeToString())
                    processorHeaders += headers.toMap()["X-TaoEcho-Processors-Revision"]
                    val labels = headers.filter { it.first == "X-TS-Strategy" }.map { it.second }
                    strategyHeaders += labels
                    code?.let { OfficialResponse(409, """{"error":{"code":"${it.wire}"}}""") } ?: OfficialResponse(200, success(labels))
                }
                else -> throw AssertionError("意外请求 $path")
            }
        }
        private val requests = OfficialRequests(transport, object : OfficialIdentity {
            override val registered = true
            override suspend fun resolve(registrar: OfficialRegistrar, startNew: Boolean): OfficialDevice {
                if (lost) throw app.resound.official.OfficialException(OfficialError.IdentityLost)
                return OfficialDevice("phone", ::sign)
            }
            override fun nonce() = "nonce"
            override fun sha256(bytes: ByteArray) = byteArrayOf()
            fun sign(bytes: ByteArray) = "signature"
        }, { 1000L }, { settings.consentedProcessorsRevision.value })
        private val config = OfficialConfig.direct(base).let { direct ->
            if (disable == null) direct else direct.copy(switches = direct.switches + (disable.wire to false))
        }
        private val discovery = OfficialDiscovery(emptyList(), { error("意外发现") }, { _, _ -> false }, { null }, {}, config)
        val official = OfficialClient(discovery, requests, Dispatchers.Unconfined, 10) { 0L }
        val gate = app.resound.official.CreditGate(official.wallet, {}, object : app.resound.official.CreditGateStore {
            override fun load(): String? = null
            override fun save(value: String) {}
        }) { 1000L }
        val llm = OfficialLlm(official, requests, settings, Dispatchers.Unconfined, { 1000L }, credits = gate) { "ask-id" }
        val client = LlmClient(http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val labels = request.headers("X-TS-Strategy")
            byokHeaders += labels
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(success(labels).toResponseBody()).build()
        }.build(), officialLlm = llm)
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
        fun selectByok() = providers.activate(byok)
        inline fun <T> withDatabase(block: (CaptureDatabase) -> T): T {
            val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
                .setDriver(AndroidSQLiteDriver()).allowMainThreadQueries().build()
            try { return block(db) } finally { db.close() }
        }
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

    private val eventReply = """{"events":[{"from":1,"to":1,"scene":"工作","title":"结果"}],"items":[]}"""
    private val mergeReply = """{"merged":{"scene":"工作","title":"合并结果"}}"""

    private fun strategyProvider(active: () -> Map<String, StrategyVersion>) =
        StrategyProvider({ StrategyValues() }, active) { _, _, _, _ -> }

    private fun strategy(module: String, version: String) =
        StrategyVersion(version, "rollout", StrategyValues(prompts = mapOf(module to "版本模板")))

    private suspend fun source(db: CaptureDatabase, id: Long, eventId: Long? = null) {
        val start = id * 1_000
        db.capture().segment(SegmentEntity(id, start, start + 500, "mic", "/fixture-$id", 0, "Done"))
        db.transcribe().insertLines(listOf(TranscriptLineEntity(id, id, start, start + 500, "原话", null,
            eventId = eventId, digestedAt = eventId?.let { 1L })))
    }

    @Test fun digestKeepsTheVersionFromBeforeTheReply() = runBlocking {
        val f = Fixture()
        f.selectOfficial()
        f.settings.consentProcessors("p1")
        var active = mapOf("digest" to strategy("digest", "7"))
        val old = AppGraph.strategyProvider
        AppGraph.strategyProvider = strategyProvider { active }
        try {
            f.withDatabase { db ->
                source(db, 1)
                f.response = {
                    active = mapOf("digest" to strategy("digest", "8"))
                    eventReply
                }
                val runner = DigestRunner(f.context, db.memory(), f.client, f.digest, { "本地模板" }, { true }, now = { 3_600_000 })
                assertEquals(DigestOutcome.Done, runner.runOutcome(force = true))
                assertEquals(listOf(listOf("digest:7")), f.strategyHeaders)
                assertEquals("digest:7", db.redoData().events(0, 3_600_000).single().strategy)
            }
        } finally { AppGraph.strategyProvider = old }
    }

    @Test fun digestRecordsCustomTemplateWhenOfficialVersionIsAvailable() = runBlocking {
        val f = Fixture()
        f.selectOfficial()
        f.settings.consentProcessors("p1")
        val oldProvider = AppGraph.strategyProvider
        val oldPrompts = if (AppGraph.isPromptsReady) AppGraph.prompts else null
        val prompts = LocalPromptTemplates(f.context)
        AppGraph.prompts = prompts
        AppGraph.strategyProvider = strategyProvider { mapOf("digest" to strategy("digest", "7")) }
        try {
            val placeholders = prompts.list.value.single { it.id == "digest" }.requiredPlaceholders
            val custom = ("用户模板 " + placeholders.joinToString(" ")).trim()
            prompts.save("digest", custom).getOrThrow()
            f.response = {
                assertEquals(listOf("digest:custom"), it)
                assertTrue(f.sent.last().getJSONArray("messages").getJSONObject(0).getString("content").startsWith("用户模板"))
                eventReply
            }
            f.withDatabase { db ->
                source(db, 1)
                val runner = DigestRunner(f.context, db.memory(), f.client, f.digest, { prompts.text("digest") }, { true }, now = { 3_600_000 })
                assertEquals(DigestOutcome.Done, runner.runOutcome(force = true))
                assertEquals("digest:custom", db.redoData().events(0, 3_600_000).single().strategy)
            }
        } finally {
            prompts.reset("digest")
            AppGraph.strategyProvider = oldProvider
            AppGraph.prompts = oldPrompts ?: prompts
        }
    }

    @Test fun automaticMergeRecordsOnlyTheRequestThatProducedTheResult() = runBlocking {
        val f = Fixture()
        f.selectOfficial()
        f.settings.consentProcessors("p1")
        val old = AppGraph.strategyProvider
        AppGraph.strategyProvider = strategyProvider { mapOf("merge" to strategy("merge", "7")) }
        try {
            for ((mergeOutput, expected) in listOf(mergeReply to "merge:7", "{}" to "digest:builtin")) {
                f.withDatabase { db ->
                    source(db, 1)
                    source(db, 2)
                    f.response = { labels ->
                        if (labels.single() == "merge:7") mergeOutput else
                            """{"events":[{"from":1,"to":1,"scene":"工作","title":"一"},{"from":2,"to":2,"scene":"工作","title":"二"}]}"""
                    }
                    val runner = DigestRunner(f.context, db.memory(), f.client, f.digest, { "本地模板" }, { true },
                        now = { 3_600_000 }, mergeTemplate = { "合并模板" })
                    assertEquals(DigestOutcome.Done, runner.runOutcome(force = true))
                    assertEquals(listOf(listOf("digest:builtin"), listOf("merge:7")), f.strategyHeaders.takeLast(2))
                    assertEquals(expected, db.redoData().events(0, 3_600_000).single().strategy)
                }
            }
        } finally { AppGraph.strategyProvider = old }
    }

    @Test fun redoAndManualMergeSaveTheirOwnStrategyAndKeepTheByokRequestClean() = runBlocking {
        val f = Fixture()
        f.settings.consentProcessors("p1")
        val oldProvider = AppGraph.strategyProvider
        val oldPrompts = if (AppGraph.isPromptsReady) AppGraph.prompts else null
        val prompts = LocalPromptTemplates(f.context)
        AppGraph.prompts = prompts
        AppGraph.strategyProvider = strategyProvider { mapOf("digest" to strategy("digest", "7"), "merge" to strategy("merge", "8")) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val transcribe = AndroidTranscribeSettings(f.context)
        val chooser = AndroidAsrChooser(f.context, transcribe, scope) { null }
        val files = SkillFiles(File(f.context.filesDir, "fixture-skills")) { emptyList() }
        val provider = object : SourceAsrProvider {
            override suspend fun recognize(audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit): AsrResult = error("不应转写")
            override suspend fun recognize(source: TranscribeSource, audio: AsrAudio, key: String,
                beforeAudio: suspend () -> Unit): AsrResult = error("不应转写")
        }
        try {
            for ((kind, module) in listOf(RedoScope.DigestOnly to "digest", RedoScope.Merge to "merge")) {
                val version = if (kind == RedoScope.DigestOnly) "7" else "8"
                for (label in listOf(version, "builtin", "custom")) {
                    if (label == "builtin") f.selectByok() else f.selectOfficial()
                    if (label == "custom") prompts.save(module, prompts.defaultText(module) + "\n用户补充").getOrThrow()
                    f.response = { if (kind == RedoScope.Merge) mergeReply else eventReply }
                    f.withDatabase { db ->
                        val ids = if (kind == RedoScope.Merge) listOf(1L, 2L) else listOf(1L)
                        for (id in ids) {
                            db.memory().insertEvent(MemoryEventEntity(id, id * 1_000, id * 1_000 + 500, "工作", "旧事件", "",
                                "[]", "[]", null, null, null, false, createdAt = 1, model = "fixture"))
                            source(db, id, id)
                        }
                        val engine = createRedoEngine(f.context, db, chooser,
                            transcribe, f.digest, f.client, { emptyList() }, { prompts.text("digest") }, { prompts.text("merge") },
                            {}, { true }, provider, files = files)
                        engine.run("fixture", RedoRequest(ids, scope = kind), {}, { _, _ -> })
                        assertEquals("$module:$label", db.redoData().events(0, 3_600_000).single().strategy)
                        if (label != "builtin") {
                            val run = f.sent.last().getJSONObject("run")
                            assertEquals("redo", run.getString("action"))
                            assertEquals("同一任务续做仍是一行", UUID.nameUUIDFromBytes("redo:fixture".encodeToByteArray()).toString(), run.getString("id"))
                        }
                        if (label == "builtin") assertEquals(emptyList<String>(), f.byokHeaders.last())
                        else assertEquals(listOf("$module:$label"), f.strategyHeaders.last())
                    }
                    prompts.reset(module)
                }
            }
        } finally {
            scope.cancelAndWait()
            AppGraph.strategyProvider = oldProvider
            AppGraph.prompts = oldPrompts ?: prompts
        }
    }

    @Test fun everyRequestCarriesItsLedgerRun() = runBlocking {
        val f = Fixture()
        f.selectOfficial()
        f.settings.consentProcessors("p1")
        f.withDatabase { db ->
            suspend fun send(use: LlmUse) = f.digest.failover.request(use, db.memory(), f.client::chatJson)(f.digest.preset, "", "s", "u")
            val outer = app.resound.official.LedgerRun("0123456789abcdef", "import_training", app.resound.official.RunAction.Manual)
            kotlinx.coroutines.withContext(outer.part(2, 3)) { send(LlmUse.ImportMinutes) }
            repeat(2) { send(LlmUse.AskSuggestion) }
            send(LlmUse.Todo)
        }
        val runs = f.sent.map { it.getJSONObject("run") }
        assertEquals("""{"id":"0123456789abcdef","name":"import_training","action":"manual","stage":"part","part":2,"total":3}""", runs[0].toString())
        assertEquals(listOf("ask_suggestion", "ask_suggestion", ""), runs.drop(1).map { it.optString("name") })
        assertEquals(listOf("auto", "auto", "manual"), runs.drop(1).map { it.getString("action") })
        assertEquals(4, runs.map { it.getString("id") }.distinct().size)
    }

    /** 卡 369：点数用完后自动任务不再反复请求，直接用自己的备用模型；用户亲手点的照常发 */
    @Test fun autoRequestsStopAfterCreditsRunOutButManualOnesStillTry() = runBlocking {
        val f = Fixture()
        f.selectOfficial()
        f.settings.consentProcessors("p1")
        val auto = app.resound.official.LedgerRun("0123456789abcdef", null, app.resound.official.RunAction.Auto)
        f.code = OfficialError.InsufficientCredits
        repeat(3) { kotlinx.coroutines.withContext(auto) { f.run() } }
        assertEquals("只有第一次真的发出去", 1, f.sent.size)
        assertEquals("每次都由备用模型接着整理", 3, f.seen.count { it != OfficialLlmProvider.ID })
        f.byokFails = true
        try { kotlinx.coroutines.withContext(auto) { f.run() }; fail() } catch (e: LlmException) { assertEquals(OUT_OF_CREDITS, e.detail) }
        f.code = null
        f.run()
        assertEquals("亲手点的照常请求", 2, f.sent.size)
        assertNull(f.gate.state.value.digestStop)
        kotlinx.coroutines.withContext(auto) { f.run() }
        assertEquals("成功过一次，自动任务也恢复", 3, f.sent.size)
    }

    @Test fun officialWirePurposeForEveryCallSite() = runBlocking {
        val expected = mapOf("合并事件" to "digest", "回顾" to "review", "夜里周报" to "review", "技能" to "skill",
            "重做技能" to "skill", "导入纪要" to "topic", "技能生成" to "draft", "专题整理" to "topic",
            "手动待办" to "todo", "寻物" to "things", "微信问题识别" to "ask", "问答推荐" to "ask")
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
        assertNull(f.digest.failover.lastOfficialFallback.value)
        f.digest.failover.clear(f.providers.activeId.value)
        f.settings.setAllowCreditFallback(true)
        assertEquals("服务端选模", f.run().actualModel)
        assertEquals(listOf("/v1/trial/claim", "/v1/chat/completions"), f.requestsSeen)
    }

    @Test fun successfulFallbackNoticeSurvivesRestartAndDismissalCoversLaterBatches() = runBlocking {
        val f = Fixture()
        f.settings.consentProcessors("p1")
        f.settings.setAllowCreditFallback(true)
        f.byokFails = true
        f.run()
        val event = requireNotNull(f.digest.failover.lastOfficialFallback.value)
        assertFalse(event.dismissed)
        assertEquals(OfficialFeature.Digest, event.group)
        f.digest.failover.dismissFallback()
        f.run()
        f.settings.setAllowCreditFallback(false)
        val restored = LlmFailover(f.context, f.providers).lastOfficialFallback.value
        assertTrue(requireNotNull(restored).dismissed)
    }

    @Test fun officialPrimaryRunsWithoutFallbackPermissionAndInsufficientCreditsTriesNextProvider() = runBlocking {
        val f = Fixture()
        f.settings.consentProcessors("p1")
        f.selectOfficial()
        assertTrue(f.digest.canUseWithoutKey(f.digest.preset))
        assertTrue(f.digest.hasKey.value)
        f.code = OfficialError.InsufficientCredits
        assertEquals("byok", f.run().actualModel)
        assertNull(f.digest.failover.lastOfficialFallback.value)
        assertEquals("暂无", f.digest.failover.coolingDiagnostics())
        f.code = null
        assertEquals("服务端选模", f.run().actualModel)
        assertEquals(1, f.requestsSeen.count { it == "/v1/trial/claim" })
    }

    @Test fun lostIdentityStopsDigestAndAskUntilUserActs() = runBlocking {
        val f = Fixture()
        f.selectOfficial()
        f.settings.consentProcessors("p1")
        f.lost = true
        val failure = runCatching { f.run() }.exceptionOrNull() as LlmException
        assertEquals(LlmError.OfficialNeedsUser, failure.type)
        assertEquals(OfficialError.IdentityLost, failure.officialError)
        assertFalse(failure.type.retryable)
        val (preset, key) = f.providers.credentials()
        val ask = runCatching {
            f.client.streamChat(preset, key, JSONArray(), JSONArray(), {}, { _, _ -> })
        }.exceptionOrNull() as LlmException
        assertEquals(LlmError.OfficialNeedsUser, ask.type)
        assertEquals(OfficialError.IdentityLost, ask.officialError)
        assertTrue(f.requestsSeen.isEmpty())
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
