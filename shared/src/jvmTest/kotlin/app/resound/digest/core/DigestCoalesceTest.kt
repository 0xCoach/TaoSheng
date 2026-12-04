package app.resound.digest.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DigestCoalesceTest {
    private val min = 60_000L
    private var nextLine = 1L
    private fun event(startMin: Long, endMin: Long, scene: String = "闲聊", title: String = "t$startMin", lines: Int = 5,
                      people: List<String> = emptyList(), points: List<String> = listOf("p$startMin")) =
        DigestPrompt.ParsedEvent((0 until lines).map { nextLine++ }, startMin * min, endMin * min, scene, title, "s$startMin。",
            points, people, null, "平静", 2, false)
    private fun item(eventIndex: Int) = DigestPrompt.ParsedItem(eventIndex, "待办", "我要做", "c$eventIndex", null, null, null, null)

    @Test fun adjacentSameSceneMergeAndItemsFollow() = runBlocking {
        val events = listOf(event(0, 5), event(6, 10), event(11, 15), event(30, 35))
        val (merged, items) = DigestCoalesce.coalesce(events, listOf(item(1), item(3)))
        assertEquals(2, merged.size)
        assertEquals(0L, merged[0].startAt); assertEquals(15 * min, merged[0].endAt)
        assertEquals(events.take(3).flatMap { it.lineIds }, merged[0].lineIds)
        assertEquals(listOf(0, 1), items.map { it.eventIndex })
    }

    @Test fun mergedItemKeepsCertainSourceAndUnrelatedItemsKeepTheirOwnAttribution() = runBlocking {
        val first = item(0).copy(attributionUncertain = true, lineId = 1)
        val second = first.copy(eventIndex = 1, lineId = 2, attributionUncertain = false)
        val other = first.copy(content = "独立事项")
        val (_, items) = DigestCoalesce.coalesce(listOf(event(0, 4), event(5, 9)), listOf(first, other, second))
        assertEquals(listOf(second.copy(eventIndex = 0), other), items)
    }

    /** 卡 260：默认间隔与“停多久算说完了”的默认 10 分钟一致，停不到 10 分钟、场景相同就合并 */
    @Test fun gapOfTenMinutesOrMoreKeepsApart() = runBlocking {
        assertEquals(2, DigestCoalesce.coalesce(listOf(event(0, 5), event(15, 20)), emptyList()).first.size)
        assertEquals(1, DigestCoalesce.coalesce(listOf(event(0, 5), event(8, 10)), emptyList()).first.size)
    }

    /** 卡 260：不到 2 分钟的碎片按时长认定，场景不同也并入（媒体除外） */
    @Test fun shortFragmentsMergeRegardlessOfScene() = runBlocking {
        assertEquals(1, DigestCoalesce.groups(listOf(event(0, 5, "会议"), event(5, 6, "技术讨论", lines = 6))).size)
        assertEquals(2, DigestCoalesce.groups(listOf(event(0, 5, "会议"), event(5, 8, "电话", lines = 6))).size)
    }

    @Test fun mediaAndRealTalkStayApart() = runBlocking {
        assertEquals(2, DigestCoalesce.coalesce(listOf(event(0, 5), event(5, 6, scene = "媒体", lines = 1)), emptyList()).first.size)
    }

    @Test fun differentSceneOnlyAbsorbsFragments() = runBlocking {
        assertEquals(2, DigestCoalesce.groups(listOf(event(0, 5, "电话"), event(6, 10, "闲聊"))).size)
        assertEquals(1, DigestCoalesce.groups(listOf(event(0, 5, "电话"), event(6, 7, "独白", lines = 2))).size)
    }

    @Test fun disjointNamedPeopleStayApart() = runBlocking {
        val groups = DigestCoalesce.groups(listOf(event(0, 5, people = listOf("我", "老王")), event(6, 10, people = listOf("我", "张老师"))))
        assertEquals(2, groups.size)
        assertEquals(1, DigestCoalesce.groups(listOf(event(0, 5, people = listOf("老王")), event(6, 10, people = listOf("我", "老王")))).size)
    }

    @Test fun spanCappedAtFortyFiveMinutes() = runBlocking {
        val events = (0 until 12).map { event(it * 5L, it * 5L + 4) }
        val groups = DigestCoalesce.groups(events)
        assertTrue(groups.size >= 2)
        groups.forEach { g -> assertTrue(events[g.last()].endAt - events[g.first()].startAt <= DigestCoalesce.MAX_SPAN_MS) }
    }

    @Test fun blankSceneBecomesOther() = runBlocking {
        assertEquals("其他", DigestCoalesce.coalesce(listOf(event(0, 5, scene = " ")), emptyList()).first.single().scene)
    }

    @Test fun modelMergeUsedAndCannotTurnRealTalkIntoMedia() = runBlocking {
        val reply = """{"merged":{"scene":"媒体","title":"午饭闲聊","summary":"两人吃饭时聊天。","points":["a","b","c","d","e","f","g"],"people":["老王","说话人1"],"emotion":"愉快","intensity":3,"important":true}}"""
        val (merged, _) = DigestCoalesce.coalesce(listOf(event(0, 5), event(6, 9)), emptyList()) { _, _ -> reply }
        val one = merged.single()
        assertEquals("午饭闲聊", one.title); assertEquals("闲聊", one.scene)
        assertEquals(6, one.points.size); assertEquals(listOf("老王"), one.people); assertTrue(one.important)
    }

    @Test fun failedOrMissingMergeFallsBackToMechanical() = runBlocking {
        val events = listOf(event(0, 2, title = "短", lines = 2), event(2, 9, title = "长", lines = 8))
        val thrown = DigestCoalesce.coalesce(events, emptyList()) { _, _ -> throw IllegalStateException("net") }.first.single()
        val garbage = DigestCoalesce.coalesce(events, emptyList()) { _, _ -> "不是 JSON" }.first.single()
        listOf(thrown, garbage).forEach {
            assertEquals("长", it.title)
            assertEquals(listOf("p0", "p2"), it.points)
            assertEquals("s0。s2。", it.summary)
        }
    }

    @Test fun mergeCallsCapped() = runBlocking {
        // 每组两段、组与组之间停 5 分钟
        val events = (0 until 20).flatMap { g -> listOf(event(g * 20L, g * 20L + 5), event(g * 20L + 6, g * 20L + 10)) }
        var calls = 0
        val merged = DigestCoalesce.coalesce(events, emptyList()) { _, _ -> calls++; null }.first
        assertEquals(20, merged.size)
        assertEquals(DigestCoalesce.MAX_MERGE_CALLS, calls)
    }

    @Test fun switchedLimitsRegroupRemainingEventsAndCapRewrites() = runBlocking {
        val events = listOf(event(0, 4), event(5, 8), event(9, 11), event(14, 16), event(17, 20), event(25, 27))
        var limits = DigestCoalesce.Limits(gap = 3 * min)
        var requests = 0
        val (merged, items) = DigestCoalesce.coalesceResolved(events, listOf(item(2), item(4)), { limits }) { _, _, group ->
            assertEquals(3, group(limits).size)
            limits = DigestCoalesce.Limits(gap = 3 * min, span = 8 * min, calls = 1)
            requests++
            DigestCoalesce.MergeResult(group(limits).size, null)
        }
        assertEquals(1, requests)
        assertEquals(listOf(0L, 9 * min, 14 * min, 25 * min), merged.map { it.startAt })
        assertEquals(listOf(1, 2), items.map { it.eventIndex })
    }
}
