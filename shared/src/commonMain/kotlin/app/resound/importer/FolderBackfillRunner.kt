package app.resound.importer

import app.resound.data.IMPORT_STOPPED
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 平台只提供读文件、入队、时钟和通知；排队、续做、去重、整轮完成由共用层决定。 */
data class FolderQueueProbe(val size: Long, val modified: Long, val fingerprint: String)

class FolderBackfillRunner(
    private val dao: FolderRecordingDao, private val imports: ImportRecordDao,
    private val now: () -> Long, private val paused: () -> Boolean, private val newFilesPending: () -> Boolean,
    private val enabledFolders: () -> Set<String>, private val running: () -> Boolean,
    private val queuedBackfill: () -> Boolean?, private val pendingExists: (String) -> Boolean,
    private val newId: () -> String, private val probe: suspend (FolderRecordingRow) -> FolderQueueProbe,
    private val enqueue: suspend (FolderRecordingRow,String,String) -> Boolean,
    private val complete: (String,Int) -> Unit,
    /** 卡 210：读文件或入队失败时交给平台记下原因（原先一律当成“原文件不在了”且不留痕） */
    private val failed: (FolderRecordingRow, Exception) -> Unit = { _, _ -> },
) {
    private val gate = Mutex()
    suspend fun transcribe(ids: List<Long>) = gate.withLock { FolderHistoryStore(dao).transcribe(ids) }
    suspend fun pump() = gate.withLock {
        var after = 0L
        while (true) {
            val page = dao.unattached(after)
            if (page.isEmpty()) break
            for ((id, pending) in page) {
                val record = imports.byPending(pending)
                if (record != null) dao.attached(pending,record.id)
                else if (!pendingExists(pending)) dao.retryLost(id, pending)
            }
            after = page.last().id
        }
        // 兼容旧版遗留的停止标记。只处理活跃轮次，不把所有历史导入加载到内存。
        dao.leaveStopped(IMPORT_STOPPED)
        for ((folder, total) in dao.completedFolders()) {
            complete(folder, total)
            dao.notified(folder)
        }
        if (running()) return@withLock
        val queued = queuedBackfill()
        val manual = dao.hasManual()
        if (queued != null && (!queued || !manual)) return@withLock
        if (!manual && dao.hasUnfinished()) return@withLock
        val enabled = enabledFolders()
        if (enabled.isEmpty()) return@withLock
        val row = dao.nextQueued(enabled.toList(), paused() || newFilesPending()) ?: return@withLock
        var admissionId: String? = null
        try {
            val file = probe(row)
            if (file.size <= 0 || file.modified != row.modified) return@withLock
            if (file.size != row.size) {
                // 无修改时间的文件可能还在增长。以新大小再观察一轮，避免一直和旧快照比较。
                if (file.modified <= 0 && row.fingerprint == null && row.importRecordId == null)
                    dao.update(row.copy(size = file.size))
                return@withLock
            }
            if (file.modified > 0 && file.modified >= now() - 120_000) return@withLock
            val duplicate = dao.duplicate(row.id, file.fingerprint)
            if (duplicate != null) {
                dao.update(row.copy(fingerprint=file.fingerprint,pendingId=duplicate.pendingId,importRecordId=duplicate.importRecordId,
                    state=if (duplicate.importRecordId != null) "Imported" else "Queued",backfill=false,notified=true))
                return@withLock
            }
            val id = newId()
            dao.update(row.copy(fingerprint=file.fingerprint,pendingId=id))
            admissionId = id
            if (!enqueue(row,id,file.fingerprint)) dao.update(row.copy(state="Listed",pendingId=null))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (admissionId == null || !pendingExists(admissionId)) {
                dao.update(row.copy(state="Missing",pendingId=null))
                failed(row, e)
            }
        }
    }
}
