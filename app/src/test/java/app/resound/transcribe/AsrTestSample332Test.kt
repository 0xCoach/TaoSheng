package app.resound.transcribe

import app.resound.diagnostics.ServiceFailure
import app.resound.net.ServiceErrorKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 卡 332（议题 #113）：测试连接发真实人声，结论带状态码。 */
class AsrTestSample332Test {
    private val wav = File("src/main/assets/$TEST_SAMPLE").readBytes()

    @Test fun sampleIsSixteenKilohertzMonoPcmWav() {
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4)); assertEquals("WAVE", String(wav, 8, 4)); assertEquals("data", String(wav, 36, 4))
        assertEquals(1, b.getShort(20).toInt()); assertEquals(1, b.getShort(22).toInt())
        assertEquals(16_000, b.getInt(24)); assertEquals(16, b.getShort(34).toInt())
        assertEquals(wav.size - 44, b.getInt(40))
        assertEquals(3_000L, TestSample.durationMillis(wav))
    }

    @Test fun sampleIsNotSilence() {
        val b = ByteBuffer.wrap(wav, 44, wav.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var loud = 0
        while (b.hasRemaining()) if (kotlin.math.abs(b.get().toInt()) > 1_000) loud++
        assertTrue("测试音频应当有人声，实际响亮采样 $loud 个", loud > 4_000)
    }

    @Test fun conclusionsCarryStatusButNoServiceText() {
        assertEquals("模型名不对或这个密钥没开通该模型（HTTP 404）", ServiceFailure(ServiceErrorKind.Model, 404).conclusion.reason)
        assertEquals("密钥无效或已过期（HTTP 401）", ServiceFailure(ServiceErrorKind.Auth, 401).conclusion.reason)
        assertEquals("服务商返回了错误（HTTP 400）", ServiceFailure(ServiceErrorKind.Other, 400).conclusion.reason)
        assertEquals("连不上服务商", ServiceFailure(ServiceErrorKind.Network).conclusion.reason)
        assertFalse(ServiceFailure(ServiceErrorKind.Model, 404).conclusion.text.contains("HTTP 404）（"))
    }
}
