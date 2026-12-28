package app.resound.importer

/** 平台读取媒体后传入的快照，不含 Uri、文件对象或系统时钟。 */
data class FolderMediaSnapshot(val uri: String, val name: String, val size: Long, val modified: Long,
    val duration: Long, val recordedAt: Long?, val call: CallFileInfo) {
    fun start(kind: ImportKind, receivedAt: Long): Long =
        (if (kind == ImportKind.Call) call.startAt else recordedAt)?.takeUnless { it == 0L }
            ?: modified.takeIf { it > 0 } ?: importTimeStart(receivedAt, duration)
}
data class FolderPreviewTotals(val total: Int, val millis: Long, val last7: Int, val millis7: Long,
    val last30: Int, val millis30: Long, val oldest: Long?, val callLike: Int)

object FolderPreviewPolicy {
    fun count(files: List<FolderMediaSnapshot>, now: Long): FolderPreviewTotals {
        val seven = files.filter { FolderHistoryPolicy.queues(FolderHistory.Days7, it.start(ImportKind.Call, now), now) }
        val thirty = files.filter { FolderHistoryPolicy.queues(FolderHistory.Days30, it.start(ImportKind.Call, now), now) }
        return FolderPreviewTotals(files.size, files.sumOf { it.duration }, seven.size, seven.sumOf { it.duration },
            thirty.size, thirty.sumOf { it.duration }, files.minOfOrNull { it.start(ImportKind.Call, now) },
            files.count { it.call.number != null || it.call.name != null })
    }
}

class FolderHistoryStore(private val dao: FolderRecordingDao) {
    suspend fun history(folder: String, kind: ImportKind, files: List<FolderMediaSnapshot>, history: FolderHistory, now: Long) {
        if (history == FolderHistory.OnlyNew) return
        for (file in files) {
            val recording = row(folder, kind, file, now)
            val old = dao.find(folder,file.uri)
            if (old != null && (old.state != "Listed" || old.pendingId != null || old.notified)) continue
            // 扩大历史范围时重新接收没有原始时间的旧文件，排队窗口和落库使用同一时刻。
            val queued = FolderHistoryPolicy.queues(history, recording.startAt, now)
            if (old == null) dao.insert(recording.copy(state=if (queued) "Queued" else "Listed",backfill=queued))
            else if (queued) {
                val row = if (old.modified <= 0L && file.modified <= 0L) old.copy(
                    startAt = recording.startAt, createdAt = now, durationMillis = file.duration) else old
                dao.update(row.copy(state="Queued",backfill=true,notified=false))
            }
        }
    }
    fun row(folder: String, kind: ImportKind, file: FolderMediaSnapshot, now: Long): FolderRecordingRow {
        return FolderRecordingRow(
            folderId=folder,documentUri=file.uri,fileName=file.name,size=file.size,modified=file.modified,
            startAt=file.start(kind, now),
            durationMillis=file.duration,number=file.call.number.takeIf { kind == ImportKind.Call },
            partyName=file.call.name.takeIf { kind == ImportKind.Call },direction=file.call.direction?.name.takeIf { kind == ImportKind.Call },
            createdAt=now,kind=kind.name)
    }
    suspend fun transcribe(ids: List<Long>) {
        for (id in ids.distinct()) dao.get(id)?.takeIf { it.state in setOf("Listed","Missing","Queued") && it.pendingId == null }?.let {
            dao.update(it.copy(state="Queued",backfill=false,notified=true))
        }
    }
}
