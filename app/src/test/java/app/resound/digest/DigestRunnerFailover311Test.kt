package app.resound.digest

import android.app.Application
import android.content.Context
import androidx.room.Room
import app.resound.data.CaptureDatabase
import app.resound.data.SegmentEntity
import app.resound.data.TranscriptLineEntity
import app.resound.data.testSql
import app.resound.diagnostics.LlmDiagnostics
import app.resound.digest.core.DigestOutcome
import app.resound.official.OfficialError
import app.resound.official.OfficialLlmRequest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class DigestRunnerFailover311Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val state get() = context.getSharedPreferences("digest-state", 0)
    private lateinit var db: CaptureDatabase
    private lateinit var settings: AndroidDigestSettings
    private lateinit var backup: LlmPreset
    private val client = LlmClient()
    private val calls = mutableListOf<Pair<String, String>>()
    private val unknown = DigestOutcome.NeedsUser("有一批整理未收到确定结果，可点“重试整理”重新请求")

    @Before fun setup() {
        listOf("digest", "digest-state", "llm-providers", "llm-batch-budget").forEach {
            context.getSharedPreferences(it, 0).edit().clear().commit()
        }
        val providers = AndroidLlmProviders(context, client, object : ProviderKeys {
            private val keys = mutableMapOf<String, String>()
            override fun has(id: String) = id in keys
            override fun read(id: String) = keys[id].orEmpty()
            override fun write(id: String, key: String) { keys[id] = key }
            override fun remove(id: String) { keys.remove(id) }
        })
        fun save(model: String) = providers.saveNow(null, null, model, "https://fixture.invalid/v1", model, "fixture", "", "")
        save("primary")
        backup = providers.credentials(save("backup")).first
        settings = AndroidDigestSettings(context, client, providers)
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
    }

    @After fun close() = db.close()

    private suspend fun seed(count: Int = 1, text: String = "合成") {
        db.capture().segment(SegmentEntity(1, 0, 50_000, "mic", "/fixture", 0, "Done"))
        db.transcribe().insertLines((1L..count.toLong()).map { i ->
            TranscriptLineEntity(i, 1, i * 1000, i * 1000 + 500, text, null)
        })
    }

    private fun runner(failure: (String, Int) -> LlmException?) = replying { model, size ->
        failure(model, size)?.let { throw it }
        LlmReply("""{"events":[{"from":1,"to":$size,"title":"合成事件"}],"items":[]}""", 1, 1)
    }

    private fun replying(reply: (String, Int) -> LlmReply) =
        DigestRunner(context, db.memory(), client, settings, { "合成" }, { true }, now = { 3_600_000 },
            request = { p, _, _, _ ->
                val id = checkNotNull(state.getString("inflight", null))
                assertEquals(app.resound.official.OfficialFeature.Digest, currentCoroutineContext()[OfficialLlmRequest]?.feature)
                val size = checkNotNull(state.getString("inflight-lines", null)).split(',').size
                calls += p.model to id
                reply(p.model, size)
            })

    private fun addBackup(model: String): LlmPreset = settings.providers.run {
        credentials(saveNow(null, null, model, backup.baseUrl, model, "fixture", "", "")).first
    }

    @Test fun backupsThatNeedResizingDoNotBlockSameCapacityCandidateBeyondShortlist() = runBlocking {
        seed(40, "合".repeat(550))
        val second = addBackup("second")
        val third = addBackup("third")
        listOf(backup, second).forEach { settings.batchBudget.failed(it, shrink = true) }
        val digest = runner { model, _ -> if (model == "primary") LlmException(LlmError.TooSlow, silent = true) else null }

        assertEquals(DigestOutcome.Done, digest.runOutcome())
        assertEquals(listOf("primary", third.model), calls.map { it.first })
        assertEquals(1, calls.map { it.second }.distinct().size)
        assertEquals(1, db.redoData().events(0, 50_000).size)
        assertEquals(backup.id, settings.failover.expected(settings.preset).id)
        assertEquals("模型长时间没有响应", settings.failover.latestSwitch.value?.reason)
    }

    @Test fun stopsAfterThreeSentRequestsEvenWithAnotherReadyBackup() = runBlocking {
        seed()
        val second = addBackup("second")
        addBackup("third")
        val digest = runner { model, _ ->
            when (model) {
                "primary" -> LlmException(LlmError.TooSlow, silent = true)
                backup.model, second.model -> LlmException(LlmError.Server, 503)
                else -> null
            }
        }

        assertEquals(unknown, digest.runOutcome())
        assertEquals(unknown, digest.runOutcome())
        assertEquals(listOf("primary", backup.model, second.model), calls.map { it.first })
        assertEquals(1, calls.map { it.second }.distinct().size)
    }

    @Test fun deletedLinesAreNotSentToBackup() = runBlocking {
        seed()
        val digest = runner { model, _ ->
            if (model == "primary") runBlocking { db.privacy().deleteLine(1) }
            LlmException(LlmError.TooSlow, silent = true)
        }
        assertEquals(DigestOutcome.Done, digest.runOutcome())
        assertEquals(listOf("primary"), calls.map { it.first })
        assertFalse(state.contains("inflight"))
    }

    @Test fun malformedBackupBodyIsCountedAgainstTheModelThatReturnedIt() = runBlocking {
        seed()
        fun failures() = DigestHealthLog.summary(DigestHealthLog.rows(context).value)
            .associate { (model, totals) -> model to totals.formatFailures }
        val before = failures()
        val digest = replying { model, _ ->
            if (model == "primary") throw LlmException(LlmError.TooSlow, silent = true)
            LlmReply("not-json", 1, 1)
        }
        assertTrue(digest.runOutcome() is DigestOutcome.Retryable)
        assertEquals(listOf("primary", backup.model), calls.map { it.first })
        val after = failures()
        assertEquals(before["primary"] ?: 0, after["primary"] ?: 0)
        assertEquals((before[backup.model] ?: 0) + 1, after[backup.model])
    }

    @Test fun silentTimeoutKeepsBatchIdentityAndCommitsOnceEvenWhenBudgetShrinks() = runBlocking {
        seed(40, "合".repeat(550))
        val digest = runner { model, _ -> if (model == "primary") LlmException(LlmError.TooSlow, silent = true) else null }
        assertEquals(DigestOutcome.Done, digest.runOutcome())
        assertEquals(DigestOutcome.NothingToDo, digest.runOutcome())
        assertEquals(listOf("primary", "backup"), calls.map { it.first })
        assertEquals(calls.first().second, calls.last().second)
        assertEquals(1, db.redoData().events(0, 50_000).size)
        assertTrue(db.memory().pendingDigests().isEmpty())
        assertFalse(state.all.keys.any { it == "inflight" || it.startsWith("held/") })
        assertEquals(backup.id, settings.failover.expected(settings.preset).id)
        assertEquals("模型长时间没有响应", settings.failover.latestSwitch.value?.reason)
        assertTrue(LlmDiagnostics(context).state().getString("switch", "").orEmpty().contains("模型长时间没有响应"))
    }

    @Test fun partialTimeoutSplitsFirstAndSwitchesOnlyAtMinimum() = runBlocking {
        seed(40)
        val sizes = mutableListOf<Int>()
        val digest = runner { model, size ->
            sizes += size
            if (model == "primary") LlmException(LlmError.TooSlow) else null
        }
        assertEquals(DigestOutcome.Done, digest.runOutcome())
        assertEquals(listOf(40, 20, 20, 20), sizes)
        assertEquals(listOf("primary", "primary", "backup", "backup"), calls.map { it.first })
        assertEquals(calls[1].second, calls[2].second)
        assertEquals(3, calls.map { it.second }.distinct().size)
    }

    @Test fun interruptedSplitDoesNotResubmitTimedOutParent() = runBlocking {
        seed(40)
        val sizes = mutableListOf<Int>()
        val digest = runner { _, size ->
            sizes += size
            if (size == 40) LlmException(LlmError.TooSlow) else LlmException(LlmError.Format)
        }
        assertTrue(digest.runOutcome() is DigestOutcome.Retryable)
        val resumed = runner { _, size -> sizes += size; null }
        assertEquals(DigestOutcome.Done, resumed.runOutcome())
        assertEquals(listOf(40, 20, 20, 20), sizes)
        assertEquals(calls[1].second, calls[2].second)
    }

    @Test fun singleLineTruncationCanSwitch() = runBlocking {
        seed()
        val digest = runner { model, _ -> if (model == "primary") LlmException(LlmError.Truncated, truncated = true) else null }
        assertEquals(DigestOutcome.Done, digest.runOutcome())
        assertEquals(listOf("primary", "backup"), calls.map { it.first })
    }

    @Test fun gatewayTimeoutUsesBackup() = runBlocking {
        seed()
        val digest = runner { model, _ -> if (model == "primary") LlmException(LlmError.Server, 504) else null }
        assertEquals(DigestOutcome.Done, digest.runOutcome())
        assertEquals(listOf("primary", "backup"), calls.map { it.first })
        assertEquals("模型长时间没有响应", settings.failover.latestSwitch.value?.reason)
    }

    @Test fun backupFailureCannotReleaseUnknownPrimaryRequest() = runBlocking {
        seed()
        val digest = runner { model, _ ->
            if (model == "primary") LlmException(LlmError.Server, 408) else LlmException(LlmError.Server, 503)
        }
        assertEquals(unknown, digest.runOutcome())
        assertEquals(unknown, digest.runOutcome())
        assertEquals(listOf("primary", "backup"), calls.map { it.first })
        assertEquals(calls.first().second, calls.last().second)
        assertEquals(1, db.memory().undigestedCount())
    }

    @Test fun interruptedCommitReplaysOnlyBackupReply() = runBlocking {
        seed()
        db.testSql.execSQL("CREATE TRIGGER fail_clear BEFORE DELETE ON digest_pending BEGIN SELECT RAISE(ABORT, 'fixture'); END")
        val digest = runner { model, _ -> if (model == "primary") LlmException(LlmError.TooSlow, silent = true) else null }
        assertTrue(digest.runOutcome() is DigestOutcome.Retryable)
        assertEquals(calls.first().second, db.memory().pendingDigests().single().id)
        assertTrue(db.redoData().events(0, 50_000).isEmpty())
        db.testSql.execSQL("DROP TRIGGER fail_clear")
        assertEquals(DigestOutcome.Done, runner { _, _ -> error("不应重发") }.runOutcome())
        assertEquals(listOf("primary", "backup"), calls.map { it.first })
        assertEquals(1, db.redoData().events(0, 50_000).size)
        assertTrue(db.memory().pendingDigests().isEmpty())
    }

    private suspend fun assertHeld(failure: LlmException) {
        seed(40)
        val digest = runner { _, _ -> failure }
        assertEquals(unknown, digest.runOutcome())
        assertEquals(unknown, digest.runOutcome())
        assertEquals(listOf("primary"), calls.map { it.first })
        assertEquals(40, db.memory().undigestedCount())
    }

    @Test fun disabledKeepsWholeBatchForConsent() = runBlocking {
        settings.failover.setEnabled(false)
        assertHeld(LlmException(LlmError.TooSlow))
    }

    private suspend fun cool(model: LlmPreset) {
        settings.failover.chat("整理", model, "fixture", "s", "u", { p, _, _, _ ->
            if (p.id == model.id) throw LlmException(LlmError.Server, 503)
            LlmReply("{}", 1, 1)
        })
    }

    @Test fun coolingBackupIsNotRetriedAfterTimeout() = runBlocking {
        cool(backup)
        assertHeld(LlmException(LlmError.TooSlow, silent = true))
    }

    @Test fun coolingBackupsDoNotHideReadyCandidate() = runBlocking {
        seed()
        cool(backup)
        cool(addBackup("second"))
        val ready = addBackup("third")
        val digest = runner { model, _ -> if (model == "primary") LlmException(LlmError.TooSlow, silent = true) else null }
        assertEquals(DigestOutcome.Done, digest.runOutcome())
        assertEquals(listOf("primary", "third"), calls.map { it.first })
        assertEquals(ready.id, settings.failover.expected(settings.preset).id)
    }

    @Test fun networkStillRequiresConsent() = runBlocking { assertHeld(LlmException(LlmError.Network)) }
    @Test fun officialNetworkStillRequiresConsent() = runBlocking { assertHeld(OfficialError.Network.toLlmException()) }
}
