package app.resound.diagnostics

import app.resound.digest.LlmError
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class SupportFeedbackTest {
    private val now = Instant.parse("2026-12-02T15:30:00Z")

    private fun copy(id: String?, problems: List<SupportProblem>) =
        supportContactText(id, "0.7.0", "小米 14 Pro", "15", "官方", "本地", problems, now, ZoneOffset.UTC)

    private fun problem(ref: String, secondsAgo: Long) =
        SupportProblem(now.minusSeconds(secondsAgo).toEpochMilli(), SupportFeature.Digest, LlmError.TooSlow.human, ref)

    @Test fun noOfficialServiceAndNoProblemsCopyThreeLines() {
        assertEquals(
            listOf("涛声 · 未开通官方服务", "版本 0.7.0 · 小米 14 Pro · Android 15", "整理：官方 · 转写：本地"),
            copy(null, emptyList()).lines(),
        )
    }

    @Test fun copiesUpToThreeRecentProblemsNewestFirst() {
        val id = "TS-7K3M-9QXA"
        val recent = (0..3).map { problem("E-4F2K9A7$it", it * 60L) }
        val old = problem("E-4F2K9A74", 7 * 24 * 60 * 60L + 1)
        assertEquals(3, copy(id, listOf(old)).lines().size)
        assertEquals("最近问题 E-4F2K9A70（12-02 15:30 整理失败：${LlmError.TooSlow.human}）",
            copy(id, recent.take(1)).lines().last())
        assertEquals(5, copy(id, recent.take(2)).lines().size)
        val lines = copy(id, listOf(old) + recent.reversed()).lines()
        assertEquals("涛声支持编号 $id", lines.first())
        assertEquals(recent.take(3).map { it.line(ZoneOffset.UTC) }, lines.drop(3))
    }
}
