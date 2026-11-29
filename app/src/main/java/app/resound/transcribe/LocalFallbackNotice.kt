package app.resound.transcribe

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 云端转写出错、当场改用本机转写的最近一次记录，转写页状态卡显示一天。 */
object LocalFallbackNotice {
    data class Notice(val source: TranscribeSource, val reason: String, val at: Long, val count: Int)

    private val state = MutableStateFlow<Notice?>(null)
    val last: StateFlow<Notice?> = state.asStateFlow()

    fun record(source: TranscribeSource, reason: String, at: Long = System.currentTimeMillis()) {
        state.value = state.value?.takeIf { it.source == source && it.reason == reason && at - it.at < 3_600_000L }
            ?.let { it.copy(at = at, count = it.count + 1) } ?: Notice(source, reason, at, 1)
    }

    /** 状态卡里的一行字；超过一天不再显示。 */
    fun text(notice: Notice?, now: Long): String? {
        if (notice == null || now - notice.at > 86_400_000L) return null
        val segments = if (notice.count > 1) "${notice.count} 段" else "这段"
        return "${notice.source.title}：${notice.reason}。${segments}已改用本机转写"
    }
}
