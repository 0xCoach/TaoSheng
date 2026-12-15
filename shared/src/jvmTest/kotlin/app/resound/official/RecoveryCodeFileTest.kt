package app.resound.official

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class RecoveryCodeFileTest {
    @Test fun roundTripAndRejectAmbiguousFiles() {
        val code = "0123456789ABCDEFGHJK"
        val text = RecoveryCodeFile.text(code)
        assertTrue("不要发给任何人，包括客服" in text)
        assertEquals(code, RecoveryCodeFile.parse(text))
        assertEquals(code, RecoveryCodeFile.parse("\uFEFF" + text.lowercase().replace("-", " -\r\n") + code))
        assertNull(RecoveryCodeFile.parse(text + "9".repeat(20)))
        assertNull(RecoveryCodeFile.parse("无恢复码"))
    }

    @Test fun redactsIssuedCodesButKeepsOrdinaryNumbers() {
        val code = "0123456789ABCDEFGHJK"
        listOf(code, code.lowercase(), "01234-56789-ABCDE-FGHJK", "01234 56789 ABCDE FGHJK").forEach {
            assertEquals("码 [恢复码已隐藏] 完", RecoveryCodeFile.redact("码 $it 完"))
        }
        listOf("20261215 131106 123456", "1734238000 1734239000", "12\n345 678901 23456 7890").forEach {
            assertEquals(it, RecoveryCodeFile.redact(it))
        }
    }

    @Test fun debugStringsDoNotIncludeCodes() {
        val code = "0123456789ABCDEFGHJK"
        assertEquals("SavedRecovery(current=true, found=true)", SavedRecovery(code, code).toString())
        assertFalse(code in OfficialResponse(200, code).toString())
    }
}
