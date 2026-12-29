package app.resound.transcribe.local

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class QnnPoolTest {
    private fun reconstruct(index: Int, start: Int = 128): ByteArray {
        val meta = ByteBuffer.allocate(56 + 28 + 5 + 4).order(ByteOrder.LITTLE_ENDIAN)
        meta.position(56)
        for (v in listOf(start, 0, 32, 128, 0, 128, 128)) meta.putInt(v)
        meta.put(84, 2.toByte())
        meta.putInt(89, index)
        meta.position(56)
        val cpu = ByteBuffer.wrap(ByteArray(4096) { (it/128 + it%128 + 128).toByte() })
        val pool = ByteBuffer.wrap(ByteArray(256) { if (it >= 128) 1 else 0 })
        val out = ByteArrayOutputStream()
        QnnPool.expand(meta, 1, 5, cpu, pool, out, 4352)
        return out.toByteArray()
    }

    @Test fun appliesResidualToInterleavedWeightsAndPreservesGaps() {
        val out = reconstruct(1)
        assertEquals(4352, out.size)
        assertArrayEquals(ByteArray(128), out.copyOfRange(0,128))
        assertArrayEquals(byteArrayOf(1,2,3,4,2,3,4,5), out.copyOfRange(128,136))
        assertEquals(4, out[256].toInt())
        assertEquals(32, out[1152].toInt())
        assertArrayEquals(ByteArray(128), out.takeLast(128).toByteArray())
    }

    @Test fun rejectsBadIndexAndInvalidOffsets() {
        assertThrows(IllegalArgumentException::class.java) { reconstruct(2) }
        assertThrows(IllegalArgumentException::class.java) { reconstruct(1, 1) }
        assertThrows(IllegalArgumentException::class.java) { reconstruct(1, 384) }
    }
}
