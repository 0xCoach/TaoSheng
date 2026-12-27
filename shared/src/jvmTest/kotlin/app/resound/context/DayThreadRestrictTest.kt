@file:OptIn(kotlin.time.ExperimentalTime::class)
package app.resound.context

import app.resound.platform.ZoneHistory
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

/** 封存日的线索按当前订阅收窄时，屏幕时间的缺口行和 App、播放一样整类去掉。 */
class DayThreadRestrictTest {
    private val zones = ZoneHistory(emptyList(), "Asia/Shanghai")
    private val date = LocalDate(2026, 11, 16)
    private val start = zones.zonesOn(date).first().from
    private val hour = 3_600_000L
    private val gaps = listOf(
        ThreadGap(start, start + hour, "屏幕时间：等待下一次采集", screen = true),
        ThreadGap(start + 2 * hour, start + 3 * hour, qualified = true))
    private fun thread() = DayThreads.build(ThreadInput(date, start, start + 24 * hour, 0, gaps = gaps), zones)

    @Test fun screenOffDropsScreenGapsLikeBuildDoes() {
        assertEquals(listOf("屏幕时间：等待下一次采集", "没有录音"), thread().entries.map { it.text })
        assertEquals(listOf("没有录音"), DayThreads.restrict(thread(), location = true, screen = false).entries.map { it.text })
    }

    @Test fun screenOnKeepsScreenGaps() {
        assertEquals(2, DayThreads.restrict(thread(), location = true, screen = true).entries.size)
    }

    @Test fun entriesSavedBeforeTheFlagStillDecode() {
        val old = """{"kind":"Gap","start":0,"end":60000,"text":"屏幕时间：等待下一次采集"}"""
        assertFalse(Json.decodeFromString<ThreadEntry>(old).screen)
        // 默认值不写出，其余条目的存档不变
        assertFalse(Json.encodeToString(ThreadEntry(ThreadKind.Gap, 0, 60000, "没有录音")).contains("screen"))
    }
}
