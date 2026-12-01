package app.resound.ui.official

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 0.7.2：购买页每行小字优先用服务端整句，按“·”拆段换行 */
class StoreRowTextTest {
    @Test fun splitsServerRowAtDots() {
        assertEquals(listOf("整理约 2,700 分钟", "或转写约 1,800 分钟"), rowParts("整理约 2,700 分钟 · 或转写约 1,800 分钟"))
        assertEquals(listOf("约 600 分钟"), rowParts("约 600 分钟"))
    }
    @Test fun missingOrBlankFallsBack() {
        assertNull(rowParts(null)); assertNull(rowParts("  ·  "))
    }
}
