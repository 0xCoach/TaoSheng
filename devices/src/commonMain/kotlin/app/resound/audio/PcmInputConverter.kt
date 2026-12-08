package app.resound.audio

/** 连续流箱形积分重采样：跨 read 保留相位、声道和帧余量；降采样先平均，避免直接抽点。
 * 输出保持 AudioSource 的既有约定：16 kHz、单声道、每帧 480 采样；不依赖平台音源接口。
 */
class PcmInputConverter(private val rate: Int, private val channels: Int) {
    init { require(rate > 0 && channels in 1..2) }
    private var channelSum = 0L
    private var channelCount = 0
    private var weighted = 0.0
    private var weight = 0
    private val frame = ShortArray(480)
    private var filled = 0
    fun reset() { channelSum = 0; channelCount = 0; weighted = 0.0; weight = 0; filled = 0 }
    fun accept(pcm: ShortArray, count: Int): List<ShortArray> {
        val result = mutableListOf<ShortArray>()
        convert(pcm, count) { result.add(it.copyOf()) }
        return result
    }

    /** 每次消费完成后立即复用帧，调用者不能保留引用。 */
    suspend fun consumeFrames(pcm: ShortArray, count: Int, consume: suspend (ShortArray) -> Unit) {
        convert(pcm, count) { consume(it) }
    }

    private inline fun convert(pcm: ShortArray, count: Int, consume: (ShortArray) -> Unit) {
        require(count in 0..pcm.size)
        if (rate == 16_000 && channels == 1) {
            var offset = 0
            while (offset < count) {
                val copied = minOf(frame.size - filled, count - offset)
                pcm.copyInto(frame, filled, offset, offset + copied)
                offset += copied
                filled += copied
                if (filled == frame.size) { filled = 0; consume(frame) }
            }
            return
        }
        for (i in 0 until count) {
            channelSum += pcm[i]; channelCount++
            if (channelCount != channels) continue
            val mono = channelSum.toDouble() / channels
            channelSum = 0; channelCount = 0
            var remaining = 16000
            while (remaining > 0) {
                val part = minOf(remaining, rate - weight)
                weighted += mono * part; weight += part; remaining -= part
                if (weight == rate) {
                    frame[filled++] = (weighted / rate).toInt().coerceIn(-32768, 32767).toShort()
                    weighted = 0.0; weight = 0
                    if (filled == frame.size) { filled = 0; consume(frame) }
                }
            }
        }
    }
}
