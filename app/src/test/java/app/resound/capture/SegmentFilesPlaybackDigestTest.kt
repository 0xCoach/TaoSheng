package app.resound.capture

import app.resound.data.allAudio
import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.data.CaptureDao
import app.resound.data.CaptureDatabase
import app.resound.data.SegmentEntity
import app.resound.transcribe.PlaybackMode
import app.resound.transcribe.PlaybackSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class SegmentFilesPlaybackDigestTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val samples = ShortArray(CaptureTuning.MIN_SPEECH_SAMPLES)

    @Test fun spoolRecoversCurrentAndLegacyPlaybackDecisions() = runBlocking {
        context.deleteDatabase("segment-playback-digest.db")
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).allowMainThreadQueries().build()
        val spool = File(context.filesDir, "segment-spool")
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val settings = playbackSettings(context.getSharedPreferences("transcribe", 0), 0L)
        val files1 = SegmentFiles(context, db.capture(), scope1, settings)
        files1.awaitReady()
        scope1.coroutineContext[Job]!!.cancelAndJoin()
        val produced = listOf(
            record(files1, settings, 1_700_000_000_000L, playbackSamples = samples.size.toLong(), include = false),
            record(files1, settings, 1_700_000_010_000L, playbackSamples = samples.size.toLong(), include = true),
            record(files1, settings, 1_700_000_020_000L, playbackSamples = 0, include = true),
        )

        produced.forEach { (base, bytes) ->
            val onDisk = File(spool, "$base.playback")
            assertTrue(onDisk.isFile)
            assertEquals(bytes, onDisk.readText())
        }
        val legacyBase = record(files1, settings, 1_700_000_030_000L, playbackSamples = 0, include = true).first
        File(spool, "$legacyBase.playback").writeText("500:false:false")

        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val files2 = SegmentFiles(context, db.capture(), scope2)
        try {
            files2.awaitReady()
            val rows = withTimeout(8_000) {
                var found = emptyList<app.resound.data.SegmentEntity>()
                while (found.size < 4) {
                    found = db.transcribe().allAudio().sortedBy { it.startAt }
                    if (found.size < 4) delay(20)
                }
                found
            }
            assertEquals(listOf(1, 2, 0, 1), rows.map { it.playbackDigest })
            assertEquals(listOf("SkippedPlayback", "Pending", "Pending", "Pending"), rows.map { it.status })
            assertEquals(listOf(1000L, 1000L, 0L, 500L), rows.map { it.playbackMillis })
            assertTrue(rows.take(3).all { it.speakerIntervals != null })
            assertNull(rows.last().speakerIntervals)
        } finally {
            scope2.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
        }
    }

    @Test fun slowTranscriptionDoesNotBlockNextSaveOrPrivacyDeletion() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val settings = playbackSettings(context.getSharedPreferences("transcribe", 0), 0L)
        val files = SegmentFiles(context, db.capture(), scope, settings)
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val resume = kotlinx.coroutines.CompletableDeferred<Unit>()
        val again = kotlinx.coroutines.CompletableDeferred<Unit>()
        files.onSaved = { if (!entered.complete(Unit)) again.complete(Unit); resume.await() }
        try {
            files.awaitReady()
            record(files, settings, 1_700_000_000_000L, 0, true)
            withTimeout(5_000) { entered.await() }
            record(files, settings, 1_700_000_010_000L, 0, true)
            withTimeout(2_000) {
                while (db.transcribe().allAudio().size != 2) delay(10)
                files.withRecentDeletion(0, 1) { Unit }
            }
            resume.complete(Unit)
            withTimeout(2_000) { again.await() }
        } finally {
            resume.complete(Unit)
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
        }
    }

    @Test fun interruptedSaveRetriesInProcessButRespectsRecentDeletion() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).allowMainThreadQueries().build()
        val spool = File(context.filesDir, "segment-spool").apply { mkdirs() }
        val start = 1_700_000_000_000L
        val files = listOf(start, start + 10_000L).map { time ->
            File(spool, "${time}_test.pcm").apply {
                writeBytes(ByteArray(32000))
                plantOgg(this)
                File(spool, "$nameWithoutExtension.playback").writeText("{")
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val saver = SegmentFiles(context, db.capture(), scope)
        try {
            saver.awaitReady()
            withTimeout(5_000) {
                while (!context.getSharedPreferences("capture", 0).getString("lastSegmentError", "").orEmpty()
                        .contains(files.last().name)) delay(10)
            }
            assertTrue(files.all { it.exists() })
            saver.withRecentDeletion(start, start + 1000) { Unit }
            File(spool, "${files.last().nameWithoutExtension}.playback").writeText("0:false:false")
            withTimeout(6_000) { while (files.any { it.exists() }) delay(10) }
            assertEquals(listOf(start + 10_000), db.transcribe().allAudio().map { it.startAt })
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
        }
    }

    @Test fun damagedPlaybackStopsPollingButTransientStorageFailureStillRecovers() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).allowMainThreadQueries().build()
        val spool = File(context.filesDir, "segment-spool").apply { mkdirs() }
        val start = 1_700_000_000_000L
        val broken = File(spool, "${start}_broken.pcm").apply { writeBytes(ByteArray(32000)) }
        val metadata = File(spool, "${start}_broken.playback").apply { writeText("{") }
        val valid = File(spool, "${start + 10000}_valid.pcm").apply { writeBytes(ByteArray(32000)) }
        plantOgg(broken)
        plantOgg(valid)
        var attempts = 0
        val dao = object : CaptureDao by db.capture() {
            override suspend fun segment(row: SegmentEntity) {
                if (row.startAt == start + 10000 && ++attempts == 1) {
                    // 模拟积压。损坏片段的两秒复查到期时，首轮扫描仍在处理这一段。
                    delay(2_500)
                    throw java.io.IOException("临时写入失败")
                }
                db.capture().segment(row)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val saver = SegmentFiles(context, dao, scope)
        try {
            saver.awaitReady()
            withTimeout(6_000) {
                while (valid.exists() || "等待重试=false" !in saver.diagnostics()) delay(20)
            }
            assertEquals(2, attempts)
            assertEquals(listOf(start + 10000), db.transcribe().allAudio().map { it.startAt })
            assertEquals(32000L, broken.length())
            assertEquals("{", metadata.readText())
            saver.withRecentDeletion(start, start + 1000) { Unit }
            assertTrue(!broken.exists() && !metadata.exists())
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
        }
    }

    @Test fun interruptedPlaybackWriteUsesTheCommittedSkipDecision() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).allowMainThreadQueries().build()
        val spool = File(context.filesDir, "segment-spool").apply { mkdirs() }
        val base = "1700000000000_restore"
        val pcm = File(spool, "$base.pcm").apply { writeBytes(ByteArray(32000)) }
        plantOgg(pcm)
        File(spool, "$base.playback").writeText("{")
        File(spool, "$base.playback.bak").writeText("1000:true:false")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val saver = SegmentFiles(context, db.capture(), scope)
        try {
            saver.awaitReady()
            withTimeout(5_000) { while (db.transcribe().allAudio().isEmpty()) delay(20) }
            assertEquals("SkippedPlayback", db.transcribe().allAudio().single().status)
            saver.withRecentDeletion(0, 1) { Unit }
            assertTrue(spool.listFiles().orEmpty().none { it.name.startsWith(base) })
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
        }
    }

    @Test fun overloadedQueueRecoversEveryFileAcrossPagesWithoutRestart() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val settings = playbackSettings(context.getSharedPreferences("transcribe", 0), 0L)
        val files = SegmentFiles(context, db.capture(), scope, settings)
        val start = 1_700_000_000_000L
        val spool = File(context.filesDir, "segment-spool")
        try {
            files.awaitReady()
            files.withRecentDeletion(0, 1) {
                // 持有编码锁模拟积压。前 960 段只在磁盘，后 40 段强制触发队列溢出。
                for (i in 0 until 960) {
                    val pcm = File(spool, "${start + 2_000L * i}_pending.pcm")
                    pcm.writeBytes(byteArrayOf(1, 0))
                    plantOgg(pcm)
                }
                for (i in 960 until 1000) record(files, settings, start + 2_000L * i, 0, true)
            }
            withTimeout(30_000) {
                while (spool.listFiles().orEmpty().any { it.extension == "pcm" }) delay(50)
            }
            val rows = db.transcribe().allAudio()
            assertEquals(1000, rows.size)
            assertEquals(1000, rows.map { it.startAt }.distinct().size)
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
        }
    }

    @Config(sdk = [33])
    @Test fun failedFinalPlaybackWritePreservesSkipAndNextRecording() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val settings = playbackSettings(context.getSharedPreferences("transcribe", 0), 0L)
        val files = SegmentFiles(context, db.capture(), scope, settings)
        val start = 1_700_000_000_000L
        try {
            files.awaitReady()
            settings.setDefault(PlaybackMode.Skip)
            val sink = files.sink(start)
            sink.begin(0)
            sink.write(samples)
            sink.playback(0)
            sink.confirmed()
            val spool = File(context.filesDir, "segment-spool")
            val first = spool.listFiles()!!.single { it.extension == "recording" }
            plantOgg(first)
            val blocked = File(spool, first.nameWithoutExtension + ".playback.new")
            assertTrue(blocked.mkdir())
            sink.speakerRange(0, samples.size.toLong())
            sink.end(samples.size.toLong(), true)
            record(files, settings, start + 10_000, 0, true)
            withTimeout(5_000) {
                while (db.transcribe().allAudio().isEmpty()) delay(20)
            }
            assertEquals(start + 10_000, db.transcribe().allAudio().single().startAt)
            assertTrue(blocked.delete())
            withTimeout(8_000) {
                while (db.transcribe().allAudio().size < 2) delay(20)
            }
            val rows = db.transcribe().allAudio().sortedBy { it.startAt }
            assertEquals(listOf("SkippedPlayback", "Pending"), rows.map { it.status })
            assertEquals(1000L, rows.first().playbackMillis)
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
        }
    }

    private fun record(
        files: SegmentFiles,
        settings: PlaybackSettings,
        epoch: Long,
        playbackSamples: Long,
        include: Boolean,
    ): Pair<String, String> {
        settings.setDefault(if (include) PlaybackMode.Digest else PlaybackMode.Skip)
        val sink = files.sink(epoch)
        sink.begin(0)
        sink.write(samples)
        if (playbackSamples > 0) sink.speakerRange(0, playbackSamples)
        sink.playback(playbackSamples)
        sink.confirmed()
        val spool = File(context.filesDir, "segment-spool")
        val recording = spool.listFiles()!!.single { it.extension == "recording" && it.name.startsWith("${epoch}_") }
        val base = recording.nameWithoutExtension
        val playback = File(spool, "$base.playback")
        assertTrue("producer 应写出 .playback", playback.isFile)
        val bytes = playback.readText()
        plantOgg(recording)
        sink.end(samples.size.toLong(), true)
        return base to bytes
    }

    private fun plantOgg(recording: File) {
        val start = recording.nameWithoutExtension.substringBefore('_').toLong()
        val local = Instant.ofEpochMilli(start).atZone(ZoneId.systemDefault())
        val folder = File(context.filesDir, "segments/${local.toLocalDate()}").apply { mkdirs() }
        val base = File(folder, "${local.format(DateTimeFormatter.ofPattern("HH-mm-ss-SSS"))}_${recording.nameWithoutExtension}")
        File(base.path + ".ogg").writeBytes(byteArrayOf(1, 2, 3, 4))
    }
}
