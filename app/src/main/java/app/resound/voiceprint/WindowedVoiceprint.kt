package app.resound.voiceprint

import app.resound.diagnostics.FailureNotes

import app.resound.data.TranscriptLineEntity
import app.resound.data.VoiceprintSampleEntity

/** 卡 044：连续时间窗，绝不把不相邻的语音拼成一个说话人。 */
internal object WindowedVoiceprint {
    const val WINDOW_MILLIS = 3_000L
    const val MIN_MILLIS = 1_500L
    const val SURE = 0.50f
    const val VOTE = 0.75f
    const val OUTLIER = 0.45f
    const val AUTO_SCORE = 0.85f
    const val AUTO_MILLIS = 2_000L

    data class Window(val start: Long, val end: Long)
    data class Observation(val window: Window, val feature: VoiceprintFeatureCache.Feature?)

    fun windows(start: Long, end: Long, lines: List<TranscriptLineEntity>): List<Window> {
        val merged = mutableListOf<Window>()
        for (line in lines.sortedBy { it.startAt }) {
            val a = line.startAt.coerceIn(start, end)
            val b = line.endAt.coerceIn(start, end)
            if (b <= a) continue
            val last = merged.lastOrNull()
            if (last != null && a <= last.end) merged[merged.lastIndex] = last.copy(end = maxOf(b, last.end))
            else merged += Window(a, b)
        }
        return merged.flatMap { span ->
            generateSequence(span.start) { (it + WINDOW_MILLIS).takeIf { next -> next < span.end } }
                .map { Window(it, minOf(it + WINDOW_MILLIS, span.end)) }.toList()
        }
    }

    internal data class ScoredWindow(val window: Window, val match: SpeakerIdentity.Match, val clear: Boolean)

    /** 同一组只准备一次。所有候选共用已提取的窗向量，归一化只复用已有的模板余弦。 */
    fun prepare(observations: List<Observation>, candidates: List<SpeakerIdentity.Candidate>,
                improveOwner: Boolean, anonymous: List<FloatArray> = emptyList()): List<ScoredWindow> {
        val vectors = observations.mapNotNull { it.feature?.vector }
        val center = if (improveOwner && vectors.size >= 2) {
            // 相反方向的向量可能抵消，中心不可定义时保留有效窗。
            try { VoiceprintMath.representative(vectors) } catch (_: IllegalArgumentException) { null }
        } else null
        return observations.mapNotNull { obs ->
            obs.feature?.vector?.let { vector ->
                val clear = center == null || VoiceprintMath.cosine(vector, center) >= 0.60f
                ScoredWindow(obs.window, SpeakerIdentity.match(vector, candidates, improveOwner, anonymous), clear)
            }
        }
    }

    fun vote(line: TranscriptLineEntity, observations: List<Observation>, candidates: List<SpeakerIdentity.Candidate>): SpeakerIdentity.Match =
        votePrepared(line, prepare(observations, candidates, false), candidates, false)

    fun votePrepared(line: TranscriptLineEntity, windows: List<ScoredWindow>,
                     candidates: List<SpeakerIdentity.Candidate>, improveOwner: Boolean): SpeakerIdentity.Match {
        val total = (line.endAt - line.startAt).coerceAtLeast(1).toDouble()
        val votes = mutableMapOf<Long, Double>()
        val scores = mutableMapOf<Long, Double>()
        val names = mutableMapOf<Long, String>()
        var meScore = 0.0
        var measured = 0.0
        var clearMillis = 0.0
        for ((window, match, clear) in windows) {
            val overlap = (minOf(line.endAt, window.end) - maxOf(line.startAt, window.start)).coerceAtLeast(0).toDouble()
            if (overlap == 0.0) continue
            measured += overlap
            if (clear) clearMillis += overlap
            if (candidates.size == 1 && candidates.single().id == 0L) meScore += (match.score ?: 0f) * overlap
            match.personId?.let { id ->
                if (id != 0L || clear) {
                    votes[id] = (votes[id] ?: 0.0) + overlap
                    scores[id] = (scores[id] ?: 0.0) + (match.score ?: 0f) * overlap
                    names[id] = requireNotNull(match.name)
                }
            }
        }
        val best = votes.filter { (id, duration) ->
            if (improveOwner && id == 0L) clearMillis >= MIN_MILLIS && duration / clearMillis >= VOTE
            else duration / total >= VOTE
        }.let { accepted ->
            // 负责人与他人同时达标（嘈杂窗多数投给他人时可能发生）：按实际投票时长取多者，不偏向负责人，避免把别人的话记成我的。
            accepted.maxByOrNull { it.value }?.key
        }
        if (best != null)
            return SpeakerIdentity.Match(best, names[best], (scores.getValue(best) / votes.getValue(best)).toFloat())
        return SpeakerIdentity.Match(null, null, if (measured > 0 && candidates.size == 1 && candidates.single().id == 0L)
            (meScore / total).toFloat().coerceAtMost(SURE - 0.001f) else null)
    }

    /** 自动样本不参与身份中心，切断自学习反馈。人工离群通过 sampleHealth 标记，保留多种录音条件，绝不删除。 */
    fun trusted(samples: List<VoiceprintSampleEntity>): List<VoiceprintSampleEntity> {
        val manual = samples.filter { it.source != "auto" && it.source != "line-review" }.filter {
            runCatching { VoiceprintMath.unit(VoiceprintMath.decode(it.vector)) }.onFailure {
                FailureNotes.record("voiceprint/WindowedVoiceprint.kt:66", it)
            }.isSuccess
        }
        return manual
    }

    /** 只为“我”选择设备样本；调用方先排除待判定片段，避免自己匹配自己。 */
    fun forInput(samples: List<VoiceprintSampleEntity>, sourceId: String, sources: Map<Long, String?>): List<VoiceprintSampleEntity> {
        val manual = trusted(samples)
        val same = manual.filter { sources[it.id] == sourceId }
        return if (same.size >= 3 && same.sumOf { it.durationMillis } >= 30_000) same else manual
    }

    fun autoSample(observations: List<Observation>, candidates: List<SpeakerIdentity.Candidate>): VoiceprintFeatureCache.Feature? {
        // 整组各有效窗一致才允许取其中一窗；这只是单人代理证据，不是分离重叠人声。
        if (observations.isEmpty() || observations.any { it.feature?.vector == null }) return null
        val features = observations.map { requireNotNull(it.feature) }
        if (features.any { SpeakerIdentity.match(it.vector, candidates).let { m -> m.personId != 0L || (m.score ?: 0f) < AUTO_SCORE } }) return null
        val center = VoiceprintMath.representative(features.map { requireNotNull(it.vector) })
        if (features.any { VoiceprintMath.cosine(requireNotNull(it.vector), center) < AUTO_SCORE }) return null
        return features.firstOrNull { it.durationMillis >= AUTO_MILLIS }
    }
}
