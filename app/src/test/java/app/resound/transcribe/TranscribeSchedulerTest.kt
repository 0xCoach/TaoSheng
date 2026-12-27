package app.resound.transcribe

import app.resound.testing.cancelAndWait
import app.resound.testing.closeTestWork
import app.resound.testing.startTestWork
import app.resound.data.observeSegments
import kotlinx.datetime.toKotlinLocalDate
import app.resound.data.complete
import android.app.Application
import android.content.Context
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class TranscribeSchedulerTest {
    private lateinit var context: Context
    private lateinit var manager: WorkManager
    private class Settings : TranscribeSettings {
        override val hasKey = MutableStateFlow(false)
        override val intervalMinutes = MutableStateFlow(30)
        override val wifiOnly = MutableStateFlow(true)
        override fun saveKey(key: String) { hasKey.value = true }
        override fun clearKey() { hasKey.value = false }
        override fun setIntervalMinutes(minutes: Int) { intervalMinutes.value = minutes }
        override fun setWifiOnly(value: Boolean) { wifiOnly.value = value }
        override suspend fun test() = Result.success("测试")
    }
    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        startTestWork(context)
        manager = WorkManager.getInstance(context)
    }
    @After fun close() { closeTestWork() }
    @Test fun playbackSkippedStaysOutOfQueueAndManualOverrideRequeues() = runBlocking {
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, app.resound.data.CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val audio = java.io.File.createTempFile("playback-test", ".ogg", context.cacheDir).apply { writeBytes(byteArrayOf(1)) }
        try {
            db.capture().segment(app.resound.data.SegmentEntity(id = 1, startAt = 1, endAt = 10_001, sourceId = "mic", path = audio.path, sizeBytes = 1,
                status = "SkippedPlayback", completedAt = 10_001, playbackMillis = 9_000))
            assertTrue(db.transcribe().candidates(Long.MAX_VALUE).isEmpty())
            val settings = Settings()
            val repository = RoomTranscriptRepository(context, db.transcribe(), settings, TranscribeScheduler(context, settings), scope, app.resound.platform.SystemZone, app.resound.platform.SystemNow, Dispatchers.IO)
            repository.applyPlaybackAction(1, PlaybackTranscriptAction.QueueTranscription)
            withTimeout(3000) { db.transcribe().observeSegments().first { it.single().status == "Pending" } }
            assertEquals(1, db.transcribe().candidates(Long.MAX_VALUE).size)
            assertNull(db.transcribe().segment(1).completedAt)
            assertEquals(9_000L, db.transcribe().segment(1).playbackMillis)
            withTimeout(3000) { while (manager.getWorkInfosForUniqueWork(TranscribeScheduler.IMMEDIATE).get().isEmpty()) delay(20) }
            assertEquals(1, db.transcribe().segment(1).playbackDigest)
            Unit
        } finally { scope.cancelAndWait(); db.close(); audio.delete() }
    }
    @Test fun queueWithDigestRequeuesAndWritesIntent() = runBlocking {
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, app.resound.data.CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val audio = java.io.File.createTempFile("playback-digest-two", ".ogg", context.cacheDir).apply { writeBytes(byteArrayOf(1)) }
        try {
            db.capture().segment(app.resound.data.SegmentEntity(id = 1, startAt = 1, endAt = 10_001, sourceId = "mic", path = audio.path, sizeBytes = 1,
                status = "SkippedPlayback", completedAt = 10_001, playbackMillis = 9_000))
            val settings = Settings()
            val repository = RoomTranscriptRepository(context, db.transcribe(), settings, TranscribeScheduler(context, settings), scope, app.resound.platform.SystemZone, app.resound.platform.SystemNow, Dispatchers.IO)
            repository.applyPlaybackAction(1, PlaybackTranscriptAction.QueueWithDigest)
            withTimeout(3000) { db.transcribe().observeSegments().first { it.single().status == "Pending" } }
            assertEquals(2, db.transcribe().segment(1).playbackDigest)
            assertEquals(1, db.transcribe().candidates(Long.MAX_VALUE).size)
        } finally { scope.cancelAndWait(); db.close(); audio.delete() }
    }
    @Test fun repositoryPublishesAndResetsRealRoundProgress() = runBlocking {
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, app.resound.data.CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver())
            .allowMainThreadQueries().build()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        try {
            val settings = Settings()
            val repository = RoomTranscriptRepository(context, db.transcribe(), settings, TranscribeScheduler(context, settings), scope, app.resound.platform.SystemZone, app.resound.platform.SystemNow, Dispatchers.IO)
            repository.updateProgress(3, 1)
            withTimeout(3000) { repository.queue.first { it.runTotal == 3 && it.runDone == 1 } }
            repository.updateState(1000, "测试错误")
            val state = withTimeout(3000) { repository.queue.first { it.lastRunAt == 1000L } }
            assertEquals(3, state.runTotal); assertEquals(1, state.runDone)
            repository.updateProgress(0, 0)
            withTimeout(3000) { repository.queue.first { it.runTotal == 0 && it.runDone == 0 } }
            Unit
        } finally { job.cancelAndJoin(); db.close() }
    }
    @Test fun correctedClockRequeuesOnlyFutureBatch() = runBlocking {
        val name = TranscribeScheduler.BATCH_TAG
        val old = OneTimeWorkRequestBuilder<TranscribeWork>().addTag(name)
            .setInitialDelay(365, java.util.concurrent.TimeUnit.DAYS).build()
        manager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, old).result.get()
        val scheduler = TranscribeScheduler(context, Settings())
        val now = System.currentTimeMillis()
        scheduler.recoverClock(now)
        val batch = manager.getWorkInfosForUniqueWork(name).get().single { !it.state.isFinished }
        assertNotEquals(old.id, batch.id)
        assertTrue(name in batch.tags)
        assertEquals(NetworkType.UNMETERED, batch.constraints.requiredNetworkType)
        scheduler.recoverClock(now)
        assertEquals(batch.id, manager.getWorkInfosForUniqueWork(name).get().single { !it.state.isFinished }.id)
    }

    @Test fun localScheduleDoesNotRequireNetwork() {
        val settings=AndroidTranscribeSettings(context)
        settings.setSource(TranscribeSource.Local)
        TranscribeScheduler(context,settings).schedule()
        assertEquals(NetworkType.NOT_REQUIRED,manager.getWorkInfosForUniqueWork(TranscribeScheduler.PIPELINE_PERIODIC).get().single().constraints.requiredNetworkType)
    }
    @Test fun periodicOpportunityIsFifteenMinutesAndIndependentOfNetworkSettings() {
        val settings = Settings()
        val scheduler = TranscribeScheduler(context, settings)
        val before = System.currentTimeMillis()
        scheduler.schedule()
        val first = manager.getWorkInfosForUniqueWork(TranscribeScheduler.PIPELINE_PERIODIC).get().single()
        assertEquals(NetworkType.NOT_REQUIRED, first.constraints.requiredNetworkType)
        assertTrue(first.nextScheduleTimeMillis >= before + 15 * 60_000)
        settings.setIntervalMinutes(45); settings.setWifiOnly(false); scheduler.schedule()
        val next = manager.getWorkInfosForUniqueWork(TranscribeScheduler.PIPELINE_PERIODIC).get().single()
        assertEquals(first.id, next.id)
        assertEquals(NetworkType.NOT_REQUIRED, next.constraints.requiredNetworkType)
        assertEquals(15 * 60_000L, next.periodicityInfo!!.repeatIntervalMillis)
    }
    @Test fun immediateWorkIsUniqueAndReconfiguresQueuedConstraints() = runBlocking {
        val settings = Settings()
        val scheduler = TranscribeScheduler(context, settings)
        scheduler.runNow()
        withTimeout(3000) { while(manager.getWorkInfosForUniqueWork(TranscribeScheduler.IMMEDIATE).get().isEmpty()) delay(10) }
        val old = manager.getWorkInfosForUniqueWork(TranscribeScheduler.IMMEDIATE).get().single()
        scheduler.runNow()
        withTimeout(3000) { while(manager.getWorkInfosForUniqueWork(TranscribeScheduler.IMMEDIATE).get().single().id == old.id) delay(10) }
        val first = manager.getWorkInfosForUniqueWork(TranscribeScheduler.IMMEDIATE).get().single()
        assertEquals(NetworkType.UNMETERED, first.constraints.requiredNetworkType)
        settings.setWifiOnly(false)
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        scheduler.settingsChanged(scope)
        withTimeout(3000) {
            while (manager.getWorkInfosForUniqueWork(TranscribeScheduler.IMMEDIATE).get().single().constraints.requiredNetworkType != NetworkType.CONNECTED) delay(10)
        }
        job.cancelAndJoin()
        assertEquals(first.id, manager.getWorkInfosForUniqueWork(TranscribeScheduler.IMMEDIATE).get().single().id)
    }
    @Test fun diagnosticsContainOnlyAttemptMetadataAndQueueCounts() = runBlocking {
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, app.resound.data.CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver())
            .allowMainThreadQueries().build()
        val settings = Settings().apply { saveKey("synthetic-key") }
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        try {
            val dao = db.transcribe()
            val scheduler = TranscribeScheduler(context, settings)
            scheduler.schedule()
            db.capture().segment(app.resound.data.SegmentEntity(startAt = 1, endAt = 3001, sourceId = "mic", path = "/unused", sizeBytes = 1))
            val row = dao.observeSegments().first().single()
            dao.complete(row.copy(status = "Done", completedAt = 100), listOf(app.resound.data.TranscriptLineEntity(
                segmentId = row.id, startAt = 1, endAt = 3001, text = "不应导出的原话", speakerTag = "0")))
            repeat(25) { dao.attempt(app.resound.data.AsrAttemptEntity(segmentId = row.id, at = it.toLong(),
                result = "Done", errorType = null, elapsedMillis = 300, sentMillis = 3000, logId = "safe-log")) }
            dao.reserveAudio(java.time.LocalDate.now().toString(), 3000, row.id)
            val repository = RoomTranscriptRepository(context, dao, settings, scheduler, scope, app.resound.platform.SystemZone, app.resound.platform.SystemNow, Dispatchers.IO)
            withTimeout(3000) { repository.queue.first { it.usedSecondsToday == 3L } }
            val output = repository.diagnostics()
            assertEquals(20, output.lines().count { it.startsWith("转写元数据") })
            assertTrue(output.contains("usedSecondsToday=3"))
            assertTrue(output.contains("elapsedMillis=300"))
            assertFalse(output.contains("不应导出的原话"))
            assertFalse(output.contains("synthetic-key"))
            assertEquals("不应导出的原话", repository.day(java.time.Instant.ofEpochMilli(1).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toKotlinLocalDate()).first().single().lines.single().text)
            assertFalse(repository.day(java.time.Instant.ofEpochMilli(1).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toKotlinLocalDate()).first().single().audioAvailable)
        } finally { job.cancelAndJoin(); db.close() }
    }

    @Test fun upgradeCancelsThreeLegacyNamesAndKeepsOneFallback() {
        val legacyModes = mapOf(TranscribeScheduler.PERIODIC to TranscribeWork.MODE_TRANSCRIBE,
            TranscribeScheduler.DIGEST_PERIODIC to TranscribeWork.MODE_DIGEST,
            TranscribeScheduler.TIMED_GUARD to TranscribeWork.MODE_TIMED)
        for ((name, mode) in legacyModes) {
            manager.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<TranscribeWork>(15, java.util.concurrent.TimeUnit.MINUTES)
                    .setInputData(workDataOf(TranscribeWork.MODE to mode, "periodic188" to true))
                    .setInitialDelay(15, java.util.concurrent.TimeUnit.MINUTES).build()).result.get()
        }
        val scheduler = TranscribeScheduler(context, Settings())
        scheduler.schedule(); scheduler.scheduleDigest()
        for (name in legacyModes.keys) assertTrue(manager.getWorkInfosForUniqueWork(name).get().all { it.state.isFinished })
        val fallback = manager.getWorkInfosForUniqueWork(TranscribeScheduler.PIPELINE_PERIODIC).get().single()
        assertFalse(fallback.state.isFinished)
        assertEquals(15 * 60_000L, fallback.periodicityInfo!!.repeatIntervalMillis)
        assertEquals(NetworkType.NOT_REQUIRED, fallback.constraints.requiredNetworkType)
    }

}
