package app.resound.voiceprint

import kotlin.math.sqrt

/** 相似度不是概率。第一候选必须过阈值，并与第二候选拉开差距才命名。 */
object SpeakerIdentity {
    data class Candidate(val id: Long, val name: String, val vector: FloatArray,
        val templates: List<FloatArray> = listOf(vector), val threshold: Float = VoiceprintThresholds.SURE)
    data class Match(val personId: Long?, val name: String?, val score: Float?)
    fun score(vector: FloatArray, templates: List<FloatArray>) =
        templates.map { VoiceprintMath.cosine(vector, it) }.sortedDescending().take(3).average().toFloat()

    internal fun ownerThreshold(reference: List<Float>): Float {
        val top = reference.sortedDescending().take(OtherReferences.MINIMUM)
        val mean = top.average()
        val deviation = sqrt(top.sumOf { (it - mean) * (it - mean) } / top.size)
        return maxOf(0.40, mean + 4.0 * maxOf(0.05, deviation)).toFloat()
    }

    fun match(vector: FloatArray?, candidates: List<Candidate>, normalizeOwner: Boolean = false,
              anonymous: List<FloatArray> = emptyList()): Match {
        if (vector == null) return Match(null, null, null)
        val reference = mutableListOf<Float>()
        val ranked = candidates.map { candidate ->
            val scores = candidate.templates.map { VoiceprintMath.cosine(vector, it) }.sortedDescending()
            if (normalizeOwner && candidate.id != 0L) reference.addAll(scores.take(5))
            candidate to scores.take(3).average().toFloat()
        }.sortedByDescending { it.second }
        val first = ranked.firstOrNull() ?: return Match(null, null, null)
        val threshold = if (normalizeOwner && first.first.id == 0L &&
            reference.size + anonymous.size >= OtherReferences.MINIMUM) {
            anonymous.mapTo(reference) { VoiceprintMath.cosine(vector, it) }
            ownerThreshold(reference)
        } else first.first.threshold
        if (first.second < threshold || (ranked.size > 1 && first.second - ranked[1].second < 0.08f))
            return Match(null, null, first.second.takeIf { candidates.size == 1 && candidates[0].id == 0L })
        return Match(first.first.id, first.first.name, first.second)
    }
}
