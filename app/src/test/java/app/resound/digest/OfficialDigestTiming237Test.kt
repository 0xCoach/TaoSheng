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
    private var reply: (String) -> String = { """{"events":[],"items":[]}""" }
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
            LlmReply(reply(user), 0, 0)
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
        // 内置模板的规则和 JSON 示例一起校验。
        assertEquals("7fdbc5889750e839127193d90e1280d9e2c5535529abb073c2640082aa61551f", fingerprint)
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

    private val requestSizes = mutableListOf<Int>()
    private fun countLines() {
        reply = { user ->
            val n = Regex("原话\\d+").findAll(user).count()
            requestSizes += n
            """{"events":[{"from":1,"to":$n,"scene":"其他","title":"标题","summary":"摘要"}],"items":[]}"""
        }
    }

    @Test fun waitingImportDoesNotHoldPhoneOrJoinSmallSessions() = runBlocking {
        val id = db.imports().insert(app.resound.importer.ImportRecordRow(pendingId = "test", fileName = "合成", kind = "Normal",
            startAt = base, endAt = base + now, byChannel = false, ingestComplete = true, speakersReady = true))
        now = 100 * 60_000L
        line(1, 0, 1000); line(2, 50 * 60_000L, 50 * 60_000L + 1000); line(3, 20 * 60_000L, 20 * 60_000L + 1000)
        db.transcribe().update(db.transcribe().segment(2).copy(importRecordId = id))
        countLines()
        interval(runner())
        assertEquals(listOf(2), requestSizes)
        assertTrue(db.memory().undigestedLines().isEmpty())
        // 文件不再等日常整理凑批，仍留给独立导入任务。
        assertEquals(listOf(2L), db.imports().availableLines(id).filter { it.digestedAt == null }.map { it.id })
        assertEquals(id, db.imports().pending().single().id)
    }

    @Test fun fewLinesAreHeldForUpToAnHourAcrossRestarts() = runBlocking {
        countLines()
        val spoken = now
        line(1, spoken - 8_000, spoken); line(2, spoken + 30_000, spoken + 40_000)
        now = spoken + 30 * 60_000
        assertEquals(DigestOutcome.NothingToDo, interval(runner()))
        assertEquals(1, deferred)
        assertTrue(requested.isEmpty())
        // 半小时后又说了几句，和前面攒着的合成一次
        line(3, now, now + 5_000)
        now = spoken + 60 * 60_000
        assertEquals(DigestOutcome.Done, interval(runner()))
        assertEquals(1, deferred)
        assertEquals(listOf(3), requestSizes)
        assertTrue(db.memory().undigestedLines().isEmpty())
    }

    @Test fun enoughLinesRunAtFirstInterval() = runBlocking {
        countLines()
        for (id in 1L..50L) line(id, now - 60_000 + id * 1_000, now - 60_000 + id * 1_000 + 500)
        now += 15 * 60_000
        assertEquals(DigestOutcome.Done, interval(runner()))
        assertEquals(listOf(OfficialLlmProvider.ID), requested)
        assertEquals(0, deferred)
    }

    @Test fun shortConversationsShareOneRequestButDaysAndLongOnesStaySeparate() = runBlocking {
        countLines()
        val text = "字".repeat(470)
        suspend fun talk(ids: LongRange, start: Long, pad: String) = ids.forEachIndexed { i, id ->
            db.capture().segment(SegmentEntity(id, base + start + i * 1_000, base + start + i * 1_000 + 500, "mic", "/fixture-$id", 0, "Done"))
            db.transcribe().insertLines(listOf(TranscriptLineEntity(id, id, base + start + i * 1_000, base + start + i * 1_000 + 500, "原话$id$pad", null)))
        }
        val hour = 3_600_000L
        talk(1L..3L, 8 * hour, "，")
        talk(4L..6L, 9 * hour, "，")
        talk(7L..26L, 10 * hour, text) // 一万字的长对话，单独一批
        talk(27L..28L, 11 * hour, "，")
        talk(29L..30L, 32 * hour, "，") // 第二天
        now = 40 * hour
        assertEquals(DigestOutcome.Done, interval(runner()))
        assertEquals(listOf(6, 20, 2, 2), requestSizes)
    }

    @Test fun customModelKeepsIntervalBehavior() = runBlocking {
        settings.saveCustomAll("http://localhost:8000/v1", "fixture", "")
        settings.setPreset("custom")
        line(1, 0, 1_000)
        val runner = runner()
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
        line(1, now - 15 * 60_000, now - 14 * 60_000)
        val runner = runner()
        assertEquals(DigestOutcome.NothingToDo, interval(runner))
        assertEquals(DigestOutcome.Done, runner.runOutcome(force = true, manual = true))
        assertEquals(listOf(OfficialLlmProvider.ID), requested)
    }

    @Test fun uncertainRequestStaysProtectedUntilUserActs() = runBlocking {
        line(1, 0, 1_000)
        val prefs = context.getSharedPreferences("digest-state", 0)
        prefs.edit().putString("inflight", "batch-v2:fixture").putString("inflight-lines", "1").commit()
        val runner = runner()

        assertTrue(interval(runner) is DigestOutcome.NeedsUser)
        assertTrue(prefs.all.keys.any { it.startsWith("held/") })
        assertTrue(requested.isEmpty())
        assertEquals(DigestOutcome.Done, runner.runOutcome(force = true, manual = true))
        assertFalse(prefs.contains("inflight"))
    }
}
