package app.resound.envsound

/** 只给最有把握的一处声音打标。所有位置都是 16 kHz 采样点，结束位置不含在内。 */
internal object TinyAudibility {
    private const val FRAME = 1600 // 100 ms
    private const val CRY = "Baby cry, infant cry"

    fun select(whole: List<TinyHit>, gap: List<TinyHit>, audio: EnvSoundGaps.Result): TinyHit? {
        if (whole.isEmpty() || gap.isEmpty()) return null
        val byName = whole.groupBy { it.key }
        val floor by lazy(LazyThreadSafetyMode.NONE) { noiseFloor(audio) }
        var best: TinyHit? = null
        for (g in gap) {
            if (g.score < .90f) continue
            val candidates = byName[g.key] ?: continue
            val sustained = g.key != CRY && g.key != "Dog" && g.key != "Cat"
            for (raw in candidates) {
                if (raw.score < (if (g.key == CRY) .95f else .90f)) continue
                val confidence = minOf(g.score, raw.score)
                if (confidence <= (best?.score ?: 0f)) continue
                for (slice in audio.slices) {
                    // 同一个未拼接的间隙，且位于两个高分窗口的交集。
                    val delta = slice.source - slice.offset
                    val from = maxOf(slice.offset, g.start, raw.start - delta)
                    val to = minOf(slice.offset + slice.size, g.end, raw.end - delta)
                    val frames = if (sustained) 10 else 5
                    if (to - from < frames * FRAME) continue
                    // 相邻窗不得重叠，避免原声末尾被重复推理时自己证明自己。
                    if (sustained && candidates.none {
                            (it.end == raw.start || raw.end == it.start) && it.end - it.start >= 16000 && it.score >= .80f
                        }) continue
                    val at = clearRun(audio.pcm, from, to, frames, floor) ?: continue
                    best = TinyHit(g.key, confidence, at + delta, at + delta + frames * FRAME)
                    break
                }
            }
        }
        return best
    }

    // 非人声间隙中较安静的 20% 分位作底噪。仅对有候选的音频计算，最多 30 秒。
    private fun noiseFloor(audio: EnvSoundGaps.Result): Long {
        val powers = LongArray(audio.pcm.size / FRAME)
        var count = 0
        for (slice in audio.slices) {
            for (at in slice.offset..slice.offset + slice.size - FRAME step FRAME)
                powers[count++] = power(audio.pcm, at)
        }
        powers.sort(0, count)
        return powers[count / 5]
    }

    // RMS 至少约 -42 dBFS，且高于底噪约 6 dB。持续响亮的声音自身也可能占满间隙。
    private fun clearRun(pcm: ShortArray, from: Int, to: Int, frames: Int, floor: Long): Int? {
        val threshold = (floor * 4).coerceIn(256L * 256, 1024L * 1024)
        // 一秒持续声允许中间有一次 100 ms 的短暂衰减，短促声要求全程清晰。
        val required = if (frames == 10) 9 else frames
        val mask = (1 shl frames) - 1
        var recent = 0
        for (at in from..to - FRAME step FRAME) {
            recent = ((recent shl 1) and mask) or (if (power(pcm, at) >= threshold) 1 else 0)
            val start = at + FRAME - frames * FRAME
            if (start >= from && recent.countOneBits() >= required) return start
        }
        return null
    }

    private fun power(pcm: ShortArray, from: Int): Long {
        var sum = 0L
        for (i in from until from + FRAME) {
            val x = pcm[i].toInt()
            sum += x * x
        }
        return sum / FRAME
    }
}
