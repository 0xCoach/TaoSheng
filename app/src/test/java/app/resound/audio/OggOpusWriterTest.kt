package app.resound.audio

import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class OggOpusWriterTest {
    private class Page(val flags: Int, val granule: Long, val sequence: Int, val packets: List<ByteArray>)

    /** 按 RFC 3533 读回页，并逐页核对 CRC。 */
    private fun pages(bytes: ByteArray): List<Page> {
        val result = mutableListOf<Page>()
        var at = 0
        val carry = ByteArrayOutputStream()
        while (at < bytes.size) {
            assertEquals("OggS", String(bytes, at, 4, Charsets.US_ASCII))
            val b = ByteBuffer.wrap(bytes, at, 27).order(ByteOrder.LITTLE_ENDIAN)
            val flags = bytes[at + 5].toInt()
            val granule = b.getLong(at + 6); val sequence = b.getInt(at + 18); val crc = b.getInt(at + 22)
            val count = bytes[at + 26].toInt() and 0xFF
            val lacing = (0 until count).map { bytes[at + 27 + it].toInt() and 0xFF }
            val size = 27 + count + lacing.sum()
            val copy = bytes.copyOfRange(at, at + size).also { for (i in 22..25) it[i] = 0 }
            assertEquals("第 $sequence 页 CRC", crc, OggOpusWriter.crc(0, copy))
            var body = at + 27 + count
            val packets = mutableListOf<ByteArray>()
            for (l in lacing) {
                carry.write(bytes, body, l); body += l
                if (l < 255) { packets += carry.toByteArray(); carry.reset() }
            }
            result += Page(flags, granule, sequence, packets)
            at += size
        }
        assertEquals("不跨页", 0, carry.size())
        return result
    }

    private val head = "OpusHead".toByteArray() + byteArrayOf(1, 1, 0x38, 0x01, 0x80.toByte(), 0x3E, 0, 0, 0, 0, 0)

    @Test fun headersAndPagesFollowRfc7845() {
        val out = ByteArrayOutputStream()
        val packet = byteArrayOf((9 shl 3).toByte()) + ByteArray(40) { it.toByte() } // SILK WB 20 ms
        OggOpusWriter(out, head).use { w ->
            repeat(120) { w.write(packet) }
            w.finish(inputSamples48k = 119L * 960 + 100)
        }
        val pages = pages(out.toByteArray())
        assertEquals(0x02, pages[0].flags); assertArrayEquals(head, pages[0].packets.single())
        assertEquals("OpusTags", String(pages[1].packets.single(), 0, 8))
        assertEquals(listOf(0, 0), pages.take(2).map { it.granule.toInt() })
        assertEquals(pages.indices.toList(), pages.map { it.sequence })
        assertEquals(0x04, pages.last().flags)
        assertEquals(120, pages.drop(2).sumOf { it.packets.size })
        val granules = pages.drop(2).map { it.granule }
        assertEquals(granules.sorted(), granules)
        assertEquals(312L + 119 * 960 + 100, granules.last())
        assertEquals(312, OggOpusWriter(ByteArrayOutputStream(), head).preSkip)
    }

    @Test fun largePacketsStartNewPageInsteadOfSpanning() {
        val out = ByteArrayOutputStream()
        OggOpusWriter(out, head).use { w ->
            repeat(40) { w.write(byteArrayOf((31 shl 3).toByte()) + ByteArray(2000)) } // CELT FB 20 ms，每包 8 个分段
            w.finish(null)
        }
        val audio = pages(out.toByteArray()).drop(2)
        assertTrue(audio.size >= 2)
        assertEquals(40, audio.sumOf { it.packets.size })
        assertTrue(audio.all { p -> p.packets.all { it.size == 2001 } })
    }

    @Test fun packetDurationFromToc() {
        assertEquals(960, OggOpusWriter.packetSamples(byteArrayOf((9 shl 3).toByte())))
        assertEquals(2880, OggOpusWriter.packetSamples(byteArrayOf((11 shl 3).toByte())))
        assertEquals(480, OggOpusWriter.packetSamples(byteArrayOf((12 shl 3).toByte())))
        assertEquals(120, OggOpusWriter.packetSamples(byteArrayOf((16 shl 3).toByte())))
        assertEquals(1920, OggOpusWriter.packetSamples(byteArrayOf(((9 shl 3) or 1).toByte())))
        assertEquals(2880, OggOpusWriter.packetSamples(byteArrayOf(((3 shl 3) or 0).toByte())))
        assertEquals(5 * 960, OggOpusWriter.packetSamples(byteArrayOf(((9 shl 3) or 3).toByte(), 5)))
    }

    @Test fun opusHeadFoundInsideAndroidWrapper() {
        val wrapped = "AOPUSHDR".toByteArray() + ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(19).array() + head +
            "AOPUSDLY".toByteArray() + ByteArray(16)
        assertArrayEquals(head, OggOpusWriter.opusHead(wrapped))
        assertArrayEquals(head, OggOpusWriter.opusHead(head))
        assertNull(OggOpusWriter.opusHead(ByteArray(30)))
    }

    /** 本机有 ffmpeg 时：拿 ffmpeg 编出的真实 Opus 包重新封装，解码结果须与原文件逐样本一致。 */
    @Test fun ffmpegDecodesRewrappedStreamIdentically() {
        val ffmpeg = listOf("/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg", "/usr/bin/ffmpeg").map(::File).firstOrNull { it.canExecute() }
        Assume.assumeTrue(ffmpeg != null)
        val dir = kotlin.io.path.createTempDirectory("ogg").toFile()
        try {
            fun run(vararg args: String) = assertEquals(0, ProcessBuilder(ffmpeg!!.path, "-v", "error", "-y", *args)
                .redirectErrorStream(true).start().also { it.inputStream.readBytes() }.waitFor())
            val source = File(dir, "a.ogg"); val mine = File(dir, "b.ogg")
            run("-f", "lavfi", "-i", "sine=frequency=330:duration=7.3:sample_rate=16000", "-ac", "1", "-c:a", "libopus", "-b:a", "24k", source.path)
            val original = pages(source.readBytes())
            OggOpusWriter(mine, original[0].packets.single()).use { w ->
                original.drop(2).flatMap { it.packets }.forEach(w::write)
                w.finish((7.3 * 48_000).toLong())
            }
            pages(mine.readBytes())
            val a = File(dir, "a.raw"); val b = File(dir, "b.raw")
            run("-i", source.path, "-f", "s16le", "-ar", "48000", a.path)
            run("-i", mine.path, "-f", "s16le", "-ar", "48000", b.path)
            assertEquals(a.length(), b.length())
            assertArrayEquals(a.readBytes(), b.readBytes())
        } finally { dir.deleteRecursively() }
    }
}
