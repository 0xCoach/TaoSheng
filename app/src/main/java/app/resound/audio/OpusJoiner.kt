package app.resound.audio

import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.File

/**
 * 把多段 Ogg Opus 首尾相接成一个文件：只搬动编码后的包，不解码、不重新压缩，声音没有损失。
 * 每段之间放半秒静音，让解码器平稳过渡，听起来也不会突然跳到下一句。
 */
internal class OpusJoiner(private val target: File) : Closeable {
    private var writer: OggOpusWriter? = null
    private var samples = 0L

    /** 已写入的总时长 */
    val millis get() = ((samples - (writer?.preSkip ?: 0)).coerceAtLeast(0)) / SAMPLES_PER_MS

    /** 接上一段，返回它从第几毫秒开始。 */
    fun append(audio: OpusAudio): Long {
        val out = writer?.also { repeat(GAP_PACKETS) { _ -> put(it, SILENCE) } }
            ?: OggOpusWriter(target, audio.head).also { writer = it }
        val start = millis
        for (packet in audio.packets) put(out, packet)
        return start
    }

    private fun put(out: OggOpusWriter, packet: ByteArray) {
        out.write(packet)
        samples += OggOpusWriter.packetSamples(packet)
    }

    fun finish() = checkNotNull(writer) { "没有可以拼接的录音" }.finish(null)
    override fun close() { writer?.close() }

    companion object {
        private const val SAMPLES_PER_MS = 48L
        private const val GAP_PACKETS = 25
        /** 20 毫秒的静音包 */
        private val SILENCE = byteArrayOf(0xF8.toByte(), 0xFF.toByte(), 0xFE.toByte())

        /** 读出一段录音；不是单声道 Ogg Opus、或文件不完整时返回 null，调用方单独处理这一段。 */
        fun read(file: File): OpusAudio? = try {
            packets(file).let { all ->
                val head = all.getOrNull(0)?.let(OggOpusWriter::opusHead)
                val mono = head != null && head[9].toInt() == 1 && head[16].toInt() == 0 && head[17].toInt() == 0 && head[18].toInt() == 0
                val tags = all.getOrNull(1)?.let { it.size >= 8 && String(it, 0, 8, Charsets.US_ASCII) == "OpusTags" } == true
                val audio = all.drop(2)
                if (mono && tags && audio.isNotEmpty() && audio.all { it.isNotEmpty() && OggOpusWriter.packetSamples(it) > 0 }) OpusAudio(head!!, audio) else null
            }
        } catch (_: java.io.IOException) { null } catch (_: IllegalArgumentException) { null }

        private fun packets(file: File): List<ByteArray> = DataInputStream(file.inputStream().buffered()).use { input ->
            val result = mutableListOf<ByteArray>()
            var partial = ByteArray(0)
            val header = ByteArray(27)
            var serial: Int? = null
            while (true) {
                val first = input.read()
                if (first < 0) break
                header[0] = first.toByte()
                input.readFully(header, 1, 26)
                require(String(header, 0, 4, Charsets.US_ASCII) == "OggS")
                val id = java.nio.ByteBuffer.wrap(header, 14, 4).getInt()
                require(serial == null || serial == id) { "一个文件里有多路声音" }
                serial = id
                val sizes = ByteArray(header[26].toInt() and 0xFF).also(input::readFully)
                for (size in sizes) {
                    val part = ByteArray(size.toInt() and 0xFF).also(input::readFully)
                    partial = if (partial.isEmpty()) part else partial + part
                    if (part.size < 255) { result += partial; partial = ByteArray(0) }
                }
            }
            if (partial.isNotEmpty()) throw EOFException()
            result
        }
    }
}

internal class OpusAudio(val head: ByteArray, val packets: List<ByteArray>)
