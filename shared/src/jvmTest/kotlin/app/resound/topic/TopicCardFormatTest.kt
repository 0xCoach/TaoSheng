package app.resound.topic

import app.resound.digest.core.TranscriptLineData
import app.resound.skills.FieldType
import app.resound.skills.SkillField
import app.resound.skills.SkillOrigin
import app.resound.skills.core.SkillJson
import app.resound.topic.core.*
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** 专题卡片格式与模型无关：几种真实出现过的偏差都在本地修好，汇总失败也不让整场失败。 */
class TopicCardFormatTest {
    private val meeting = listOf(
        SkillField("topic", "议题", FieldType.Text, "", true), SkillField("conclusion", "结论先行", FieldType.Paragraph, "", true),
        SkillField("points", "分点要点", FieldType.Bullets, ""), SkillField("actions", "行动项", FieldType.Checklist, ""),
        SkillField("quotes", "关键原话", FieldType.Quotes, ""))
    private fun card(text: String) = Json.parseToJsonElement(TopicCardFormat.normalize(text, meeting, "会议"))
        .jsonObject["cards"]!!.jsonArray.single().jsonObject

    @Test fun missingClosingBraceIsRepairedLocally() {
        val c = card("""{"cards":[{"title":"复盘","summary":"s","values":{"topic":"带教","conclusion":"要建机制","points":["a"],"actions":{"items":[],"checked":[]},"quotes":["L5"]},"evidence":["L5"]}]""")
        assertEquals("带教", c["values"]!!.jsonObject["topic"]!!.jsonPrimitive.content)
        assertEquals(listOf("L5"), c["evidence"]!!.jsonArray.map { it.jsonPrimitive.content })
    }
    @Test fun typeNameKeysAndSeveralCardsBecomeOneCard() {
        val c = card("""{"cards":[{"title":"向量检索","summary":"一","values":{"Text":"索引流程","Bullets":["抽取","索引"]}},
            {"title":"向量概念","summary":"二","values":{"Paragraph":"嵌入是核心","Bullets":["存储"]}}]}""")
        val v = c["values"]!!.jsonObject
        assertEquals("向量检索", c["title"]!!.jsonPrimitive.content)
        assertEquals("索引流程", v["topic"]!!.jsonPrimitive.content)
        assertEquals("嵌入是核心", v["conclusion"]!!.jsonPrimitive.content)
        assertEquals(listOf("抽取", "索引", "存储"), v["points"]!!.jsonArray.map { it.jsonPrimitive.content })
    }
    @Test fun storageShapedValuesAndMissingRequiredFieldsAreAccepted() {
        val c = card("""{"cards":[{"title":"选型","summary":"讲了选型","values":{"topic":{"text":"数据库选型","items":[],"quotes":[]},
            "points":{"text":null,"items":["百万级用轻量库"]},"quotes":[{"lineId":12,"text":"原话"}]}}]}""")
        val v = c["values"]!!.jsonObject
        assertEquals("数据库选型", v["topic"]!!.jsonPrimitive.content)
        assertEquals("讲了选型", v["conclusion"]!!.jsonPrimitive.content)
        assertEquals(listOf("L12"), v["quotes"]!!.jsonArray.map { it.jsonPrimitive.content })
    }
    @Test fun emptyOrNonJsonAnswerIsStillAFormatError() {
        for (bad in listOf("""{"cards":[]}""", "好的，以下是纪要", "{\"cards\":[{\"values\":{}}]}"))
            try { TopicCardFormat.normalize(bad, meeting, "会议"); fail(bad) } catch (_: IllegalArgumentException) { }
    }
    @Test fun repairOnlyClosesWhatIsOpen() {
        assertEquals("""{"a":["b"]}""", TopicJsonRepair.repair("""{"a":["b"]"""))
        // 没写完的回答不补，避免把半截内容当成完整结果。
        assertTrue(TopicJsonRepair.cutOff("{\"events\":[{\"people\":[\"甲\"],\"emoti"))
        assertFalse(TopicJsonRepair.cutOff("好的")); assertFalse(TopicJsonRepair.cutOff("{\"a\":1}"))
        for (cut in listOf("""{"a":["b""", """{"events":[""", """{"a":1,""")) assertEquals(cut, TopicJsonRepair.repair(cut))
        assertEquals("""{"a":1}""", TopicJsonRepair.repair("""好的：{"a":1} 以上"""))
        assertEquals("{\"a\":1}", TopicJsonRepair.repair("{\"a\":1]"))
        // 写错类型的收尾括号（真实出现过：证据数组后把卡片的 } 写成 ]）。
        assertEquals("""{"cards":[{"v":["x"],"evidence":["L1"]}]}""", TopicJsonRepair.repair("""{"cards":[{"v":["x"],"evidence":["L1"]]}"""))
        assertEquals("好的", TopicJsonRepair.repair("好的"))
    }
    @Test fun inlineLineNumbersAndUnmarkedStarsAreRemoved() {
        assertEquals("检索结果可裁剪", TopicCardFormat.cleanText("★ 检索结果可裁剪（L92502-L92503）", false))
        assertEquals("要点 甲", TopicCardFormat.cleanText("★ 重点：要点 [L12、L15] 甲", false).replace("  ", " "))
        assertEquals("★ 重点：要点", TopicCardFormat.cleanText("★ 重点：要点（L3）", true))
        assertEquals("L2 缓存很快", TopicCardFormat.cleanText("L2 缓存很快", false))
        assertEquals("书面整理自己的思路", TopicCardFormat.cleanText("某人：书面整理自己的思路（依据L58026、L58027）", false))
        assertEquals("梳理意见形成书面材料", TopicCardFormat.cleanText("某人（发言者）梳理意见形成书面材料", false))
        assertTrue(TopicCardFormat.placeholder("未提及明确决议，主要处于问题陈述和建议阶段。"))
        assertTrue(TopicCardFormat.placeholder("暂无行动项"))
        assertFalse(TopicCardFormat.placeholder("尚未确定具体标准与预算，秋招补充云网工程师"))
        assertFalse(TopicCardFormat.placeholder("今年先上线一版初级人才评价模型"))
    }
    @Test fun mergedListsDropRepeatsAndContainedItems() {
        assertEquals(listOf("建立带教机制，师傅手把手带", "人员持续下降"),
            TopicCardFormat.compact(listOf("建立带教机制", "建立带教机制，师傅手把手带", "人员持续下降", "人员持续下降。")))
    }
    @Test fun writtenConclusionIsKeptInsteadOfJoiningEveryBlock() {
        val fields = listOf(SkillField("conclusion", "结论", FieldType.Paragraph, ""))
        val leaves = listOf(mapOf("conclusion" to app.resound.skills.FieldValue(text = "一")), mapOf("conclusion" to app.resound.skills.FieldValue(text = "二")))
        val whole = mapOf("conclusion" to app.resound.skills.FieldValue(text = "整场"))
        assertEquals("整场", TopicFactMerge.values(fields, whole, leaves, keepWritten = true)["conclusion"]?.text)
        assertEquals("一\n\n二", TopicFactMerge.values(fields, emptyMap(), leaves, keepWritten = true)["conclusion"]?.text)
    }
    @Test fun wholeTopicSummaryMustBeOneCard() {
        val two = """{"cards":[{"title":"一","summary":"a","values":{"topic":"x"}},{"title":"二","summary":"b","values":{"topic":"y"}}]}"""
        TopicCardFormat.normalize(two, meeting, "会议")
        try { TopicCardFormat.normalize(two, meeting, "会议", single = true); fail() } catch (_: IllegalArgumentException) { }
    }
    @Test fun sectionsSurviveStorageAndOnlyShowWhenTheyLineUp() {
        val v = app.resound.skills.FieldValue(items = listOf("a", "b", "c"), sections = listOf("14:00–14:30", "14:00–14:30", "14:30–15:00"))
        val back = SkillJson.values(SkillJson.values(mapOf("points" to v)))["points"]!!
        assertEquals(v.sections, back.sections)
        assertEquals(listOf("14:00–14:30" to listOf(0, 1), "14:30–15:00" to listOf(2)), back.sectioned())
        assertNull(back.copy(items = listOf("a")).sectioned()) // 编辑后对不上就平铺
        assertNull(back.copy(sections = listOf("x", "x", "x")).sectioned()) // 只有一段不分
        assertFalse(SkillJson.values(mapOf("p" to app.resound.skills.FieldValue(items = listOf("a")))).getJSONObject("p").has("sections"))
    }
    @Test fun skeletonNamesEveryFieldKey() {
        val keys = Json.parseToJsonElement(TopicCardFormat.skeleton(meeting)).jsonObject["cards"]!!.jsonArray[0]
            .jsonObject["values"]!!.jsonObject.keys
        assertEquals(meeting.map { it.key }.toSet(), keys)
    }

