package app.resound.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach

internal interface LiveMicSource : AudioSource {
    /** 采集服务在当前回调内读完 PCM，不能缓冲、转发或保留借来的帧。 */
    fun captureEvents(): Flow<AudioEvent>
}

/** 显式指定内置麦克风，避免插入 USB / 耳机后系统默认路由冒充手机录音。 */
internal class MicAudioSource(
    private val context: Context,
    private val onOpenChanged: (Boolean) -> Unit = {},
    private val readDurationMillis: () -> Int = { CaptureReadPolicy.INTERACTIVE_MS },
) : LiveMicSource, AudioTimeline {
    override val id = "mic"
    override val displayName = "手机麦克风"
    override var frameEpochMillis: Long? = null
        private set
    override var clockRevision = 0
        private set
    override fun events() = events(false)
    override fun captureEvents() = events(true)
    private fun events(borrowFrames: Boolean): Flow<AudioEvent> {
        val recording = RoutedRecording(context, {
            context.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_INPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        }, InputKind.Phone, readDurationMillis, onOpenChanged = onOpenChanged)
        return recording.events(borrowFrames).onEach { frameEpochMillis = recording.frameEpochMillis; clockRevision = recording.clockRevision }
    }
    override val frameArchiveId: String? get() = null
    override fun processed(samples: Int) {}
    override fun finished(discarded: Boolean) {}
}
