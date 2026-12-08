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

private const val SESSION_FRESH_MS = 65_000L

/** 时间使用单调时钟。只认会话自行报告的更新时间，读取快照不会续期。 */
fun resolvePlaybackSource(
    sessions: List<PlaybackSessionSignal>, foreground: String?, now: Long,
): PlaybackAttribution {
    val session = sessions.asSequence()
        .filter { it.playing && it.updatedAt > 0 && now - it.updatedAt in 0..SESSION_FRESH_MS }
        .maxWithOrNull(compareBy<PlaybackSessionSignal> { it.updatedAt }.thenBy { it.key })
    return when {
        session != null -> PlaybackAttribution(PlaybackSource(session.pkg, PlaybackSourceKind.Session), session.key)
        foreground != null -> PlaybackAttribution(PlaybackSource(foreground, PlaybackSourceKind.Foreground))
        else -> PlaybackAttribution(PlaybackSource.Unknown)
    }
}
