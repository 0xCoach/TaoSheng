package app.resound.screentime

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import app.resound.capture.MicHolderGuess

/** 系统使用情况事件源；授权判断与 MicHolderGuess 同源，不复制第二份逻辑。 */
class AndroidScreenEventSource(private val context: Context) : ScreenEventSource {
    private val guess = MicHolderGuess(context)
    private val stats = context.getSystemService(UsageStatsManager::class.java)

    override fun permitted(): Boolean = guess.permitted()

    override suspend fun since(from: Long, until: Long): List<RawScreenEvent> = buildList {
        val query = stats.queryEvents(from, until) ?: return@buildList
        val cursor = UsageEvents.Event()
        while (query.getNextEvent(cursor)) {
            val name = eventPackage(cursor.eventType, cursor.packageName) ?: continue
            add(RawScreenEvent(cursor.timeStamp, name, cursor.className, cursor.eventType))
        }
    }

    internal companion object {
        // 部分系统的熄屏、锁屏等全局事件没有包名。应用事件仍须有归属。
        fun eventPackage(type: Int, name: String?): String? = when (ScreenEventType.of(type)) {
            ScreenEventType.SCREEN_ON, ScreenEventType.SCREEN_OFF,
            ScreenEventType.KEYGUARD_SHOWN, ScreenEventType.KEYGUARD_HIDDEN,
            ScreenEventType.SHUTDOWN, ScreenEventType.STARTUP -> name ?: ""
            else -> name?.takeIf { it.isNotBlank() }
        }
    }

    override suspend fun appNames(pkgs: Set<String>): Map<String, String> = appLabels(context, pkgs - "")

    internal fun foregroundMillis(from: Long, until: Long): Map<String, Long> =
        stats.queryAndAggregateUsageStats(from, until).mapValues { it.value.totalTimeInForeground }
}
