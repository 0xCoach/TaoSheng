package app.resound.topic

import app.resound.digest.core.TranscriptLineData
import app.resound.net.Obj
import app.resound.skills.Skill
import app.resound.skills.SkillOrigin
import app.resound.skills.core.SkillJson
import app.resound.topic.core.*
import app.resound.topic.core.TopicGroup
import app.resound.topic.core.TopicMarkRow
import app.resound.topic.core.TopicRow
import app.resound.topic.core.TopicSpanRow
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** 专题笔记：原话只读一遍，目录只编一次，正文本地拼装；模型漏写、写错编号都不丢内容。 */
class TopicNotesTest {
    private val minute = 60_000L
    private fun lines(n: Int, speaker: String? = null) = (0 until n).map {
        TranscriptLineData(id = 100L + it, segmentId = 1, startAt = it * 1000L, endAt = it * 1000L + 900, text = "第${it}句", speakerTag = "0", speakerName = speaker) }
    private fun skill(kind: TopicKind): Skill = SkillJson.parse(File(File("..").canonicalFile,
        "app/src/main/assets/skills/import_${kind.name.lowercase()}/skill.json").readText(), SkillOrigin.Builtin).skill
    private fun note(title: String, text: String) = TopicNoteSection(title, listOf(TopicNote("", text)))

    @Test fun extractKeepsRealLineIdsAndMarksAndDropsBadNumbers() {
        val got = TopicNotes.extract("""{"sections":[{"title":"预算","notes":[{"head":"金额","text":"定为三万（L12）","lines":[1,"[2]",99]},{"head":"空","text":""}]}],
            "decisions":[{"text":"暂无明确决定","lines":[1]}],"actions":[{"text":"发合同","who":"我","due":"明天","lines":[3]}]}""", lines(3, "我"), setOf(101L))
        val only = got.sections.single().notes.single()
        assertEquals("★ 金额：定为三万", only.line); assertEquals(listOf(100L, 101L), only.lineIds)
        assertTrue(got.decisions.isEmpty())
        assertTrue(got.actions.single().mine); assertEquals("第2句", got.actions.single().quote)
        assertThrows(IllegalArgumentException::class.java) { TopicNotes.extract("""{"notes":[]}""", lines(3)) }
    }

    @Test fun outlineNeverLosesSectionsAndIgnoresMadeUpNumbers() {
        val parts = TopicExtract((1..10).map { note("小节$it", "内容$it") })
        val raw = """{"chapters":{"1":"甲","2":"乙","3":""},"assign":[${(1..9).filter { it != 5 }.joinToString(",") { """{"s":"S$it","c":"${if (it < 5) "甲" else "乙"}"}""" }},{"s":77,"c":"甲"}],
            "highlights":{"1":{"text":"重点","n":[3,"1-1",500]}},"todos":[{"a":4,"k":"安排"}],"title":"t","summary":"s"}"""
        assertThrows(IllegalArgumentException::class.java) { TopicNotes.outline(raw, parts, true) }
        val outline = TopicNotes.outline(raw, parts, false)
        val chapters = TopicNotes.chapters(parts, outline)
        assertEquals((1..10).map { "内容$it" }.toSet(), chapters.flatMap { it.notes }.map { it.text }.toSet())
        assertEquals(listOf("甲", "乙"), chapters.map { it.title })
        assertEquals(5, chapters[0].notes.size) // 漏排的第 5 节跟着时间上在前的最近一节
        assertEquals(listOf(3), outline.highlights.single().notes); assertTrue(outline.todos.isEmpty())
    }

    @Test fun skeletonIsValidJsonWithFixedSlots() {
        val json = kotlinx.serialization.json.Json.parseToJsonElement(TopicNotes.skeleton(3, 4)) as kotlinx.serialization.json.JsonObject
        assertEquals(3, (json["chapters"] as Map<*, *>).size); assertEquals(4, (json["highlights"] as Map<*, *>).size)
        assertTrue(TopicNotes.skeleton(3, 4).contains("\"1\": {\"text\": \"\", \"n\": []}, \"2\""))
    }

