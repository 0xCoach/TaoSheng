package app.resound.audio

import android.media.AudioRecordingConfiguration

/** 仅描述系统这次回调中可见的配置。没有回调不等于没有冲突，也无法知道谁尝试过打开录音。 */
internal enum class OtherInput { Unknown, NoneSeen, Silenced, Unsilenced }

internal fun otherInput(configs: List<AudioRecordingConfiguration>): OtherInput {
    var seen = OtherInput.NoneSeen
    for (config in configs) {
        if (OwnRecordingSessions.contains(config.clientAudioSessionId) || config.clientAudioSource == CaptureHealth.HOTWORD) continue
        if (!config.isClientSilenced) return OtherInput.Unsilenced
        seen = OtherInput.Silenced
    }
    return seen
}

/** 本进程内最近的收音状态变化。只收枚举和数值，不留设备名、会话号或任何音频。 */
internal class MicSignalHistory {
    private val rows = ArrayDeque<String>()
    private var last: String? = null

    @Synchronized fun note(kind: InputKind, source: Int, mode: Int, silenced: Boolean?, other: OtherInput, released: Boolean = false) {
        val state = if (released) "已释放" else "持有 silenced=${silenced ?: "unknown"} otherCallback=$other"
        val line = "input=$kind source=$source mode=$mode $state"
        if (line == last) return
        last = line
        rows.addLast("${System.currentTimeMillis()} $line")
        while (rows.size > 16) rows.removeFirst()
    }

    @Synchronized fun lines() = rows.toList()
}

internal val micSignalHistory = MicSignalHistory()
