package app.resound.digest

import app.resound.appName
import android.app.Application
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.AppGraph
import app.resound.data.CaptureDatabase
import app.resound.data.SegmentEntity
import app.resound.data.TranscriptLineEntity
import app.resound.digest.core.DigestOutcome
import app.resound.official.OfficialLlmRequest
import app.resound.official.StrategyProvider
import app.resound.official.StrategyValues
import app.resound.official.StrategyVersion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class OfficialDigestTiming237Test {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: CaptureDatabase
    private lateinit var settings: AndroidDigestSettings
    private val client = LlmClient()
    private val requested = mutableListOf<String>()
    private val base = LocalDate.of(2026, 11, 30).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private var now = 3_600_000L
    private var elapsed = 10_000L
    private var deferred = 0
    private var beforeReply: suspend () -> Unit = {}
    private var respond: (LlmPreset, String, String) -> Unit = { _, _, _ -> }

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).allowMainThreadQueries().build()
        val officialId = OfficialLlmProvider.ID
        context.getSharedPreferences("llm-providers", 0).edit()
            .putString("saved", """[{"id":"$officialId"}]""").putString("activeId", officialId).commit()
        settings = AndroidDigestSettings(context, client)
        settings.setFailoverEnabled(false)
    }

    @After fun close() { db.close() }

    private fun runner() = DigestRunner(
        context, db.memory(), client, settings, { "测试" }, { true },
        now = { base + now }, elapsed = { elapsed }, readKey = { "" }, request = { preset, _, system, user ->
            requested += preset.id
            beforeReply()
            respond(preset, system, user)
            LlmReply("""{"events":[],"items":[]}""", 0, 0)
        },
    )

    private suspend fun line(id: Long, start: Long, end: Long) {
        db.capture().segment(SegmentEntity(id, base + start, base + end, "mic", "/fixture-$id", 0, "Done"))
        db.transcribe().insertLines(listOf(TranscriptLineEntity(id, id, base + start, base + end, "原话$id", null)))
    }

    private suspend fun interval(runner: DigestRunner) =
        runner.runOutcome(force = false, onIntervalDeferred = { deferred++ })

    @Test fun officialStrategyChangesActualBatchCountAndDoesNotEnableUserDisabledContext() = runBlocking {
        val previous = AppGraph.strategyProvider
        val outcomes = mutableListOf<String>()
        val sizes = mutableListOf<Int>()
        AppGraph.strategyProvider = StrategyProvider({ StrategyValues() }, {
            mapOf("digest" to StrategyVersion("digest-v1", "rollout", StrategyValues(
                mapOf("digest" to "策略 {{TODAY}}"), mapOf("maxBatchLines" to 2),
                mapOf("includeContext" to kotlinx.serialization.json.JsonPrimitive(true)))))
        }) { _, _, _, outcome -> outcomes += outcome }
        try {
            settings.setIncludeSituation(false)
            respond = { _, system, user ->
                assertTrue(system.startsWith("策略 " + LocalDate.now()))
                assertFalse(system.contains(SituationPrompt.RULE))
                sizes += Regex("原话[1-5]").findAll(user).count()
            }
            for (id in 1L..5L) line(id, id * 1_000, id * 1_000 + 500)
            assertEquals(DigestOutcome.Done, runner().runOutcome(force = true))
            assertEquals(listOf(2, 2, 1), sizes)
            assertEquals(listOf("empty", "empty", "empty"), outcomes)
        } finally { AppGraph.strategyProvider = previous }
    }

    @Test fun officialFailureRestoresLocalPromptAndContextOnFallback() = runBlocking {
        val previous = AppGraph.strategyProvider
        val outcomes = mutableListOf<String>()
        val prompts = mutableListOf<String>()
        AppGraph.strategyProvider = StrategyProvider({ StrategyValues() }, {
            mapOf("digest" to StrategyVersion("digest-v1", "rollout", StrategyValues(
                mapOf("digest" to "下发"), switches = mapOf("includeContext" to kotlinx.serialization.json.JsonPrimitive(false)))))
        }) { _, _, _, outcome -> outcomes += outcome }
        try {
            settings.saveCustomAll("http://localhost:8000/v1", "fixture", "")
            settings.setPreset(OfficialLlmProvider.ID)
            settings.setFailoverEnabled(true)
            settings.setIncludeSituation(true)
            respond = { preset, system, _ ->
                prompts += system
                if (preset.id == OfficialLlmProvider.ID) throw LlmException(LlmError.Server, 503)
            }
            line(1, 0, 1_000)
            assertEquals(DigestOutcome.Done, runner().runOutcome(force = true))
            assertEquals(listOf(OfficialLlmProvider.ID, "custom"), requested)
            assertTrue(prompts[0].startsWith("下发"))
            assertFalse(prompts[0].contains(SituationPrompt.RULE))
            assertTrue(prompts[1].startsWith("测试"))
            assertTrue(prompts[1].contains(SituationPrompt.RULE))
            assertEquals(listOf("upstream_error"), outcomes)
        } finally { AppGraph.strategyProvider = previous }
    }

    @Test fun builtinEvidenceFilterAndSamplingFollowActualProvider() = runBlocking {
        val old = AppGraph.strategyProvider
        val template = java.io.File("src/main/assets/prompts/digest.md").readText()
        val fingerprint = java.security.MessageDigest.getInstance("SHA-256").digest(template.toByteArray()).toHexString()
        // 卡 260 改整理模板（恢复切分标准、全覆盖、场景枚举、依据限一到三个编号）后的指纹
        assertEquals("f3e9860520ab8e1099d4ec660456376b9e4cd451b5dd82819e61553a167c1d70", fingerprint)
        val values = StrategyValues(switches = mapOf("sampling" to kotlinx.serialization.json.JsonPrimitive("deterministic")))
        val policy = StrategyProvider({ StrategyValues() }, {
            mapOf("digest" to StrategyVersion("sampling-test", "rollout", values))
        }) { _, _, _, _ -> }
        try {
            settings.saveCustomAll("http://localhost:8000/v1", "fixture", "")
            for ((index, id) in listOf(OfficialLlmProvider.ID, "custom", OfficialLlmProvider.ID).withIndex()) {
                AppGraph.strategyProvider = if (index < 2) policy else null
                settings.setPreset(id)
                val lineId = index + 1L
                line(lineId, index * 2000L, index * 2000L + 500)
                val outcome = DigestRunner(context, db.memory(), client, settings, { template }, { true },
                    now = { base + now }, readKey = { "synthetic" }, request = { preset, _, system, _ ->
                        assertEquals(id, preset.id)
                        assertEquals(index == 0, kotlin.coroutines.coroutineContext[OfficialLlmRequest]?.deterministic)
                        val expected = DigestPrompt.system(template, LocalDate.now(), context.appName)
                        assertTrue(system.contains(expected))
                        LlmReply("""{"events":[{"from":1,"to":1}],"items":[
                            {"category":"待办","who":"另一人","line":1,"content":"他人事项"},
                            {"category":"待办","who":"我","line":1,"content":"${listOf("整理书桌", "预约场地", "寄出信件")[index]}"}]}""", 0, 0)
                    }).runOutcome(force = true)
                assertEquals(DigestOutcome.Done, outcome)
                assertEquals(listOf("我"), db.memory().itemsBetween(0, Long.MAX_VALUE).first()
                    .filter { it.lineId == lineId }.map { it.who })
            }
        } finally { AppGraph.strategyProvider = old }
    }

    @Test fun shortIntervalWaitsOnlyOnceAcrossRestartAndIncludesNewLines() = runBlocking {
        // 两句跨度过了一分钟，实际说话仍不足一分钟。
        line(1, 0, 8_000); line(2, 66_000, 72_000)
        assertEquals(DigestOutcome.NothingToDo, interval(runner()))
        assertEquals(1, deferred)
        assertTrue(requested.isEmpty())
        now += 1_800_000
        line(3, 3_000_000, 3_005_000)
        assertEquals(DigestOutcome.Done, interval(runner()))
        assertEquals(1, deferred)
        assertEquals(listOf(OfficialLlmProvider.ID), requested)
        assertTrue(db.memory().undigestedLines().isEmpty())
    }

    @Test fun exactlyOneMinuteRunsAtFirstInterval() = runBlocking {
        line(1, 0, 25_000); line(2, 30_000, 65_000)
        assertEquals(DigestOutcome.Done, interval(runner()))
        assertEquals(listOf(OfficialLlmProvider.ID), requested)
        assertEquals(0, deferred)
    }

    @Test fun customModelKeepsIntervalBehaviorAndDoesNotTriggerOnOpen() = runBlocking {
        settings.saveCustomAll("http://localhost:8000/v1", "fixture", "")
        settings.setPreset("custom")
        line(1, 0, 1_000)
        val runner = runner()
        assertFalse(runner.shouldOrganizeOnForeground())
        assertEquals(DigestOutcome.Done, interval(runner))
        assertEquals(listOf("custom"), requested)
        assertEquals(0, deferred)
    }

    @Test fun timePointRunsEvenWithOneShortLine() = runBlocking {
        settings.timing.setMode(DigestMode.TimePoints)
        line(1, now - 1_000, now)
        assertEquals(DigestOutcome.Done, runner().runOutcome(force = true))
        assertEquals(listOf(OfficialLlmProvider.ID), requested)
    }

    @Test fun manualRunCanPickUpDeferredLinesImmediately() = runBlocking {
        line(1, 0, 1_000)
        val runner = runner()
        assertEquals(DigestOutcome.NothingToDo, interval(runner))
        assertEquals(DigestOutcome.Done, runner.runOutcome(force = true, manual = true))
        assertEquals(listOf(OfficialLlmProvider.ID), requested)
    }

    @Test fun foregroundRunsRecentSpeechAndDeduplicatesFromRequestStart() = runBlocking {
        val runner = runner()
        assertFalse(runner.shouldOrganizeOnForeground())
        line(1, now - 1_000, now)
        assertTrue(runner.shouldOrganizeOnForeground())

        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        beforeReply = { started.complete(Unit); release.await() }
        val first = async { runner.runOutcome(foreground = true) }
        withTimeout(5_000) { started.await() }
        assertFalse(runner.shouldOrganizeOnForeground())
        assertEquals(DigestOutcome.NothingToDo, runner.runOutcome(foreground = true))
        release.complete(Unit)
        assertEquals(DigestOutcome.Done, first.await())

        now += 2_000
        line(2, now - 1_000, now)
        elapsed += 119_999
        assertFalse(runner.shouldOrganizeOnForeground())
        assertEquals(DigestOutcome.NothingToDo, runner.runOutcome(foreground = true))
        elapsed++
        assertTrue(runner.shouldOrganizeOnForeground())
        assertEquals(DigestOutcome.Done, runner.runOutcome(foreground = true))
        assertEquals(listOf(OfficialLlmProvider.ID, OfficialLlmProvider.ID), requested)
    }

    @Test fun foregroundKeepsUncertainRequestProtectedUntilUserActs() = runBlocking {
        line(1, now - 1_000, now)
        val prefs = context.getSharedPreferences("digest-state", 0)
        prefs.edit().putString("inflight", "batch-v2:fixture").putString("inflight-lines", "1").commit()
        val runner = runner()

        assertTrue(runner.shouldOrganizeOnForeground())
        assertTrue(runner.runOutcome(foreground = true) is DigestOutcome.NeedsUser)
        assertTrue(prefs.all.keys.any { it.startsWith("held/") })
        assertTrue(requested.isEmpty())
        assertEquals(DigestOutcome.Done, runner.runOutcome(force = true, manual = true))
        assertFalse(prefs.contains("inflight"))
    }
}
