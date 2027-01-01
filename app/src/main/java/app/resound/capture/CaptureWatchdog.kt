package app.resound.capture

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.SharedPreferences
import app.resound.scheduling.DemandWorkPolicy
import android.content.Intent
import androidx.work.*
import app.resound.ResoundApp
import app.resound.recoverSchedules
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

class CaptureWatchdog(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as ResoundApp
        if (app.store.prefs.getBoolean("enabled", false)) BackgroundTrace.inspected(app, CaptureService.alive)
        inspect(app, early = TASK_REMOVED in tags)
        return Result.success()
    }
    companion object {
        internal const val TASK_REMOVED = "capture-after-task-removed"

        /** 这是补充检查。厂商直接结束进程时可能没有移除任务回调，仍保留周期巡检。 */
        internal fun afterTaskRemoved(context: Context) {
            val check = OneTimeWorkRequestBuilder<CaptureWatchdog>()
                .setInitialDelay(90, TimeUnit.SECONDS).addTag(TASK_REMOVED).build()
            WorkManager.getInstance(context).enqueueUniqueWork(TASK_REMOVED, ExistingWorkPolicy.KEEP, check)
        }

        internal fun processStarted(app: ResoundApp) {
            val prefs = app.store.prefs
            if (!prefs.getBoolean("enabled", false) || !prefs.getBoolean("unclean", false)) return
            CaptureResumeReceiver.restore(app, prefs)
            app.scope.launch {
                // 给系统重建服务、用户打开界面恢复的机会，避免一启动就误报。
                val elapsed = System.currentTimeMillis() - prefs.getLong("heartbeat", 0)
                val wait = if (elapsed in 0 until CaptureTuning.HEARTBEAT_MS) CaptureTuning.HEARTBEAT_MS - elapsed else 0L
                delay(maxOf(8_000L, wait))
                captureMaintenance("capture/startup-check") { inspect(app, early = true) }
            }
        }

        internal fun overdue(last: Long, now: Long, early: Boolean): Boolean =
            last <= 0 || last > now + CaptureTuning.HEARTBEAT_MS ||
                now - last >= CaptureTuning.HEARTBEAT_MS * (if (early) 1 else 3)

        /** 服务仍在但已连续缺心跳时，先请求它自检。自检也没响应才提醒，不能只凭 alive 判定正常。 */
        internal suspend fun needsAlert(early: Boolean, alive: Boolean, probe: () -> Unit, overdue: () -> Boolean): Boolean {
            if (!overdue()) return false
            if (!alive) return true
            if (early) return false
            probe()
            delay(8_000L)
            return overdue()
        }

        private suspend fun inspect(app: ResoundApp, early: Boolean) {
            val prefs = app.store.prefs
            val wasAlive = CaptureService.alive
            if (!needsAlert(early, wasAlive, { CaptureService.probeHeartbeat() }) {
                prefs.getBoolean("enabled", false) && overdue(prefs.getLong("heartbeat", 0), System.currentTimeMillis(), early)
            }) return
            val alive = CaptureService.alive
            if (alive && (!wasAlive || app.controller.status.value.isSpeakerPause)) return
            if (app.quietSchedule.capturePlan() != null) return
            if (alive == CaptureService.alive && prefs.getBoolean("enabled", false))
                CaptureNotifications.interrupted(app, stalled = alive)
        }

        internal fun observe(context: Context, prefs: SharedPreferences): SharedPreferences.OnSharedPreferenceChangeListener {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == "enabled") reconcile(context, prefs.getBoolean("enabled", false))
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            reconcile(context, prefs.getBoolean("enabled", false))
            return listener // 装配方持有强引用，覆盖服务已死后用户点停止的路径。
        }
        internal fun reconcile(context: Context, enabled: Boolean) {
            if (DemandWorkPolicy.watchdog(enabled)) schedule(context) else cancel(context)
        }
        fun cancel(context: Context) {
            val manager = WorkManager.getInstance(context)
            manager.cancelUniqueWork("capture-watchdog")
            manager.cancelUniqueWork(TASK_REMOVED)
        }
        fun schedule(context: Context) = WorkManager.getInstance(context).enqueueUniquePeriodicWork("capture-watchdog",
            ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequestBuilder<CaptureWatchdog>(15, TimeUnit.MINUTES).build())
    }
}
class CaptureBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED, android.app.AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)) return
        val app = context.applicationContext as ResoundApp
        app.rescheduleDigest(changed = true)
        if (intent.action == Intent.ACTION_TIME_CHANGED || intent.action == Intent.ACTION_TIMEZONE_CHANGED)
            app.recoverSchedules(clockChanged = true)
        app.scope.launch { app.topics.repository.tick() }
        app.quietSchedule.refresh(forceArm = true)
        CaptureResumeReceiver.restore(context, app.store.prefs)
        CaptureService.recheck()
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        app.scope.launch {
            try {
                if (app.store.prefs.getBoolean("enabled", false) && !CaptureService.alive) {
                    app.store.event(WatchdogEventType.BootRestart, "${intent.action}：等待点击通知恢复，未从后台启动麦克风")
                    if (app.quietSchedule.capturePlan() == null) CaptureNotifications.interrupted(context)
                    CaptureWatchdog.schedule(context)
                }
            } finally { pending.finish() }
        }
    }
}
class CaptureResumeReceiver : BroadcastReceiver() {
    companion object {
        private fun intent(context: Context) = PendingIntent.getBroadcast(context, 10,
            Intent(context, CaptureResumeReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        internal fun cancel(context: Context) = captureMaintenance("capture/alarm-cancel") {
            context.getSystemService(AlarmManager::class.java).cancel(intent(context))
        }

        /** 重启、更新或恢复精确闹钟权限后，重建仍有效的暂停计时。闹钟只能复核状态。 */
        internal fun restore(context: Context, prefs: SharedPreferences) {
            if (!prefs.getBoolean("enabled", false)) return
            val until = maxOf(prefs.getLong("manualPausedUntil", 0), prefs.getLong("pausedUntil", 0))
            if (until > System.currentTimeMillis() && until != Long.MAX_VALUE) schedule(context, until)
        }

        internal fun schedule(context: Context, until: Long) = captureMaintenance("capture/pause-alarm") {
            if (until == Long.MAX_VALUE) { cancel(context); return@captureMaintenance }
            val manager = context.getSystemService(AlarmManager::class.java)
            val check = intent(context)
            try {
                if (android.os.Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()) {
                    manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, until, check)
                    return@captureMaintenance
                }
            } catch (_: SecurityException) { /* 授权在检查后被收回，改用普通闹钟。 */ }
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, until, check)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as ResoundApp
        val prefs = app.store.prefs
        app.quietSchedule.refresh(forceArm = true)
        if (!prefs.getBoolean("enabled", false)) return
        if (CaptureService.alive) CaptureService.recheck()
        else if (app.quietSchedule.capturePlan() == null) CaptureNotifications.interrupted(context)
    }
}
