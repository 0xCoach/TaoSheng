package app.resound.voiceprint

import app.resound.data.SegmentEntity
import app.resound.data.TranscriptLineEntity
import app.resound.data.VoiceprintOtherEntity
import app.resound.voiceprint.WindowedVoiceprint.Observation

internal object OtherReferences {
    const val MANUAL = 12
    const val AUTO = 38
    const val MINIMUM = 5

    fun vectors(rows: List<VoiceprintOtherEntity>) = rows.mapNotNull { row ->
        try { VoiceprintMath.unit(VoiceprintMath.decode(row.vector)) }
        catch (_: IllegalArgumentException) { null }
    }

    fun enabled(candidates: List<SpeakerIdentity.Candidate>, anonymous: List<FloatArray>) =
        candidates.any { it.id == 0L } &&
            anonymous.size + candidates.sumOf { if (it.id == 0L) 0 else it.templates.size } >= MINIMUM

    data class Pick(val observation: Observation, val ownerScore: Float, val consistency: Float) {
        fun row(line: TranscriptLineEntity, source: String, now: Long) = VoiceprintOtherEntity(
            line.segmentId, VoiceprintAudio.groupKey(line), line.id, source, observation.window.start, now,
            VoiceprintMath.encode(requireNotNull(observation.feature?.vector)))
    }

    val order = compareBy<Pick> { it.ownerScore }.thenByDescending { it.consistency }.thenBy { it.observation.window.start }

    fun automatic(segment: SegmentEntity, lines: List<TranscriptLineEntity>, observations: List<Observation>,
                  me: SpeakerIdentity.Candidate): Pick? {
        if (segment.playbackMillis != 0L || segment.playbackDigest != 0 || segment.sourceId == "voice-input" ||
            lines.any { it.speakerManual || it.voiceInputJson != null || it.speakerTag?.startsWith("uncertain:") == true }) return null
        return pick(observations, me)
    }

    private fun full(obs: Observation) = obs.window.end - obs.window.start == WindowedVoiceprint.WINDOW_MILLIS

    /** 手动也须知道每个窗的有效性。缺缓存不能将未知窗当成静音。 */
    fun pick(observations: List<Observation>, me: SpeakerIdentity.Candidate? = null): Pick? {
        if (observations.any { it.feature == null }) return null
        val valid = observations.filter { it.feature?.vector != null }
        if (valid.isEmpty()) return null
        if (me != null && (valid.count(::full) < 2 || observations.any { full(it) && it.feature?.vector == null })) return null
        fun vector(obs: Observation) = requireNotNull(obs.feature?.vector)
        val center = try { VoiceprintMath.representative(valid.map(::vector)) }
            catch (_: IllegalArgumentException) { return null }
        val similarities = valid.associateWith { VoiceprintMath.cosine(vector(it), center) }
        val consistency = similarities.values.min()
        if (consistency < (if (me == null) 0.75f else 0.85f)) return null
        val score = if (me == null) 0f else valid.maxOf { SpeakerIdentity.score(vector(it), me.templates) }
        if (score > 0.20f) return null
        val best = valid.filter(::full).ifEmpty { valid }.maxBy { similarities.getValue(it) }
        return Pick(best, score, consistency)
    }
}