    private fun run(kind: TopicKind, speech: List<TranscriptLineData>, reply: (String, String) -> String,
        marks: List<TopicMarkRow> = emptyList()) = runBlocking {
        val g = TopicGroup(TopicRow(id = 3, kind = kind.name, name = null, status = "Ended", createdAt = 0),
            listOf(TopicSpanRow(topicId = 3, startAt = 0, endAt = 10 * minute)), marks)
        val generator = TopicBlockGenerator({ error("不读平常整理的提示词") }, { skill(it) }, { s, u -> reply(s, u) }, { emptyList() }, { 0 }, { TimeZone.UTC }, "涛声")
        TopicBlockProcessor(3, MemoryTopicCheckpoints(), generator, { it }, { e -> when (e) {
            is IllegalArgumentException -> TopicFailure(TopicFailureKind.Format, "格式")
            is IllegalStateException -> TopicFailure(TopicFailureKind.Capacity, "拒收")
            else -> TopicFailure(TopicFailureKind.Permanent, "其他") } }, {}, { 11 * minute }, { "${it / minute}" })
            .run(g, speech, emptyList(), { false }, true, { "" })
    }
    private fun values(run: TopicBlockRun) = SkillJson.values(Obj(run.summary!!.card!!.valuesJson))

    private val actions = """{"sections":[{"title":"方案","notes":[{"head":"预算","text":"三万","lines":[2]}]}],"decisions":[{"text":"用甲方案","lines":[1]}],
        "actions":[{"text":"发合同","who":"我","due":"明天","lines":[1]},{"text":"订会场","who":"小王","due":"","lines":[2]},{"text":"交总结","who":"全体","due":"","lines":[3]},
        {"text":"可以多复盘","who":"","due":"","lines":[4]},{"text":"开投影","who":"我","due":"","lines":[5]}]}"""

    @Test fun onlyRealCommitmentsBecomeTodosAndAdviceStaysInNotes() {
        val run = run(TopicKind.Meeting, lines(6, "我"), { s, u -> if (NotesReplies.isOutline(s)) {
            assertTrue(u.contains("日历"))
            NotesReplies.outline(u, todos = """{"a":1,"k":"承诺","due":"1970-01-02"},{"a":2,"k":"安排"},{"a":3,"k":"安排"},{"a":5,"k":"当场"}""")
        } else actions })
        val v = values(run)
        assertEquals(listOf("发合同（我 · 1970-01-02）", "订会场（小王）", "交总结（全体）"), v.getValue("actions").items)
        assertEquals(listOf("预算：三万", "可以多复盘"), v.getValue("chapters").items)
        assertEquals(listOf("章节", "提到的建议"), v.getValue("chapters").sections)
        assertEquals(listOf(listOf(101L), listOf(103L)), v.getValue("chapters").refs)
        val items = run.items
        assertEquals(listOf("用甲方案", "发合同", "交总结"), items.map { it.content }) // 明确归别人的不进我的待办
        assertFalse(items[1].attributionUncertain); assertEquals(86_400_000L, items[1].dueAt)
        assertTrue(items[2].attributionUncertain); assertNull(items[2].who)
        assertEquals("整场标题", run.event(TopicGroup(TopicRow(id = 3, kind = "Meeting", name = null, status = "Ended", createdAt = 0),
            listOf(TopicSpanRow(topicId = 3, startAt = 0, endAt = 10 * minute)), emptyList())) { 0 }.title)
    }

    @Test fun badOutlineStillGivesFullNotes() {
        var outlines = 0
        val run = run(TopicKind.Meeting, lines(6, "我"), { s, _ -> if (NotesReplies.isOutline(s)) { outlines++; "{\"chapters\":{}}" } else actions })
        assertEquals(2, outlines)
        assertEquals(listOf("预算：三万"), values(run).getValue("chapters").items)
        assertEquals("方案", run.summary!!.card!!.title)
        assertTrue(run.items.filter { it.category == "待办" && it.content == "交总结" }.single().attributionUncertain)
    }

    @Test fun refusedSentencesAreSkippedAndNotedButFullRefusalFails() {
        val run = run(TopicKind.Training, lines(40), { s, u -> when {
            NotesReplies.isOutline(s) -> NotesReplies.outline(u)
            u.contains("第3句") -> throw IllegalStateException("拒收")
            else -> NotesReplies.extract()
        } })
        assertTrue(run.summary!!.text.contains("00:00–00:00 有几句没整理")); assertEquals(40, run.acceptedIds.size)
        assertThrows(TopicException::class.java) { run(TopicKind.Training, lines(40), { _, _ -> throw IllegalStateException("拒收") }) }
    }

    @Test fun trainingHidesSpeakersAndMarkedLinesArePointedOut() {
        val seen = mutableListOf<String>()
        val run = run(TopicKind.Training, lines(3), { s, u -> seen += u; if (NotesReplies.isOutline(s)) NotesReplies.outline(u) else NotesReplies.extract() },
            listOf(TopicMarkRow(id = 1, topicId = 3, at = 1000)))
        assertFalse(seen.first().contains("说话人")); assertTrue(seen.first().contains("用户标的重点：[1]、[2]、[3]"))
        assertEquals(setOf("★ 最重要的事"), values(run).getValue("highlights").items.toSet())
    }
}
