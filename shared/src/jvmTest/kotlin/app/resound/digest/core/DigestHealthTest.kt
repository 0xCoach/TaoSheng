package app.resound.digest.core

import org.junit.Assert.*
import org.junit.Test

/** 卡 260：整理体检只看结构，任何模型都一样算 */
class DigestHealthTest {
    private val min = 60_000L

    @Test fun countsUncoveredUntitledInventedScenesFragmentsAndTodos() {
        val reply = """{"events":[
            {"from":1,"to":3,"scene":"会议","title":"周会"},
            {"from":6,"to":8,"scene":"技术问题讨论","title":""},
            {"from":9,"to":12,"scene":"闲聊"}]}"""
        val final = listOf(0L to 30 * min, 31 * min to 32 * min)
        val t = DigestHealth.measure(reply, 10, final, todos = 2)
        assertEquals(1, t.batches)
        assertEquals(10, t.lines)
        assertEquals(2, t.uncovered) // 第 4、5 句
        assertEquals(2, t.untitled)  // 空标题和缺标题
        assertEquals(1, t.invented)
        assertEquals(2, t.events)
        assertEquals(1, t.fragments)
        assertEquals(2 * 60.0 / 31, t.todosPerHour, 1e-9)
    }

    @Test fun totalsAddUpAndFormatFailureDoesNotCountAsBatch() {
        val a = DigestHealth.measure("""{"events":[{"from":1,"to":2,"title":"t","scene":"其他"}]}""", 2, listOf(0L to 10 * min), 0)
        val sum = a + DigestHealth.formatFailure() + a
        assertEquals(2, sum.batches)
        assertEquals(1, sum.formatFailures)
        assertEquals(0.0, sum.uncoveredRate, 0.0)
        assertEquals(1, DigestHealth.measure("不是 JSON", 5, emptyList(), 0).formatFailures)
    }
}
