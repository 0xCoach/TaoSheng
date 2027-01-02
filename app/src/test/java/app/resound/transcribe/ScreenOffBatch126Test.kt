package app.resound.transcribe

import app.resound.testing.cancelAndWait
import app.resound.testing.closeTestWork
import app.resound.testing.startTestWork
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.work.*
import androidx.work.impl.WorkManagerImpl
import androidx.work.testing.TestListenableWorkerBuilder
import app.resound.AppGraph
import app.resound.ResoundApp
import app.resound.capture.CaptureTuning
import app.resound.data.CaptureDatabase
import app.resound.data.SegmentEntity
import app.resound.scheduling.PipelineDue
import app.resound.scheduling.PipelineOffer
import app.resound.scheduling.PipelineRequest
import app.resound.transcribe.local.InferenceWakeLock
import app.resound.transcribe.local.LocalModels
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.io.File
import java.io.RandomAccessFile
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class ScreenOffBatch126Test {
    private lateinit var context: Context
    private lateinit var manager: WorkManagerImpl
    private lateinit var settings: AndroidTranscribeSettings
    private lateinit var scheduler: TranscribeScheduler
    private val specs get() = manager.workDatabase.workSpecDao()
    private fun infos() = manager.getWorkInfosForUniqueWork(TranscribeScheduler.EARLY_WORK).get()
    private fun spec(id: java.util.UUID) = specs.getWorkSpec(id.toString())!!
    private fun power(interactive: Boolean, charging: Boolean) {
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(interactive)
        shadowOf(context.getSystemService(BatteryManager::class.java)).apply {
            setIsCharging(charging)
            setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, 80)
        }
    }

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        context.noBackupFilesDir.resolve("transcribe-power").deleteRecursively()
        context.getSharedPreferences("pipeline-times", 0).edit().clear().commit()
        context.getSharedPreferences("transcribe", 0).edit().clear().commit()
        // 官方队列可离线执行。测试用挂起的 Worker 检查 WorkManager 的入队参数和依赖关系。
        val workerFactory = object : WorkerFactory() {
            override fun createWorker(
                appContext: Context, workerClassName: String, workerParameters: WorkerParameters,
            ): ListenableWorker = object : CoroutineWorker(appContext, workerParameters) {
                override suspend fun getForegroundInfo(): ForegroundInfo = awaitCancellation()
                override suspend fun doWork(): Result = awaitCancellation()
            }
        }
        startTestWork(context, workerFactory)
        manager = WorkManager.getInstance(context) as WorkManagerImpl
        settings = AndroidTranscribeSettings(context).apply {
            setSource(TranscribeSource.OfficialCloud)
            setRealtime(true)
            setWifiOnly(true)
        }
        scheduler = TranscribeScheduler(context, settings)
        power(false, false)
        network(unmetered = true)
    }

    private fun network(unmetered: Boolean) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        if (unmetered) shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
    }
    @After fun close() {
        closeTestWork()
    }

    @Test fun screenOffUnpluggedKeepsFirstBatchAndItsTimer() = runBlocking {
        assertTrue(EarlyTranscribe.shouldBatch(false, false, mayRunLocally = true))
        assertFalse(EarlyTranscribe.shouldBatch(true, false, mayRunLocally = true))
        assertFalse(EarlyTranscribe.shouldBatch(false, true, mayRunLocally = true))
        scheduler.segmentSaved(1000)
        val first = infos().single()
        val enqueued = spec(first.id).lastEnqueueTime
        ShadowSystemClock.advanceBy(Duration.ofMinutes(2))
        scheduler.segmentSaved(2000)
        assertEquals(first.id, infos().single().id)
        val work = spec(first.id)
        assertFalse(work.expedited)
        assertTrue(work.input.getBoolean(TranscribeWork.BATCHED, false))
        assertEquals(600_000L, work.initialDelay)
        assertEquals(CaptureTuning.BATCH_DELAY_MS, work.initialDelay)
        assertEquals(enqueued, work.lastEnqueueTime)
        assertEquals("", TranscribePowerDiagnostics.dump(context)) // 入队不计为执行，也不持锁。
    }

    @Test fun cloudSavesDuringUploadShareOnePipelineRound() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withWorkerRunner(null, serviceAlive = true, onCloud = {
            started.complete(Unit)
            release.await()
        }) { app, calls ->
            val dao = app.database.transcribe()
            insert(app.database, 1)
            scheduler.segmentSaved(1000)
            withTimeout(5_000) { started.await() }
            try {
                for (id in 2L..4L) {
                    insert(app.database, id)
                    scheduler.segmentSaved(dao.pendingMillis(), topicPending = id == 3L)
                }
                assertEquals(listOf(TranscribeSource.Custom), calls)
                assertTrue(manager.getWorkInfosByTag(TranscribeScheduler.TAG).get().isEmpty())
            } finally { release.complete(Unit) }
            withTimeout(5_000) { PipelineScheduler.gate.mutex.withLock {} }
            assertEquals(List(4) { TranscribeSource.Custom }, calls)
            for (id in 1L..4L) assertEquals("Done", dao.segment(id).status)
            assertTrue(manager.getWorkInfosByTag(TranscribeScheduler.TAG).get().isEmpty())
            assertTrue(TranscribePowerDiagnostics.dump(context).contains(
                "realtimeExecutions=1 expedited=0 batched=0 inProcess=1"))
        }
    }

    @Test fun offlinePolicyBatchesLocallyOnMeteredNetworkWithoutUploading() = runBlocking {
        network(unmetered = false)
        withWorkerRunner(null, serviceAlive = true) { app, calls ->
            insert(app.database, 1)
            scheduler.segmentSaved(1000)
            val batch = waitingBatch()
            assertEquals(NetworkType.NOT_REQUIRED, spec(batch.id).constraints.requiredNetworkType)
            assertEquals(ListenableWorker.Result.success(), runWorker(app, batch))
            assertEquals(listOf(TranscribeSource.Local), calls)
            assertEquals(0L, app.database.transcribe().segment(1).sentMillis)
        }
    }

    @Test fun meteredNetworkLeavesOneConstrainedRecoveryInsteadOfStartingUploads() = runBlocking {
        settings.setLocalPolicy(TranscribeSource.Custom, false)
        network(unmetered = false)
        withWorkerRunner(null, serviceAlive = true) { app, calls ->
            for (id in 1L..2L) {
                insert(app.database, id)
                scheduler.segmentSaved(app.database.transcribe().pendingMillis())
            }
            recoveryWork()
            assertTrue(calls.isEmpty())
            assertEquals(2000L, app.database.transcribe().pendingMillis())
        }
    }

    @Test fun stoppedServiceQueuesOneOrdinaryWorkerAndRecoversInterruptedSegment() = runBlocking {
        withWorkerRunner(null) { app, calls ->
            val dao = app.database.transcribe()
            insert(app.database, 1)
            assertEquals(1, dao.claim(1))
            for (id in 2L..3L) {
                insert(app.database, id)
                scheduler.segmentSaved(dao.pendingMillis())
            }
            val recovery = recoveryWork()
            assertEquals(ListenableWorker.Result.success(), runWorker(app, recovery))
            assertEquals(List(3) { TranscribeSource.Custom }, calls)
            for (id in 1L..3L) assertEquals("Done", dao.segment(id).status)
            assertTrue(TranscribePowerDiagnostics.dump(context).contains("expedited=0 batched=0 inProcess=0 recovery=1"))
        }
    }

    @Test fun inProcessTimeoutRetainsBackoffAndSchedulesOrdinaryRetry() = runBlocking {
        withWorkerRunner(AsrError.Timeout, serviceAlive = true) { app, calls ->
            insert(app.database, 1)
            scheduler.segmentSaved(1000)
            withTimeout(5_000) {
                while (manager.getWorkInfosByTag(TranscribeWork.RECOVERY).get().isEmpty()) delay(10)
            }
            val dao = app.database.transcribe()
            val failed = dao.segment(1)
            assertEquals("Failed", failed.status)
            assertEquals(1, failed.attempts)
            assertEquals(AsrError.Timeout.name, dao.recentAttempts().single().errorType)
            assertEquals(failed.firstFailedAt!! + 60_000L, failed.nextRetryAt)
            val work = recoveryWork(30_000L)
            assertEquals(ListenableWorker.Result.retry(), runWorker(app, work))
            assertEquals(listOf(TranscribeSource.Custom), calls)
        }
    }

    @Test fun inProcessFailureKeepsDeferredLocalMarkerUntilBatch() = runBlocking {
        val start = SystemClock.elapsedRealtime()
        withWorkerRunner(AsrError.Protocol, serviceAlive = true, onCloud = {
            ShadowSystemClock.advanceBy(Duration.ofMinutes(1))
        }) { app, calls ->
            insert(app.database, 1)
            scheduler.segmentSaved(1000)
            withTimeout(5_000) {
                while (manager.getWorkInfosByTag(TranscribeScheduler.BATCH_TAG).get().isEmpty()) delay(10)
            }
            val dao = app.database.transcribe()
            withTimeout(5_000) { PipelineScheduler.gate.mutex.withLock {} }
            assertEquals(60_000L, batchEnqueuedAt() - start)
            assertEquals("Pending", dao.segment(1).status)
            assertEquals(0, dao.segment(1).attempts)
            assertEquals(ListenableWorker.Result.success(), runWorker(app, waitingBatch()))
            assertEquals(listOf(TranscribeSource.Custom, TranscribeSource.Local), calls)
            assertEquals("Done", dao.segment(1).status)
            assertEquals(1000L, dao.segment(1).sentMillis)
        }
    }

    private fun batchEnqueuedAt() = spec(waitingBatch().id).input
        .getLong(BackgroundTranscribeDiagnostics.ENQUEUED_AT, -1)

    @Test fun continuousSavesKeepFirstFailureTimerAndFinishEverySegmentOnce() = runBlocking {
        val uploading = Channel<Unit>()
        val release = Channel<Unit>()
        var first = true
        withWorkerRunner(null, serviceAlive = true, onCloud = {
            uploading.send(Unit)
            release.receive()
            if (first) {
                first = false
                throw AsrException(AsrError.Protocol)
            }
        }) { app, calls ->
            val dao = app.database.transcribe()
            val start = SystemClock.elapsedRealtime()
            insert(app.database, 1)
            scheduler.segmentSaved(1000)
            withTimeout(15_000) {
                for (id in 1L..31L) {
                    uploading.receive()
                    if (id == 2L) assertEquals(60_000L, batchEnqueuedAt() - start)
                    ShadowSystemClock.advanceBy(Duration.ofMinutes(1))
                    if (id < 31) {
                        insert(app.database, id + 1)
                        scheduler.segmentSaved(dao.pendingMillis())
                    }
                    val periodic = if (id == 15L || id == 30L) async(start = CoroutineStart.UNDISPATCHED) {
                        PipelineScheduler.gate.offer(PipelineRequest(periodic = true),
                            { PipelineDue.Decision.NotDue }) { error("无需执行") }
                    } else null
                    release.send(Unit)
                    if (periodic != null) assertEquals(PipelineOffer.Skipped, periodic.await())
                }
                PipelineScheduler.gate.mutex.withLock {}
            }
            assertEquals(60_000L, batchEnqueuedAt() - start)
            assertEquals(1, PipelineTimes.dump(context).lines().count { "stage=deferred-batch-enqueued" in it })
            assertTrue(TranscribePowerDiagnostics.dump(context).contains("inProcess=7 "))
            assertEquals(List(31) { TranscribeSource.Custom }, calls)
            assertEquals("Pending", dao.segment(1).status)
            assertEquals(ListenableWorker.Result.success(), runWorker(app, waitingBatch()))
            assertEquals(List(31) { TranscribeSource.Custom } + TranscribeSource.Local, calls)
            for (id in 1L..31L) {
                assertEquals("Done", dao.segment(id).status)
                assertEquals(1000L, dao.segment(id).sentMillis)
            }
        }
    }

    @Test fun yieldingMidSnapshotContinuesWithoutAnotherSave() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withWorkerRunner(null, serviceAlive = true, onCloud = {
            started.complete(Unit)
            release.await()
        }) { app, calls ->
            for (id in 1L..3L) insert(app.database, id)
            scheduler.segmentSaved(3000)
            withTimeout(5_000) { started.await() }
            ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
            release.complete(Unit)
            withTimeout(5_000) {
                while (app.database.transcribe().segment(3).status != "Done") delay(10)
                PipelineScheduler.gate.mutex.withLock {}
            }
            assertEquals(List(3) { TranscribeSource.Custom }, calls)
            assertTrue(TranscribePowerDiagnostics.dump(context).contains("inProcess=2 "))
        }
    }

    @Test fun dueBatchGetsGateBeforeContinuousSavesCanExtendUpload() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withWorkerRunner(null, serviceAlive = true, onCloud = {
            started.complete(Unit)
            release.await()
        }) { app, calls ->
            insert(app.database, 1, TranscribeSource.Local)
            scheduler.enqueueDeferredBatch()
            ShadowSystemClock.advanceBy(Duration.ofMinutes(9))
            insert(app.database, 2)
            scheduler.segmentSaved(2000)
            withTimeout(5_000) { started.await() }
            insert(app.database, 3)
            scheduler.segmentSaved(2000)
            ShadowSystemClock.advanceBy(Duration.ofMinutes(1))
            val batch = async(start = CoroutineStart.UNDISPATCHED) { runWorker(app, waitingBatch()) }
            release.complete(Unit)
            withTimeout(5_000) {
                assertEquals(ListenableWorker.Result.success(), batch.await())
                PipelineScheduler.gate.mutex.withLock {}
            }
            assertEquals(listOf(TranscribeSource.Custom, TranscribeSource.Local, TranscribeSource.Custom), calls)
            for (id in 1L..3L) assertEquals("Done", app.database.transcribe().segment(id).status)
        }
    }

    private fun recoveryWork(delayMillis: Long = 0): WorkInfo {
        val info = manager.getWorkInfosByTag(TranscribeScheduler.TAG).get().single()
        val work = spec(info.id)
        assertFalse(work.expedited)
        assertEquals(delayMillis, work.initialDelay)
        assertFalse(work.input.getBoolean(TranscribeWork.BATCHED, true))
        assertEquals(NetworkType.UNMETERED, work.constraints.requiredNetworkType)
        return info
    }

    @Test fun screenOffCloudFailureDefersLocalFallbackToBatch() = runBlocking {
        withWorkerRunner(AsrError.Protocol) { app, calls ->
            val dao = app.database.transcribe()
            insert(app.database, id = 1)
            scheduler.segmentSaved(1000)
            assertEquals(ListenableWorker.Result.success(), runWorker(app, recoveryWork()))
            assertEquals(listOf(TranscribeSource.Custom), calls)
            val pending = dao.segment(1)
            assertEquals("Pending", pending.status)
            assertEquals(0, pending.attempts)
            assertEquals(1000L, pending.sentMillis)
            assertNull(pending.nextRetryAt)
            assertEquals(listOf(AsrError.Protocol.name), dao.recentAttempts().map { it.errorType })

            val batch = waitingBatch()
            ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
            assertEquals(ListenableWorker.Result.success(), runWorker(app, batch))
            assertEquals(listOf(TranscribeSource.Custom, TranscribeSource.Local), calls)
            assertEquals(1000L, dao.segment(1).sentMillis)
            assertEquals("Done", dao.segment(1).status)
            assertEquals("已转写", dao.linesForRedo(1).single().text)
        }
    }

    @Test fun screenOffCloudRoundLeavesPinnedLocalImportForBatch() = runBlocking {
        withWorkerRunner(cloudError = null) { app, calls ->
            val dao = app.database.transcribe()
            insert(app.database, id = 1, source = TranscribeSource.Local)
            insert(app.database, id = 2)
            scheduler.segmentSaved(2000)
            assertEquals(ListenableWorker.Result.success(), runWorker(app, recoveryWork()))
            assertEquals(listOf(TranscribeSource.Custom), calls)
            assertEquals("Pending", dao.segment(1).status)
            assertEquals(0, dao.segment(1).attempts)
            assertEquals("Done", dao.segment(2).status)

            val batch = waitingBatch()
            ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
            assertEquals(ListenableWorker.Result.success(), runWorker(app, batch))
            assertEquals(listOf(TranscribeSource.Custom, TranscribeSource.Local), calls)
            assertEquals("Done", dao.segment(1).status)
        }
    }

    @Test fun screenOffLocalDefaultEnqueuesDelayedNonExpeditedBatch() = runBlocking {
        installLocalModel()
        settings.setSource(TranscribeSource.Local)
        assertTrue(settings.ready.value)
        scheduler.segmentSaved(1000)
        assertEquals(infos().single().id, waitingBatch().id)
    }

    @Test fun screenOnCloudFailureFallsBackInSameRound() = runBlocking {
        power(true, false)
        withWorkerRunner(AsrError.Protocol) { app, calls ->
            insert(app.database, id = 1)
            scheduler.segmentSaved(1000)
            assertEquals(ListenableWorker.Result.success(), runWorker(app, infos().single()))
            assertEquals(listOf(TranscribeSource.Custom, TranscribeSource.Local), calls)
            assertEquals("Done", app.database.transcribe().segment(1).status)
            assertTrue(manager.getWorkInfosByTag(TranscribeScheduler.BATCH_TAG).get().isEmpty())
        }
    }

    private fun installLocalModel() {
        val model = LocalModels.cpu
        val dir = LocalModels.directory(context, model).apply { mkdirs() }
        RandomAccessFile(File(dir, model.modelName), "rw").use { it.setLength(model.modelBytes) }
        File(dir, "tokens.txt").writeText("test")
        File(dir, "verified").writeText(model.modelHash)
    }

    private suspend fun withWorkerRunner(cloudError: AsrError?, serviceAlive: Boolean = false,
                                         onCloud: suspend () -> Unit = {},
                                         check: suspend (ResoundApp, List<TranscribeSource>) -> Unit) {
        settings.setSource(TranscribeSource.Custom)
        settings.saveCustom("https://example.com/v1", "test-model")
        installLocalModel()
        assertTrue(settings.ready(TranscribeSource.Local))
        val calls = mutableListOf<TranscribeSource>()
        val provider = object : SourceAsrProvider {
            override suspend fun recognize(audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit): AsrResult =
                error("必须按来源调用转写")

            override suspend fun recognize(source: TranscribeSource, audio: AsrAudio, key: String,
                                           beforeAudio: suspend () -> Unit): AsrResult {
                calls += source
                if (source == TranscribeSource.Custom) {
                    beforeAudio()
                    onCloud()
                    if (cloudError != null) throw AsrException(cloudError)
                }
                return AsrResult(listOf(AsrSentence(0, 1000, "已转写", null)), 1000, null)
            }
        }
        val database = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).allowMainThreadQueries().build()
        // 运行真实 Worker 和流水线，只替换数据库与转写服务，避免启动录音等无关组件。
        val app = ResoundApp()
        ReflectionHelpers.callInstanceMethod<Unit>(app, "attachBaseContext", ClassParameter.from(Context::class.java, context))
        ReflectionHelpers.setField(app, "captureDatabase", lazyOf(database))
        scheduler = TranscribeScheduler(app, settings) { serviceAlive }
        ReflectionHelpers.setField(app, "transcribeScheduler", scheduler)
        ReflectionHelpers.setField(app, "transcribeRunner", TranscribeRunner(database.transcribe(), provider, { "test-key" }, { _, _ -> },
            networkAllowed = {
                val cm = context.getSystemService(ConnectivityManager::class.java)
                !settings.wifiOnly.value || cm.getNetworkCapabilities(cm.activeNetwork)
                    ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
            },
            allowsLocal = settings::allowsLocal, defaultSource = { settings.queueSource }, localFallbackReady = { settings.ready(TranscribeSource.Local) }))
        AppGraph.transcribeSettings = settings
        try { check(app, calls) }
        finally { app.scope.cancelAndWait(); database.close() }
    }

    private suspend fun insert(database: CaptureDatabase, id: Long, source: TranscribeSource? = null) {
        val audio = File.createTempFile("batch126", ".ogg", context.cacheDir)
        database.capture().segment(SegmentEntity(id = id, startAt = id * 1000, endAt = id * 1000 + 1000,
            sourceId = if (source == null) "mic" else "import", path = audio.path, sizeBytes = 0, asrSource = source?.name))
    }

    private suspend fun runWorker(app: ResoundApp, info: WorkInfo): ListenableWorker.Result {
        specs.setState(WorkInfo.State.RUNNING, info.id.toString())
        return TestListenableWorkerBuilder<TranscribeWork>(app).setId(info.id).setInputData(spec(info.id).input)
            .setTags(info.tags.toList()).build().doWork()
    }

    private fun waitingBatch(): WorkInfo {
        val batch = manager.getWorkInfosByTag(TranscribeScheduler.BATCH_TAG).get().single { !it.state.isFinished }
        val work = spec(batch.id)
        assertFalse(work.expedited)
        assertEquals(CaptureTuning.BATCH_DELAY_MS, work.initialDelay)
        assertTrue(work.input.getBoolean(TranscribeWork.BATCHED, false))
        return batch
    }

    @Test fun screenOnEnqueuesImmediately() = runBlocking {
        power(true, false)
        scheduler.segmentSaved(1000)
        val work = spec(infos().single().id)
        assertTrue(work.expedited)
        assertEquals(0L, work.initialDelay)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, work.outOfQuotaPolicy)
    }

    @Test fun chargingEnqueuesImmediatelyEvenWithScreenOff() = runBlocking {
        power(false, true)
        scheduler.segmentSaved(1000)
        val work = spec(infos().single().id)
        assertTrue(work.expedited)
        assertEquals(0L, work.initialDelay)
    }

    @Test fun screenOnAndPowerConnectedReplaceWaitingParametersWithoutExtraWork() = runBlocking {
        for (action in listOf(Intent.ACTION_SCREEN_ON, Intent.ACTION_POWER_CONNECTED)) {
            manager.cancelUniqueWork(TranscribeScheduler.EARLY_WORK).result.get()
            scheduler.segmentSaved(1000)
            val before = infos().single { !it.state.isFinished }
            scheduler.resumeWaitingBatch(action)
            scheduler.resumeWaitingBatch(action)
            val after = infos().single { !it.state.isFinished }
            assertEquals(before.id, after.id)
            assertTrue(spec(after.id).expedited)
            assertEquals(0L, spec(after.id).initialDelay)
            assertFalse(spec(after.id).input.getBoolean(TranscribeWork.BATCHED, true))
            assertFalse(TranscribeScheduler.BATCH_TAG in after.tags)
        }
    }

    @Test fun savesDuringInferenceShareOneExpeditedSuccessorAcrossSchedulers() = runBlocking {
        scheduler.segmentSaved(1000)
        val parent = infos().single()
        specs.setState(WorkInfo.State.RUNNING, parent.id.toString())
        power(true, false)
        scheduler.segmentSaved(2000)
        val child = infos().single { it.id != parent.id }
        val recreated = TranscribeScheduler(context, settings)
        val saves = List(6) { index ->
            async(kotlinx.coroutines.Dispatchers.Default) {
                if (index % 2 == 0) scheduler.segmentSaved(3000L + index) else recreated.resumeService()
            }
        }
        saves.forEach { it.await() }
        assertEquals(setOf(parent.id, child.id), infos().map { it.id }.toSet())
        assertEquals(WorkInfo.State.RUNNING, spec(parent.id).state)
        assertEquals(WorkInfo.State.BLOCKED, spec(child.id).state)
        assertTrue(spec(child.id).expedited)
        assertEquals(0L, spec(child.id).initialDelay)
        assertEquals(listOf(parent.id.toString()), manager.workDatabase.dependencyDao().getPrerequisites(child.id.toString()))
    }

    @Test fun cancelledExpeditedSuccessorDoesNotSwallowNextSave() = runBlocking {
        scheduler.segmentSaved(1000)
        val parent = infos().single()
        specs.setState(WorkInfo.State.RUNNING, parent.id.toString())
        power(true, false)
        scheduler.segmentSaved(2000)
        val cancelled = infos().single { it.id != parent.id }
        manager.cancelUniqueWork(TranscribeScheduler.EARLY_WORK).result.get()
        scheduler.segmentSaved(3000)
        val next = infos().single { !it.state.isFinished }
        assertNotEquals(parent.id, next.id)
        assertNotEquals(cancelled.id, next.id)
        assertTrue(spec(next.id).expedited)
        assertTrue(manager.workDatabase.dependencyDao().getPrerequisites(next.id.toString()).isEmpty())
    }

    @Test fun runningRoundAppendsDelayedBatchAndPromotionPreservesParent() = runBlocking {
        scheduler.segmentSaved(1000)
        val parent = infos().single()
        specs.setState(WorkInfo.State.RUNNING, parent.id.toString())
        scheduler.segmentSaved(2000)
        val child = infos().single { it.id != parent.id }
        assertEquals(WorkInfo.State.BLOCKED, child.state)
        assertFalse(spec(child.id).expedited)
        assertEquals(600_000L, spec(child.id).initialDelay)
        val enqueued = spec(child.id).lastEnqueueTime
        scheduler.segmentSaved(3000)
        assertEquals(2, infos().size)
        assertEquals(enqueued, spec(child.id).lastEnqueueTime)
        scheduler.resumeWaitingBatch(Intent.ACTION_SCREEN_ON)
        assertEquals(WorkInfo.State.RUNNING, spec(parent.id).state)
        assertEquals(WorkInfo.State.BLOCKED, spec(child.id).state)
        assertTrue(spec(child.id).expedited)
        assertEquals(0L, spec(child.id).initialDelay)
        assertEquals(listOf(parent.id.toString()), manager.workDatabase.dependencyDao().getPrerequisites(child.id.toString()))
        power(true, false)
        scheduler.segmentSaved(4000)
        assertEquals(2, infos().size)
    }

    @Test fun disabledRealtimeOrUnrelatedBroadcastDoesNotPromoteOrCreateWork() = runBlocking {
        scheduler.resumeWaitingBatch(Intent.ACTION_SCREEN_ON)
        assertTrue(infos().isEmpty())
        scheduler.segmentSaved(1000)
        val first = infos().single()
        scheduler.resumeWaitingBatch(Intent.ACTION_POWER_DISCONNECTED)
        assertFalse(spec(first.id).expedited)
        settings.setRealtime(false)
        scheduler.resumeWaitingBatch(Intent.ACTION_SCREEN_ON)
        scheduler.segmentSaved(2000)
        assertEquals(1, infos().size)
        assertFalse(spec(first.id).expedited)
    }

    @Test fun promotionDoesNotTouchPeriodicFallbackOrDigest() = runBlocking {
        scheduler.schedule()
        val fallback = manager.getWorkInfosForUniqueWork(TranscribeScheduler.PIPELINE_PERIODIC).get().single()
        scheduler.segmentSaved(1000)
        scheduler.resumeWaitingBatch(Intent.ACTION_POWER_CONNECTED)
        assertEquals(fallback.id, manager.getWorkInfosForUniqueWork(TranscribeScheduler.PIPELINE_PERIODIC).get().single().id)
        assertEquals(15 * 60_000L, spec(fallback.id).intervalDuration)
        assertTrue(manager.getWorkInfosForUniqueWork(TranscribeScheduler.DIGEST_PERIODIC).get().all { it.state.isFinished })
    }

    @Test fun dailyDiagnosticsAccumulateSplitMidnightAndExportThroughPipeline() {
        val midnight = LocalDate.of(2026, 11, 10).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        TranscribePowerDiagnostics.execution(context, TranscribePowerDiagnostics.Execution.Expedited, midnight)
        repeat(2) { TranscribePowerDiagnostics.execution(context, TranscribePowerDiagnostics.Execution.Batched, midnight) }
        TranscribePowerDiagnostics.held(context, midnight - 100, 300)
        TranscribePowerDiagnostics.held(context, midnight, 50)
        val rows = PipelineTimes.dump(context).lines().filter { it.startsWith("转写省电") }
        assertEquals(2, rows.size)
        assertTrue(rows[0].contains("day=2026-11-09 localAsrHeldMillis=100 realtimeExecutions=0"))
        assertTrue(rows[1].contains("day=2026-11-10 localAsrHeldMillis=250 realtimeExecutions=3 expedited=1 batched=2"))
    }

    @Test fun inferenceCancellationRecordsOnceAndOnlyWhileHeld() = runBlocking {
        val lock = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "test:126")
        val durations = mutableListOf<Long>()
        val lease = InferenceWakeLock(lock) { _, millis -> assertFalse(lock.isHeld); durations += millis }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10)) // 排队不计时。
        lease.run(1000) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(200))
            lease.release() // 模拟 IPC 取消，JNI 尚未返回。
            ShadowSystemClock.advanceBy(Duration.ofMillis(300))
        }
        lease.release()
        assertEquals(listOf(200L), durations)
        lease.run(1000) { fail("取消后不能重新获取锁") }
    }

    @Test fun heldDurationIsCappedAtAutomaticTimeoutEvenIfInferenceReturnsLate() = runBlocking {
        val lock = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "test:126")
        val durations = mutableListOf<Long>()
        try {
            InferenceWakeLock(lock) { _, millis -> durations += millis }.run(1000) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(2000))
                throw IllegalStateException("推理失败")
            }
        } catch (_: IllegalStateException) { }
        assertEquals(listOf(1000L), durations)
        assertFalse(lock.isHeld)
    }
}
