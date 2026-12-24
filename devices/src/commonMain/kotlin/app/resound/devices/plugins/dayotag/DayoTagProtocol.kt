package app.resound.devices.plugins.dayotag

import app.resound.devices.driver.AudioSpan
import app.resound.devices.driver.DeviceException
import app.resound.devices.driver.ErrorCode
import kotlinx.serialization.json.*

/** 控制命令与文件帧的编解码。设备按紧凑 JSON 逐字匹配，命令里不能有空格，字段顺序也照协议写。 */
internal object DayoTagProtocol {
    const val SERVICE = "12345678-1234-5678-1234-56789abcdef0"
    const val NOTIFY = "12345678-1234-5678-1234-56789abcdef1"
    const val CONTROL = "12345678-1234-5678-1234-56789abcdef2"
    /** 广播名：Micband-1A2B；后四位和设备屏幕上的编号一致，编号还没定下来时没有后缀 */
    private val NAME = Regex("Micband(?:-([0-9A-Fa-f]{4}))?")
    private val FILE_NAME = Regex("[A-Za-z0-9._-]{1,63}")
    private val SHORT_COPY = Regex(".*_idea[0-9]{4}\\.opus")
    private const val HEADER = 15
    private const val DAY = 86_400_000L
    /** 只有文件头的空录音不到 1 KB */
    private const val EMPTY_LIMIT = 4_096L

    fun advertised(name: String?): Boolean = name != null && NAME.matches(name)
    fun number(name: String?): String? = name?.let { NAME.matchEntire(it)?.groupValues?.get(1) }?.takeIf { it.isNotEmpty() }?.uppercase()

    const val STATUS = "{\"type\":\"status_request\"}"
    const val AUTH_BEGIN = "{\"type\":\"auth_begin\"}"
    const val UNPAIR = "{\"type\":\"unpair\"}"
    fun auth(mac: ByteArray) = "{\"type\":\"auth\",\"mac\":\"${mac.hex()}\"}"
    fun pairBegin(id: String) = "{\"type\":\"pair_begin\",\"method\":\"button_confirm\",\"request_id\":\"$id\"}"
    fun pairCancel(id: String) = "{\"type\":\"pair_cancel\",\"method\":\"button_confirm\",\"request_id\":\"$id\"}"
    fun timeSync(epochMillis: Long, zoneMinutes: Int) = "{\"type\":\"time_sync\",\"epoch_ms\":$epochMillis,\"tz_min\":$zoneMinutes}"
    fun syncNow(id: String) = "{\"type\":\"sync_now\",\"request_id\":\"$id\",\"batch\":true}"
    fun storageInfo(id: String) = "{\"type\":\"storage_info\",\"request_id\":\"$id\"}"
    fun skipReset(id: String) = "{\"type\":\"skip_reset\",\"request_id\":\"$id\"}"
    fun skipAdd(id: String, offer: Offer) =
        "{\"type\":\"skip_add\",\"request_id\":\"$id\",\"fileId\":\"${offer.name}\",\"size\":${offer.size},\"crc32\":${offer.crc}}"
    fun ready(offer: Offer, offset: Long) = "{\"fileId\":\"${offer.name}\",\"status\":\"ready\",\"offset\":$offset}"
    fun chunk(offer: Offer, offset: Long) = "{\"fileId\":\"${offer.name}\",\"status\":\"chunk\",\"offset\":$offset}"
    fun retry(offer: Offer, offset: Long) = "{\"fileId\":\"${offer.name}\",\"status\":\"retry\",\"offset\":$offset}"
    fun done(offer: Offer) = "{\"fileId\":\"${offer.name}\",\"status\":\"done\"}"
    fun error(offer: Offer) = "{\"fileId\":\"${offer.name}\",\"status\":\"error\"}"

    fun parse(bytes: ByteArray): JsonObject? = if (bytes.firstOrNull() != '{'.code.toByte()) null else
        try { Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject } catch (_: IllegalArgumentException) { null }

    class Chunk(val offset: Long, val data: ByteArray)
    /** "MBF" 1 | 类型 2 | 序号 LE32 | 偏移 LE32 | 长度 LE16 | 数据 */
    fun chunk(bytes: ByteArray): Chunk? {
        if (bytes.size < HEADER || bytes[0] != 'M'.code.toByte() || bytes[1] != 'B'.code.toByte() || bytes[2] != 'F'.code.toByte() ||
            bytes[3] != '1'.code.toByte() || bytes[4] != 2.toByte()) return null
        val offset = le(bytes, 9, 4)
        val length = le(bytes, 13, 2).toInt()
        if (length <= 0 || length != bytes.size - HEADER) return null
        return Chunk(offset, bytes.copyOfRange(HEADER, bytes.size))
    }
    private fun le(bytes: ByteArray, at: Int, count: Int): Long {
        var value = 0L
        for (i in count - 1 downTo 0) value = (value shl 8) or (bytes[at + i].toLong() and 255)
        return value
    }

