package app.resound.ui.official

import org.junit.Assert.assertEquals
import org.junit.Test

class UsagePartsTest {
    @Test fun splitsPlanLineAtOr() = assertEquals("本机转写加整理约 6,000 分钟" to "或云端转写加整理约 1,200 分钟",
        usageParts("本机转写加整理约 6,000 分钟，或云端转写加整理约 1,200 分钟"))
    @Test fun splitsPackLineAtDot() = assertEquals("本机约 600 分钟" to "云端约 120 分钟", usageParts("本机约 600 分钟 · 云端约 120 分钟"))
    @Test fun splitsEnglish() = assertEquals("About 6,000 min on-device" to "or about 1,200 min with cloud",
        usageParts("About 6,000 min on-device, or about 1,200 min with cloud"))
    @Test fun keepsUnsplittableLine() = assertEquals("约 6,000 分钟" to null, usageParts("约 6,000 分钟"))
}
