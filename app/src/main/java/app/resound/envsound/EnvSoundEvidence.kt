package app.resound.envsound

import org.json.JSONObject
import java.math.RoundingMode

/** 过滤保留整段证据。Tiny 只保存通过原声与间隙核对的标签和时间。 */
data class EnvSoundEvidence(
    val whole: Map<String, Float>,
    val gaps: Map<String, Float> = emptyMap(),
    val availableGapSamples: Int = 0,
    val usedGapSamples: Int = 0,
    val gapFailed: Boolean = false,
    val tiny: TinyScene? = null,
    val audibleMs: IntRange? = null,
) {
    internal fun json(): String =
        scoreJson(whole).apply {
            tiny?.let { put("_tiny", JSONObject().put("version", 2).put("media", it.media)
                .put("confirmed", it.confirmed).put("musicOnly", it.musicOnly).apply {
                    audibleMs?.let { span -> put("fromMs", span.first).put("toMs", span.last + 1) }
                }) }
        }.put("_gap075", JSONObject()
            .put("availableSamples", availableGapSamples).put("usedSamples", usedGapSamples)
            .put("status", when { gapFailed -> "failed"; usedGapSamples < EnvSoundGaps.MIN_SAMPLES -> "insufficient"; else -> "ready" })
            .put("scores", scoreJson(gaps))).toString()

    private fun scoreJson(scores: Map<String, Float>) = JSONObject().apply {
        scores.forEach { (name, score) ->
            if (name in EnvSoundRules.storedNames) compactEnvScore(score)?.let { put(name, it) }
        }
    }
}

// 向下保留三位小数，避免中断重跑时把略低于门槛的证据进位到门槛上。
internal fun compactEnvScore(score: Float): Double? = if (score in .001f..1f)
    score.toString().toBigDecimal().setScale(3, RoundingMode.DOWN).toDouble() else null
