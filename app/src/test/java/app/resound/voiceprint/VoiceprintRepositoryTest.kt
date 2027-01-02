package app.resound.voiceprint

import android.app.Application
import android.content.Context
import androidx.room.Room
import app.resound.data.*
import app.resound.digest.*
import app.resound.transcribe.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class VoiceprintRepositoryTest {
    private lateinit var context: Context
    private lateinit var db: CaptureDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var repository: LocalVoiceprintRepository
    private val scheduled = Channel<Unit>(Channel.UNLIMITED)
    private val audio = mutableMapOf<String, ShortArray>()
    private val files = mutableListOf<File>()
    private var computations = 0
    private var failDecode = false
    private lateinit var sampleStore: SampleAudioStore
    private var clock = 100_000_000L
    private fun vector(index: Int) = FloatArray(192).apply { this[index] = 1f }
    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        sampleStore = SampleAudioStore(java.nio.file.Files.createTempDirectory("sample-audio").toFile().also { files += it })
        repository = createRepository()
    }
    private fun createRepository() = LocalVoiceprintRepository(db, scope, { file ->
        if (failDecode) error("解码失败")
        audio.getValue(file.path)
    }, { SpeakerEmbedding { pcm -> computations++; vector(if (pcm.first() > 0) 0 else 1) } }, { scheduled.trySend(Unit); Unit }, { clock }, sampleAudioStore = sampleStore)
    @After fun close() = runBlocking {
        scope.coroutineContext[Job]!!.cancelAndJoin(); db.close(); files.forEach { it.deleteRecursively() }
    }
    @Test fun missingImportsAcrossPagesKeepTextAndLeaveUnenrolledMicAlone() = runBlocking {
        db.writeTransaction {
            for (id in 1L..502) db.capture().segment(SegmentEntity(id, id, id + 500,
                if (id == 502L) "mic" else "import", File(context.cacheDir, "absent-$id.ogg").path, 1,
                "Done", localAudio = -1))
            db.transcribe().insertLines(listOf(TranscriptLineEntity(1, 1, 1, 100, "已恢复", null)))
        }
        assertFalse(repository.run())
        val rows = db.transcribe().observeSegments().first()
        assertEquals(501, rows.count { it.voiceprintProcessedAt == clock })
        assertNull(rows.single { it.id == 502L }.voiceprintProcessedAt)
        assertEquals("已恢复", db.voiceprint().lines(1).single().text)
        assertEquals(0, computations)
    }

    private suspend fun enroll() {
        repeat(3) { repository.enrollPcm(ShortArray(160_000) { 1000 }).getOrThrow(); scheduled.receive() }
    }
    private suspend fun segment(start: Long = 1000, sign: Int = 1, seconds: Int = 5): Pair<SegmentEntity, List<TranscriptLineEntity>> {
        val file = File.createTempFile("voiceprint-test-", ".ogg", context.cacheDir).also { files += it }
        audio[file.path] = ShortArray(seconds * 16000) { (sign * 1000).toShort() }
        db.capture().segment(SegmentEntity(startAt = start, endAt = start + seconds * 1000, sourceId = "mic", path = file.path,
            sizeBytes = 1, status = "Done", completedAt = 1))
        val segment = db.transcribe().observeSegments().first().first { it.path == file.path }
        db.transcribe().insertLines(listOf(
            TranscriptLineEntity(segmentId = segment.id, startAt = start, endAt = start + seconds * 500, text = "第一句", speakerTag = "0"),
            TranscriptLineEntity(segmentId = segment.id, startAt = start + seconds * 500, endAt = start + seconds * 1000, text = "第二句", speakerTag = "0")))
        return segment to db.voiceprint().lines(segment.id)
    }
    private suspend fun action(block: () -> Unit) { block(); withTimeout(5000) { scheduled.receive() } }

    @Test fun multiplePeopleKeepCorrectionsRenameAndDeleteWithoutLosingAudio() = runBlocking {
        enroll()
        val person = repository.addPerson("同事").getOrThrow()
        repeat(3) { repository.enrollPerson(person, ShortArray(160_000) { -1000 }).getOrThrow(); scheduled.receive() }
        val (other, lines) = segment(sign = -1)
        repository.run()
        assertTrue(db.voiceprint().lines(other.id).all { it.speakerName == "同事" && it.speakerPersonId == person })
        assertFalse(db.voiceprint().allSamples().any { it.source == "auto" })
        action { repository.assignPerson(lines.first().id, 0) }
        repository.run()
        assertTrue(db.voiceprint().lines(other.id).all { it.speakerName == "我" && it.speakerManual })
        action { repository.assignPerson(lines.first().id, person) }
        action { repository.renamePerson(person, "老王") }
        assertEquals("老王", db.voiceprint().line(lines.first().id)!!.speakerName)
        action { repository.clearIdentity(lines.first().id) }
        repository.run()
        assertNull(db.voiceprint().line(lines.first().id)!!.speakerName)
        action { repository.assignPerson(lines.first().id, person) }
        action { repository.deletePerson(person) }
        assertTrue(db.voiceprint().people().isEmpty())
        assertTrue(db.voiceprint().allSamples().all { it.personId == 0L })
        assertNull(db.voiceprint().line(lines.first().id)!!.speakerName)
        assertTrue(File(other.path).isFile)
        assertEquals(2, db.voiceprint().lines(other.id).size)
    }

    /** 卡 377：两个人被认成一个人，逐句改开；后台重新认人不改回去 */
    @Test fun oneLineCanLeaveItsGroupAndStaysCorrected() = runBlocking {
        enroll()
        val (segment, lines) = segment()
        suspend fun names() = db.voiceprint().lines(segment.id).map { it.speakerName }
        repository.nameAndAssign(lines[1].id, "小王").getOrThrow(); scheduled.receive()
        assertEquals(listOf("小王", "小王"), names())
        assertEquals(2, repository.groupSize(lines[0].id))
        val wang = db.voiceprint().people().single().id

        repository.nameAndAssign(lines[0].id, "我", onlyThis = true).getOrThrow(); scheduled.receive()
        assertEquals(listOf("我", "小王"), names())
        repository.run()
        assertEquals(listOf("我", "小王"), names())
        assertEquals(1, repository.groupSize(lines[0].id))
        // 取自另一句的人工样本留着，两句各代表各的人
        assertEquals(mapOf(lines[0].id to 0L, lines[1].id to wang),
            db.voiceprint().allSamples().filter { it.segmentId == segment.id }.associate { it.sourceLineId to it.personId })

        // 以后再改原来那组，也不带上已经分出来的这句
        action { repository.clearIdentity(lines[1].id) }
        repository.run()
        assertEquals(listOf("我", null), names())
    }

    @Test fun leavingDropsTheSampleTakenFromThatLine() = runBlocking {
        enroll()
        val (segment, lines) = segment()
        repository.nameAndAssign(lines[0].id, "小王").getOrThrow(); scheduled.receive()
        action { repository.clearIdentity(lines[0].id, onlyThis = true) }
        repository.run()
        val after = db.voiceprint().lines(segment.id)
        assertEquals(listOf(null, "小王"), after.map { it.speakerName })
        assertTrue(after[0].speakerManual)
        assertTrue(db.voiceprint().allSamples().none { it.segmentId == segment.id })
    }

    @Test fun oneLineCanBeCorrectedAfterItsAudioIsGone() = runBlocking {
        val (segment, lines) = segment()
        File(segment.path).delete()
        repository.nameAndAssign(lines[0].id, "小王", onlyThis = true).getOrThrow(); scheduled.receive()
        assertEquals(listOf("小王", null), db.voiceprint().lines(segment.id).map { it.speakerName })
    }

    @Test fun expiredAudioStillAllowsManualIdentityWithoutInventingSample() = runBlocking {
        val person = repository.addPerson("家人").getOrThrow()
        val (segment, lines) = segment()
        File(segment.path).delete()
        action { repository.assignPerson(lines.first().id, person) }
        assertEquals("家人", db.voiceprint().line(lines.first().id)!!.speakerName)
        assertTrue(db.voiceprint().line(lines.first().id)!!.speakerManual)
        assertTrue(db.voiceprint().allSamples().isEmpty())
    }

    @Test fun enteringNameCreatesPersonAndReusesItForNextRecording() = runBlocking {
        val (first, lines) = segment()
        repository.nameAndAssign(lines.first().id, "小王").getOrThrow(); scheduled.receive()
        val person = db.voiceprint().people().single()
        assertEquals("小王", db.voiceprint().line(lines.first().id)!!.speakerName)
        assertEquals(person.id,db.voiceprint().allSamples().single().personId)
        val (second, next) = segment(start=9000)
        repository.nameAndAssign(next.first().id, " 小王 ").getOrThrow(); scheduled.receive()
        assertEquals(1, db.voiceprint().people().size)
        assertEquals(2, db.voiceprint().allSamples().size)
        assertEquals(person.id,db.voiceprint().line(next.first().id)!!.speakerPersonId)
        assertTrue(File(first.path).isFile && File(second.path).isFile)
    }

    @Test fun notReadySkipsModelThenScoresEachGroupOnceAndSurvivesColdStart() = runBlocking {
        val (segment, _) = segment()
        assertFalse(repository.run()); assertEquals(0, computations)
        assertNull(db.transcribe().segment(segment.id).voiceprintProcessedAt)
        enroll()
        val cold = createRepository()
        assertTrue(cold.isReady()) // 不能用尚未刷新的 StateFlow 初值做整理门禁。
        assertFalse(cold.run()); assertEquals(5, computations)
        val lines = db.voiceprint().lines(segment.id)
        assertTrue(lines.all { it.speakerName == "我" && it.speakerScore == 1f })
        assertEquals(clock, db.transcribe().segment(segment.id).voiceprintProcessedAt)
        assertFalse(cold.run()); assertEquals(5, computations)
        assertTrue(DigestPrompt.transcript(lines).first.contains("我："))
        Unit
    }
    @Test fun differentSpeakerGetsScoreButNoNameAndShortGroupIsSkipped() = runBlocking {
        enroll()
        val (different, _) = segment(sign = -1)
        val (short, _) = segment(start = 10000, seconds = 1)
        assertFalse(repository.run())
        assertTrue(db.voiceprint().lines(different.id).all { it.speakerName == null && it.speakerScore == 0f })
        assertTrue(db.voiceprint().lines(short.id).all { it.speakerScore == null })
        assertNotNull(db.transcribe().segment(short.id).voiceprintProcessedAt)
        assertEquals(5, computations)
    }
    @Test fun markMeIsGroupScopedDeduplicatedAndNotMeRemovesPoisonedSamplePermanently() = runBlocking {
        enroll()
        val (segment, lines) = segment()
        val (other, _) = segment(start = 10000, seconds = 2)
        action { repository.markMe(lines[0].id) }
        assertEquals(4, db.voiceprint().samples().size)
        assertEquals(2500, db.voiceprint().samples().last().durationMillis) // 只补所点句子，不再拼整组。
        action { repository.markMe(lines[1].id) }
        assertEquals(4, db.voiceprint().samples().size)
        action { repository.markNotMe(lines[1].id) }
        assertEquals(3, db.voiceprint().samples().size)
        assertEquals(listOf("tag:0"), db.voiceprint().exclusions(segment.id))
        assertTrue(db.voiceprint().lines(segment.id).all { it.speakerName == null && it.speakerScore == null })
        repository.run() // 纠正只提交并调度，历史重打分交给后台。
        assertTrue(db.voiceprint().lines(other.id).all { it.speakerName == "我" })
        repository.enrollPcm(ShortArray(160_000) { 1000 }).getOrThrow(); scheduled.receive()
        repository.run()
        assertTrue(db.voiceprint().lines(segment.id).all { it.speakerName == null })
        // 明确重新确认可以撤回排除；自动重算不可以。
        action { repository.markMe(lines[0].id) }
        assertTrue(db.voiceprint().exclusions(segment.id).isEmpty())
        assertTrue(db.voiceprint().lines(segment.id).all { it.speakerName == "我" })
    }
    @Test fun resetClearsSamplesNamesScoresExclusionsAndReadiness() = runBlocking {
        enroll(); val (segment, lines) = segment()
        action { repository.markNotMe(lines[0].id) }
        action { repository.reset() }
        assertFalse(repository.isReady()); assertTrue(db.voiceprint().samples().isEmpty())
        assertTrue(db.voiceprint().exclusions(segment.id).isEmpty())
        assertTrue(db.voiceprint().lines(segment.id).all { it.speakerName == null && it.speakerScore == null })
        assertNull(db.transcribe().segment(segment.id).voiceprintProcessedAt)
    }
    @Test fun failedProcessingRetainsAudioThenRetriesBeforeCleanupAndMissingFilesDoNotBlockForever() = runBlocking {
        installCleanup()
        enroll(); val (segment, _) = segment()
        val transcribe = TranscribeRunner(db.transcribe(), object : AsrProvider {
            override suspend fun recognize(audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit): AsrResult = error("不应上传")
        }, { "" }, { _, _ -> }, now = { clock })
        transcribe.run()
        assertTrue(File(segment.path).exists()) // App 的转写开始阶段不再提前删待比对录音。
        failDecode = true
        assertTrue(repository.run()); repository.cleanupAudio()
        assertTrue(File(segment.path).exists()); assertNull(db.transcribe().segment(segment.id).voiceprintProcessedAt)
        failDecode = false
        assertFalse(repository.run()); repository.cleanupAudio()
        assertFalse(File(segment.path).exists())
        db.voiceprint().invalidate(); assertFalse(repository.run())
        assertNotNull(db.transcribe().segment(segment.id).voiceprintProcessedAt)
        assertTrue(db.voiceprint().lines(segment.id).all { it.speakerScore == 1f }) // 音频已删仍可复用缓存。
    }
    @Test fun backgroundScanIncludesImportedChannelWithoutDiarization() = runBlocking {
        val (segment, _) = segment()
        db.transcribe().update(segment.copy(sourceId = "import", separateSpeakers = false, importChannel = 0))
        assertTrue(db.voiceprint().hasPending())
        assertFalse(repository.run())
        assertNotNull(db.transcribe().segment(segment.id).voiceprintProcessedAt)
    }
    @Test fun digestUsesCompletedTranscriptWhileVoiceprintIsPending() = runBlocking {
        val (segment, lines) = segment()
        val client = LlmClient()
        val digest = DigestRunner(context, db.memory(), client, AndroidDigestSettings(context, client), { "" }, { true },
            now = { clock })
        assertTrue(digest.closed(lines, true))
        enroll(); assertTrue(digest.closed(lines, true))
        repository.run(); assertTrue(digest.closed(lines, true))
        db.voiceprint().invalidate(); assertTrue(digest.closed(lines, false))
        assertEquals(1, db.memory().voiceprintPending(listOf(segment.id)))
        Unit
    }
    @Test fun concurrentRoundsShareOneGateAndDigestHoldsStableResults() = runBlocking {
        enroll(); val (segment, lines) = segment()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var decodes = 0
        val serial = LocalVoiceprintRepository(db, scope, { file ->
            decodes++; entered.complete(Unit); release.await(); audio.getValue(file.path)
        }, { SpeakerEmbedding { vector(0) } }, { scheduled.trySend(Unit); Unit }, { clock })
        val first = async { serial.run() }; entered.await()
        val second = async { serial.run() }
        yield(); assertEquals(1, decodes)
        release.complete(Unit); first.await(); second.await()
        assertEquals(1, decodes)
        serial.withStableResults {
            serial.markNotMe(lines[0].id)
            delay(30)
            assertTrue(db.voiceprint().exclusions(segment.id).isEmpty())
            assertTrue(db.voiceprint().lines(segment.id).all { it.speakerName == "我" })
        }
        withTimeout(5000) { scheduled.receive() }
        assertEquals(listOf("tag:0"), db.voiceprint().exclusions(segment.id))
    }

    @Test fun insufficientOrSilentEnrollmentDoesNotPersistAndCancellationIsPropagated() = runBlocking {
        assertTrue(repository.enrollPcm(ShortArray(160_000)).isFailure)
        assertTrue(repository.enrollPcm(ShortArray(23999) { 1000 }).isFailure)
        assertTrue(db.voiceprint().samples().isEmpty()); assertEquals(0, computations)
        val cancelled = LocalVoiceprintRepository(db, scope, { shortArrayOf() },
            { SpeakerEmbedding { throw CancellationException() } }, {}, { clock })
        try { cancelled.enrollPcm(ShortArray(24000) { 1000 }); fail("必须传播取消") } catch (_: CancellationException) { }
        assertTrue(db.voiceprint().samples().isEmpty())
    }

    private fun scoredVector(score: Float) = FloatArray(192).apply {
        this[0] = score; this[1] = kotlin.math.sqrt(1f - score * score)
    }

    @Test fun autoSamplesRequireScoreAndEffectiveSpeechAndRespectExclusionsAndDeduplicate() = runBlocking {
        enroll()
        val (boundary, _) = segment(seconds = 3)
        val (belowScore, _) = segment(start = 10000, seconds = 3)
        val (belowTime, _) = segment(start = 20000, seconds = 3)
        val (silentPart, _) = segment(start = 30000, seconds = 3)
        val (excluded, excludedLines) = segment(start = 40000, seconds = 3)
        audio[boundary.path] = ShortArray(32000) { 850 }
        audio[belowScore.path] = ShortArray(48000) { 849 }
        audio[belowTime.path] = ShortArray(31999) { 1000 }
        audio[silentPart.path] = ShortArray(32000) { if (it < 320) 0 else 1000 }
        repository = LocalVoiceprintRepository(db, scope, { audio.getValue(it.path) },
            { SpeakerEmbedding { scoredVector(it.first() / 1000f) } }, { scheduled.trySend(Unit); Unit }, { clock })
        action { repository.markNotMe(excludedLines.first().id) }
        assertFalse(repository.run())
        val auto = db.voiceprint().samples().filter { it.source == "auto" }
        assertEquals(listOf(boundary.id), auto.map { it.segmentId })
        assertEquals(2000L, auto.single().durationMillis)
        assertEquals(0.85f, db.voiceprint().lines(boundary.id).first().speakerScore!!, 0.00001f)
        assertNull(db.voiceprint().lines(excluded.id).first().speakerScore)
        // 自动样本不参与打分；再次排队已入样本的组，验证同组去重。
        db.transcribe().update(db.transcribe().segment(boundary.id).copy(voiceprintProcessedAt = null))
        assertFalse(repository.run())
        assertEquals(1, db.voiceprint().samples().count { it.segmentId == boundary.id })
    }

    @Test fun autoLimitEvictsOldestByTimeThenIdAndNeverManualSamples() = runBlocking {
        enroll()
        val (_, manualLines) = segment(start = 500, seconds = 3)
        action { repository.markMe(manualLines.first().id) }
        repeat(40) { i ->
            db.voiceprint().saveSample(VoiceprintSampleEntity(source = "auto", sourceLineId = null,
                segmentId = 1000L + i, groupKey = "tag:0", vector = VoiceprintMath.encode(vector(0)),
                durationMillis = 3000, createdAt = if (i == 39) 1 else 2))
        }
        val (newest, _) = segment(start = 10000, seconds = 3)
        val (next, _) = segment(start = 20000, seconds = 3)
        assertFalse(repository.run())
        val samples = db.voiceprint().samples()
        val auto = samples.filter { it.source == "auto" }
        assertEquals(40, auto.size)
        assertFalse(auto.any { it.segmentId == 1039L || it.segmentId == 1000L })
        assertTrue(auto.any { it.segmentId == newest.id })
        assertTrue(auto.any { it.segmentId == next.id })
        assertEquals(3, samples.count { it.source == "enroll" })
        assertEquals(1, samples.count { it.source == "line" })
        assertTrue(samples.filter { it.source == "enroll" }.all { it.createdAt == clock })
    }

    @Test fun confirmingAutoSamplePromotesItWithoutDecodingAndProtectsItFromEviction() = runBlocking {
        enroll(); val (segment, lines) = segment(seconds = 3)
        segment(start = 10000, seconds = 1) // 保留另一个有缓存的段，让后续处理执行自动样本淘汰。
        repository.run()
        val original = db.voiceprint().samples().single { it.source == "auto" }
        assertTrue(File(segment.path).delete()) // 音频过期才复用已有样本，不重新解码。
        failDecode = true
        action { repository.markMe(lines.first().id) }
        val promoted = db.voiceprint().samples().single { it.segmentId == segment.id }
        assertEquals(original.id, promoted.id)
        assertEquals("line", promoted.source)
        repeat(41) { i ->
            db.voiceprint().saveSample(VoiceprintSampleEntity(source = "auto", sourceLineId = null,
                segmentId = 1000L + i, groupKey = "tag:0", vector = VoiceprintMath.encode(vector(0)),
                durationMillis = 3000, createdAt = clock + i))
        }
        repository.run()
        assertEquals(40, db.voiceprint().samples().count { it.source == "auto" })
        assertEquals("line", db.voiceprint().samples().single { it.segmentId == segment.id }.source)
    }

    @Test fun correctionsCompleteWithinTwoSecondsWhileBackgroundEngineIsBlockedAndOldResultsCannotOverwrite() = runBlocking {
        enroll()
        val (slowSegment, slowLines) = segment(seconds = 3)
        val (_, manualLines) = segment(start = 10000, seconds = 3, sign = -1)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val closed = java.util.concurrent.atomic.AtomicInteger()
        repository = LocalVoiceprintRepository(db, scope, { audio.getValue(it.path) }, {
            object : SpeakerEmbedding, AutoCloseable {
                override fun compute(pcm: ShortArray): FloatArray {
                    if (pcm.first() > 0) {
                        entered.countDown()
                        check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    return vector(if (pcm.first() > 0) 0 else 1)
                }
                override fun close() { closed.incrementAndGet() }
            }
        }, { scheduled.trySend(Unit); Unit }, { clock })
        val background = async(Dispatchers.IO) { repository.run() }
        try {
            assertTrue(withContext(Dispatchers.IO) { entered.await(3, java.util.concurrent.TimeUnit.SECONDS) })
            val start = System.nanoTime()
            withTimeout(2000) { action { repository.markMe(manualLines.first().id) } }
            assertTrue((System.nanoTime() - start) / 1_000_000 < 2000)
            assertTrue(db.voiceprint().samples().any { it.sourceLineId == manualLines.first().id && it.source == "line" })
            withTimeout(2000) { action { repository.markNotMe(slowLines.first().id) } }
            assertFalse(background.isCompleted)
            assertEquals(listOf("tag:0"), db.voiceprint().exclusions(slowSegment.id))
            assertNull(db.voiceprint().lines(slowSegment.id).first().speakerScore)
        } finally { release.countDown() }
        assertTrue(background.await())
        assertFalse(db.voiceprint().samples().any { it.segmentId == slowSegment.id })
        assertNull(db.voiceprint().lines(slowSegment.id).first().speakerScore)
        assertEquals(2, closed.get()) // 人工与后台各自拥有并释放引擎。
        assertFalse(repository.run())
        assertNull(db.voiceprint().lines(slowSegment.id).first().speakerName)
    }

    @Test fun rescoringUsesCachedVectorsAndCurrentThresholdAndPreservesOtherNames() = runBlocking {
        enroll()
        val (target, _) = segment(seconds = 2)
        audio[target.path] = ShortArray(32000) { 700 }
        val (named, namedLines) = segment(start = 10000, seconds = 2)
        db.transcribe().deleteLines(named.id)
        db.transcribe().insertLines(namedLines.map { it.copy(speakerName = "同事") })
        repository = LocalVoiceprintRepository(db, scope, { file ->
            check(!failDecode); audio.getValue(file.path)
        }, { SpeakerEmbedding { pcm -> computations++; if (pcm.first() == 700.toShort()) scoredVector(0.55f) else vector(0) } },
            { scheduled.trySend(Unit); Unit }, { clock })
        repository.run()
        assertEquals("我", db.voiceprint().lines(target.id).first().speakerName)
        assertEquals(0.55f, db.voiceprint().lines(target.id).first().speakerScore!!, 0.00001f)
        val (correction, correctionLines) = segment(start = 20000, seconds = 3, sign = -1)
        assertTrue(File(correction.path).delete()) // 此段仅触发排除，不引入未缓存音频。
        // Top-3 不按时长加权：替换两条可信模板才会使 0.55 降到当前 SURE=0.50 以下。
        val originalSamples = db.voiceprint().samples().filter { it.source == "enroll" }
        val correctedVector = FloatArray(192).apply { this[1] = -1f }
        originalSamples.take(2).forEach {
            db.voiceprint().saveSample(it.copy(vector = VoiceprintMath.encode(correctedVector)))
        }
        // 排除纠正段，无需提取新声音；目标录音保留，后台必须命中窗口缓存。
        failDecode = true
        val before = computations
        action { repository.markNotMe(correctionLines.first().id) }
        assertFalse(repository.run())
        assertEquals(before, computations)
        assertNull(db.voiceprint().lines(target.id).first().speakerName)
        assertTrue(db.voiceprint().lines(target.id).first().speakerScore!! < WindowedVoiceprint.SURE)
        assertTrue(db.voiceprint().lines(named.id).all { it.speakerName == "同事" })
        originalSamples.forEach { db.voiceprint().saveSample(it) }
        action { repository.markNotMe(correctionLines.first().id) }
        assertFalse(repository.run())
        assertEquals(before, computations)
        assertEquals("我", db.voiceprint().lines(target.id).first().speakerName)
        action { repository.reset() }
        assertTrue(db.voiceprint().lines(named.id).all { it.speakerName == "同事" && it.speakerScore == null })
    }

    @Test fun persistentFeatureCacheSurvivesDatabaseReopenWithoutAudioOrEngine() = runBlocking {
        scope.coroutineContext[Job]!!.cancelAndJoin(); db.close()
        val file = File.createTempFile("voiceprint-db-", ".db", context.cacheDir).also { files += it }
        files += File("${file.path}.voiceprint-features")
        db = CaptureDatabase.open(context, file.path)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        repository = createRepository()
        enroll()
        val (segment, _) = segment(seconds = 3)
        // 单句 1.5 秒，窗口键与点击范围一致，且低于自动补样本的 2 秒门槛。
        db.transcribe().deleteLines(segment.id)
        db.transcribe().insertLines(listOf(TranscriptLineEntity(segmentId = segment.id,
            startAt = segment.startAt, endAt = segment.startAt + 1500, text = "短句", speakerTag = "0")))
        val lines = db.voiceprint().lines(segment.id)
        repository.run()
        assertFalse(db.voiceprint().samples().any { it.segmentId == segment.id })
        scope.coroutineContext[Job]!!.cancelAndJoin(); db.close()
        db = CaptureDatabase.open(context, file.path)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        repository = LocalVoiceprintRepository(db, scope, { error("不得重新解码") }, { error("不得重新加载模型") },
            { scheduled.trySend(Unit); Unit }, { clock })
        assertTrue(File(segment.path).delete())
        action { repository.markMe(lines.first().id) }
        assertFalse(repository.run())
        assertEquals("line", db.voiceprint().samples().single { it.segmentId == segment.id }.source)
        assertEquals(1f, db.voiceprint().lines(segment.id).first().speakerScore)
        action { repository.reset() }
        assertTrue(File("${file.path}.voiceprint-features").listFiles()!!.isEmpty())
    }

    @Test fun resetDuringBackgroundDecodeDoesNotRestoreSamplesResultsOrFeatures() = runBlocking {
        enroll(); val (segment, lines) = segment(seconds = 3)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var decodes = 0
        repository = LocalVoiceprintRepository(db, scope, { file ->
            decodes++
            if (decodes == 1) { entered.complete(Unit); release.await() }
            audio.getValue(file.path)
        }, { SpeakerEmbedding { vector(0) } }, { scheduled.trySend(Unit); Unit }, { clock })
        val background = async { repository.run() }
        try {
            withTimeout(3000) { entered.await() }
            withTimeout(2000) { action { repository.reset() } }
        } finally { release.complete(Unit) }
        assertTrue(background.await())
        assertTrue(db.voiceprint().samples().isEmpty())
        assertNull(db.transcribe().segment(segment.id).voiceprintProcessedAt)
        assertNull(db.voiceprint().lines(segment.id).first().speakerScore)
        action { repository.markMe(lines.first().id) }
        assertEquals(2, decodes) // reset 后旧轮次没有复活缓存，需重新提取。
    }

    @Test fun cleanupDoesNotDeleteAudioBeingReadByCorrectionBeforeSamplesAreReady() = runBlocking {
        val (segment, lines) = segment(seconds = 3)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repository = LocalVoiceprintRepository(db, scope, { file ->
            entered.complete(Unit); release.await(); audio.getValue(file.path)
        }, { SpeakerEmbedding { vector(0) } }, { scheduled.trySend(Unit); Unit }, { clock })
        installCleanup()
        repository.markMe(lines.first().id)
        try {
            withTimeout(3000) { entered.await() }
            repository.cleanupAudio()
            assertTrue(File(segment.path).isFile)
        } finally { release.complete(Unit) }
        withTimeout(3000) { scheduled.receive() }
        repository.cleanupAudio()
        assertTrue(File(segment.path).exists()) // 未处理完的原音频仍应保留。
        db.voiceprint().processed(segment.id, clock)
        repository.cleanupAudio()
        assertFalse(File(segment.path).exists())
    }
    private fun installCleanup() {
        val prefs = context.getSharedPreferences("sample-cleanup-test", Context.MODE_PRIVATE)
        prefs.edit().putInt("originalRetentionDays", 1).commit()
        val cleaner = app.resound.transcribe.LocalOriginalAudio(db, prefs, scope,
            guard = { block -> repository.withAudioCleanup(block) },
            playback = app.resound.transcribe.PlaybackCaptureHold(scope, {}), now = { clock })
        repository.cleanupOriginalAudio = { cleaner.cleanup(); Unit }
    }

    @Test fun deletingSampleRemovesAudioAndPreventsAutomaticRelearning() = runBlocking {
        enroll(); val (_, lines) = segment()
        action { repository.markMe(lines.first().id) }
        val sample = db.voiceprint().samples().single { it.source == "line" }
        assertNotNull(repository.sampleAudio("local:${sample.id}"))
        action { repository.deleteSample("local:${sample.id}") }
        assertNull(repository.sampleAudio("local:${sample.id}"))
        assertFalse(sampleStore.exists("local-${sample.id}"))
        repository.run()
        assertTrue(db.voiceprint().samples().none { it.segmentId == sample.segmentId })
    }

    @Test fun deletingPersonAndResetRemoveOnlyTheirAudio() = runBlocking {
        enroll()
        val person = repository.addPerson("测试人物").getOrThrow()
        repository.enrollPerson(person, ShortArray(160000) { -1000 }).getOrThrow(); scheduled.receive()
        val own = db.voiceprint().samples().map { it.id }
        val other = db.voiceprint().allSamples().single { it.personId == person }.id
        action { repository.deletePerson(person) }
        assertFalse(sampleStore.exists("local-$other"))
        assertTrue(own.all { sampleStore.exists("local-$it") })
        action { repository.reset() }
        assertEquals(0L, repository.sampleAudioBytes.value)
        assertTrue(db.voiceprint().samples().isEmpty())
    }

    @Test fun clearAudioKeepsVectorsAndRecognitionAndDisablesFallbackAcrossRestart() = runBlocking {
        enroll(); val (_, lines) = segment()
        action { repository.markMe(lines.first().id) }
        val before = db.voiceprint().samples()
        assertTrue(repository.sampleAudioBytes.value > 0)
        repository.clearSampleAudio().getOrThrow()
        val after = db.voiceprint().samples()
        assertEquals(before.size, after.size)
        before.zip(after).forEach { (old, current) ->
            assertArrayEquals(old.vector, current.vector)
            assertEquals(old, current.copy(vector = old.vector))
        }
        assertEquals(0L, repository.sampleAudioBytes.value)
        repository = createRepository()
        assertTrue(repository.samples(0).first().all { !it.playable })
        assertNull(repository.sampleAudio("local:${before.last().id}"))
        val (fresh, _) = segment(start = 20000)
        repository.run()
        assertTrue(db.voiceprint().lines(fresh.id).all { it.speakerName == "我" })
        repository.enrollPcm(ShortArray(160000) { 1000 }).getOrThrow(); scheduled.receive()
        assertTrue(repository.sampleAudioBytes.value > 0)
    }

    @Test fun legacySampleCanPlayFromOriginalWithoutChangingDatabase() = runBlocking {
        val (_, lines) = segment()
        action { repository.markMe(lines.first().id) }
        val sample = db.voiceprint().samples().single()
        sampleStore.delete("local-${sample.id}")
        val before = db.voiceprint().samples()
        assertNotNull(repository.sampleAudio("local:${sample.id}"))
        val after = db.voiceprint().samples()
        assertEquals(before.size, after.size)
        before.zip(after).forEach { (old, current) ->
            assertArrayEquals(old.vector, current.vector)
            assertEquals(old, current.copy(vector = old.vector))
        }
    }

    @Test fun manualReferencesUseCachedGroupAndAreRevokedOnReassignmentClearAndReset() = runBlocking {
        enroll()
        val (s, lines) = segment(sign = -1, seconds = 5)
        repository.run()
        assertTrue(File(s.path).delete())
        failDecode = true
        val id = lines.first().id
        suspend fun others() = db.voiceprint().recentOthers("manual", null, 12)
        action { repository.markNotMe(id) }
        assertEquals(s.id, others().single().segmentId)
        action { repository.markMe(id) }
        assertTrue(others().isEmpty())
        assertTrue(db.voiceprint().exclusions(s.id).isEmpty())
        action { repository.markNotMe(id) }
        action { repository.clearIdentity(id) }
        assertTrue(others().isEmpty())
        action { repository.markNotMe(id) }
        assertEquals(1, others().size)
        action { repository.reset() }
        assertTrue(others().isEmpty())
    }

    @Test fun automaticPicksLowestGroupWithoutNewInferenceOrRequeueAndRedoDoesNotTrain() = runBlocking {
        enroll()
        val (s, lines) = segment(seconds = 12)
        db.transcribe().deleteLines(s.id)
        db.transcribe().insertLines(listOf(lines.first(), lines.last().copy(speakerTag = "1")))
        audio[s.path] = ShortArray(12 * 16000) { if (it < 6 * 16000) 190 else 100 }
        computations = 0
        repository = LocalVoiceprintRepository(db, scope, { audio.getValue(it.path) }, {
            SpeakerEmbedding { computations++; scoredVector(it.first() / 1000f) }
        }, {}, { clock })
        assertFalse(repository.recognizeRedo(listOf(s.id)))
        assertTrue(db.voiceprint().recentOthers("auto", null, 38).isEmpty())
        assertFalse(repository.runSegment(s.id))
        assertEquals(4, computations)
        assertEquals("tag:1", db.voiceprint().recentOthers("auto", null, 38).single().groupKey)
        assertTrue(db.voiceprint().pending().isEmpty())
        assertTrue(db.voiceprint().people().isEmpty())
        assertTrue(db.voiceprint().lines(s.id).all { it.speakerName == null && it.speakerPersonId == null })
    }

    @Test fun referenceCapsUseRecordingTimeAndSkipCurrentSegmentBeforeTakingManualLimit() = runBlocking {
        val dao = db.voiceprint()
        val (s, _) = segment()
        repeat(41) { i ->
            val id = i + 10L
            db.capture().segment(s.copy(id = id, path = "fixture-$i"))
            val row = VoiceprintOtherEntity(id, "tag:0", 1, "auto", i.toLong(), 100L-i, VoiceprintMath.encode(vector(1)))
            dao.saveOther(row)
            if (i < 13) dao.saveOther(row.copy(groupKey = "tag:1", source = "manual"))
        }
        dao.trimOthers(38)
        assertEquals((50L downTo 13L).toList(), dao.recentOthers("auto", null, 50).map { it.segmentId })
        assertEquals(13, dao.recentOthers("manual", null, 50).size)
        assertEquals((21L downTo 10L).toList(), dao.recentOthers("manual", 22, 12).map { it.segmentId })
        val state = withTimeout(5000) { repository.state.first { it.others == 50 } }
        assertFalse(state.ready)
    }

    @Test fun progressCountsTrustedRecordingDatesAndReadyNamedTemplatesOnly() = runBlocking {
        val dao = db.voiceprint()
        val (s, lines) = segment(start = clock - 3 * 86_400_000L)
        val row = VoiceprintSampleEntity(source = "enroll", sourceLineId = null, segmentId = null, groupKey = null,
            vector = VoiceprintMath.encode(vector(0)), durationMillis = 10000, createdAt = clock)
        repeat(2) { dao.saveSample(row) }
        dao.saveSample(row.copy(source = "auto"))
        dao.saveSample(row.copy(source = "line-review"))
        val person = repository.addPerson("合成人物").getOrThrow()
        repeat(3) { dao.saveSample(row.copy(personId = person)) }
        val before = withTimeout(5000) { repository.state.first { it.others == 3 && it.samples == 2 } }
        assertEquals(20, before.seconds)
        assertFalse(before.ready)
        dao.saveSample(row.copy(source = "line", segmentId = s.id, sourceLineId = lines.first().id, groupKey = "tag:0"))
        val after = withTimeout(5000) { repository.state.first { it.ready } }
        assertEquals(3, after.samples)
        assertEquals(30, after.seconds)
        assertEquals(2, after.days)
        db.transcribe().deleteLines(s.id)
        val reopened = createRepository()
        assertEquals(2, withTimeout(5000) { reopened.state.first { it.ready }.days })
    }

    @Test fun privacyDeletionDuringManualInferenceCannotRestoreAnonymousSample() = runBlocking {
        val (s, lines) = segment()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repository = LocalVoiceprintRepository(db, scope, { file ->
            entered.complete(Unit); release.await(); audio.getValue(file.path)
        }, { SpeakerEmbedding { vector(1) } }, { scheduled.trySend(Unit) }, { clock })
        repository.markNotMe(lines.first().id)
        try {
            withTimeout(3000) {
                entered.await()
                assertEquals(listOf("tag:0"), db.voiceprint().exclusions(s.id))
                action { repository.reset() }
                assertTrue(db.voiceprint().exclusions(s.id).isEmpty())
                repository.withPrivacyDeletion { db.privacy().deleteSegment(s.id) }
            }
        } finally { release.complete(Unit) }
        withTimeout(3000) { scheduled.receive() }
        assertTrue(db.voiceprint().recentOthers("manual", null, 12).isEmpty())
    }

    @Test fun questionsFilterEntireGroupsSpreadDatesAndPlayOnlyExactSentence() = runBlocking {
        val (_, recent) = segment(start = clock - 40000, seconds = 6)
        segment(start = clock - 60000, seconds = 5)
        val (_, old) = segment(start = clock - 2 * 86_400_000, seconds = 4)
        segment(start = clock - 31 * 86_400_000L, seconds = 10)
        segment(start = clock - 90000, seconds = 3)
        val (missing, _) = segment(start = clock - 110000, seconds = 8)
        File(missing.path).delete()
        val (playback, _) = segment(start = clock - 120000, seconds = 8)
        db.transcribe().update(playback.copy(playbackMillis = 1))
        val (manual, group) = segment(start = clock - 130000, seconds = 8)
        db.voiceprint().identity(listOf(group.first().id), 0, "我", 1f, true)
        val (blocked, _) = segment(start = clock - 140000, seconds = 8)
        db.voiceprint().exclude(VoiceprintExclusionEntity(blocked.id, "tag:0", 1))
        val (pending, original) = segment(start = clock - 150000, seconds = 8)
        db.transcribe().deleteLines(pending.id)
        db.transcribe().insertLines(original.map { it.copy(speakerTag = "uncertain:1") })
        assertTrue(repository.questions(0).isEmpty())
        val result = repository.questions(2)
        assertEquals(listOf(recent.last().id, old.last().id), result.map { it.lineId })
        assertTrue(result.all { db.voiceprint().line(it.lineId)?.text == it.text })
        assertEquals(recent, db.voiceprint().lines(recent.first().segmentId))
        assertFalse(db.voiceprint().lines(manual.id).last().speakerManual)
        assertTrue(db.voiceprint().allSamples().isEmpty())
        repository.clearSampleAudio().getOrThrow()
        val wav = requireNotNull(repository.questionAudio(result.first().lineId))
        assertEquals(44L + 3000 * 32, wav.length())
        assertNotNull("答过的句子回头还能重听", repository.questionAudio(group.last().id))
        repository.withPrivacyDeletion { Unit }
        assertFalse(wav.exists())
    }

    @Test fun questionsComputeAtMostThirtySentencesReuseCacheAndPreferUncertainOwner() = runBlocking {
        enroll()
        val candidates = (1..32).map { i -> segment(start = clock - i * 10000L, seconds = 6) }
        val target = candidates[4]
        audio[target.first.path] = ShortArray(96000) { 480 }
        computations = 0
        repository = LocalVoiceprintRepository(db, scope, { audio.getValue(it.path) }, {
            SpeakerEmbedding { computations++; scoredVector(it.first() / 1000f) }
        }, {}, { clock })
        val result = repository.questions(10)
        assertEquals(10, result.size)
        assertEquals(target.second.last().id, result.first().lineId)
        assertEquals(30, computations)
        assertEquals(result, repository.questions(10))
        assertEquals(30, computations)
        assertEquals(10, result.map { db.voiceprint().line(it.lineId)!!.segmentId }.distinct().size)
    }

    @Test fun cancellingQuestionDecodeReleasesPinWithoutWritingIdentityOrCache() = runBlocking {
        val (s, lines) = segment(seconds = 6)
        val started = CompletableDeferred<Unit>()
        val slow = LocalVoiceprintRepository(db, scope, {
            started.complete(Unit); awaitCancellation()
        }, { error("取消后不能推理") }, {}, { clock })
        val job = launch { slow.questions() }
        withTimeout(3000) {
            started.await()
            slow.withAudioCleanup { assertTrue(s.id in it) }
            job.cancelAndJoin()
            slow.withAudioCleanup { assertTrue(it.isEmpty()) }
        }
        assertEquals(lines, db.voiceprint().lines(s.id))
        assertNull(db.transcribe().segment(s.id).voiceprintProcessedAt)
    }

    @Test fun changedTranscriptDuringInferenceIsNotOfferedOrCached() = runBlocking {
        val (s, lines) = segment(seconds = 6)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var reads = 0
        val slow = LocalVoiceprintRepository(db, scope, {
            reads++; entered.complete(Unit); release.await(); audio.getValue(it.path)
        }, { SpeakerEmbedding { vector(1) } }, {}, { clock })
        val job = async { slow.questions() }
        try {
            withTimeout(3000) { entered.await() }
            db.transcribe().editLineText(lines.last().id, "合成改写", clock)
        } finally { release.complete(Unit) }
        assertTrue(job.await().isEmpty())
        assertEquals("合成改写", slow.questions().single().text)
        assertEquals(2, reads)
        assertTrue(db.voiceprint().lines(s.id).all { !it.speakerManual && it.speakerName == null })
    }

    /** 快速确认是连着点的：前一句还在取声音，后一句已经答完，两句都要留下 */
    @Test fun rapidNotMeAnswersKeepEveryReference() = runBlocking {
        val (first, a) = segment(seconds = 6)
        val (second, b) = segment(start = 20_000, seconds = 6)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repository = LocalVoiceprintRepository(db, scope, { file ->
            if (file.path == first.path) { entered.complete(Unit); release.await() }
            audio.getValue(file.path)
        }, { SpeakerEmbedding { vector(1) } }, { scheduled.trySend(Unit) }, { clock }, sampleAudioStore = sampleStore)
        repository.markNotMe(a.first().id)
        try {
            withTimeout(3000) { entered.await() }
            action { repository.markNotMe(b.first().id) }
        } finally { release.complete(Unit) }
        withTimeout(3000) { scheduled.receive() }
        assertEquals(setOf(first.id, second.id), db.voiceprint().recentOthers("manual", null, 12).map { it.segmentId }.toSet())
    }

    /** 上一句的回答在挑句子、取声音期间存进来，不能让下一句变成“没有了”或放不出来 */
    @Test fun answeringDuringQuestionWorkDoesNotDropIt() = runBlocking {
        val (asked, lines) = segment(start = clock - 20_000, seconds = 6)
        val (_, earlier) = segment(start = clock - 60_000, seconds = 6)
        var entered = CompletableDeferred<Unit>()
        var release = CompletableDeferred<Unit>()
        repository = LocalVoiceprintRepository(db, scope, { file ->
            if (file.path == asked.path) { entered.complete(Unit); release.await() }
            audio.getValue(file.path)
        }, { SpeakerEmbedding { vector(0) } }, { scheduled.trySend(Unit) }, { clock }, sampleAudioStore = sampleStore)
        val picking = async(Dispatchers.IO) { repository.questions() }
        try { withTimeout(3000) { entered.await() }; action { repository.markMe(earlier.first().id) } } finally { release.complete(Unit) }
        assertEquals(asked.id, db.voiceprint().line(picking.await().single().lineId)!!.segmentId)

        entered = CompletableDeferred(); release = CompletableDeferred()
        val playing = async(Dispatchers.IO) { repository.questionAudio(lines.first().id) }
        try { withTimeout(3000) { entered.await() }; action { repository.markMe(earlier.last().id) } } finally { release.complete(Unit) }
        assertNotNull(playing.await())
    }
}
