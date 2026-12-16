package app.resound.transcribe

import android.content.Context
import androidx.work.*
import app.resound.importer.ImportOrphans
import app.resound.ResoundApp
import app.resound.data.TranscribeDao
import java.io.File
import java.util.concurrent.TimeUnit

internal const val IMPORT_RETENTION = 3 * 24 * 60 * 60 * 1000L

/** 年代久远的导入录音也从本次生成临时片段的时间算 3 天，不从录制时间算。 */
internal suspend fun cleanupImportedAudio(
    dao: TranscribeDao, now: Long, reading: Set<Long> = emptySet(),
    guard: suspend (Long, suspend () -> Unit) -> Unit = { _, commit -> commit() },
) {
    for (segment in dao.importedAudio()) {
        // 成功/环境音导入沿用原声保留策略；失败、已放弃和待处理导入最多暂存三天。
        if (segment.status in setOf("Done", "Empty", "SkippedPlayback", "SkippedEnv")) continue
        if (segment.id in reading) continue
        val file = File(segment.path)
        if (file.exists() && now - file.lastModified() < IMPORT_RETENTION) continue
        // 锁外筛选，只有即将清理的单个文件才与声纹读取互斥。
        guard(segment.id) {
            if (dao.findSegment(segment.id) != segment) return@guard
            if (!file.exists()) {
                dao.setAudioState(listOf(segment.id), -1)
            } else if (now - file.lastModified() >= IMPORT_RETENTION && file.delete()) {
                // 先收尾再刷新失败状态，避免老失败转成 Quiet 后覆盖原始原因。
                dao.update(segment.copy(localAudio = -1, status = "Abandoned", completedAt = segment.completedAt ?: now,
                    attempts = 5, nextRetryAt = null,
                    error = segment.error ?: "导入音频已满 3 天并删除，请重新分享"))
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
