package app.resound.backup

import android.content.Context
import androidx.work.*
import app.resound.AppGraph
import java.util.Calendar
import java.util.concurrent.TimeUnit

class BackupWork(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val repository = AppGraph.backup as AndroidBackupRepository
        val periodic = inputData.getBoolean("periodic", false)
        val local = inputData.getBoolean("local", false)
        val continuation = inputData.getBoolean("continuation", false)
        val retry = if (local) repository.runLocalBackup(periodic)
            else repository.runBackup(periodic, respectCooldown = true, continuation = continuation)
        if (!retry) return Result.success()
        if (!local && repository.scheduleContinuation(periodic, continuation, allowOverdue = false)) return Result.success()
        return Result.retry()
    }
}
internal class BackupScheduler(private val context: Context) {
    private val manager get() = WorkManager.getInstance(context)
    fun schedule(enabled: Boolean, local: Boolean = false) {
        scheduleOne(enabled, false)
        scheduleOne(local, true)
    }
    private fun cloudBackoff(default: Long): Long =
        if (context.getSharedPreferences("backup", 0).getString("cloud", null) == CloudKind.S3.name) default else 30L
    private fun scheduleOne(enabled: Boolean, local: Boolean) {
        val name = if (local) LOCAL_PERIODIC else PERIODIC
        if (!enabled) { manager.cancelUniqueWork(name); return }
        val now = System.currentTimeMillis()
        val next = Calendar.getInstance().apply {
            timeInMillis = now; set(Calendar.HOUR_OF_DAY, 3); set(Calendar.MINUTE, 10); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now) add(Calendar.DAY_OF_YEAR, 1)
        }
        // 负责人定（10-24）：不等充电、WiFi、空闲，到点就备份；云端有网就传（手机流量也行），本机不需要网络。
        // UPDATE：已排好的任务也换成新条件（KEEP 会沿用旧的“充电 + 空闲 + WiFi”）。
        manager.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<BackupWork>(1, TimeUnit.DAYS)
                .setInitialDelay(next.timeInMillis - now, TimeUnit.MILLISECONDS)
                .setInputData(workDataOf("periodic" to true, "local" to local))
                .setConstraints(Constraints.Builder()
                    .setRequiredNetworkType(if (local) NetworkType.NOT_REQUIRED else NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, if (local) 15 else cloudBackoff(15), TimeUnit.MINUTES)
                .build())
    }
    /**
     * 手动“立即备份”：正在跑就不打断；只是排着等重试（失败后会退避几分钟到几小时）就取消等待、马上开始。
     * 原先一律 KEEP，排着重试时再点完全没反应。
     */
    private fun policy(name: String): ExistingWorkPolicy {
        val running = runCatching { manager.getWorkInfosForUniqueWork(name).get(2, TimeUnit.SECONDS).any { it.state == WorkInfo.State.RUNNING } }.getOrDefault(true)
        return if (running) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE
    }
    fun runNow() {
        manager.enqueueUniqueWork(IMMEDIATE, policy(IMMEDIATE),
            OneTimeWorkRequestBuilder<BackupWork>().setConstraints(Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, cloudBackoff(1), TimeUnit.MINUTES).build())
    }
    fun runLocalNow() {
        manager.enqueueUniqueWork(LOCAL_IMMEDIATE, policy(LOCAL_IMMEDIATE),
            OneTimeWorkRequestBuilder<BackupWork>().setInputData(workDataOf("local" to true)).build())
    }
    fun resumeAt(at: Long, periodic: Boolean, continuation: Boolean) {
        manager.enqueueUniqueWork(CONTINUATION, if (continuation) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<BackupWork>()
                .setInputData(workDataOf("periodic" to periodic, "continuation" to true))
                .setInitialDelay((at - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.MINUTES).build()).result.get()
    }
    fun cancelContinuation() { manager.cancelUniqueWork(CONTINUATION) }
    fun cancelCloud() { manager.cancelUniqueWork(PERIODIC); manager.cancelUniqueWork(IMMEDIATE); cancelContinuation() }
    fun cancel() { cancelCloud(); manager.cancelUniqueWork(LOCAL_PERIODIC); manager.cancelUniqueWork(LOCAL_IMMEDIATE) }
    companion object {
        const val LOCAL_PERIODIC = "backup-local-periodic"
        const val LOCAL_IMMEDIATE = "backup-local-now"
        const val PERIODIC = "backup-periodic"
        const val IMMEDIATE = "backup-now"
        const val CONTINUATION = "backup-continuation"
    }
}
