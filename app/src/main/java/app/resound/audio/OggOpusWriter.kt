package app.resound.audio

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * 自己写 Ogg Opus（RFC 7845），不经系统 MediaMuxer 的 OggWriter：
 * 小米等系统的 OggWriter 在写入线程里原生崩溃过（10-25、12-09），整个进程会被带走。
 * 第 1 页只放 OpusHead，第 2 页只放 OpusTags，之后每页最多约 1 秒音频；颗粒位置按 48 kHz 样本数，
 * 由每个 Opus 包的 TOC 算出时长，末页按真实输入长度裁掉编码器补的尾巴。
 */
internal class OggOpusWriter(private val out: OutputStream, opusHead: ByteArray, private val serial: Int = 0x7265736f) : Closeable {
    constructor(file: File, opusHead: ByteArray) : this(FileOutputStream(file).buffered(), opusHead)

    val preSkip: Int
    private var sequence = 0
    private var granule = 0L
    private val pending = mutableListOf<ByteArray>()
    private var pendingSamples = 0
    private var closed = false

    init {
        require(opusHead.size >= 19 && String(opusHead, 0, 8, Charsets.US_ASCII) == "OpusHead") { "不是 OpusHead" }
        preSkip = (opusHead[10].toInt() and 0xFF) or ((opusHead[11].toInt() and 0xFF) shl 8)
        page(listOf(opusHead), granule = 0, flags = BOS)
        val vendor = "TaoSheng".toByteArray()
        val tags = "OpusTags".toByteArray() + le32(vendor.size) + vendor + le32(0)
        page(listOf(tags), granule = 0, flags = 0)
    }

    /** 写入一个编码器输出的 Opus 包（不含配置包）。 */
    fun write(packet: ByteArray) {
        check(!closed)
        require(packet.isNotEmpty() && packet.size < 255 * MAX_SEGMENTS) { "Opus 包长度异常：${packet.size}" }
        if (pending.sumOf { lacing(it.size) } + lacing(packet.size) > MAX_SEGMENTS) flush(end = false, endGranule = null)
        pending += packet
        pendingSamples += packetSamples(packet)
        if (pendingSamples >= PAGE_SAMPLES) flush(end = false, endGranule = null)
    }

    /** [inputSamples48k] 为真实输入换算成 48 kHz 的样本数，用于裁掉末尾补齐；不知道时传 null。 */
    fun finish(inputSamples48k: Long?) {
        check(!closed)
        val total = granule + pendingSamples
        val trimmed = inputSamples48k?.let { minOf(total, preSkip + it) } ?: total
        flush(end = true, endGranule = maxOf(trimmed, granule))
        out.flush()
    }

    override fun close() { closed = true; out.close() }

    private fun flush(end: Boolean, endGranule: Long?) {
        if (pending.isEmpty() && !end) return
        granule += pendingSamples
        page(pending.toList(), endGranule ?: granule, if (end) EOS else 0)
        pending.clear(); pendingSamples = 0
    }

    private fun page(packets: List<ByteArray>, granule: Long, flags: Int) {
        val segments = java.io.ByteArrayOutputStream()
        for (p in packets) {
            var left = p.size
            while (left >= 255) { segments.write(255); left -= 255 }
            segments.write(left)
        }
        val table = segments.toByteArray()
        check(table.size <= MAX_SEGMENTS)
        val body = packets.fold(ByteArray(0)) { acc, p -> acc + p }
        val header = java.nio.ByteBuffer.allocate(27 + table.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .put("OggS".toByteArray()).put(0).put(flags.toByte()).putLong(granule).putInt(serial).putInt(sequence++).putInt(0)
            .put(table.size.toByte()).put(table).array()
        val crc = crc(crc(0, header), body)
        header[22] = crc.toByte(); header[23] = (crc ushr 8).toByte(); header[24] = (crc ushr 16).toByte(); header[25] = (crc ushr 24).toByte()
        out.write(header); out.write(body)
    }

    companion object {
        private const val BOS = 0x02
        private const val EOS = 0x04
        private const val MAX_SEGMENTS = 255
        private const val PAGE_SAMPLES = 48_000

        private fun lacing(size: Int) = size / 255 + 1
        private fun le32(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())

        /** 按 RFC 6716 第 3.1 节由 TOC 字节算出包内 48 kHz 样本数。 */
        internal fun packetSamples(packet: ByteArray): Int {
            val toc = packet[0].toInt() and 0xFF
            val config = toc ushr 3
            val frame = when {
                config < 12 -> intArrayOf(480, 960, 1920, 2880)[config and 3]
                config < 16 -> intArrayOf(480, 960)[config and 1]
                else -> intArrayOf(120, 240, 480, 960)[config and 3]
            }
            val frames = when (toc and 3) {
                0 -> 1
                1, 2 -> 2
                else -> { require(packet.size >= 2) { "Opus 包缺帧数" }; packet[1].toInt() and 0x3F }
            }
            return frame * frames
        }

        /** 从编码器给的配置里取出 OpusHead：可能就是 OpusHead，也可能是安卓的 AOPUSHDR 包装。 */
        internal fun opusHead(config: ByteArray): ByteArray? {
            val magic = "OpusHead".toByteArray()
            val at = (0..config.size - 19).firstOrNull { i -> magic.indices.all { config[i + it] == magic[it] } } ?: return null
            val channels = config[at + 9].toInt() and 0xFF
            val size = if (config[at + 18].toInt() == 0) 19 else 21 + channels
            return if (at + size <= config.size) config.copyOfRange(at, at + size) else null
        }

        private val table = IntArray(256) { n ->
            var r = n shl 24
            repeat(8) { r = if (r and 0x80000000.toInt() != 0) (r shl 1) xor 0x04C11DB7 else r shl 1 }
            r
        }
        /** Ogg 的 CRC-32：多项式 0x04C11DB7，初值 0，不反转。 */
        internal fun crc(start: Int, bytes: ByteArray): Int {
            var c = start
            for (b in bytes) c = (c shl 8) xor table[((c ushr 24) xor (b.toInt() and 0xFF)) and 0xFF]
            return c
        }
    }
}
