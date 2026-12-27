package app.resound.devices.plugins.sonicloud

import app.resound.devices.CrcAlgo
import app.resound.devices.core.Crc

/**
 * 声云录音卡与 QS668（CB08）共用的公开蓝牙协议：
 * `5A | 序号 | CRC(小端) | 长度(小端) | 类型 命令 参数…`，CRC-16/XMODEM 覆盖长度和内容。
 */
internal object SonicloudProtocol {
    const val SERVICE = "0000ae20-0000-1000-8000-00805f9b34fb"
    const val WRITE = "0000ae21-0000-1000-8000-00805f9b34fb"
    const val NOTIFY = "0000ae22-0000-1000-8000-00805f9b34fb"
    /** 按键通道；有的固件把电量等应答也从这里发 */
    const val KEYS = "0000ae23-0000-1000-8000-00805f9b34fb"

    const val CONTROL = 0; const val AUDIO = 1; const val FILES = 2; const val KEY = 3
    /** 每帧 40 字节、20 毫秒，也就是每秒 2000 字节 */
    const val FRAME = 40
    const val BYTES_PER_SECOND = 2_000L

    /** [gap]：序号和上一帧接不上，中间丢了东西 */
    class Frame(val seq: Int, val type: Int, val command: Int, val body: ByteArray, val gap: Boolean,
                val discontinuous: Boolean = gap)
    /** [raw]：列表里的原始记录；[fixed]：名字是固定 20 字节的那种列表 */
    class Entry(val name: String, val seconds: Long, val size: Long, val raw: ByteArray, val fixed: Boolean)

    fun frame(seq: Int, type: Int, command: Int?, body: ByteArray = ByteArray(0)): ByteArray {
        val content = (if (command == null) byteArrayOf(type.toByte()) else byteArrayOf(type.toByte(), command.toByte())) + body
        val covered = le(content.size.toLong(), 2) + content
        return byteArrayOf(0x5A, seq.toByte()) + le(Crc.compute(CrcAlgo.Crc16Xmodem, covered), 2) + covered
    }

    /** 名字固定补到 24 字节；更长的名字按原长发 */
    fun download(name: String, offset: Long): ByteArray {
        val bytes = name.encodeToByteArray()
        return le(offset, 4) + if (bytes.size < 24) bytes.copyOf(24) else bytes
    }

    /** 删除一份的两种公开写法：固定长度列表的固件收原始记录，变长列表的固件收 4 个空字节加带后缀的名字 */
    fun deletions(entry: Entry): List<ByteArray> =
        listOf(entry.raw, ByteArray(4) + "${entry.name}.opus".encodeToByteArray()).let { if (entry.fixed) it else it.reversed() }

