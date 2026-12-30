package app.resound.transcribe.local

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class VoxTokens(
    val text: String, val tokens: Array<String>, val times: FloatArray, val acceleratorRuns: Int
) {
    companion object {
        private val byteToken = Regex("<0x([0-9a-fA-F]{2})>")

        fun unpack(packet: ByteArray, samples: Int): VoxTokens {
            require(samples in 1..480000 && packet.size in 16..524288)
            val src = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
            fun string(): String {
                val n = src.int
                require(n in 0..src.remaining())
                val start = src.position()
                src.position(start + n)
                return packet.decodeToString(start, start+n, throwOnInvalidSequence = true)
            }
            require(src.int == 0x31584f56)
            val runs = src.int.also { require(it in 0..40) }
            val count = src.int.also { require(it in 0..4096) }
            val text = string()
            val values = ArrayList<String>(count)
            val seconds = FloatArray(count)
            val bytes = ByteArray(4)
            var needed = 0
            var used = 0
            var begin = 0f
            var previous = 0f
            val last = (samples - 1) / 16000f
            repeat(count) {
                val at = src.float
                require(at.isFinite() && at >= previous && at <= last + 1.51f)
                previous = at
                val raw = string()
                val hex = byteToken.matchEntire(raw)?.groupValues?.get(1)
                if (used == 0) begin = at.coerceAtMost(last)
                val value = if (hex == null) {
                    require(used == 0)
                    raw
                } else {
                    // 一个 Unicode 码点只生成一个词元，沿用第一个字节的位置。
                    val b = hex.toInt(16)
                    if (used == 0) needed = when (b) {
                        in 0..127 -> 1
                        in 194..223 -> 2
                        in 224..239 -> 3
                        in 240..244 -> 4
                        else -> error("无效的 UTF-8 首字节")
                    } else require(b in 128..191)
                    bytes[used++] = b.toByte()
                    if (used < needed) return@repeat
                    used = 0
                    bytes.decodeToString(0, needed, throwOnInvalidSequence = true)
                }
                require('\u0000' !in value)
                seconds[values.size] = begin
                values += value
            }
            // 先校验整句，不能把损坏的词元或截断时间序列写入断点文件。
            check(!src.hasRemaining() && used == 0 && values.joinToString("") == text)
            return VoxTokens(text,values.toTypedArray(),seconds.copyOf(values.size),runs)
        }
    }
}
