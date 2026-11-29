package app.resound.update

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.resound.AppGraph
import app.resound.ResoundApp
import app.resound.capture.VoiceInputService
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

private const val UPDATE_CHECK_WORK = "app-update-check"
private const val UPDATE_VOICE_WORK = "voice-input-after-update"

class UpdateWork(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!AppGraph.channel.selfUpdateEnabled) return Result.success()
        (AppGraph.updater as UpdateEngine).checkNow()
        return Result.success()
    }
    companion object {
        fun schedule(context: Context, enabled: Boolean = true, preview: Boolean = false) {
            if (!AppGraph.channel.selfUpdateEnabled) return
            val manager = WorkManager.getInstance(context)
            if (!enabled) { manager.cancelUniqueWork(UPDATE_CHECK_WORK); return }
            val hours = if (preview) 1L else 6L
            manager.enqueueUniquePeriodicWork(UPDATE_CHECK_WORK, ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<UpdateWork>(hours, TimeUnit.HOURS).setInitialDelay(hours, TimeUnit.HOURS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
        }

        internal fun cancelPending(context: Context) {
            val manager = WorkManager.getInstance(context)
            manager.cancelUniqueWork(UPDATE_CHECK_WORK)
            manager.cancelUniqueWork(UPDATE_VOICE_WORK)
        }
    }
}

class VoiceInputAfterUpdateWork(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!AppGraph.channel.selfUpdateEnabled) return Result.success()
        if (applicationContext.getSharedPreferences("voice-input", Context.MODE_PRIVATE).getBoolean("enabled", false) &&
            !VoiceInputService.connected.value) UpdateNotifications.voice(applicationContext)
        return Result.success()
    }
    companion object {
        fun schedule(context: Context) {
            if (!AppGraph.channel.selfUpdateEnabled) return
            WorkManager.getInstance(context).enqueueUniqueWork(UPDATE_VOICE_WORK, ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<VoiceInputAfterUpdateWork>().setInitialDelay(10, TimeUnit.SECONDS).build())
        }
    }
}

/** 独立监听，不改变 CaptureBootReceiver 的录音恢复行为。 */
class UpdateReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) VoiceInputAfterUpdateWork.schedule(context)
    }
}

class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!AppGraph.channel.selfUpdateEnabled || intent.action != ACTION) return
        val session = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (session < 0 || AndroidUpdateStore(context).long("session") != session.toLong()) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val pending = goAsync()
        (context.applicationContext as ResoundApp).scope.launch {
            try {
                val engine = AppGraph.updater as UpdateEngine
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    if (!engine.pending(session)) return@launch
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (confirm == null) {
                        engine.unresolved(session, "confirmation_missing")
                        return@launch
                    }
                    withContext(Dispatchers.Main) {
                        InstallRelay.pending.value = session to confirm
                        val foreground = InstallRelay.foreground is InstallRelayActivity
                        if (InstallConfirmationRule.action(InstallSignal.PENDING, foreground) == InstallAction.NOTIFY) {
                            val posted = UpdateNotifications.confirmation(context, InstallRelay.intent(context, session, confirm))
                            UpdateDiagnostics.record(context, "install session=$session confirmation_notification=$posted")
                            if (!posted) engine.unresolved(session, "notification_blocked")
                        }
                    }
                    return@launch
                }
                withContext(Dispatchers.Main) {
                    if (InstallRelay.pending.value?.first == session) InstallRelay.pending.value = null
                    UpdateNotifications.dismissConfirmation(context)
                }
                (AppGraph.updater as UpdateEngine).installResult(session,
                    success = status == PackageInstaller.STATUS_SUCCESS,
                    cancelled = status == PackageInstaller.STATUS_FAILURE_ABORTED,
                    message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE), diagnosticStatus = status)
            } finally { pending.finish() }
        }
    }
    companion object { internal const val ACTION = "app.resound.update.INSTALL_RESULT" }
}
