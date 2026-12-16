package app.resound.topic

import app.resound.digest.core.TranscriptLineData
import app.resound.skills.*
import app.resound.skills.core.*
import app.resound.topic.core.TopicGroup
import app.resound.topic.core.TopicRow
import app.resound.topic.core.TopicSpanRow
import app.resound.topic.core.*
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import org.junit.Assert.*
import org.junit.Test

/** 11-20 真机：培训专题 13 块都整理完，汇总时模板里必填的“原话”引用拿不到编号而丢卡，single() 抛 NoSuchElementException，显示“本地处理未完成”。 */
class TopicSummaryQuotes1120Test {
    private val minute = 60_000L
    private val skill = Skill("training", "培训笔记", "", "bulb", SkillOrigin.Builtin, 1, true, SkillTrigger.Manual, SkillScope(),
        listOf(SkillField("summary", "概括", FieldType.Text, "", required = true), SkillField("quotes", "原话", FieldType.Quotes, "", required = true)),
        1, false, null, false)


    @Test fun droppedCardIsFormatErrorNotLocalFailure() {
        val e = runCatching { app.resound.skills.core.SkillOutput.parse("""{"cards":[{"title":"","values":{}}]}""", skill,
            kotlinx.datetime.LocalDate(2026, 11, 20), SkillInput("", emptyMap()), 0, true).rows.singleOrNull() ?: throw app.resound.skills.core.SkillFormatException() }
            .exceptionOrNull()
        assertTrue(e is IllegalArgumentException)
    }
}
