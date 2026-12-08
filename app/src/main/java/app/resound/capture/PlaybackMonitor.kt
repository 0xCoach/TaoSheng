package app.resound.capture

import android.content.Context
import android.media.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.resound.audio.PlaybackConfigSnapshot
import app.resound.audio.PlaybackState
import app.resound.audio.playbackState
import app.resound.audio.speakerMedia
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull

object PlaybackPolicy {
    fun skip(durationMillis: Long, playbackMillis: Long, enabled: Boolean) =
        enabled && durationMillis > 0 && playbackMillis >= (durationMillis + 1) / 2
    /** 判定在共用层 speakerMedia；这里保留原签名，既有测试用真实安卓常量锁住同一条路径。 */
    fun speaker(usage: Int, routedType: Int?, outputs: List<Int>) = speakerMedia(usage, routedType, outputs)
}

/** 播放配置或设备变化立即重算；播放器挂起、系统少发事件时由低频检查补足。 */
class PlaybackMonitor(context: Context, scope: CoroutineScope) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val observed = flow {
        val changes = Channel<Unit>(Channel.CONFLATED)
        val callback = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) { changes.trySend(Unit) }
        }
        val devices = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) { changes.trySend(Unit) }
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) { changes.trySend(Unit) }
        }
        manager.registerAudioPlaybackCallback(callback, handler)
        try {
            manager.registerAudioDeviceCallback(devices, handler)
            try {
                emitAll(playbackUpdates(changes, ::compute))
            } finally {
                manager.unregisterAudioDeviceCallback(devices)
            }
        } finally {
            manager.unregisterAudioPlaybackCallback(callback)
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), null)

    val updates = observed.filterNotNull()
    val current get() = observed.value ?: PLAYBACK_IDLE

    @Suppress("DEPRECATION")
    private fun compute(): PlaybackSample {
        val active = manager.activePlaybackConfigurations
        if (active.isEmpty()) return PlaybackSample(PLAYBACK_IDLE, false)
        if (!manager.isMusicActive) return PlaybackSample(PLAYBACK_IDLE, true)
        val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { device -> device.type }
        val exposesRoute = Build.VERSION.SDK_INT >= 33
        val configs = active.map { configuration ->
            val route = if (exposesRoute) configuration.audioDeviceInfo?.type else null
            PlaybackConfigSnapshot(configuration.audioAttributes.usage, route)
        }
        val volume = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
        return PlaybackSample(playbackState(configs, outputs, true, volume), true)
    }
}

private val PLAYBACK_IDLE = PlaybackState(false, false)
private const val PLAYBACK_SETTLE_MS = 500L
private const val PLAYBACK_SETTLE_CHECKS = 2
private const val PLAYBACK_FALLBACK_MS = 3_000L

internal data class PlaybackSample(val state: PlaybackState, val hasPlayers: Boolean)

internal fun playbackUpdates(changes: ReceiveChannel<Unit>, read: () -> PlaybackSample) = flow {
    var quickChecks = PLAYBACK_SETTLE_CHECKS
    while (true) {
        val sample = read()
        emit(sample.state)
        if (!sample.hasPlayers) {
            changes.receive()
            quickChecks = PLAYBACK_SETTLE_CHECKS
        } else {
            // 回调和混音状态可能不同步，事件后沿用短间隔复查两次。
            val wait = if (quickChecks > 0) PLAYBACK_SETTLE_MS else PLAYBACK_FALLBACK_MS
            if (withTimeoutOrNull(wait) { changes.receive() } != null) quickChecks = PLAYBACK_SETTLE_CHECKS
            else if (quickChecks > 0) quickChecks--
        }
    }
}
