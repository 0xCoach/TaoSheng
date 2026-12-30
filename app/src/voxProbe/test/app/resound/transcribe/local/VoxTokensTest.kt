package app.resound.transcribe.local

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class VoxTokensTest {
    private fun packet(text: String, vararg items: Pair<Float,String>): ByteArray {
        val buf = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        fun put(value: String) {
            val bytes = value.encodeToByteArray()
            buf.putInt(bytes.size).put(bytes)
        }
        buf.putInt(0x31584f56).putInt(2).putInt(items.size)
        put(text)
        items.forEach { (at, value) -> buf.putFloat(at); put(value) }
        return buf.array().copyOf(buf.position())
    }

    @Test fun restoresBytesAndClampsOnlyPadding() {
        val value = VoxTokens.unpack(packet("你好吗？", 0f to "你好",
            .4f to "<0xE5>", .44f to "<0x90>", .48f to "<0x97>", 1.2f to "？"),16000)
        assertEquals(2, value.acceleratorRuns)
        assertArrayEquals(arrayOf("你好","吗","？"),value.tokens)
        assertArrayEquals(floatArrayOf(0f,.4f,15999/16000f),value.times,.00001f)
    }

    @Test fun noSpeechIsAnEmptyResult() {
        val value = VoxTokens.unpack(packet(""),16000)
        assertTrue(value.text.isEmpty() && value.tokens.isEmpty() && value.times.isEmpty())
    }

    @Test fun rejectsBrokenBytesAndMismatchedTranscript() {
        assertThrows(IllegalStateException::class.java) {
            VoxTokens.unpack(packet("",0f to "<0xE5>"),16000)
        }
        assertThrows(IllegalStateException::class.java) {
            VoxTokens.unpack(packet("话",.3f to "花"),16000)
        }
    }

    @Test fun rejectsReversedTimeAndTruncation() {
        assertThrows(IllegalArgumentException::class.java) {
            VoxTokens.unpack(packet("两句",.2f to "两",.1f to "句"),16000)
        }
        val data = packet("字",0f to "字")
        assertThrows(IllegalArgumentException::class.java) {
            VoxTokens.unpack(data.copyOf(data.size - 1),16000)
        }
    }

    @Test fun automaticCpuRequiresExplicitMandarinAndUnsupportedHardware() {
        assertEquals(VoxFactory.FAST_CPU, VoxFactory.automatic(LocalAsrLanguage.Chinese,false,false))
        for (language in LocalAsrLanguage.entries - LocalAsrLanguage.Chinese)
            assertNull(VoxFactory.automatic(language,false,false))
        assertNull(VoxFactory.automatic(LocalAsrLanguage.Chinese,true,false))
        assertNull(VoxFactory.automatic(LocalAsrLanguage.Chinese,false,true))
    }

    @Test fun onlyOptedInMandarinRequestsCanSelectCandidate() {
        org.junit.Assume.assumeFalse(app.resound.BuildConfig.VOX_CPU)
        assertNull(VoxFactory.select(LocalAsrLanguage.Chinese,null))
        assertNull(VoxFactory.select(LocalAsrLanguage.Auto,"other"))
        assertNull(VoxFactory.select(LocalAsrLanguage.Cantonese,VoxFactory.HTP))
        assertEquals(VoxFactory.CPU,VoxFactory.select(LocalAsrLanguage.Auto,VoxFactory.CPU))
        assertEquals(VoxFactory.HTP,VoxFactory.select(LocalAsrLanguage.Chinese,VoxFactory.HTP))
    }
}
