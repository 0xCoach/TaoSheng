package app.resound.importer

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield

/** 单轮目录清单。只在应用私有缓存中暂存，不留在主库或备份中。
 * SAF 不保证分页、顺序或唯一性。完整读完后才允许核对缺失项。
 */
internal class FolderScanIndex private constructor(private val db: SQLiteDatabase) {
    companion object {
        const val PAGE = 128
        private val active = mutableSetOf<File>()

        suspend fun <T> read(context: Context, source: FolderDocuments, tree: Uri, block: suspend (FolderScanIndex) -> T): T {
            val dir = File(context.cacheDir, "folder-scans")
            val path = synchronized(active) {
                check(dir.isDirectory || dir.mkdirs())
                // 异常退出遗留的清单不复用。所有扫描在主进程中执行。
                if (active.isEmpty()) dir.listFiles()?.filter { it.extension == "db" }?.forEach { SQLiteDatabase.deleteDatabase(it) }
                File.createTempFile("scan-", ".db", dir).also { active.add(it) }
            }
            try {
                SQLiteDatabase.openOrCreateDatabase(path, null).use { database ->
                    val index = FolderScanIndex(database)
                    index.collect(source, tree)
                    if (!source.granted(tree)) throw SecurityException()
                    return block(index)
                }
            } finally {
                synchronized(active) {
                    active.remove(path)
                    SQLiteDatabase.deleteDatabase(path)
                }
            }
        }
    }

    private var fileCount = 0

    private suspend fun collect(source: FolderDocuments, tree: Uri) {
        val coroutine = currentCoroutineContext()
        db.beginTransaction()
        try {
            // 建表和填充同一次提交，避免每轮扫描额外同步一次临时清单。
            db.execSQL("CREATE TABLE files(uri TEXT UNIQUE NOT NULL, name TEXT, size INTEGER, modified INTEGER, mime TEXT)")
            db.compileStatement("INSERT OR IGNORE INTO files VALUES(?,?,?,?,?)").use { insert ->
                source.visit(tree) { file ->
                    coroutine.ensureActive()
                    insert.bindString(1, file.uri.toString())
                    insert.bindString(2, file.name)
                    insert.bindLong(3, file.size)
                    insert.bindLong(4, file.modified)
                    insert.bindString(5, file.mime)
                    if (insert.executeInsert() != -1L) fileCount++
                }
            }
            db.setTransactionSuccessful()
            app.resound.MediaWorkBudget.directory(fileCount)
        } finally {
            db.endTransaction()
        }
    }

    suspend fun pages(action: suspend (List<FolderDocument>) -> Unit) {
        var after = 0L
        while (true) {
            yield()
            val rows = ArrayList<FolderDocument>(PAGE)
            db.rawQuery("SELECT rowid,* FROM files WHERE rowid>? ORDER BY rowid LIMIT $PAGE", arrayOf(after.toString())).use { c ->
                while (c.moveToNext()) {
                    after = c.getLong(0)
                    rows += FolderDocument(Uri.parse(c.getString(1)), c.getString(2), c.getLong(3), c.getLong(4), c.getString(5))
                }
            }
            if (rows.isEmpty()) return
            action(rows)
            if (rows.size < PAGE) return
        }
    }

    private fun present(keys: List<String>): Set<String> {
        if (keys.isEmpty()) return emptySet()
        val args = keys.joinToString(",") { "?" }
        return db.rawQuery("SELECT uri FROM files WHERE uri IN ($args)", keys.toTypedArray()).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }
    }

    suspend fun reconcile(folder: String, dao: FolderRecordingDao, observations: FolderImportDao) {
        var after = 0L
        while (true) {
            val rows = dao.presence(folder, after)
            if (rows.isEmpty()) break
            val found = present(rows.map { it.documentUri })
            for (row in rows) {
                val next = if (row.documentUri !in found) "Missing" else if (row.state == "Missing") "Listed" else row.state
                if (next != row.state) dao.markPresence(row.id, row.state, next)
            }
            after = rows.last().id
        }
        // 调用前已按去重清单逐页确认或写入全部当前文件，观察记录的写入也由扫描锁串行。
        // 此时当前集合是观察集合的子集，排除空串基线后等量才可省掉第二遍核对。
        if (observations.observedFileCount(folder) == fileCount.toLong()) return
        var key = ""
        while (true) {
            val keys = observations.observedKeys(folder, key)
            if (keys.isEmpty()) break
            val found = present(keys)
            val missing = keys.filterNot { it in found }
            if (missing.isNotEmpty()) observations.forget(folder, missing)
            key = keys.last()
        }
    }

    /** 换设备后只有新旧两侧均唯一匹配时才迁移。临时索引跨页核对同名同大小的文件。 */
    suspend fun rebind(folder: String, dao: FolderRecordingDao, accessible: Set<String>) {
        db.execSQL("CREATE TABLE old(id INTEGER PRIMARY KEY, uri TEXT, name TEXT, size INTEGER)")
        var after = 0L
        var any = false
        while (true) {
            val rows = dao.unimported(after)
            if (rows.isEmpty()) break
            db.beginTransaction()
            try {
                for (row in rows) if (row.folderId !in accessible) {
                    db.execSQL("INSERT INTO old VALUES(?,?,?,?)", arrayOf<Any>(row.id, row.documentUri, row.fileName, row.size))
                    any = true
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            after = rows.last().id
        }
        if (!any) return
        db.execSQL("CREATE INDEX oldUri ON old(uri)")
        db.execSQL("CREATE INDEX oldName ON old(name,size)")
        db.execSQL("CREATE INDEX fileName ON files(name,size)")
        pages { files ->
            for (file in files) {
                if (file.size <= 0) continue
                val uri = file.uri.toString()
                val size = file.size.toString()
                val id = db.rawQuery("""SELECT id FROM old WHERE (uri=? OR (name=? AND size=?))
                    AND (SELECT COUNT(*) FROM files WHERE name=? AND size=?)=1 LIMIT 2""",
                    arrayOf(uri, file.name, size, file.name, size)).use { if (it.count == 1 && it.moveToFirst()) it.getLong(0) else null }
                    ?: continue
                if (dao.find(folder, uri) != null) continue
                val row = dao.get(id) ?: continue
                if (row.state == "Imported" || row.folderId in accessible) continue
                dao.update(row.copy(folderId=folder,documentUri=uri,state="Listed",pendingId=null,backfill=false))
                db.execSQL("DELETE FROM old WHERE id=?", arrayOf(id))
            }
        }
    }
}
