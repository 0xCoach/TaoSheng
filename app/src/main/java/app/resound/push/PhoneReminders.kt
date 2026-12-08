package app.resound.push

import app.resound.diagnostics.FailureNotes

import android.content.Context
import android.content.SharedPreferences
import androidx.work.*
import app.resound.AppGraph
import app.resound.digest.AppointmentReminders
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/** 本地通知独立于网络订阅；每次执行前重读当前状态，旧任务不能发送已删/已完成/旧时间的条目。 */
internal class PhoneReminders(
    private val prefs: SharedPreferences,
    private val source: suspend () -> PushSnapshot,
    private val settings: () -> AppointmentReminders,
    private val notifier: Notifier,
    private val schedule: (Long?, Boolean) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    /** 打开了强提醒的待办走这个（弹出、响铃、震动）；其余照旧用 [notifier] */
    private val strongNotifier: Notifier = notifier,
    /** 每次重算时把最新数据交出去：强提醒据此停掉已完成、已删、关了铃铛的那几条 */
    private val onRefresh: (PushSnapshot) -> Unit = {},
    private val ledger: ReminderLedger? = null,
) {
    private val gate = Mutex()
    suspend fun refresh(send: Boolean = false, onSnapshot: (PushSnapshot) -> Unit = {}): Boolean = gate.withLock {
        val legacy=prefs.getString("sent",null)?.let(::JSONObject)
        val sent=if (ledger==null) legacy ?: JSONObject() else JSONObject()
        val snapshot = source()
        onSnapshot(snapshot)
        onRefresh(snapshot)
        val config=settings()
        val zone=ZoneId.systemDefault()
        val at=now()
        fun candidates(receipts:JSONObject)=SubscriptionReminders.candidates(snapshot,PushSubscription.PhoneNotice,receipts,config,zone,at)
        val candidates=ledger?.candidates(legacy,::candidates) ?: candidates(sent)
        if (ledger!=null && legacy!=null) check(prefs.edit().remove("sent").commit())
        var failed = false
        if (send) for (reminder in candidates.filter { it.at <= now() }) {
            try {
                // 推给智能体的文字带 I123 / E45 这样的编号，手机上给人看的去掉
                (if (reminder.strong) strongNotifier else notifier).send("待办提醒", reminder.text.replace(Regex("""(?<=· )[IE]\d+ """), ""),
                    "resound://today?open=todos&reminder=${reminder.key}", PushTopic.TodoReminder)
                reminder.keys.forEach { sent.put(it, now()) }
                if (ledger!=null) ledger.remember(reminder.keys,now()) else check(prefs.edit().putString("sent", sent.toString()).commit())
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (caught: Exception) {
                FailureNotes.record("push/PhoneReminders.kt:42", caught)
                failed = true; break }
        }
        val next = candidates.filter { r -> r.keys.any { !sent.has(it) } }.minOfOrNull { it.at }
        if (!failed && (next != null || !send)) schedule(next, send)
        failed
    }
}

class PhoneReminderWork(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val runtime = (AppGraph.push as? AndroidPushChannels)?.phoneReminders ?: return Result.retry()
        return if (runtime.refresh(send = true)) Result.retry() else Result.success()
    }
}
internal fun schedulePhoneReminder(context: Context, at: Long?, continuation: Boolean) {
    val work = WorkManager.getInstance(context)
    PhoneReminderAlarm.set(context, at)
    if (at == null) { work.cancelUniqueWork("phone-reminders"); return }
    val request = OneTimeWorkRequestBuilder<PhoneReminderWork>()
        .setInitialDelay((at - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
    // APPEND_OR_REPLACE 避免在当前 Worker 内重排时取消自己；旧任务执行时也会重新检查数据库。
    work.enqueueUniqueWork("phone-reminders", if (continuation) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE, request)
}

/**
 * 后台任务的延时在省电模式下可能晚好几分钟；到点提醒另定一个准点闹钟，响了立刻跑一次提醒任务。
 * 后台任务仍保留兜底，两边都会先查“已发过”，不会重复提醒。
 */
internal object PhoneReminderAlarm {
    private fun pending(context: Context) = android.app.PendingIntent.getBroadcast(context, 531,
        android.content.Intent(context, PhoneReminderReceiver::class.java),
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
    fun set(context: Context, at: Long?) {
        val alarms = context.getSystemService(android.app.AlarmManager::class.java)
        if (at == null) { alarms.cancel(pending(context)); return }
        val canExact = android.os.Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()
        try {
            if (canExact) alarms.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pending(context))
            else alarms.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pending(context))
        } catch (caught: SecurityException) {
            FailureNotes.record("push/PhoneReminders.kt:82", caught)

            alarms.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pending(context))
        }
    }
}

class PhoneReminderReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: android.content.Intent) {
        WorkManager.getInstance(context).enqueueUniqueWork("phone-reminders-now", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<PhoneReminderWork>().setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build())
    }
}
