package app.resound.feedback

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.work.*
import app.resound.AppGraph
import app.resound.MainActivity
import app.resound.R
import app.resound.ResoundApp
import app.resound.official.OfficialResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.TimeUnit

private const val CHANNEL = "feedback-replies"
internal const val EXTRA_FEEDBACK = "app.resound.feedback.ticket"

internal fun ResoundApp.installFeedback(registered: () -> Boolean, request: suspend (String, String?) -> OfficialResponse) {
    val visibility = FeedbackVisibility(this)
    registerActivityLifecycleCallbacks(visibility)
    val repository = FeedbackRepository(File(noBackupFilesDir, "feedback.json"), { needed ->
        val work = WorkManager.getInstance(this)
        if (needed) {
            val check = PeriodicWorkRequestBuilder<FeedbackWorker>(6, TimeUnit.HOURS)
                .setInitialDelay(6, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            work.enqueueUniquePeriodicWork(CHANNEL, ExistingPeriodicWorkPolicy.KEEP, check)
        } else work.cancelUniqueWork(CHANNEL)
    }, visibility::notifyReply, registered, request)
    AppGraph.feedback = repository
    scope.launch { runCatching { repository.start() } }
}

private class FeedbackVisibility(private val app: ResoundApp) : Application.ActivityLifecycleCallbacks {
    @Volatile private var started = 0
    override fun onActivityStarted(activity: Activity) {
        if (started++ == 0) app.scope.launch { runCatching { AppGraph.feedback?.refresh(foreground = true) } }
    }
    override fun onActivityStopped(activity: Activity) { started-- }
    override fun onActivityCreated(activity: Activity, state: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}

    fun notifyReply(ticket: FeedbackTicket) {
        val id = ticket.id
        if (started > 0) return
        val manager = app.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "反馈回复", NotificationManager.IMPORTANCE_DEFAULT))
        val intent = Intent(app, MainActivity::class.java).putExtra(EXTRA_FEEDBACK, id)
            .setAction("app.resound.feedback.$id")
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(app, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notice = Notification.Builder(app, CHANNEL).setSmallIcon(R.drawable.ic_notify)
            
            .setContentTitle(if (ticket.fromTeam) "涛声团队给你发了消息" else "问题反馈有新回复")
            .setContentText(if (ticket.fromTeam) "点击查看" else "点击查看 $id 的回复")
            .setContentIntent(open).setAutoCancel(true).build()
        try { manager.notify(id, 337, notice) } catch (_: SecurityException) { /* 通知权限已撤销，保留未读 */ }
    }
}

class FeedbackWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        checkNotNull(AppGraph.feedback).refresh()
        Result.success()
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { Result.retry() }
}
