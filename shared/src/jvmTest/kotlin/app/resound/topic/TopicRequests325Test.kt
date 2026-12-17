package app.resound.topic

import app.resound.digest.core.TranscriptLineData
import app.resound.skills.*
import app.resound.topic.core.*
import app.resound.topic.core.TopicGroup
import app.resound.topic.core.TopicMarkRow
import app.resound.topic.core.TopicRow
import app.resound.topic.core.TopicSpanRow
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.MessageDigest

class TopicRequests325Test {
    @Test fun fixedSpeechRequestsAndBoundaries() = runBlocking {
        val trace = StringBuilder()
        val lines = listOf(0L, 419000, 1200000, 1379999, 1380000, 1980000).mapIndexed { i, at ->
            TranscriptLineData(i + 1L, i + 10L, at, at + 500, "合成输入$i", "0", "我")
        }
        for (kind in listOf("Normal", "Training", "Meeting", "Call")) {
            val group = TopicGroup(TopicRow(1, kind, "测试场次", "Ended", 0),
                listOf(TopicSpanRow(1, 1, 0, 420000), TopicSpanRow(2, 1, 1200000, 2100000)),
                listOf(TopicMarkRow(1, 1, 419000)))
            val store = MemoryTopicCheckpoints()
            val generator = TopicBlockGenerator({ "" }, {
                Skill("sample", "测试", "", "bulb", SkillOrigin.Builtin, 1, true, SkillTrigger.Manual,
                    SkillScope(), emptyList(), 1, false, null, false)
            }, { system, user ->
                trace.appendLine(system.length).appendLine(system).appendLine(user.length).appendLine(user)
                if (NotesReplies.isOutline(system)) NotesReplies.outline(user) else NotesReplies.extract()
            }, { listOf("合成词") }, { 2100000 }, { TimeZone.UTC }, "涛声")
            val result = TopicBlockProcessor(1, store, generator, { it }, { error(it) }, {}, { 2100000 }, { "$it" })
                .run(group, lines, emptyList(), { false }, true, { "" }, unseparated = setOf(10L))
            assertEquals(lines.map { it.id }, result.acceptedIds)
            store.read(1)!!.blocks.toSortedMap().forEach { (i, b) ->
                trace.appendLine("$kind $i ${b.ranges} ${b.result!!.lineIds}")
            }
        }
        val bytes = trace.toString().toByteArray()
        java.io.File("build/topic325.bin").writeBytes(bytes)
        assertEquals("cceb994e1b55a9ea289d6ccad87d92811f59bb598c06839df3cb70c3cf3f79aa",
            MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
    }
}
