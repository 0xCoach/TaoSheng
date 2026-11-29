package app.resound.digest.core

import app.resound.net.NetLlmException
import kotlinx.datetime.TimeZone
import org.junit.Assert.*
import org.junit.Test

class DigestCostTest {
    private val lines = listOf(TranscriptLineData(91, 7, 10, 20, "明天签合同", null))
    private fun parse(text: String) = DigestPrompt.parse(text, lines, TimeZone.UTC)

    @Test fun punctuationRepairPreservesAllFields() {
        val verbose = """{"events":[{"from":1,"to":1,"important":false,"place":null}],"items":[{"category":"待办","content":"明天签合同","line":1}],"done_hints":[{"item_id":7,"line_id":1}]}"""
        val damaged = "\uFEFF```JSON\n" + """{"events":[{"from":1,"to":1,},],"items":[{"category":"待办","content":"明天签合同","line":1},],"done_hints":[{"item_id":7,"line_id":1}]""" + "\n```"
        assertEquals(parse(verbose), parse(damaged))
        assertEquals(listOf(7L to 91L), DigestPrompt.doneHints(damaged, lines, setOf(7)))
    }

    @Test fun unfinishedContentAndMissingEventsStillFail() {
        for (raw in listOf("[]", """{"events":[""", """{"events":[{"title":"没写完""", """{"items":[]}"""))
            assertThrows(NetLlmException::class.java) { parse(raw) }

    }
}
