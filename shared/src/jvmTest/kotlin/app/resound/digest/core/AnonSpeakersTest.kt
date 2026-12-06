package app.resound.digest.core

import kotlinx.datetime.TimeZone
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse

class AnonSpeakersTest {
    @Test fun rewritesAnonymousLabels() {
        assertEquals("有人提到分布式测底器，认为没必要双盲。", AnonSpeakers.clean("说话人1提到分布式测底器，认为没必要双盲。"))
        assertEquals("双方讨论项目是否延期。", AnonSpeakers.clean("说话人1与说话人2讨论项目是否延期。"))
        assertEquals("双方讨论", AnonSpeakers.clean("说话人 2 和说话人 10讨论"))
        assertEquals("几人讨论", AnonSpeakers.clean("说话人1、说话人2和说话人3讨论"))
        assertEquals("我与对方确认时间，有人同意。", AnonSpeakers.clean("我与说话人1确认时间，说话人2同意。"))
        assertEquals("我问对方几点到，对方说三点。", AnonSpeakers.clean("我问说话人2几点到，说话人2说三点。"))
        assertEquals("有人建议吃猫草，此人又说猫砂到处都是。", AnonSpeakers.clean("说话人1建议吃猫草，说话人1又说猫砂到处都是。"))
        assertEquals("有人认为要延长，另一人否认。", AnonSpeakers.clean("说话人2认为要延长，说话人1否认。"))
    }

    @Test fun leavesOrdinaryTextAlone() {
        for (text in listOf("讨论说话人分段模型", "说话人识别不准", "老王提到 3 个方案", ""))
            assertEquals(text, AnonSpeakers.clean(text))
        assertEquals("""["老王说的"]""", AnonSpeakers.cleanJson("""["老王说的"]"""))
        assertEquals(null, AnonSpeakers.cleanJson(null))
        assertEquals("""["有人说的","双方同意"]""", AnonSpeakers.cleanJson("""["说话人1说的","说话人1和说话人2同意"]"""))
    }

    /** 不变式：任何整理入口解析出的事件文字里都不含匿名标签 */
    @Test fun parsedEventsNeverContainLabels() {
        val lines = listOf(
            TranscriptLineData(1, 4, 0, 10, "要不要做双盲", "0"),
            TranscriptLineData(2, 4, 10, 20, "成本太高了", "1"),
        )
        val event = """{"from":1,"to":2,"scene":"工作","title":"说话人1问双盲","summary":"说话人1和说话人2讨论双盲。","points":["说话人2认为成本太高"]}"""
        val (events, _) = DigestPrompt.parse("""{"events":[$event],"items":[]}""", lines, TimeZone.UTC)
        val merged = MergePrompt.parse("""{"merged":{"title":"说话人1问双盲","summary":"说话人1和说话人2讨论双盲。","points":["说话人2认为成本太高"]}}""", lines, TimeZone.UTC).first
        val coalesced = requireNotNull(DigestCoalesce.parseMerged("""{"merged":{"title":"双盲","summary":"说话人1与说话人2讨论。","points":["说话人1提问"]}}""", events))
        for (e in events + merged + coalesced) {
            val text = listOf(e.title, e.summary) + e.points
            assertFalse(text.toString(), text.any { Regex("""说话人\s*\d""").containsMatchIn(it) })
        }
        assertEquals("双方讨论双盲。", events.single().summary)
        assertEquals(listOf("有人认为成本太高"), merged.points)
    }
}
