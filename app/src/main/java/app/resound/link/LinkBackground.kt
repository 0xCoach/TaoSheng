package app.resound.link

import android.app.*
import android.content.*
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.*
import app.resound.AppGraph
import app.resound.R
import app.resound.ResoundApp
import app.resound.capture.CaptureService
import kotlinx.coroutines.launch
import java.io.File

private const val CHANNEL = "agent_link"
private const val NOTICE = 48348
private const val STOP = "app.resound.link.STOP"
private const val RETRY = "app.resound.link.RETRY"

internal class LinkBackground(private val app: ResoundApp, private val networkChanged: () -> Unit) {
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val service = Intent(app, LinkForegroundService::class.java)
    private var own = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var last: String? = null
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private var watcher: ConnectivityManager.NetworkCallback? = null

    fun online() = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

    /** 换了 Wi-Fi、流量或 VPN 就马上重连，不等旧连接自己超时 */
    private fun watch() {
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var known: Network? = null
            override fun onAvailable(network: Network) {
                val changed = known != null && known != network
                known = network
                if (changed) networkChanged()
            }
        }
        // 登记不上时仍靠心跳发现断线
        if (runCatching { connectivity.registerDefaultNetworkCallback(callback) }.isSuccess) watcher = callback
    }

    @Synchronized fun show(opening: LinkOpening, handoff: Boolean = false) {
        if (last == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "智能体连接", NotificationManager.IMPORTANCE_LOW))
            // 即使录音暂停，仍让锁屏时的心跳、下载和到期清理有机会执行。
            wakeLock = app.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "resound:agent-link").apply {
                    acquire((opening.latest - System.currentTimeMillis()).coerceAtLeast(1))
                }
            watch()
        }
        if ((handoff || !CaptureService.alive) && !own) {
            ContextCompat.startForegroundService(app, service)
            own = true
        }
        val text = remaining(opening)
        if (last != text) {
            manager.notify(NOTICE, notice(app, opening))
            last = text
        }
    }

    @Synchronized fun hide() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        watcher?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        watcher = null
        if (own) app.stopService(service)
        own = false
        last = null
        manager.cancel(NOTICE)
    }
}

private fun remaining(opening: LinkOpening): String {
    val minutes = ((opening.until - System.currentTimeMillis() + 59999) / 60000).coerceAtLeast(0)
    return if (opening.reconnecting) "连接断了，点一下恢复" else "还剩 $minutes 分钟"
}

private fun notice(context: Context, opening: LinkOpening): Notification {
    fun action(name: String) = PendingIntent.getBroadcast(context, 0,
        Intent(context, LinkActionReceiver::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE)
    return NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notify)
        .setContentTitle("智能体连接正在开放").setContentText(remaining(opening))
        .setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false)
        .setContentIntent(if (opening.reconnecting) action(RETRY) else PendingIntent.getActivity(context, NOTICE,
            context.packageManager.getLaunchIntentForPackage(context.packageName)!!, PendingIntent.FLAG_IMMUTABLE))
        .addAction(0, "结束", action(STOP)).build()
}

class LinkForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val opening = AppGraph.agentLink.state.value.opening
        if (opening == null) stopSelf(startId)
        else try { startForeground(NOTICE, notice(this, opening)) }
        catch (_: RuntimeException) { AppGraph.agentLink.close(); stopSelf() }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        AppGraph.agentLink.close()
        stopSelf()
    }
}

class LinkActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            STOP -> AppGraph.agentLink.close()
            RETRY -> (AppGraph.agentLink as AndroidAgentLink).reconnect()
        }
    }
}

class LinkRemovalWork(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        if ((AppGraph.agentLink as AndroidAgentLink).flushRemoved()) Result.success() else Result.retry()

    companion object {
        fun schedule(context: Context) {
            val request = OneTimeWorkRequestBuilder<LinkRemovalWork>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
            WorkManager.getInstance(context).enqueueUniqueWork("link-removals", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }
}

internal fun ResoundApp.installAgentLink(ticket: suspend () -> String) {
    val path = File(noBackupFilesDir, "agent-link")
    val cache = File(cacheDir, "agent-link")
    val cleanup = scope.launch { if (cache.exists()) cache.deleteRecursively() }
    val service = lazy { AndroidAgentLink(this, ticket, path, cache, cleanup) }
    AppGraph.linkProvider = service
    if (path.exists() || File(path.path + ".bak").exists()) service.value
}

internal class LinkForegroundChecks(private val service: AndroidAgentLink) : Application.ActivityLifecycleCallbacks {
    private var count = 0
    override fun onActivityStarted(activity: Activity) { if (count++ == 0) { service.inFront.value = true; service.foreground() } }
    override fun onActivityStopped(activity: Activity) { if (--count == 0) service.inFront.value = false }
    override fun onActivityCreated(activity: Activity, state: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
