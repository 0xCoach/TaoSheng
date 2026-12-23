package app.resound.importer

import app.resound.data.IMPORT_STOPPED
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 平台只提供读文件、入队、时钟和通知；排队、续做、去重、整轮完成由共用层决定。 */
data class FolderQueueProbe(val size: Long, val modified: Long, val fingerprint: String)

/** 停掉的历史录音退出这一轮补转：它不会自己变成 Done，留着会一直占住唯一的补转名额。 */
suspend fun FolderRecordingDao.leaveStopped(imports: ImportRecordDao) {
    for (row in all()) {
        val id = row.importRecordId?.takeIf { row.backfill && !row.notified } ?: continue
        val record = imports.get(id)?.takeIf { it.status != "Done" } ?: continue
        if (record.error != IMPORT_STOPPED && imports.segments(id).none { it.error == IMPORT_STOPPED }) continue
        update(row.copy(backfill = false, notified = true))
    }
}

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
        var current = dao.all()
        for (row in current.filter { it.pendingId != null && it.importRecordId == null }) {
            val pending = requireNotNull(row.pendingId)
            val record = imports.byPending(pending)
            if (record != null) dao.attached(pending,record.id)
            else if (!pendingExists(pending)) dao.update(row.copy(pendingId=null,state="Queued"))
        }
        // 停止时已经处理过；这里再看一次，让 0.9.0 里已经卡住的也能接着补转
        dao.leaveStopped(imports)
        current = dao.all()
        val records = current.mapNotNull { it.importRecordId }.distinct().associateWith { imports.get(it) }
        for ((folder, round) in current.filter { it.backfill && !it.notified }.groupBy { it.folderId }) {
            if (round.isNotEmpty() && round.all { records[it.importRecordId]?.status == "Done" }) {
                complete(folder,round.size)
                dao.notified(folder)
            }
        }
        val queued = queuedBackfill()
        val manual = current.any { it.state == "Queued" && !it.backfill && it.pendingId == null }
        if (running() || (queued != null && (!queued || !manual))) return@withLock
        // 未完成或失败的补转只占一个槽；失败等待用户处理，手动请求仍优先。
        if (!manual && current.any { it.backfill && !it.notified && it.importRecordId != null && records[it.importRecordId]?.status != "Done" }) return@withLock
        val row = FolderHistoryPolicy.next(current.filter { it.folderId in enabledFolders() },paused() || newFilesPending()) ?: return@withLock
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
            val duplicate = current.firstOrNull { it.id != row.id && it.fingerprint == file.fingerprint && (it.importRecordId != null || it.pendingId != null) }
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
