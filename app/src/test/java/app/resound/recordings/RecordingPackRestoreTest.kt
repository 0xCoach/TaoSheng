package app.resound.recordings

import android.app.Application
import android.content.Context
import android.net.Uri
import app.resound.audio.OggOpusWriter
import app.resound.audio.OpusJoiner
import app.resound.backup.BackupRestore
import app.resound.backup.DayVolumes
import app.resound.data.*
import app.resound.transcribe.LocalOriginalAudio
import app.resound.transcribe.PlaybackCaptureHold
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RecordingPackRestoreTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var db: CaptureDatabase
    private val uri = Uri.parse("content://test/recordings.zip")
    private val restored get() = File(context.filesDir, RESTORED_RECORDINGS)
    private val originals get() = File(context.filesDir, "segments")
    private val at = 1700000000000L

    @Before fun setup() {
        context.deleteDatabase("capture.db")
        db = CaptureDatabase.open(context)
        originals.mkdirs()
    }

    @After fun close() = runBlocking {
        scope.coroutineContext[Job]!!.cancelAndJoin()
        db.close()
        restored.deleteRecursively()
        originals.deleteRecursively()
        Unit
    }

    private fun local() = LocalOriginalAudio(db, context.getSharedPreferences("retention", 0), scope,
        playback = PlaybackCaptureHold(scope, {}))
    private suspend fun seed(id: Long): RecordingSource {
        val file = File(originals, "$id.ogg")
        val head = "OpusHead".toByteArray() + byteArrayOf(1, 1) + ByteArray(9)
        OggOpusWriter(file, head).use {
            it.write(byteArrayOf(0xf8.toByte(), -1, -2))
            it.finish(null)
        }
        val start = at + id * 60_000
        val segment = SegmentEntity(id, start, start + 20, "mic", file.path, file.length(), "Done",
            completedAt = start + 100, localAudio = 1)
        db.capture().segment(segment)
        val line = TranscriptLineEntity(id, id, start, start + 20, "合成原话$id", null, digestedAt = start)
        db.transcribe().insertLines(listOf(line))
        return RecordingSource(SegmentWithLines(segment, listOf(line)))
    }

    private suspend fun pack(vararg rows: RecordingSource): ByteArray {
        val out = ByteArrayOutputStream()
        RecordingZip.write(out, rows.toList(), false) {}
        return out.toByteArray()
    }

    private suspend fun RecordingPackRestore.scanBytes(bytes: ByteArray): PackRestoreState {
        shadowOf(context.contentResolver).registerInputStream(uri, bytes.inputStream())
        scan(uri)
        return withTimeout(10000) { state.first { it !is PackRestoreState.Scanning } }
    }

    private suspend fun RecordingPackRestore.finish(): PackRestoreState {
        restore()
        return withTimeout(10000) { state.first { it is PackRestoreState.Finished || it is PackRestoreState.Failed } }
    }

    @Test fun separateDataAndAudioRoundTripReplaysWithoutReprocessingAndSurvivesExpiry() = runBlocking {
        val original = seed(1)
        val bytes = original.file.readBytes()
        val zip = pack(original)
        val bundle = File(context.cacheDir, "history.zip")
        DayVolumes.export(context, db, File(context.cacheDir, "day-work").apply { mkdirs() }, bundle, null)
        assertTrue(original.file.delete())
        db.writeSql("DELETE FROM segments")
        BackupRestore.restoreFile(context, bundle, db, closeDatabase = db::close, restartProcess = {})
        BackupRestore.applyPending(context)
        db = CaptureDatabase.open(context)
        val audio = local()
        val task = RecordingPackRestore(context, db, scope, audio::withRestoreLock)
        assertEquals(PackRestoreState.Preview(1, 1, 0, 0, bytes.size.toLong(), false, true), task.scanBytes(zip))
        assertNull(audio.locate(1))
        assertEquals(PackRestoreState.Finished(1, 0, 0, false), task.finish())
        val label = db.transcribe().segment(1)
        assertEquals("Done", label.status)
        assertEquals(0, label.attempts)
        assertEquals(1, label.localAudio)
        assertEquals(original.row.lines, db.transcribe().linesForRedo(1))
        assertTrue(db.voiceprint().pending().isEmpty())
        val copy = audio.locate(1)!!.file
        assertArrayEquals(bytes, copy.readBytes())
        assertNotNull(OpusJoiner.read(copy))
        assertEquals(0, audio.cleanup().segments)
        assertEquals(copy, RecordingSources(db, originals).load().single().file)
        assertTrue(RecordingSources(db, originals).days().isNotEmpty())
        assertTrue(RecordingSources(db, originals, includeImports = true).loadIds(setOf(1)).isEmpty())
        task.reset()
        assertEquals(PackRestoreState.Preview(1, 0, 1, 0, 0, false, true), task.scanBytes(zip))
        task.cancel()
        withTimeout(5000) { task.state.first { it == PackRestoreState.Idle } }
        assertEquals(1, audio.clear(true).segments)
        assertFalse(copy.exists())
        assertEquals(original.row.lines, db.transcribe().linesForRedo(1))
    }

    @Test fun rechecksDeletionAndExistingFileAtCommitAndSkipsBadAudio() = runBlocking {
        val a = seed(1)
        val b = seed(2)
        val c = seed(3)
        val d = seed(4)
        c.file.writeBytes(ByteArray(c.file.length().toInt()))
        val zip = pack(a, b, c, d)
        listOf(a, b, c, d).forEach { it.file.delete() }
        val task = RecordingPackRestore(context, db, scope, local()::withRestoreLock)
        assertEquals(4, (task.scanBytes(zip) as PackRestoreState.Preview).matched)
        db.transcribe().deleteLines(1)
        b.file.writeText("保留")
        assertEquals(PackRestoreState.Finished(1, 0, 3, false), task.finish())
        assertFalse(a.file.exists())
        assertEquals("保留", b.file.readText())
        assertEquals(c.file.path, db.transcribe().segment(3).path)
        assertEquals(1, restored.listFiles()!!.size)
        assertEquals(1, task.revision.value)
    }

    @Test fun alteredDigestIsRejectedButOriginalLegacyTextRestoresTheSameClip() = runBlocking {
        val row = seed(1)
        val archive = File(context.cacheDir, "source.zip")
        RecordingZip.write(archive.outputStream(), listOf(row), true) {}
        fun copy(legacy: Boolean): ByteArray {
            val output = ByteArrayOutputStream()
            ZipFile(archive).use { zip ->
                ZipOutputStream(output).use { out ->
                    for (entry in zip.entries().asSequence()) {
                        val manifest = entry.name == RecordingPackIndex.NAME
                        if (manifest && legacy) continue
                        val bytes = zip.getInputStream(entry).use { it.readBytes() }
                        if (manifest) {
                            val start = String(bytes).substringBefore("\"sha256\":\"").toByteArray().size + 10
                            bytes[start] = if (bytes[start] == 48.toByte()) 49 else 48
                        }
                        out.putNextEntry(ZipEntry(entry.name).apply {
                            method = ZipEntry.STORED
                            size = bytes.size.toLong()
                            compressedSize = size
                            crc = CRC32().apply { update(bytes) }.value
                        })
                        out.write(bytes)
                        out.closeEntry()
                    }
                }
            }
            return output.toByteArray()
        }
        val expected = row.file.readBytes()
        row.file.delete()
        val audio = local()
        val task = RecordingPackRestore(context, db, scope, audio::withRestoreLock)
        assertEquals(1, (task.scanBytes(copy(false)) as PackRestoreState.Preview).matched)
        assertEquals(PackRestoreState.Finished(0, 0, 1, false), task.finish())
        assertNull(audio.locate(1))
        task.reset()
        val preview = task.scanBytes(copy(true)) as PackRestoreState.Preview
        assertTrue(preview.legacy)
        assertEquals(1, preview.matched)
        assertEquals(PackRestoreState.Finished(1, 0, 0, false), task.finish())
        assertArrayEquals(expected, audio.locate(1)!!.file.readBytes())
    }

    @Test fun cancellationAfterFirstPageResumesOnlyMissingAndReconcilesInterruptedMoves() = runBlocking {
        val rows = (1L..65L).map { seed(it) }
        val zip = pack(*rows.toTypedArray())
        rows.forEach { it.file.delete() }
        val audio = local()
        val secondPage = CompletableDeferred<Unit>()
        var commits = 0
        val task = RecordingPackRestore(context, db, scope) { block ->
            if (++commits == 2) {
                secondPage.complete(Unit)
                awaitCancellation()
            }
            audio.withRestoreLock(block)
        }
        assertEquals(65, (task.scanBytes(zip) as PackRestoreState.Preview).matched)
        task.restore()
        withTimeout(10000) { secondPage.await() }
        task.cancel()
        assertEquals(PackRestoreState.Finished(64, 0, 1, true),
            withTimeout(5000) { task.state.first { it is PackRestoreState.Finished } })
        val saved = restored.listFiles()!!.first()
        val orphan = File(restored, "99-${java.util.UUID.randomUUID()}.ogg").apply { writeText("未提交") }
        File(restored, ".pending").writeText(saved.name + "\n" + orphan.name)
        RestoredFiles(restored, db, audio::withRestoreLock).reconcile()
        assertTrue(saved.exists())
        assertFalse(orphan.exists())
        task.reset()
        val remaining = task.scanBytes(zip) as PackRestoreState.Preview
        assertEquals(1, remaining.matched)
        assertEquals(64, remaining.existing)
        assertEquals(PackRestoreState.Finished(1, 64, 0, false), task.finish())
        assertEquals(65, restored.listFiles()!!.size)
    }

    @Test fun databaseFailureRollsBackRenamesAndKeepsOriginalReferences() = runBlocking {
        val a = seed(1)
        val b = seed(2)
        val zip = pack(a, b)
        a.file.delete()
        b.file.delete()
        db.writeSql("""CREATE TRIGGER stop_second_move BEFORE UPDATE OF path ON segments
            WHEN OLD.id=2 BEGIN SELECT RAISE(ABORT, 'interrupted'); END""")
        val task = RecordingPackRestore(context, db, scope, local()::withRestoreLock)
        assertEquals(2, (task.scanBytes(zip) as PackRestoreState.Preview).matched)
        assertTrue(task.finish() is PackRestoreState.Failed)
        assertEquals(a.file.path, db.transcribe().segment(1).path)
        assertEquals(b.file.path, db.transcribe().segment(2).path)
        assertTrue(restored.listFiles().orEmpty().isEmpty())
        assertEquals(0, task.revision.value)
    }

    @Test fun rejectsTraversalAndCancelsBeforeApplying() = runBlocking {
        val row = seed(1)
        val zip = pack(row)
        row.file.delete()
        val unsafe = ByteArrayOutputStream()
        ZipOutputStream(unsafe).use { it.putNextEntry(ZipEntry("../outside.ogg")); it.write(1) }
        val task = RecordingPackRestore(context, db, scope, local()::withRestoreLock)
        assertTrue(task.scanBytes(unsafe.toByteArray()) is PackRestoreState.Failed)
        task.reset()
        assertTrue(task.scanBytes(zip) is PackRestoreState.Preview)
        task.cancel()
        withTimeout(5000) { task.state.first { it == PackRestoreState.Idle } }
        assertNull(local().locate(1))
        assertFalse(restored.exists())
    }
}
