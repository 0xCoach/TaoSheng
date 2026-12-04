package app.resound.voiceprint

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.resound.ResoundApp
import app.resound.diagnostics.FailureNotes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 独立扫描已转写的片段。停止或退避只影响声纹这份工作。 */
class PendingVoiceprintWork(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val repository = (applicationContext as ResoundApp).voiceprintRepository
        return try {
            var promoted = false
            val retry = repository.run { _, _ ->
                if (!promoted) {
                    promoted = true
                    // 只有确有片段要计算时才显示通知；长轮次可跨普通 Worker 的时限。
                    try { setForegroundAsync(notification()).get() }
                    catch (e: Exception) { FailureNotes.record("voiceprint/前台通知", e) }
                }
            }
            repository.cleanupAudio()
            if (retry) Result.retry() else Result.success()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            FailureNotes.record("voiceprint/后台处理", e)
            Result.retry()
        }
    }

    private fun notification(): ForegroundInfo {
        val channel = "voiceprint-background"
        applicationContext.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "后台认人", NotificationManager.IMPORTANCE_LOW))
        val notice = NotificationCompat.Builder(applicationContext, channel)
            .setSmallIcon(app.resound.R.drawable.ic_notify).setContentTitle("正在识别说话人").setOngoing(true).build()
        return ForegroundInfo(3004, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    companion object {
        private const val NAME = "pending-voiceprint"

        /** 转写流水线已串行。正在识别时至多追加一轮，覆盖之前快照之后的新片段。 */
        suspend fun enqueue(context: Context) = withContext(Dispatchers.IO) {
            val manager = WorkManager.getInstance(context)
            val work = manager.getWorkInfosForUniqueWork(NAME).get()
            if (work.none { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }) {
                manager.enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE,
                    OneTimeWorkRequestBuilder<PendingVoiceprintWork>().build()).result.get()
            }
        }
    }
}
