package app.resound.audio

import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.resound.diagnostics.FailureNotes
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/** 仅在让出话筒期间订阅。回调只唤醒核对，不能用迟到的回调直接判断挂断。 */
internal class CallWaitSignals(private val manager: AudioManager, network: Boolean) : AutoCloseable {
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val handler = Handler(Looper.getMainLooper())
    private val recordings = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            changes.trySend(Unit)
        }
    }
    private val mode: Any? = if (Build.VERSION.SDK_INT >= 31)
        AudioManager.OnModeChangedListener { changes.trySend(Unit) } else null
    private fun observe(site: String, action: () -> Unit): Boolean = try {
        action()
        true
    } catch (e: RuntimeException) {
        FailureNotes.record(site, e)
        false
    }
    private val modes = Build.VERSION.SDK_INT >= 31 && observe("audio/wait-mode") {
        manager.addOnModeChangedListener(handler::post, mode as AudioManager.OnModeChangedListener)
    }
    private val configs = network && observe("audio/wait-config") {
        manager.registerAudioRecordingCallback(recordings, handler)
    }
    private val reliable = modes && (!network || configs)

    suspend fun await(stable: Boolean) {
        // 系统不支持、注册失败、短暂让麦和安静确认仍按原间隔兜底。
        withTimeoutOrNull(if (reliable && stable) 1_500L else 500L) { changes.receive() }
    }
    override fun close() {
        if (configs) observe("audio/wait-config-close") { manager.unregisterAudioRecordingCallback(recordings) }
        if (Build.VERSION.SDK_INT >= 31 && modes) observe("audio/wait-mode-close") {
            manager.removeOnModeChangedListener(mode as AudioManager.OnModeChangedListener)
        }
        changes.close()
    }
}
