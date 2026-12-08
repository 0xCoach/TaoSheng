package app.resound.audio

import kotlinx.serialization.Serializable

@Serializable
enum class PlaybackSourceKind { Session, Foreground, Unknown }

/** 可随录音保存的来源；会话标识只在本次运行中使用。 */
@Serializable
data class PlaybackSource(val pkg: String?, val kind: PlaybackSourceKind) {
    companion object {
        val Unknown = PlaybackSource(null, PlaybackSourceKind.Unknown)
    }
}

data class PlaybackSessionSignal(val pkg: String, val key: String, val playing: Boolean, val updatedAt: Long)
data class PlaybackAttribution(val source: PlaybackSource, val sessionKey: String? = null)

/**
 * 来源判定：会话自己报告“正在播”的优先，不设时限——播客、音乐连续播放时往往很久不再上报状态，
 * 按时限判过期会让同一段播放中途换规则（前 1 分钟按 App 例外，之后掉回默认档）。
 * 已暂停的会话不算。多个会话同时在播时取最近上报的；时间只用会话自行报告的更新时间，读取快照不会续期。
 * 没有在播的会话时，才用前台 App 推断。
 */
fun resolvePlaybackSource(
    sessions: List<PlaybackSessionSignal>, foreground: String?, now: Long,
): PlaybackAttribution {
    val session = sessions.asSequence()
        .filter { it.playing }
        .maxWithOrNull(compareBy<PlaybackSessionSignal> { it.updatedAt }.thenBy { it.key })
    return when {
        session != null -> PlaybackAttribution(PlaybackSource(session.pkg, PlaybackSourceKind.Session), session.key)
        foreground != null -> PlaybackAttribution(PlaybackSource(foreground, PlaybackSourceKind.Foreground))
        else -> PlaybackAttribution(PlaybackSource.Unknown)
    }
}
