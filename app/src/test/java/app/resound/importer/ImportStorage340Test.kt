package app.resound.importer

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.room.Room
import app.resound.data.CaptureDatabase
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** 卡 340：运行中目录被清、写入失败、原录音打不开，要各说各的，并能自己恢复 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ImportStorage340Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: CaptureDatabase
    private lateinit var scope: CoroutineScope
    private val root get() = AndroidAudioImporter.directory(context)
    private val tree = Uri.parse("content://calls/tree/root")
    private val now = 1794902400000L
    private val bytes = ByteArray(100) { it.toByte() }
    private val files = mutableListOf<FolderDocument>()
    private val docs = object : FolderDocuments {
        override fun acquire(tree: Uri) {}
        override fun granted(tree: Uri) = true
        override fun root(tree: Uri) = FolderDocument(tree, "通话录音", 0, 0, "vnd.android.document/directory")
        override fun visit(tree: Uri, emit: (FolderDocument) -> Unit) = files.forEach(emit)
        override fun stat(uri: Uri) = files.first { it.uri == uri }
        override fun fingerprint(document: FolderDocument) = audioFingerprint(ByteArrayInputStream(bytes))
        override fun metadata(document: FolderDocument) = AudioMetadata(60_000, null)
    }
    private fun add(name: String): FolderDocument {
        val file = FolderDocument(Uri.parse("content://calls/document/$name"), name, 100, now - 86_400_000)
        files += file
        shadowOf(context.contentResolver).registerInputStreamSupplier(file.uri) { ByteArrayInputStream(bytes) }
        return file
    }
    private fun importer() = AndroidAudioImporter(context, scope, inspect = { AudioMetadata(60_000, null) },
        describe = { SharedAudio("a.mp3", null) }, enqueue = {}, fingerprints = db.folderImports(), clock = { now })

    @Before fun setup() {
        listOf("folder-imports", "imports", "folder-import-problems").forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
        root.deleteRecursively(); File(context.cacheDir, "import").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver())
            .addCallback(ImportRecordSchema.callback).build()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
    @After fun close() = runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin(); db.close(); root.deleteRecursively(); Unit }

    @Test fun clearingCacheKeepsQueueAndNextImportWorks() = runBlocking {
        val file = add("a.mp3")
        val importer = importer()
        val first = importer.receive(listOf(file.uri)).single().getOrThrow()
        context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        assertTrue(importer.file(first.id).isFile)
        root.deleteRecursively()
        assertTrue(importer.receive(listOf(file.uri)).single().isSuccess)
    }

    @Test fun queuedFilesMoveOutOfCacheOnUpgrade() {
        val id = java.util.UUID.randomUUID().toString()
        val row = JSONObject().put("id", id).put("name", "a.mp3").put("duration", 60_000).put("suggested", now).put("start", now)
        context.getSharedPreferences("imports", 0).edit().putString("entries", JSONArray(listOf(row)).toString()).commit()
        val old = File(context.cacheDir, "import").apply { mkdirs() }
        File(old, id).writeBytes(bytes); File(old, "orphan").writeBytes(bytes)
        val importer = importer()
        assertArrayEquals(bytes, importer.file(id).readBytes())
        assertFalse(old.exists())
        assertEquals(1, root.listFiles()!!.size)
    }

    @Test fun reasonsSeparateSourceFromStorage() = runBlocking {
        assertEquals("原文件不在了", FolderImportProblems.reason(FileNotFoundException("open failed: ENOENT")))
        assertEquals("手机不允许读取这个录音", FolderImportProblems.reason(FileNotFoundException("open failed: EACCES (Permission denied)")))
        assertEquals("手机空间不足，清理后再试", FolderImportProblems.storage(IOException("write failed: ENOSPC (No space left on device)")))
        val file = add("a.mp3")
        val importer = importer()
        root.deleteRecursively(); root.writeText("占位")
        assertEquals("涛声没能保存这个录音，可以重试", importer.receive(listOf(file.uri)).single().exceptionOrNull()!!.message)
    }

    /** 一次写入失败后，下次扫描自动导入，且原来那行变成已导入，不留“未转写” */
    @Test fun failedNewRecordingIsImportedByNextScan() = runBlocking {
        val importer = importer()
        val folders = AndroidFolderImports(context, db, scope, importer, docs, { now }, { _, _, _ -> }, {}, deferScan = { false })
        folders.addHistory(tree, ImportKind.Call, FolderHistory.OnlyNew)
        add("张三_20261116153012.mp3")
        folders.scan()
        root.deleteRecursively(); root.writeText("占位")
        folders.scan()
        assertNull(importer.next())
        assertEquals("Missing", db.folderRecordings().all().single().state)
        assertTrue(root.delete())
        folders.scan()
        val entry = requireNotNull(importer.next())
        val row = db.folderRecordings().all().single()
        assertEquals("Imported", row.state)
        assertEquals(entry.pending.id, row.pendingId)
        folders.scan()
        assertEquals(1, importer.progress.value.queued)
    }
}