    fun time(epochMillis: Long, zoneOffsetMinutes: Int): ByteArray {
        val local = epochMillis + zoneOffsetMinutes * 60_000L
        val days = local.floorDiv(DAY); val second = local.mod(DAY) / 1000
        // 公历换算（Howard Hinnant 的算法）
        val z = days + 719_468; val era = z.floorDiv(146_097L); val doe = z - era * 146_097
        val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100); val mp = (5 * doy + 2) / 153
        val month = if (mp < 10) mp + 3 else mp - 9
        val year = yoe + era * 400 + if (month <= 2) 1 else 0
        return le(year, 2) + byteArrayOf(month.toByte(), (doy - (153 * mp + 2) / 5 + 1).toByte(),
            (second / 3600).toByte(), (second / 60 % 60).toByte(), (second % 60).toByte())
    }

    /** 从文件名里取录音开始的当地时间（毫秒，不含时区）；没对过时的名字（如 2070-00-00）返回 null */
    fun localTime(name: String): Long? {
        val digits = name.filter { it in '0'..'9' }
        if (digits.length < 14) return null
        fun part(from: Int, count: Int) = digits.substring(from, from + count).toLong()
        val year = part(0, 4); val month = part(4, 2); val day = part(6, 2)
        val hour = part(8, 2); val minute = part(10, 2); val second = part(12, 2)
        if (month !in 1..12 || day !in 1..31 || hour > 23 || minute > 59 || second > 59) return null
        val y = if (month <= 2) year - 1 else year
        val era = y.floorDiv(400L); val yoe = y - era * 400
        val doy = (153 * (month + if (month > 2) -3 else 9) + 2) / 5 + day - 1
        val days = era * 146_097 + yoe * 365 + yoe / 4 - yoe / 100 + doy - 719_468
        return days * DAY + ((hour * 60 + minute) * 60 + second) * 1000
    }

    /**
     * 一帧列表。整数是大端。名字有两种排法：固定 20 字节补 0，或以“.”结尾、后面紧跟下一条。
     * 正好能按 28 字节一条分完时按固定长度读，否则按“.”切。
     */
    fun entries(body: ByteArray): List<Entry> {
        if (body.size < 4) return emptyList()
        val count = be(body, 0)
        if (count == 0L || count > body.size / 9) return emptyList()
        if (body.size - 4L == count * 28) return (0 until count.toInt()).map { i ->
            val at = 4 + i * 28
            Entry(clean(body.copyOfRange(at + 8, at + 28)), be(body, at), be(body, at + 4), body.copyOfRange(at, at + 28), true)
        }.filter { it.name.isNotEmpty() }
        val result = mutableListOf<Entry>(); var at = 4
        while (result.size < count && at + 8 < body.size) {
            var end = at + 8
            while (end < body.size && body[end] != DOT) end++
            clean(body.copyOfRange(at + 8, end)).takeIf { it.isNotEmpty() }?.let {
                result += Entry(it, be(body, at), be(body, at + 4), body.copyOfRange(at, minOf(end + 1, body.size)), false) }
            at = end + 1
        }
        return result
    }
    fun clean(bytes: ByteArray) = bytes.takeWhile { it != 0.toByte() }.toByteArray().decodeToString().trim().trimEnd('.')
        .removeSuffix(".opus").removeSuffix(".wav").trim()

    /** 每个通知通道各用一个：半帧、连着的几帧都能拆，坏帧丢掉重新找头 */
    class Parser {
        private var buffer = ByteArray(0)
        private var last = -1
        private var steady = 0
        fun feed(bytes: ByteArray): List<Frame> {
            buffer += bytes
            val result = mutableListOf<Frame>(); var at = 0
            while (buffer.size - at >= 6) {
                val size = if (buffer[at] == 0x5A.toByte()) le(buffer, at + 4, 2).toInt() else 0
                if (size !in 1..8192) { at++; continue }
                if (buffer.size - at < 6 + size) {
                    // 可能是丢包后碰巧像帧头的数据：后面已经有校验正确的整帧，就不再等它
                    at = (at + 1..buffer.size - 7).firstOrNull(::whole) ?: break
                    continue
                }
                val crc = le(buffer, at + 2, 2)
                // 老固件不算校验，固定填 0
                if (crc != 0L && crc != Crc.compute(CrcAlgo.Crc16Xmodem, buffer.copyOfRange(at + 4, at + 6 + size))) { at++; continue }
                val seq = buffer[at + 1].toInt() and 255
                // 先确认这台设备的序号真的逐个加一，才拿来判断丢没丢
                val next = last < 0 || seq == (last + 1 and 255)
                val gap = !next && steady >= 8
                steady = if (next) steady + 1 else 0
                last = seq
                if (size > 1) result += Frame(seq, buffer[at + 6].toInt() and 255, buffer[at + 7].toInt() and 255,
                    buffer.copyOfRange(at + 8, at + 6 + size), gap, !next)
                at += 6 + size
            }
            buffer = buffer.copyOfRange(at, buffer.size)
            return result
        }
        private fun whole(at: Int): Boolean {
            if (buffer[at] != 0x5A.toByte()) return false
            val size = le(buffer, at + 4, 2).toInt()
            return size in 1..8192 && buffer.size - at >= 6 + size && le(buffer, at + 2, 2).let { it != 0L && it == Crc.compute(CrcAlgo.Crc16Xmodem, buffer.copyOfRange(at + 4, at + 6 + size)) }
        }
    }

    fun le(value: Long, count: Int) = ByteArray(count) { (value ushr (8 * it)).toByte() }
    fun le(bytes: ByteArray, at: Int, count: Int) = (0 until count).fold(0L) { sum, i -> sum or ((bytes[at + i].toLong() and 255) shl (8 * i)) }
    private fun be(bytes: ByteArray, at: Int) = (0 until 4).fold(0L) { sum, i -> (sum shl 8) or (bytes[at + i].toLong() and 255) }
    private const val DOT: Byte = 0x2E
    private const val DAY = 86_400_000L
}
