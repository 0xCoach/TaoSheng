package app.resound.topic

import app.resound.digest.core.TranscriptLineData
import app.resound.topic.core.*
import org.junit.Assert.*
import org.junit.Test

/** 模型把括号、引号、外层写坏时，内容照样逐条认得出来；真缺内容时不蒙混过关。 */
class TopicReplyTest {
    private val lines = (0 until 9).map { TranscriptLineData(id = 100L + it, segmentId = 1, startAt = it * 1000L, endAt = it * 1000L + 900, text = "第${it}句", speakerTag = "0", speakerName = null) }
    private val notes = """{"sections": [{"title": "甲节", "notes": [{"head": "一", "text": "内容一", "lines": [1]}, {"head": "二", "text": "内容二", "lines": [2]}]}, {"title": "乙节", "notes": [{"head": "三", "text": "内容三", "lines": [3]}]}], "decisions": [{"text": "定了", "lines": [4]}], "actions": [{"text": "去办", "who": "", "due": "", "lines": [5]}]}"""
    private fun check(raw: String) = TopicNotes.extract(raw, lines).run {
        assertEquals(raw, listOf("甲节" to 2, "乙节" to 1), sections.map { it.title to it.notes.size })
        assertEquals(1, decisions.size); assertEquals(1, actions.size); assertEquals(listOf(102L), sections[1].notes.single().lineIds)
    }

    @Test fun brokenWrappingStillGivesEveryNote() {
        check(notes)
        check("<think>先想 {一下}</think>\n```json\n$notes\n```")
        check("好的，结果如下：\n$notes\n以上。")
        check(notes.replace("}]}, {\"title\": \"乙节\"", "}, {\"title\": \"乙节\""))       // 少收一层
        check(notes.replace("}]}], \"decisions\"", "}]}]}, \"decisions\""))                    // 提前收尾，后半截落在外面
        check(notes.dropLast(1)); check("$notes}")
        check(notes.replace("\"内容一\"", "\"内\n容一\""))
        assertEquals("他说\"可以\"再定", TopicNotes.extract(notes.replace("内容一", "他说\"可以\"再定"), lines).sections[0].notes[0].text)
    }
    @Test fun missingContentIsNotAccepted() {
        for (bad in listOf(notes.substringBefore(", \"lines\": [2]"), notes.substringBefore(", \"actions\""), "{}", "我无法处理"))
            assertThrows(bad, IllegalArgumentException::class.java) { TopicNotes.extract(bad, lines) }
    }

    private val parts = TopicExtract((1..10).map { TopicNoteSection("节$it", listOf(TopicNote("", "内容$it"))) }, actions = listOf(TopicClaim("去办")))
    private val assign = (1..10).joinToString(", ") { """{"s": $it, "t": "节$it", "c": "${if (it < 6) "前半" else "后半"}"}""" }
    private val points = (1..3).joinToString(", ") { """"$it": {"text": "重点$it", "n": [$it]}""" }
    private val outline = """{"chapters": {"1": "前半", "2": "后半"}, "assign": [$assign], "highlights": {$points}, "todos": [{"a": 1, "k": "安排", "due": ""}], "title": "标题", "summary": "总述"}"""
    private fun checkOutline(raw: String) = TopicNotes.outline(raw, parts, true).run {
        assertEquals(raw, listOf("前半", "后半"), chapters); assertEquals(10, assign.size); assertEquals(3, highlights.size)
        assertEquals(1, todos.size); assertEquals("标题", title); assertEquals("总述", summary)
    }

    @Test fun outlineSurvivesBrokenWrappingAndOtherShapes() {
        checkOutline(outline)
        checkOutline(outline.replace("}}, \"todos\"", "}, \"todos\""))                        // 少收一层
        checkOutline(outline.replace("\"2\": {\"text\"", "{\"2\": {\"text\""))               // 多开一层
        checkOutline(outline.replace("], \"highlights\"", "]}, \"highlights\""))              // 提前收尾
        checkOutline("{\"result\": $outline}")
        checkOutline(outline.replace("""{"1": "前半", "2": "后半"}""", """["前半", "后半"]"""))
        checkOutline(outline.replace(Regex("""\{"text": ("重点\d"), "n": \[\d]}"""), "$1"))    // 重点直接写成文字
        checkOutline(outline.replace("\"c\": \"前半\"", "\"c\": \"前 半。\"").replace("\"c\": \"后半\"", "\"c\": 2"))
    }
}
