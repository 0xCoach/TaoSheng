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

    @Test fun debugStringsDoNotIncludeCodes() {
        val code = "0123456789ABCDEFGHJK"
        assertEquals("SavedRecovery(current=true, found=true)", SavedRecovery(code, code).toString())
        assertFalse(code in OfficialResponse(200, code).toString())
    }
}
