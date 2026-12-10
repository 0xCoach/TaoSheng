package app.resound.transcribe

import kotlinx.serialization.Serializable

/** 首页外放提醒的原因：改版后第一次外放、某个 App 第一次外放、某个 App 当天外放偏长。 */
enum class PlaybackHintReason { First, NewApp, Heavy }

@Serializable
data class PlaybackHint(val pkg: String?, val reason: PlaybackHintReason, val day: String)

/**
 * 外放提醒的全部状态。只在外放声音会被录下来时计数和提醒：
 * 一天最多出一张；用户点“不再显示”或自己改过外放设置后不再出现。
 */
@Serializable
data class PlaybackHintState(
    val off: Boolean = false,
    /** 改版后的第一次提醒已经出过 */
    val started: Boolean = false,
    /** 已经提醒过“这个 App 外放也录了”的 App */
    val apps: Set<String> = emptySet(),
    /** 已经提醒过“外放偏长”的 App */
    val heavy: Set<String> = emptySet(),
    /** 最近一次出提醒的日期，一天最多一次 */
    val raisedDay: String? = null,
    val pending: PlaybackHint? = null,
    /** 当天各 App 被录下的外放毫秒数；换天清零 */
    val day: String? = null,
    val millis: Map<String, Long> = emptyMap(),
)

object PlaybackHintRules {
    const val HEAVY_MS = 30 * 60_000L

    /**
     * 外放进行中每次复查调用一次。[pkg] 为空表示来源不明；[recorded] 表示这段外放按规则会被录下；
     * [decided] 表示用户已给这个 App 单独设过规则，不再就它提醒。
     */
    fun tick(state: PlaybackHintState, pkg: String?, day: String, addMs: Long, recorded: Boolean, decided: Boolean): PlaybackHintState {
        if (state.off || !recorded) return state
        var next = if (state.day == day) state else state.copy(day = day, millis = emptyMap())
        if (pkg != null && addMs > 0) next = next.copy(millis = next.millis + (pkg to (next.millis[pkg] ?: 0L) + addMs))
        if (next.raisedDay == day) return next
        val reason = when {
            !next.started -> PlaybackHintReason.First
            pkg == null || decided -> null
            pkg !in next.apps -> PlaybackHintReason.NewApp
            pkg !in next.heavy && (next.millis[pkg] ?: 0L) >= HEAVY_MS -> PlaybackHintReason.Heavy
            else -> null
        } ?: return next
        val about = pkg.takeUnless { decided }
        return next.copy(
            started = true, raisedDay = day, pending = PlaybackHint(about, reason, day),
            apps = next.apps + listOfNotNull(about),
            heavy = if (reason == PlaybackHintReason.Heavy) next.heavy + listOfNotNull(about) else next.heavy,
        )
    }

    fun dismissed(state: PlaybackHintState) = state.copy(pending = null)

    /** “不再显示”，或用户自己去改了外放设置 */
    fun turnedOff(state: PlaybackHintState) = state.copy(off = true, pending = null)
}

/**
 * 外放默认档从“不录”改回“照常记录”（0.8.5）。只有 0.8.3 起新装、拿到的就是默认“不录”的用户跟着改；
 * 更早安装还选着“不录”的，是自己选的，保留。其他档位不动。
 */
fun migratePlaybackDefault(saved: PlaybackMode, installedAt: Long): PlaybackMode =
    if (saved == PlaybackMode.NoRecord && installedAt >= NO_RECORD_DEFAULT_SINCE) PlaybackMode.Digest else saved

/** 2026-12-08 00:00（北京时间）：这之后装的版本，外放默认才是“不录” */
const val NO_RECORD_DEFAULT_SINCE = 1_796_659_200_000L
