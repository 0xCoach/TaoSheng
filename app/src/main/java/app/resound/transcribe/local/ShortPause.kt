package app.resound.transcribe.local

/** 只在一个原始块内尝试一次分段。返回原始 PCM 的切点，不丢弃停顿。 */
internal object ShortPause {
    private const val WINDOW = 320 // 20 ms，16 kHz
    private const val MIN_PAUSE = 18 // 两边各保留至少 180 ms 安静上下文
    private const val MIN_SIDE = 16000 * 3 / 2
    const val MAX_FRAMES = 116

    fun cut(pcm: FloatArray, chunkCount: Int = 1): Int? {
        // 连续会议保留已有上下文和重叠边界，尾块不单独拆短。
        if (chunkCount != 1) return null
        if (senseVoiceFrames(pcm.size) <= MAX_FRAMES ||
            senseVoiceFrames((pcm.size + 1) / 2) > MAX_FRAMES) return null
        val power = FloatArray(pcm.size / WINDOW) { i ->
            var sum = 0f
            for (j in i * WINDOW until (i + 1) * WINDOW) sum += pcm[j] * pcm[j]
            sum / WINDOW
        }
        // 静音同时满足绝对门限和相对门限，避免把轻声说话判为停顿。
        val threshold = minOf(0.006f * 0.006f, power.max() * 0.08f * 0.08f)
        if (threshold <= 0f) return null
        fun active(from: Int, end: Int): Boolean {
            var voiced = 0
            for (i in from until end) if (power[i] > threshold * 16 && ++voiced >= 5) return true
            return false
        }
        var best = 0
        var cut: Int? = null
        var start = 0
        for (end in power.indices) {
            if (power[end] < threshold) continue
            val length = end - start
            if (length >= MIN_PAUSE && length > best) {
                val at = (start + end) * WINDOW / 2
                if (minOf(at, pcm.size-at) >= MIN_SIDE &&
                    senseVoiceFrames(maxOf(at, pcm.size-at)) <= MAX_FRAMES &&
                    active(maxOf(0,start-50),start) && active(end,minOf(end+50,power.size))) {
                    cut = at
                    best = length
                }
            }
            start = end + 1
        }
        return cut
    }
}
