package app.resound.backup

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [29], manifest = org.robolectric.annotation.Config.NONE, application = android.app.Application::class)
class BackupErrorTextTest {
    private fun text(e: Exception) = backupError(e).human

    @Test fun messagesAreChineseAndNeverExposeClassNames() {
        val cases = listOf(
            IOException("timeout") to "网络不通",
            IOException("write failed: ENOSPC (No space left on device)") to "存储空间不够",
            android.database.sqlite.SQLiteFullException("full") to "存储空间不够",
            android.database.sqlite.SQLiteException("x") to "读取本机资料",
            IllegalStateException(java.security.GeneralSecurityException("x")) to "备份口令",
            org.json.JSONException("x") to "读不懂",
            IllegalStateException("x") to "问题记录",
        )
        for ((error, expected) in cases) {
            val shown = text(error)
            assertTrue("$shown 应含 $expected", expected in shown)
            assertFalse(shown, Regex("[A-Za-z]{4,}").containsMatchIn(shown.substringBefore("（错误码")))
            if (error !is IOException || expected != "网络不通")
                assertTrue(shown, Regex("（错误码 B[1-9]-[0-9A-F]{4}）$").containsMatchIn(shown))
        }
    }

    @Test fun sameSiteGivesSameCode() {
        fun fail() = IllegalStateException("x")
        val codes = (1..2).map { Regex("B9-[0-9A-F]{4}").find(text(fail()))!!.value }
        assertEquals(codes[0], codes[1])
    }

    @Test fun backupFailurePassesThrough() {
        val failure = BackupFailure("口令不对")
        assertSame(failure, backupError(failure))
    }
}
