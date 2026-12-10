package app.resound.capture

import android.content.SharedPreferences
import app.resound.diagnostics.FailureNotes
import app.resound.transcribe.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.ZoneId

/**
 * 首页外放提醒（规则见 [PlaybackHintRules]）。录音服务在外放时每秒调用 [observe]；
 * 计数只在内存里累加，提醒或状态变化时立即写盘，累计时长最多每分钟写一次。
 */
class PlaybackHints(private val prefs: SharedPreferences, private val zone: () -> ZoneId = ZoneId::systemDefault) {
    private val json = Json { ignoreUnknownKeys = true }
    private var state = runCatching { prefs.getString(KEY, null)?.let { json.decodeFromString<PlaybackHintState>(it) } }
        .onFailure { FailureNotes.record("capture/playback-hints-read", it) }.getOrNull() ?: PlaybackHintState()
    private val current = MutableStateFlow(state.pending.takeUnless { state.off })
    val pending: StateFlow<PlaybackHint?> = current.asStateFlow()
    private var lastAt = 0L
    private var savedAt = 0L

    /** [audible]：扬声器正在出声；[rule]：这段外放实际用的规则；[decided]：这个 App 用户单独设过。 */
    @Synchronized fun observe(at: Long, audible: Boolean, pkg: String?, rule: PlaybackOverride, decided: Boolean) {
        val gap = if (lastAt > 0) (at - lastAt).coerceIn(0, MAX_TICK_MS) else 0
        lastAt = if (audible) at else 0
        if (!audible || state.off) return
        val recorded = rule != PlaybackOverride.NoRecord && rule != PlaybackOverride.NotPlayback
        val day = Instant.ofEpochMilli(at).atZone(zone()).toLocalDate().toString()
        val next = PlaybackHintRules.tick(state, pkg, day, gap, recorded, decided)
        val important = next.copy(millis = state.millis, day = state.day) != state
        state = next
        if (important || at - savedAt >= SAVE_MS) save(at)
    }

    @Synchronized fun dismiss() { state = PlaybackHintRules.dismissed(state); save(lastAt) }

    /** “不再显示”，或用户在外放设置里自己改过 */
    @Synchronized fun turnOff() { if (!state.off) { state = PlaybackHintRules.turnedOff(state); save(lastAt) } }

    private fun save(at: Long) {
        savedAt = at
        current.value = state.pending.takeUnless { state.off }
        runCatching { prefs.edit().putString(KEY, json.encodeToString(PlaybackHintState.serializer(), state)).apply() }
            .onFailure { FailureNotes.record("capture/playback-hints-save", it) }
    }

    private companion object {
        const val KEY = "state"
        /** 两次复查之间最多算 5 秒，进程挂起、休眠不会一下子记成很长的外放 */
        const val MAX_TICK_MS = 5_000L
        const val SAVE_MS = 60_000L
    }
}