    /** 设备要给的一份录音 */
    data class Offer(val name: String, val size: Long, val crc: Long, val startTs: Long, val audioMillis: Long, val spans: List<Pair<Long, Long>>) {
        /** 文件名按“月.日.时”起，每年会重复，加上校验值才唯一 */
        val id get() = "$name@${crc.toString(16).padStart(8, '0')}"
        /** 没有声音的整点通告只有文件头；短按标记的副本在同一小时的录音里已经有一份，再导入就重复了 */
        val nothingToImport get() = audioMillis <= 0 || SHORT_COPY.matches(name)
        val timeline by lazy { timeline(spans, audioMillis) }
        /** 从第一段声音到最后一段声音真实经过的时间 */
        val realMillis get() = if (timeline.isEmpty()) audioMillis else {
            val stored = timeline.sumOf { it.durationMillis }
            timeline.last().let { it.atMillis + it.durationMillis } + (audioMillis - stored).coerceAtLeast(0)
        }
        val checksum get() = ByteArray(4) { (crc ushr (24 - it * 8)).toByte() }
    }

    /** 收齐 file_start 和它声明的全部 file_spans 才算一份；设备没等到应答会整组重发。 */
    class OfferAssembler {
        private var start: JsonObject? = null
        private var parts = arrayOfNulls<String>(0)
        fun start(message: JsonObject): Offer? {
            val name = message.text("name") ?: return null
            if (!FILE_NAME.matches(name)) return null
            val count = message.number("spans_parts") ?: 0
            if (count !in 0..128) return null
            start = message; parts = arrayOfNulls(count.toInt())
            return complete()
        }
        fun spans(message: JsonObject): Offer? {
            val current = start ?: return null
            if (message.text("name") != current.text("name") || message.number("parts") != parts.size.toLong()) return null
            val index = message.number("part")?.toInt() ?: return null
            if (index !in parts.indices) return null
            parts[index] = message.text("s") ?: return null
            return complete()
        }
        private fun complete(): Offer? {
            val message = start ?: return null
            if (parts.any { it == null }) return null
            val size = message.number("size") ?: return null
            val crc = message.number("crc32") ?: return null
            if (size !in 1..0xffff_ffffL || crc !in 0..0xffff_ffffL) return null
            start = null
            // 时长是 0 又明显有内容，或没给时长：按码率估一个，宁可多导入也不能当成空的丢掉
            val declared = message.number("duration_ms")?.takeIf { it > 0 || it == 0L && size <= EMPTY_LIMIT }
            return Offer(message.text("name")!!, size, crc, message.number("start_ts") ?: 0, declared ?: (size * 8 / 24),
                parseSpans(parts.filterNotNull().filter { it.isNotEmpty() }.joinToString(",")))
        }
    }

    fun parseSpans(text: String): List<Pair<Long, Long>> {
        if (text.isEmpty()) return emptyList()
        return text.split(',').map { pair ->
            val fields = pair.split(':')
            val from = fields.getOrNull(0)?.toLongOrNull(); val length = fields.getOrNull(1)?.toLongOrNull()
            if (fields.size != 2 || from == null || length == null || from < 0 || length < 0) return emptyList()
            from to length
        }.filter { it.second > 0 }
    }

    /**
     * 设备给的位置相对整点，而录音开始时间就是第一段声音的时间，所以只用相对第一段的距离，不必再猜整点。
     * 位置有重叠时顺延，声音一点不丢；跨度超过一天说明这张表不可信，按连续录音处理。
     */
    fun timeline(spans: List<Pair<Long, Long>>, audioMillis: Long): List<AudioSpan> {
        if (spans.isEmpty()) return emptyList()
        val base = spans.first().first
        val result = mutableListOf<AudioSpan>()
        for ((from, length) in spans) {
            val last = result.lastOrNull()
            val end = last?.let { it.atMillis + it.durationMillis } ?: 0
            val at = maxOf(from - base, end)
            if (at + length > DAY) return emptyList()
            if (last != null && at == end) result[result.lastIndex] = last.copy(durationMillis = last.durationMillis + length)
            else result += AudioSpan(at, length)
        }
        // 表比声音还长，说明两边对不上，不能拿来排时间
        return if (result.size == 1 || result.sumOf { it.durationMillis } > audioMillis + 2_000) emptyList() else result
    }

    fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    fun JsonObject.number(key: String): Long? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
    fun JsonObject.flag(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
    fun JsonObject.texts(key: String): Set<String> = (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet().orEmpty()

    fun ByteArray.hex() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    fun unhex(text: String, size: Int): ByteArray {
        if (text.length != size * 2 || !text.all { it in "0123456789abcdefABCDEF" }) throw DeviceException(ErrorCode.ProtocolError, "bad hex")
        return ByteArray(size) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
    fun uuid(random: ByteArray): String {
        val bytes = random.copyOf(16)
        bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x40).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
        val h = bytes.hex()
        return "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}"
    }
}
