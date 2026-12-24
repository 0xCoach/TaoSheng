package app.resound.devices

import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.work.*
import app.resound.AppGraph
import app.resound.devices.android.DeviceInputs
import app.resound.diagnostics.FailureNotes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.security.MessageDigest

/** User-started transfer owns a foreground worker; selected IDs survive process recreation. */
class DeviceSyncWork(context: Context, params: WorkerParameters) : CoroutineWorker(context,params) {
    override suspend fun doWork(): Result {
        if (!AppGraph.isDevicesReady) return if (runAttemptCount < 3) Result.retry() else Result.failure()
        val devices = AppGraph.devices as? DeviceInputs ?: return Result.failure()
        val address = inputData.getString("device") ?: return Result.failure()
        val selected = inputData.getStringArray("files")?.toSet()
        if (selected?.isEmpty() == true) return Result.failure()
        return try {
            FailureNotes.note("devices/DeviceSyncWork:Started")
            val quiet = inputData.getBoolean("quiet",false)
            val manager = applicationContext.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("device-transfer","设备录音补传",NotificationManager.IMPORTANCE_LOW))
            val notification = NotificationCompat.Builder(applicationContext,"device-transfer")
                .setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("正在补传设备录音")
                .setContentText("锁屏后继续；暂停会保留已确认的进度").setOngoing(true)
                .addAction(android.R.drawable.ic_media_pause,"暂停",WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)).build()
            val foreground = ForegroundInfo(17044,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            val completed = if (!quiet) { setForeground(foreground); devices.runManualSync(address,selected) } else coroutineScope {
                // 自动同步：真有录音要传才出通知，没有新录音时用户看不到任何动静
                val promote = launch {
                    devices.transferDetails.map { it[address] }.drop(1).first { it?.phase == DeviceSyncPhase.Downloading }
                    try { setForeground(foreground) }
                    catch (e: IllegalStateException) { FailureNotes.record("devices/DeviceSyncWork:Foreground",e) } // 已退到后台，系统不让开；照常传，被停了下次续
                }
                try { devices.runManualSync(address,selected,quiet = true) } finally { promote.cancel() }
            }
            if (completed) FailureNotes.note("devices/DeviceSyncWork:Completed")
            else FailureNotes.note("devices/DeviceSyncWork:Incomplete")
            if (completed) Result.success() else Result.failure()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            FailureNotes.record("devices/DeviceSyncWork:Failed",e)
            Result.failure()
        }
    }
}

internal object DeviceSyncScheduler {
    private fun name(address: String) = "device-transfer-" + MessageDigest.getInstance("SHA-256")
        .digest(address.toByteArray()).joinToString("") { "%02x".format(it) }
    fun enqueue(context: Context, address: String, fileIds: Set<String>?, quiet: Boolean = false) {
        require(fileIds == null || fileIds.isNotEmpty())
        require(fileIds == null || fileIds.sumOf { it.encodeToByteArray().size } <= 6000)
        val data = Data.Builder().putString("device",address).putBoolean("quiet",quiet).apply {
            if (fileIds != null) putStringArray("files",fileIds.toTypedArray())
        }.build()
        val request = OneTimeWorkRequestBuilder<DeviceSyncWork>().setInputData(data).build()
        WorkManager.getInstance(context).enqueueUniqueWork(name(address),ExistingWorkPolicy.KEEP,request)
    }
    fun cancel(context: Context, address: String) { WorkManager.getInstance(context).cancelUniqueWork(name(address)) }
}

/** 打开涛声时顺手同步附近的设备 */
internal class DeviceForegroundSync(private val devices: DeviceInputs) : Application.ActivityLifecycleCallbacks {
    private var started = 0
    private var changingConfiguration = false
    override fun onActivityStarted(activity: Activity) { if (started++ == 0 && !changingConfiguration) devices.syncNearby() }
    override fun onActivityStopped(activity: Activity) { started--; changingConfiguration = activity.isChangingConfigurations }
    override fun onActivityCreated(activity: Activity, state: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
