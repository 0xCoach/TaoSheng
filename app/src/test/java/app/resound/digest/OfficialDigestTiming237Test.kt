package app.resound.digest

import android.app.Application
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.data.CaptureDatabase
import app.resound.data.SegmentEntity
import app.resound.data.TranscriptLineEntity
import app.resound.digest.core.DigestOutcome
import kotlinx.coroutines.CompletableDeferred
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
        now = { base + now }, elapsed = { elapsed }, readKey = { "" }, request = { preset, _, _, _ ->
            requested += preset.id
            beforeReply()
            LlmReply("""{"events":[],"items":[]}""", 0, 0)
        },
    )

    private suspend fun line(id: Long, start: Long, end: Long) {
        db.capture().segment(SegmentEntity(id, base + start, base + end, "mic", "/fixture-$id", 0, "Done"))
        db.transcribe().insertLines(listOf(TranscriptLineEntity(id, id, base + start, base + end, "原话$id", null)))
    }

    private suspend fun interval(runner: DigestRunner) =
        runner.runOutcome(force = false, onIntervalDeferred = { deferred++ })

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
        assertTrue(prefs.contains("inflight"))
        assertTrue(requested.isEmpty())
        assertEquals(DigestOutcome.Done, runner.runOutcome(force = true, manual = true))
        assertFalse(prefs.contains("inflight"))
    }
}
