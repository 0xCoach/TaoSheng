package app.resound.digest.core

import kotlinx.datetime.TimeZone
import org.junit.Assert.*
import org.junit.Test

class DigestEvidenceTest {
    private val lines = listOf(
        TranscriptLineData(81, 4, 0, 10, "小满要来吗", null),
        TranscriptLineData(92, 4, 10, 20, "还在讨论", "0", "小禾"),
        TranscriptLineData(103, 8, 30, 40, "另一个话题", null),
    )

    private fun parse(event: String, items: String = "[]", hidden: Set<Long> = emptySet()) =
        DigestPrompt.parse("""{"events":[$event],"items":$items}""", lines, TimeZone.UTC, hidden, requireEvidence = true)

    @Test fun validatesEachClaimWithinTheOwningEvent() {
        val event = parse("""{"from":1,"to":2,"title":"议题","summary":"决定了","points":["讨论中","旁证","未知"],
            "evidence":{"title":[1,2],"summary":[1,3],"points":[[2],[81],[1.5]]}}""").first.single()
        assertEquals("议题", event.title)
        // 编号全在本事件以外才丢，部分越界照留；无法识别的编号（1.5）不算依据，保留原文
        assertEquals("决定了", event.summary)
        assertEquals(listOf("讨论中", "未知"), event.points)
    }

    @Test fun summaryFallsBackToPointsInsteadOfBlank() {
        val points = """"points":["讨论中","定了时间","未知"]"""
        val foreign = parse("""{"from":1,"to":2,"title":"议题","summary":"别处的事",$points,"evidence":{"summary":[3]}}""").first.single()
        assertEquals("讨论中；定了时间", foreign.summary)
        assertEquals("讨论中；定了时间", parse("""{"from":1,"to":2,"title":"议题",$points}""").first.single().summary)
        assertEquals("", parse("""{"from":1,"to":2,"title":"议题"}""").first.single().summary)
    }

    @Test fun invalidSourceNeverCreatesATodo() {
        val items = listOf("2", "92", "0", "3", "null", "1.5", "4294967297").joinToString(",", "[", "]") {
            """{"category":"待办","content":"提交答复","line":$it}"""
        }
        // 唯一的事件补齐全部句子后，第 3 句也有归属，可以作为依据（卡 260）
        assertEquals(listOf(92L, 103L), parse("""{"from":1,"to":2}""", items).second.map { it.lineId })
    }

    @Test fun namesComeFromEventWordsOrVisibleSpeakerIdentity() {
        val json = """{"from":1,"to":2,"people":["小满","小禾","我","小玉","说话人1"]}"""
        assertEquals(listOf("小满","小禾"), parse(json).first.single().people)
        assertEquals(listOf("小满"), parse(json, hidden = setOf(4L)).first.single().people)
    }

    /** 卡 260：模型漏写依据时保留文字（自报编号不能证明真实，清空只会丢内容），事件补齐本批全部句子 */
    @Test fun missingEvidenceKeepsTextAndEventCoversEveryLine() {
        val event = parse("""{"from":1,"to":2,"title":null,"summary":"推测","points":["断言"],"place":null}""").first.single()
        assertEquals(listOf(81L, 92L, 103L), event.lineIds)
        assertEquals("未命名", event.title)
        assertEquals("推测", event.summary)
        assertEquals(listOf("断言"), event.points)
        assertTrue(event.people.isEmpty())
        assertNull(event.place)
    }

    @Test fun stringNumbersCountAsEvidenceAndTitleIsNeverGated() {
        val event = parse("""{"from":1,"to":2,"title":"议题","summary":"小满要来","points":["还在讨论"],
            "evidence":{"title":[3],"summary":["1"],"points":[["3"]]}}""").first.single()
        assertEquals("议题", event.title)
        assertEquals("小满要来", event.summary)
        assertTrue(event.points.isEmpty())
    }

    @Test fun inventedScenesBecomeOtherWithBuiltinTemplateOnly() {
        assertEquals("其他", parse("""{"from":1,"to":3,"scene":"技术问题讨论"}""").first.single().scene)
        assertEquals("会议", parse("""{"from":1,"to":3,"scene":"会议"}""").first.single().scene)
        val legacy = DigestPrompt.parse("""{"events":[{"from":1,"to":3,"scene":"工作"}]}""", lines, TimeZone.UTC)
        assertEquals("工作", legacy.first.single().scene)
    }

    @Test fun gapBetweenEventsSplitsAtTheLongestPause() {
        val spaced = listOf(
            TranscriptLineData(1, 1, 0, 1_000, "甲", null),
            TranscriptLineData(2, 1, 2_000, 3_000, "乙", null),
            TranscriptLineData(3, 1, 600_000, 601_000, "丙", null),
            TranscriptLineData(4, 1, 602_000, 603_000, "丁", null),
            TranscriptLineData(5, 1, 604_000, 605_000, "戊", null),
        )
        val events = DigestPrompt.parse("""{"events":[{"from":1,"to":1},{"from":5,"to":5}]}""", spaced, TimeZone.UTC).first
        assertEquals(listOf(listOf(1L, 2L), listOf(3L, 4L, 5L)), events.map { it.lineIds })
        assertEquals(605_000L, events[1].endAt)
    }
}
