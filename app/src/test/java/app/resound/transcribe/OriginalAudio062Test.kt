package app.resound.transcribe

import app.resound.testing.cancelAndWait
import app.resound.data.testSql
import android.app.Application
import android.content.Context
import androidx.room.Room
import app.resound.data.*
import app.resound.search.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class OriginalAudio062Test {
    private val context get() = RuntimeEnvironment.getApplication() as Context
    private lateinit var db: CaptureDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var repo: LocalOriginalAudio
    private lateinit var directory: File
    private val day = 86_400_000L
    private val now = 20 * day
    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries()
            .addCallback(SearchIndex.callback).build()
        directory = File(context.cacheDir, "original062").apply { mkdirs() }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val prefs = context.getSharedPreferences("original062", 0)
        prefs.edit().clear().commit()
        repo = LocalOriginalAudio(db, prefs, scope, playback = PlaybackCaptureHold(scope, {}), now = { now })
    }
    @After fun close() { scope.cancelAndWait(); db.close(); directory.deleteRecursively() }
    private suspend fun segment(id: Long, age: Int, status: String = "Done", processed: Boolean = true, source: String = "mic"): File {
        val file = File(directory, "$id.ogg").apply { writeBytes(ByteArray(10)) }
        db.capture().segment(SegmentEntity(id, now - age * day, now - age * day + 1000, source, file.path, 10,
            status, completedAt = if (status == "Pending") null else now - age * day, voiceprintProcessedAt = if (processed) now else null))
        return file
    }
    private suspend fun event(id: Long = 1, age: Int = 4, starred: Boolean = false): Long = db.memory().insertEvent(
        MemoryEventEntity(id, now - age * day, now - age * day + 1000, "会议", "旧标题", "旧摘要", "[\"旧要点\"]", "[]",
            null, null, null, false, createdAt = now, model = "test", starred = starred))

    @Test fun heldSummaryPagesExpiredSegmentsWithoutCountingSameDayTwice() = runBlocking {
        val pages = mutableListOf<Int>()
        repo = LocalOriginalAudio(db, context.getSharedPreferences("original062", 0), scope,
            playback = PlaybackCaptureHold(scope, {}), now = { now },
            protection = { ids -> pages += ids.size; ids }, keepChannels = { listOf("测试") })
        db.push().transaction {
            for (id in 1L..260L) segment(id, if (id == 260L) 12 else 11)
        }
        repo.refreshHeld()
        assertEquals(listOf(256, 4), pages)
        assertEquals(260, repo.heldSummary.value.segments)
        assertEquals(2, repo.heldSummary.value.days)
        assertEquals(2600L, repo.heldSummary.value.bytes)
    }

    @Test fun card214HoldsExpiredAndReleasePreservesPendingAndManualPreviewCounts() = runBlocking {
        val held = segment(1, 11); val pending = segment(2, 11, "Pending")
        val fresh = segment(3, 1)
        repo = LocalOriginalAudio(db, context.getSharedPreferences("original062", 0), scope,
            playback = PlaybackCaptureHold(scope, {}), now = { now }, protection = { setOf(1, 2, 3) }, keepChannels = { listOf("S3") })
        assertEquals(0, repo.cleanup().segments); assertTrue(held.exists())
        assertEquals(1, repo.heldSummary.value.segments); assertTrue(repo.heldSummary.value.remind)
        assertEquals(2, repo.previewClear(true).unpushed)
        assertEquals(1, repo.releaseHeld().segments); assertFalse(held.exists())
        assertTrue(pending.exists()); assertTrue(fresh.exists()); assertEquals(0, repo.heldSummary.value.segments)
        assertEquals(1, repo.clear(true).unpushed); assertFalse(fresh.exists())
    }

    @Test fun waitingForUploadCheckDoesNotHoldTheDeletionLockAndRechecksBeforeDeleting() = runBlocking {
        val starredMeanwhile = segment(1, 11); val expired = segment(2, 12)
        val lock = kotlinx.coroutines.sync.Mutex()
        val asked = CompletableDeferred<Unit>(); val uploaded = CompletableDeferred<Unit>()
        repo = LocalOriginalAudio(db, context.getSharedPreferences("original062", 0), scope,
            guard = { block -> lock.lock(); try { block(emptySet()) } finally { lock.unlock() } },
            playback = PlaybackCaptureHold(scope, {}), now = { now },
            protection = { asked.complete(Unit); uploaded.await(); emptySet() }, keepChannels = { listOf("测试") })
        val cleaning = async(Dispatchers.IO) { repo.cleanup() }
        withTimeout(5000) { asked.await() }
        assertTrue(lock.tryLock()); lock.unlock() // 用户这时删除不用等上传。
        event(age = 11, starred = true)
        uploaded.complete(Unit)
        assertEquals(1, withTimeout(5000) { cleaning.await() }.segments)
        assertTrue(starredMeanwhile.exists()); assertFalse(expired.exists())
    }

    @Test fun usageTracksMovingAndDeletingStarsAndSameDayReferences() = runBlocking {
        segment(1,4); segment(2,4); segment(3,6)
        assertEquals(AudioUsage(30,0,2,0),repo.usage().first())
        event(age=4,starred=true)
        assertEquals(20L,repo.usage().first().starredBytes)
        db.testSql.execSQL("UPDATE memory_events SET startAt=startAt-?, endAt=endAt-? WHERE id=1",arrayOf(2*day,2*day))
        assertEquals(10L,repo.usage().first().starredBytes)
        db.testSql.execSQL("DELETE FROM memory_events WHERE id=1")
        assertEquals(0L,repo.usage().first().starredBytes)
        repo.clearRange(now-4*day,now-4*day,true)
        assertEquals(AudioUsage(10,0,1,0),repo.usage().first())
    }

    @Test fun retentionProtectsRecentStarredAndPending() = runBlocking {
        val recent = segment(1, 2); val expired = segment(2, 4)
        val starred = segment(3, 5); event(age = 5, starred = true)
        val pending = segment(4, 6, "Pending"); val voice = segment(5, 7, processed = false)
        assertEquals(3, repo.retentionDays.value)
        assertEquals(1, repo.cleanup().segments)
        assertFalse(expired.exists()); listOf(recent, starred, pending, voice).forEach { assertTrue(it.exists()) }
    }
    @Test fun shorteningCleansImmediatelyAndLengtheningDoesNot() = runBlocking {
        val file = segment(1, 2)
        repo.setRetentionDays(7)
        assertTrue(file.exists())
        repo.setRetentionDays(1)
        scope.coroutineContext[Job]!!.children.toList().joinAll()
        assertFalse(file.exists())
        assertEquals(1, context.getSharedPreferences("original062", 0).getInt("originalRetentionDays", 0))
    }
    @Test fun previewAndClearAgreeAndKeepStarredAndPending() = runBlocking {
        segment(1, 4); val star = segment(2, 5); event(age = 5, starred = true)
        val pending = segment(3, 6, "Pending")
        val preview = repo.previewClear(false)
        assertEquals(setOf(1L, 2L, 3L), repo.available(setOf(1, 2, 3)))
        assertEquals(preview, repo.clear(false))
        assertTrue(star.exists()); assertTrue(pending.exists())
        assertEquals("Done", db.transcribe().segment(1).status)
        assertNotNull(db.memory().event(1)); assertNull(repo.locate(1))
        assertEquals(1, repo.clear(true).segments)
    }
    @Test fun clearRangeOnlyRemovesAudioInsideRange() = runBlocking {
        val old = segment(1, 6); val mid = segment(2, 4); val fresh = segment(3, 2)
        val from = now - 5 * day; val until = now - 3 * day
        assertEquals(repo.previewClearRange(from, until, false), repo.clearRange(from, until, false))
        assertTrue(old.exists()); assertFalse(mid.exists()); assertTrue(fresh.exists())
    }
    @Test fun usageLocateAndTrimSupportImportedAudioWithoutChangingItsRetention() = runBlocking {
        val imported = segment(1, 8, source = "import"); event(age = 8, starred = true)
        segment(2, 4)
        assertEquals(AudioUsage(20, 10, 2, 0), repo.usage().first())
        assertEquals(imported, repo.locate(1)!!.file)
        assertEquals(1, repo.previewTrim(1).segments)
        repo.cleanup(); assertTrue(imported.exists())
        assertEquals(10L, repo.usage().first().bytes)
    }
    @Test fun playbackIsIdempotentAndScopeCancellationReleases() = runBlocking {
        val calls = mutableListOf<Boolean>()
        val hold = PlaybackCaptureHold(scope, calls::add)
        hold.begin(); hold.begin(); hold.end(); hold.end()
        assertEquals(listOf(true, false), calls)
        hold.begin(); scope.cancel()
        assertEquals(listOf(true, false, true, false), calls)
    }
    @Test fun playbackTimeoutReleasesCapture() = runBlocking {
        val calls = mutableListOf<Boolean>()
        val hold = PlaybackCaptureHold(this, calls::add, 10)
        hold.begin(); delay(30); hold.end()
        assertEquals(listOf(true, false), calls)
    }
    @Test fun editsPreserveFirstOriginalRestoreAndRefreshSearchAndEmbedding() = runBlocking {
        event()
        val store = EmbeddingStore(db)
        store.save(store.pending("fake").single(), "fake", floatArrayOf(1f, 0f))
        db.memory().editEvent(1, "新标题", "新摘要", "[\"新要点\"]", now)
        assertEquals("旧标题", db.memory().event(1)!!.originalTitle)
        assertEquals("新标题\n新摘要\n[\"新要点\"]", store.pending("fake").single().text)
        db.testSql.query("SELECT rowid FROM events_fts WHERE events_fts MATCH '新标'").use {
            assertTrue(it.moveToFirst()); assertEquals(1L, it.getLong(0))
        }
        db.memory().editEvent(1, "再次修改", "摘要二", "[]", now + 1)
        assertEquals("旧标题", db.memory().event(1)!!.originalTitle)
        db.memory().restoreEvent(1)
        val restored = db.memory().event(1)!!
        assertEquals("旧标题", restored.title); assertEquals("旧摘要", restored.summary)
        assertEquals("[\"旧要点\"]", restored.pointsJson)
        assertNull(restored.editedAt); assertNull(restored.originalTitle)
        assertNull(restored.originalSummary); assertNull(restored.originalPointsJson)
    }
    @Test fun version19MigratesKeepingExistingEvents() = runBlocking {
        val name = "migration062.db"; context.deleteDatabase(name)
        val schema = JSONObject(File("../shared/schemas/app.resound.data.CaptureDatabase/19.json").readText()).getJSONObject("database")
        context.openOrCreateDatabase(name, 0, null).use { old ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                fun sql(s: String) = s.replace("\u0024{TABLE_NAME}", entity.getString("tableName"))
                old.execSQL(sql(entity.getString("createSql")))
                val indices = entity.optJSONArray("indices") ?: org.json.JSONArray()
                for (j in 0 until indices.length()) old.execSQL(sql(indices.getJSONObject(j).getString("createSql")))
            }
            val queries = schema.getJSONArray("setupQueries")
            for (i in 0 until queries.length()) old.execSQL(queries.getString(i))
            old.execSQL("INSERT INTO memory_events (id,startAt,endAt,scene,title,summary,pointsJson,peopleJson,important,createdAt,model) VALUES (1,1,2,'会议','旧标题','旧摘要','[]','[]',0,1,'test')")
            old.version = 19
        }
        val migrated = Room.databaseBuilder(context, CaptureDatabase::class.java, name).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries()
            .addMigrations(*CaptureDatabase.MIGRATIONS).build()
        try {
            assertEquals(CaptureDatabase.VERSION, migrated.testSql.version)
            val row = migrated.memory().event(1)!!
            assertEquals("旧标题", row.title); assertNull(row.editedAt); assertNull(row.originalTitle)
            migrated.memory().editEvent(1, "新标题", "新摘要", "[]", now)
            assertEquals("旧标题", migrated.memory().event(1)!!.originalTitle)
        } finally { migrated.close(); context.deleteDatabase(name) }
    }
}
