package app.resound.transcribe

import android.content.Context
import androidx.work.*
import app.resound.importer.ImportOrphans
import app.resound.ResoundApp
import app.resound.data.SegmentEntity
import app.resound.data.TranscribeDao
import java.io.File
import java.util.concurrent.TimeUnit

internal const val IMPORT_RETENTION = 3 * 24 * 60 * 60 * 1000L

/** 年代久远的导入录音也从本次生成临时片段的时间算 3 天，不从录制时间算。 */
internal suspend fun cleanupImportedAudio(
    dao: TranscribeDao, now: Long, reading: Set<Long> = emptySet(),
    guard: suspend (Long, suspend () -> Unit) -> Unit = { _, commit -> commit() },
) {
    // 同一轮只检查开始时已有的导入段。成功和环境音等由原声保留策略处理。
    for (range in dao.importCleanupRanges()) {
        var after = Long.MIN_VALUE
        while (after < range.lastId) {
            val page = dao.importedAudioPage(range.status, after, range.lastId, 128)
            if (page.isEmpty()) break
            after = page.last().id
            val missing = mutableMapOf<Long, SegmentEntity>()
            for (segment in page) {
                if (segment.id in reading) continue
                val file = File(segment.path)
                if (!file.exists()) {
                    // 旧备份常整页都没有文件。读保护内只收集编号，不逐条获取数据库写锁。
                    guard(segment.id) { missing[segment.id] = segment }
                    continue
                }
                if (now - file.lastModified() < IMPORT_RETENTION) continue
                // 真正删除时只锁一段，事务内重查状态和文件年龄，防止已开始转写或文件被换掉。
                guard(segment.id) {
                    dao.transaction {
                        if (dao.findSegment(segment.id) != segment) return@transaction
                        if (!file.exists()) {
                            dao.setAudioState(listOf(segment.id), -1)
                        } else if (now - file.lastModified() >= IMPORT_RETENTION && file.delete()) {
                            dao.update(segment.copy(localAudio = -1, status = "Abandoned", completedAt = segment.completedAt ?: now,
                                attempts = 5, nextRetryAt = null,
                                error = segment.error ?: "导入音频已满 3 天并删除，请重新分享"))
                        }
                    }
                }
            }
            if (missing.isNotEmpty()) dao.transaction {
                // 与初查时的行一致且文件仍缺失才标记，不改转写状态或失败原因。
                val ids = dao.segmentsByIds(missing.keys.toList()).filter {
                    it == missing[it.id] && !File(it.path).exists()
                }.map { it.id }
                if (ids.isNotEmpty()) dao.setAudioState(ids, -1)
            }
        }
    }
    dao.refreshFailures(now)
}

/** 清理不受转写密钥、WiFi 或云端可用性约束。 */
class ImportAudioCleanupWork(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as ResoundApp
        app.transcribeRunner.withIdleAudio {
            app.voiceprintRepository.cleanupAudio()
            // 兜底回收进程恰好在编码完成、入库前死亡留下的孤立文件。
            ImportOrphans(File(applicationContext.filesDir, "import-segments"))
                .clean(app.database.transcribe(), System.currentTimeMillis())
        }
        return Result.success()
    }
    companion object {
        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("import-audio-cleanup", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<ImportAudioCleanupWork>(1, TimeUnit.HOURS).build())
        }
    }
}
