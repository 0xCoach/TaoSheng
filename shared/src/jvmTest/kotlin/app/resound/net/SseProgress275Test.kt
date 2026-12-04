package app.resound.net

import org.junit.Assert.*
import org.junit.Test

class SseProgress275Test {
    @Test fun endlessCommentsAndEmptyLinesConsumeTheWireBudget() {
        val parser = NetSseParser({ error("没有正文") }, { _, _ -> })
        val comment = ":" + "x".repeat(32_766)
        var lines = 0
        val failure = assertThrows(NetLlmException::class.java) {
            while (!parser.done) {
                check(++lines <= 2049)
                parser.line(if (lines % 2 == 0) "" else comment)
            }
        }
        assertEquals(NetLlmError.Format, failure.type)
        assertTrue(parser.done)
    }

    @Test fun longLineLimitUsesUtf8BytesIncludingSurrogatePairs() {
        for (unit in listOf("x", "界", "🌿")) {
            val exact = unit.repeat(SSE_LINE_BYTES / unit.encodeToByteArray().size)
            assertTrue(exact.fitsSseLine())
            assertFalse((exact + unit).fitsSseLine())
        }
    }
}