    /** 70 分钟的会议：各块的要点按半小时分成三段，标签是实际起止时刻；重复条目只留一条。 */
    @Test fun longTopicListsAreSectionedByTime() = runBlocking {
        val root = File("..").canonicalFile
        val skill = SkillJson.parse(File(root, "app/src/main/assets/skills/import_meeting/skill.json").readText(), SkillOrigin.Builtin).skill
        val minute = 60_000L
        val g = app.resound.topic.core.TopicGroup(app.resound.topic.core.TopicRow(id = 4, kind = "Meeting", name = null, status = "Ended", createdAt = 0, revision = 1),
            listOf(app.resound.topic.core.TopicSpanRow(topicId = 4, startAt = 0, endAt = 70 * minute)), emptyList())
        val lines = (0 until 70).map { TranscriptLineData(id = it + 1L, segmentId = 1, startAt = it * minute, endAt = it * minute + 1000,
            text = "第${it}句" + "说".repeat(60), speakerTag = "0") }
        val generator = TopicBlockGenerator({ "提取 events items" }, { skill to "整理会议" }, { system, user ->
            val first = Regex("""\[L(\d+)]""").find(user)?.groupValues?.get(1)
            when {
                system.contains("提取 events") -> """{"events":[{"from":1,"to":2,"title":"讨论","summary":"s","points":["p"]}],"items":[]}"""
                // 时间段整理：要点合成一条，并给一句概括。
                system.contains("一个时间段") -> """{"summary":"段概括","values":{"points":["本段合并要点"]}}"""
                first == null -> """{"cards":[{"title":"整场","summary":"整场摘要","values":{"topic":"方案","conclusion":"定了"}}]}"""
                else -> """{"cards":[{"title":"t","summary":"s","values":{"topic":"方案","conclusion":"c","points":["第${first}句起的要点","共同要点"]}}]}"""
            }
        }, { emptyList() }, { 0L }, { TimeZone.UTC }, "涛声")
        val processor = TopicBlockProcessor(4, MemoryTopicCheckpoints(), generator, { it }, { e ->
            if (e is IllegalArgumentException) TopicFailure(TopicFailureKind.Format, "格式") else TopicFailure(TopicFailureKind.Temporary, "暂时") },
            {}, { 80 * minute }, { (it / minute).toString() })
        val run = processor.run(g, lines, listOf(TopicBlockSegment(1, 0, 70 * minute, "Done")), { false }, true, { "" })
        val points = SkillJson.values(app.resound.net.Obj(run.summary!!.card!!.valuesJson))["points"]!!
        assertEquals("定了", SkillJson.values(app.resound.net.Obj(run.summary!!.card!!.valuesJson))["conclusion"]?.text)
        val sections = requireNotNull(points.sectioned()).map { it.first }
        assertEquals(3, sections.size)
        assertTrue(sections.first().startsWith("00:00–")); assertTrue(sections.last().startsWith("01:"))
        assertTrue(sections.all { it.endsWith("｜段概括") })
        assertEquals(List(3) { "本段合并要点" }, points.items)
    }

