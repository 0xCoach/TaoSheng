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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull

object PlaybackPolicy {
    fun skip(durationMillis: Long, playbackMillis: Long, enabled: Boolean) =
        enabled && durationMillis > 0 && playbackMillis >= (durationMillis + 1) / 2
    /** 判定在共用层 speakerMedia；这里保留原签名，既有测试用真实安卓常量锁住同一条路径。 */
    fun speaker(usage: Int, routedType: Int?, outputs: List<Int>) = speakerMedia(usage, routedType, outputs)
}

internal data class PlaybackObservation(
    val state: PlaybackState,
    val speakerRoute: Boolean,
    val musicActive: Boolean,
    val volumeZero: Boolean,
    val configs: List<PlaybackConfigSnapshot>,
    val mediaRoutes: List<Int> = emptyList(),
    val sessionFallback: Boolean = false,
) {
    /** 系统音乐标志缺失时，只有本地在播会话和扬声器路由同时成立才补停录。 */
    fun forNoRecord(localSessionPlaying: Boolean): PlaybackObservation =
        if (!musicActive && localSessionPlaying && speakerRoute && !volumeZero)
            copy(state = PlaybackState(true, true), sessionFallback = true)
        else this
}

internal fun mediaOutputs(selected: List<Int>, available: List<Int>): List<Int> =
    selected.takeIf { it.isNotEmpty() && AudioDeviceInfo.TYPE_UNKNOWN !in it } ?: available

/**
 * 公共回调列出的是“还没释放”的播放器，不只是正在出声的：很多应用暂停、切走后播放器仍挂着，
 * 只看列表会一直当成在外放。所以列表只用来判断“会不会走扬声器”，
 * 真正在不在出声另问系统 isMusicActive。本 App 当前没有音频播放器。
 *
 * 播放配置或设备变化立即重算，同时发布播放状态和诊断快照。有播放配置时，事件后每隔 500 毫秒
 * 短查两次，再每隔 3 秒兜底。没有播放配置时只等回调。最后一个订阅者离开时注销回调。
 */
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

    internal val observations = observed.filterNotNull()
    val updates = observations.map { it.state }.distinctUntilChanged()
    val current get() = observed.value?.state ?: PLAYBACK_IDLE

    @Suppress("DEPRECATION")
    private fun compute(): PlaybackObservation {
        val active = manager.activePlaybackConfigurations
        val exposesRoute = Build.VERSION.SDK_INT >= 33
        val configs = active.map { configuration ->
            val route = if (exposesRoute) configuration.audioDeviceInfo?.type else null
            PlaybackConfigSnapshot(configuration.audioAttributes.usage, route)
        }
        val playing = manager.isMusicActive
        val volume = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
        // 连接着耳机不代表媒体正在走耳机。只有播放器未公开路由时才查询媒体输出。
        val unknownMedia = configs.any { (it.usage == AudioAttributes.USAGE_MEDIA ||
            it.usage == AudioAttributes.USAGE_GAME || it.usage == AudioAttributes.USAGE_UNKNOWN) &&
            (it.routedType == null || it.routedType == AudioDeviceInfo.TYPE_UNKNOWN) }
        val selected = if (unknownMedia && Build.VERSION.SDK_INT >= 33) try {
            manager.getAudioDevicesForAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .map { it.type }
        } catch (_: RuntimeException) { emptyList() } else emptyList()
        val outputs = if (!unknownMedia) emptyList() else mediaOutputs(selected,
            manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type })
        val speakerRoute = configs.any { speakerMedia(it.usage, it.routedType, outputs) }
        return PlaybackObservation(playbackState(configs, outputs, playing, volume), speakerRoute, playing, volume == 0, configs, selected)
    }
}

private val PLAYBACK_IDLE = PlaybackState(false, false)
private const val PLAYBACK_SETTLE_MS = 500L
private const val PLAYBACK_SETTLE_CHECKS = 2
private const val PLAYBACK_FALLBACK_MS = 3_000L

internal fun playbackUpdates(changes: ReceiveChannel<Unit>, read: () -> PlaybackObservation) = flow {
    var quickChecks = PLAYBACK_SETTLE_CHECKS
    while (true) {
        val observation = read()
        emit(observation)
        if (observation.configs.isEmpty()) {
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
