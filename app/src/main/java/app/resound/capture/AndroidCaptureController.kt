package app.resound.capture

import app.resound.diagnostics.FailureNotes

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val SPEAKER_PAUSE_DETAIL = "本机正在外放，暂停录音"
internal val CaptureStatus.isSpeakerPause get() = state == CaptureState.Paused && busyDetail == SPEAKER_PAUSE_DETAIL

class AndroidCaptureController(private val context: Context, private val store: CaptureStore) : CaptureController {
    private val current = MutableStateFlow(CaptureStatus(CaptureState.Stopped, System.currentTimeMillis()))
    override val status = current.asStateFlow()
    private val currentLevel = MutableStateFlow(0f)
    override val level = currentLevel.asStateFlow()
    /** 卡 173：有没有界面在看声波；没人看时录音改成批量读。 */
    internal val levelObserved: Boolean get() = currentLevel.subscriptionCount.value > 0
    internal fun update(state: CaptureState, pausedUntil: Long? = null, busyDetail: String? = null, quietName: String? = null) {
        val old = current.value
        current.value = old.copy(state = state, since = if (old.state == state) old.since else System.currentTimeMillis(), pausedUntil = pausedUntil,
            busyDetail = busyDetail.takeIf { state == CaptureState.MicBusy || state == CaptureState.Paused }, quietName = quietName.takeIf { state == CaptureState.Paused })
        // 不在收音的状态下声波归零（原来每次状态更新都会把音量清零）
        if (state != CaptureState.Listening && state != CaptureState.Recording) currentLevel.value = 0f
        if (CaptureTilePolicy.action(old.state) != CaptureTilePolicy.action(state) || old.pausedUntil != pausedUntil) {
            CaptureTileService.refresh(context)
        }
    }
    /** 没有界面订阅时只是改一个值，不会叫醒任何人。 */
    internal fun level(level: Float) { currentLevel.value = level }
    /** 只从已获得焦点的主界面调用。恢复沿用 START，不清除手动暂停或跳过停录时段。 */
    internal fun recoverInForeground(quiet: AndroidQuietSchedule, fromNotice: Boolean) {
        val prefs = store.prefs
        if (!prefs.getBoolean("enabled", false) || quiet.capturePlan() != null) return
        if (CaptureService.alive) {
            if (fromNotice || CaptureWatchdog.overdue(prefs.getLong("heartbeat", 0), System.currentTimeMillis(), false))
                CaptureService.probeHeartbeat()
            return
        }
        // 异常退出后界面状态可能尚未复位。开关和停录计划才决定是否恢复。
        if (current.value.state !in setOf(CaptureState.Stopped, CaptureState.NoPermission) &&
            !prefs.getBoolean("unclean", false)) return
        dispatch(CaptureService.START, route = if (fromNotice) "recovery-notice" else "foreground-recovery")
    }

    override fun start() = dispatch(CaptureService.START)
    override fun resume() = dispatch(CaptureService.RESUME)
    override fun pause(minutes: Int) { require(minutes > 0); dispatch(CaptureService.PAUSE, minutes) }
    override fun pauseUntil(at: Long) { require(at > System.currentTimeMillis()); dispatch(CaptureService.PAUSE, until = at) }
    override fun stop() {
        store.prefs.edit().putBoolean("enabled", false).putLong("pausedUntil", 0).putLong("manualPausedUntil", 0)
            .remove("quietName").apply { if (!CaptureService.alive) putBoolean("unclean", false) }.commit()
        CaptureNotifications.clearInterruption(context)
        // 服务在运行时由它负责收尾，未运行时绝不为 stop 新建麦克风服务。
        if (CaptureService.alive) context.startService(Intent(context, CaptureService::class.java).setAction(CaptureService.STOP))
        else {
            CaptureResumeReceiver.cancel(context)
            update(CaptureState.Stopped)
        }
    }
    private fun dispatch(action: String, minutes: Int = 60, until: Long = 0, route: String = "controller") {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED || !CaptureNotifications.permitted(context)) {
            update(CaptureState.NoPermission); return
        }
        try {
            ContextCompat.startForegroundService(context, Intent(context, CaptureService::class.java).setAction(action)
                .putExtra("minutes", minutes).putExtra("until", until).putExtra("route", route))
        } catch (caught: RuntimeException) {
            FailureNotes.record("capture/AndroidCaptureController.kt:46", caught)

            update(CaptureState.Stopped)
            CaptureNotifications.interrupted(context)
        }
    }
}