    @Test fun sectionAnswerIsCheckedAgainstTheInput() {
        val (gist, values) = TopicCardFormat.section("""{"summary":"讲了梯队","values":{"points":["a","某人：b（依据L12）"],"actions":["未提及明确行动"]}}""", listOf("points", "actions"))
        assertEquals("讲了梯队", gist)
        assertEquals(listOf("a", "b"), values["points"]); assertEquals(emptyList<String>(), values["actions"])
        try { TopicCardFormat.section("""{"values":{"points":["a"]}}""", listOf("points")); fail() } catch (_: IllegalArgumentException) { }
    }

    /** 走完整的专题流程：分块卡用的是有偏差的回答，汇总一直不合格，最后仍由本地合成出纪要。 */
    @Test fun summaryFailureFallsBackToLocalCardAndModelNeverSeesStorageFormat() = runBlocking {
        val root = File("..").canonicalFile
        val skill = SkillJson.parse(File(root, "app/src/main/assets/skills/import_meeting/skill.json").readText(), SkillOrigin.Builtin).skill
        val minute = 60_000L
        val g = app.resound.topic.core.TopicGroup(app.resound.topic.core.TopicRow(id = 3, kind = "Meeting", name = null, status = "Ended", createdAt = 0, revision = 1),
            listOf(app.resound.topic.core.TopicSpanRow(topicId = 3, startAt = 0, endAt = 20 * minute)), emptyList())
        val lines = (0 until 20).map { TranscriptLineData(id = it + 1L, segmentId = 1, startAt = it * minute, endAt = it * minute + 1000,
            text = "第${it}句", speakerTag = "0") }
        val users = mutableListOf<String>(); val systems = mutableListOf<String>()
        val generator = TopicBlockGenerator({ "提取 events items" }, { skill to "整理会议" }, { system, user ->
            users += user; systems += system
            when {
                system.contains("提取 events") -> """{"events":[{"from":1,"to":2,"title":"讨论","summary":"定了方案","points":["方案"]}],"items":[]}"""
                user.startsWith("专题：") || user.contains("上一份回答") -> "抱歉，无法完成"
                else -> """{"cards":[{"title":"方案讨论","summary":"定了方案","values":{"Text":"方案","Paragraph":"采用甲方案","Bullets":["比较两案"]},"evidence":["L1"]}]"""
            }
        }, { emptyList() }, { 30 * minute }, { TimeZone.UTC }, "涛声")
        val processor = TopicBlockProcessor(3, MemoryTopicCheckpoints(), generator, { it }, { e ->
            if (e is IllegalArgumentException) TopicFailure(TopicFailureKind.Format, "格式") else TopicFailure(TopicFailureKind.Temporary, "暂时")
        }, {}, { 30 * minute }, { (it / minute).toString() })
        val run = processor.run(g, lines, listOf(TopicBlockSegment(1, 0, 20 * minute, "Done")), { false }, true, { "" })
        val card = requireNotNull(run.summary?.card)
        val values = SkillJson.values(app.resound.net.Obj(card.valuesJson))
        assertEquals("方案", values["topic"]?.text)
        assertEquals("采用甲方案", values["conclusion"]?.text)
        assertEquals(listOf("比较两案"), values["points"]?.items)
        val summaryInput = users.first { it.startsWith("专题：") }
        assertFalse(systems.first { it.contains("各块的列表已另行逐条保留") }.contains("\"points\""))
        assertFalse(summaryInput.contains("\"items\":[]")); assertFalse(summaryInput.contains("\"rating\""))
        assertFalse(summaryInput.contains("比较两案")) // 列表只在本地合并，不交给汇总
    }
}
