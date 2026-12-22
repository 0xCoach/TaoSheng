package app.resound.importer

import app.resound.data.CaptureDatabase
import app.resound.data.IMPORT_STOPPED
import app.resound.data.writeTransaction

/** 卡 345：停止导入的落库部分，一次事务完成。[ids] 是还在排队的文件，[records] 是它们的导入记录编号。 */
internal suspend fun CaptureDatabase.stopImports(ids: Set<String>, records: Set<String>, now: Long) = writeTransaction {
    val folders = folderRecordings()
    // 自动导入文件夹来的退回“未转写”，用户以后可以逐个点；不清掉排队编号会被补转流程重新排进来。
    folders.all().filter { it.pendingId in ids && it.importRecordId == null }
        .forEach { folders.update(it.copy(state = "Listed", pendingId = null, backfill = false, notified = true)) }
    for (key in records) imports().byPending(key)?.let {
        imports().update(it.copy(ingestComplete = true, status = "Failed", error = IMPORT_STOPPED))
    }
    transcribe().stopImported(now)
    // 停掉的历史录音退出这一轮补转：它不会自己变成 Done，留着会一直占住唯一的补转名额。
    folders.all().filter { it.backfill && !it.notified }.forEach { row ->
        val id = row.importRecordId ?: return@forEach
        if (imports().get(id)?.error == IMPORT_STOPPED || imports().segments(id).any { it.error == IMPORT_STOPPED })
            folders.update(row.copy(backfill = false, notified = true))
    }
}
