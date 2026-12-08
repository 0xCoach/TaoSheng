package app.resound.screentime

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import app.resound.diagnostics.FailureNotes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 只在外放且没有新鲜会话时查询。保留前台回放的进度，避免每次都扫描一天。 */
internal class ForegroundPlaybackSource(
    context: Context,
    private val events: AndroidScreenEventSource,
    private val excluded: Set<String>,
) {
    private val power = context.getSystemService(PowerManager::class.java)
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private var checkedAt = 0L
    private var foreground: RawScreenEvent? = null

    suspend fun current(at: Long): String? = withContext(Dispatchers.IO) {
        try {
            if (!events.permitted()) {
                reset()
                return@withContext null
            }
            if (!power.isInteractive || keyguard.isKeyguardLocked) return@withContext null
            if (at < checkedAt || at - checkedAt >= LOOKBACK) reset()

            // 少量重叠用于接住系统稍晚送到的前后台事件。
            val from = maxOf(at - LOOKBACK, checkedAt - 2_000, 0)
            for (event in events.since(from, at + 1)) {
                when (ScreenEventType.of(event.type)) {
                    ScreenEventType.RESUMED -> foreground = event
                    ScreenEventType.PAUSED, ScreenEventType.STOPPED ->
                        if (foreground?.pkg == event.pkg && foreground?.cls == event.cls) foreground = null
                    ScreenEventType.SHUTDOWN, ScreenEventType.STARTUP -> foreground = null
                    else -> Unit
                }
            }
            checkedAt = at
            foreground?.pkg?.takeUnless { it in excluded }
        } catch (failure: RuntimeException) {
            reset()
            FailureNotes.record("capture/playback-foreground", failure)
            null
        }
    }

    private fun reset() {
        checkedAt = 0
        foreground = null
    }

    private companion object {
        val LOOKBACK = ScreenTimeConfig().lookbackMillis
    }
}
