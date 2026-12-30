package app.resound.envsound

import kotlin.math.min

internal enum class TinyPurpose { Whole, Gap, Night }

/** 标记可以覆盖局部背景。只有逐块完成保护检查后才可能影响转写或整理。 */
class TinyScene internal constructor(
    val media: Boolean,
    val confirmed: Boolean,
    val musicOnly: Boolean,
)

internal data class TinyResult(val scores: Map<String, Float>, val scene: TinyScene? = null)

/** 对应本包的 ts_report、ts_review 和 36 + 4 + 16 + 7 个声学输出。 */
internal object TinyClassifier {
    const val WINDOW = 48_000
    const val BLOCK = 6 * WINDOW
    private const val HEADER = 18
    private const val WIDTH = 63
    private const val BABY = 1
    private const val SPEECH = 1 shl 10
    private const val HUMAN = BABY or SPEECH or (1 shl 7) or (1 shl 9) or (1 shl 11) or (1 shl 12)

    fun analyze(engine: TinySession, pcm: ShortArray, purpose: TinyPurpose, checkActive: () -> Unit): TinyResult {
        require(pcm.isNotEmpty())
        val whole = purpose == TinyPurpose.Whole
        val scores = mutableMapOf<String, Float>()
        fun add(key: String, value: Float) {
            scores[key] = maxOf(scores[key] ?: 0f, value)
        }
        var media = false
        var confirmed = true
        var musicOnly = true
        var offset = 0
        while (offset < pcm.size) {
            checkActive()
            // 只有仍可能过滤的长录音需要回看原始末 18 秒；其余尾窗保留真实长度。
            if (whole && confirmed && offset > 0 && pcm.size - offset < BLOCK) offset = pcm.size - BLOCK
            val count = min(BLOCK, pcm.size - offset)
            val v = engine.infer(pcm, offset, count, whole)
            checkActive()
            val rows = (count + WINDOW - 1) / WINDOW
            validate(v, count, rows, whole)
            var human = v[4] == 1f || v[7] == 1f || v[17] >= 0f
            var speech = false
            var strongMusic = count >= 2 * WINDOW
            var backing = 0
            for (i in 0 until rows) {
                val mask = v[9 + i].toInt()
                val k = HEADER + i * WIDTH
                when (purpose) {
                    TinyPurpose.Night -> {
                        add("Snoring", v[k + 20])
                        add("Cough", v[k + 21])
                    }
                    TinyPurpose.Gap -> {
                        // 仅保存校准头命中的标签及实分，未识别的类别保持缺失。
                        if (mask and BABY != 0) add("Baby cry, infant cry", v[k + 36])
                        if (mask and 2 != 0 && v[k + 1] >= .70f) add("Dog", v[k + 1])
                        if (mask and 4 != 0) add("Cat", v[k + 2])
                        if (mask and 8 != 0) add("Water", v[k + 3])
                        if (mask and 16 != 0) add("Train", v[k + 56])
                        if (mask and 32 != 0) add("Vehicle", maxOf(v[k + 57], v[k + 61]))
                        if (mask and 64 != 0) add("Typing", v[k + 58])
                        if (mask and (1 shl 13) != 0) add("Traffic noise, roadway noise", maxOf(v[k + 56], v[k + 57], v[k + 60]))
                        if (v[k + 13] >= .8f) add("Music", v[k + 13])
                    }
                    TinyPurpose.Whole -> {
                        if (v[k + 13] >= .55f) backing++
                        add("Speech", v[k + 11])
                        add("Music", v[k + 13])
                        add("Baby cry, infant cry", v[k + 36])
                        human = human || mask and (HUMAN xor SPEECH) != 0
                        speech = speech || mask and SPEECH != 0
                        strongMusic = strongMusic && v[k + 13] >= .90f && v[k + 11] < .05f
                    }
                }
            }
            if (whole) {
                val hint = v[6] == 1f
                media = media || hint
                confirmed = confirmed && count == BLOCK && hint && v[16] == 1f && v[7] == 0f &&
                    !human && !speech && backing >= 4
                musicOnly = musicOnly && !hint && !human && !speech && strongMusic
            }
            offset += count
        }
        return TinyResult(scores, if (whole) TinyScene(media, confirmed, musicOnly) else null)
    }

    private fun validate(v: FloatArray, n: Int, rows: Int, full: Boolean) {
        check(v.size == HEADER + rows * WIDTH)
        for (i in 0 until HEADER) check(v[i].isFinite() && v[i].toInt().toFloat() == v[i])
        check(v[0] == 1f && v[1].toInt() == n && v[2].toInt() == rows)
        check(v[4] in 0f..1f && v[5] in 0f..1f && v[6] in -1f..1f && v[16] in -1f..1f)
        for (j in 9..14) check(v[j].toInt() in 0 until (1 shl 14))
        for (j in HEADER until v.size) {
            val x = v[j]
            check(if ((j - HEADER) % WIDTH in 40..55) x in -1e6f..1e6f else x in 0f..1f)
        }
        val complete = if (full) n / WINDOW else 0
        check(v[3].toInt() == if (complete >= 2) complete * WINDOW else 0)
        check(if (complete < 2) v[6] == -1f && v[5] == 0f else v[6] >= 0f)
        if (v[6] == 1f) check(v[5] == 1f) else check(v[16] == -1f)
        if (v[6] == 1f && n == BLOCK) {
            if (v[7] == 1f) {
                check(v[8].toInt() in 0..5 && v[15].toInt() in 0 until n && v[15].toInt() / WINDOW == v[8].toInt())
                check(v[17] == -1f)
            } else {
                check(v[7] == 0f && v[8] == -1f && v[15] == -1f)
                check(v[17] == -1f || (v[16] == 1f && v[17].toInt() in 0 until n))
            }
        } else check(v[7] == -1f && v[8] == -1f && v[15] == -1f && v[17] == -1f)
    }
}
