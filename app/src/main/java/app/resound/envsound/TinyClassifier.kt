package app.resound.envsound

import kotlin.math.min

internal enum class TinyPurpose { Whole, Gap, Night }

/** 标记可以覆盖局部背景。只有逐块完成保护检查后才可能影响转写或整理。 */
class TinyScene internal constructor(
    val media: Boolean,
    val confirmed: Boolean,
    val musicOnly: Boolean,
)

internal data class TinyHit(val key: String, val score: Float, val start: Int, val end: Int)
internal data class TinyResult(
    val scores: Map<String, Float>, val scene: TinyScene? = null, val hits: List<TinyHit> = emptyList(),
)

/** 对应本包的 ts_report、ts_review 和 36 + 4 + 16 + 7 个声学输出。 */
internal object TinyClassifier {
    const val WINDOW = 48_000
    const val BLOCK = 6 * WINDOW
    private const val HEADER = 18
    private const val WIDTH = 63
    private const val BABY = 1
    private const val SPEECH = 1 shl 10
    private const val LAUGHTER = 1 shl 7
    private const val PROTECTED = BABY or (1 shl 9) or (1 shl 11) or (1 shl 12) // 人群、鼾声、咳嗽
    private const val HUMAN = PROTECTED or SPEECH or LAUGHTER

    fun analyze(engine: TinySession, pcm: ShortArray, purpose: TinyPurpose, checkActive: () -> Unit): TinyResult {
        require(pcm.isNotEmpty())
        val whole = purpose == TinyPurpose.Whole
        val scores = mutableMapOf<String, Float>()
        fun add(key: String, value: Float) {
            scores[key] = maxOf(scores[key] ?: 0f, value)
        }
        val hits = mutableListOf<TinyHit>()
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
            // 只在完整块上信任原生插话检测和轻声复核。位置 0 也是有效提示。
            var protect = v[4] == 1f || v[7] == 1f || v[17] >= 0f
            var strongMusic = !protect && count >= 2 * WINDOW
            var firstHalf = false
            var secondHalf = false
            for (i in 0 until rows) {
                val mask = v[9 + i].toInt()
                val k = HEADER + i * WIDTH
                // 复用两条时间轴上的原生输出。整段的标签候选不参与过滤和人声保护。
                if (purpose != TinyPurpose.Night) {
                    val start = offset + i * WINDOW
                    val end = min(start + WINDOW, offset + count)
                    fun candidate(key: String, score: Float) {
                        if (!whole) add(key, score)
                        if (score >= .80f) hits += TinyHit(key, score, start, end)
                    }
                    if (mask and BABY != 0) candidate("Baby cry, infant cry", v[k + 36])
                    if (mask and 2 != 0 && v[k + 1] >= .70f) candidate("Dog", v[k + 1])
                    if (mask and 4 != 0) candidate("Cat", v[k + 2])
                    if (mask and 8 != 0) candidate("Water", v[k + 3])
                    if (mask and 16 != 0) candidate("Train", v[k + 56])
                    if (mask and 32 != 0) candidate("Vehicle", maxOf(v[k + 57], v[k + 61]))
                    if (mask and 64 != 0) candidate("Typing", v[k + 58])
                    if (mask and (1 shl 13) != 0) candidate("Traffic noise, roadway noise", maxOf(v[k + 56], v[k + 57], v[k + 60]))
                    if (v[k + 13] >= .8f) candidate("Music", v[k + 13])
                }
                when (purpose) {
                    TinyPurpose.Night -> {
                        add("Snoring", v[k + 20])
                        add("Cough", v[k + 21])
                    }
                    TinyPurpose.Gap -> Unit
                    TinyPurpose.Whole -> {
                        val music = v[k + 13]
                        add("Speech", v[k + 11])
                        add("Music", music)
                        add("Baby cry, infant cry", v[k + 36])
                        // 复用原生 Context 的配乐、节目和音效线索。对白和笑声可来自节目本身。
                        if (v[6] == 1f && v[16] == 1f && !protect) {
                            val fx = maxOf(maxOf(v[k + 1], v[k + 2]), maxOf(v[k + 7], v[k + 9]))
                            val programme = v[k + 14]
                            val bareSpeech = mask and SPEECH != 0 && music < .08f && programme < .25f && fx < .25f
                            protect = mask and PROTECTED != 0 || bareSpeech
                            if (music >= .15f || programme >= .38f || fx >= .38f) {
                                if (i < 3) firstHalf = true else secondHalf = true
                            }
                        }
                        // 纯音乐仍采用原有严格条件，不能把带对白的片段当作无人说话。
                        strongMusic = strongMusic && mask and HUMAN == 0 && music >= .90f && v[k + 11] < .05f
                    }
                }
            }
            if (whole) {
                val hint = v[6] == 1f
                media = media || hint
                confirmed = confirmed && count == BLOCK && hint && v[16] == 1f && v[7] == 0f &&
                    !protect && firstHalf && secondHalf
                musicOnly = musicOnly && !hint && strongMusic
            }
            offset += count
        }
        return TinyResult(scores, if (whole) TinyScene(media, confirmed, musicOnly) else null, hits)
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
