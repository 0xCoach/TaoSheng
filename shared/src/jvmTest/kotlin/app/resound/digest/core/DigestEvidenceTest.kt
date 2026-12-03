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
        assertEquals("", event.summary)
        assertEquals(listOf("讨论中"), event.points)
    }

    @Test fun invalidSourceNeverCreatesATodo() {
        val items = listOf("2", "92", "0", "3", "null", "1.5", "4294967297").joinToString(",", "[", "]") {
            """{"category":"待办","content":"提交答复","line":$it}"""
        }
        assertEquals(listOf(92L), parse("""{"from":1,"to":2}""", items).second.map { it.lineId })
    }

    @Test fun namesComeFromEventWordsOrVisibleSpeakerIdentity() {
        val json = """{"from":1,"to":2,"people":["小满","小禾","我","小玉","说话人1"]}"""
        assertEquals(listOf("小满","小禾"), parse(json).first.single().people)
        assertEquals(listOf("小满"), parse(json, hidden = setOf(4L)).first.single().people)
    }

    @Test fun missingEvidenceAndNullFieldsPreserveOnlyTheSourceRange() {
        val event = parse("""{"from":1,"to":2,"title":null,"summary":"推测","points":["断言"],"place":null}""").first.single()
        assertEquals(listOf(81L, 92L), event.lineIds)
        assertEquals("未命名", event.title)
        assertTrue(event.summary.isEmpty() && event.points.isEmpty() && event.people.isEmpty())
        assertNull(event.place)
    }
}
