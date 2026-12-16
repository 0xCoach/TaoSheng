package app.resound.topic

import app.resound.skills.core.SkillJson
import app.resound.topic.core.*
import org.junit.Assert.*
import org.junit.Test

/** 几种真实出现过的回答偏差都在本地修好。 */
class TopicCardFormatTest {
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
    @Test fun sectionsSurviveStorageAndOnlyShowWhenTheyLineUp() {
        val v = app.resound.skills.FieldValue(items = listOf("a", "b", "c"), sections = listOf("14:00–14:30", "14:00–14:30", "14:30–15:00"))
        val back = SkillJson.values(SkillJson.values(mapOf("points" to v)))["points"]!!
        assertEquals(v.sections, back.sections)
        assertEquals(listOf("14:00–14:30" to listOf(0, 1), "14:30–15:00" to listOf(2)), back.sectioned())
        assertNull(back.copy(items = listOf("a")).sectioned()) // 编辑后对不上就平铺
        assertNull(back.copy(sections = listOf("x", "x", "x")).sectioned()) // 只有一段不分
        assertFalse(SkillJson.values(mapOf("p" to app.resound.skills.FieldValue(items = listOf("a")))).getJSONObject("p").has("sections"))
    }

}
