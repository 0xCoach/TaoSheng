package app.resound.voiceprint

import app.resound.data.SegmentEntity
import app.resound.data.TranscriptLineEntity
import app.resound.voiceprint.WindowedVoiceprint.Observation
import app.resound.voiceprint.WindowedVoiceprint.Window
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.sqrt

class OtherReferences295Test {
    private fun vector(x: Float, y: Float = 0f) = floatArrayOf(x, y, sqrt(1f - x*x - y*y))
    private val me = SpeakerIdentity.Candidate(0, "我", vector(1f), threshold = WindowedVoiceprint.SURE)
    private fun obs(start: Long, v: FloatArray?, duration: Long = 3000) =
        Observation(Window(start, start + duration), VoiceprintFeatureCache.Feature(v, duration))
    private val line = TranscriptLineEntity(1, 1, 0, 9000, "合成句", "0")
    private val segment = SegmentEntity(1, 0, 9000, "mic", "fixture", 1)

    @Test fun manualRequiresCoherenceAndPrefersFullWindowsOverCloserTail() {
        val first = obs(0, vector(0.1f))
        val next = obs(3000, vector(0.3f))
        val tail = obs(6000, vector(0.2f), 2000)
        val chosen = OtherReferences.pick(listOf(first, next, tail))!!.observation.window
        assertEquals(3000L, chosen.end - chosen.start)
        assertNull(OtherReferences.pick(listOf(obs(0, vector(0f)), obs(3000, vector(1f)))))
        assertNull(OtherReferences.pick(listOf(first, next.copy(feature = null))))
    }

    @Test fun automaticChecksEveryValidWindowAndRequiresTwoCompleteValidOnes() {
        val full = listOf(obs(0, vector(0.2f)), obs(3000, vector(0.1f)))
        fun pick(windows: List<Observation>) = OtherReferences.automatic(segment, listOf(line), windows, me)
        assertEquals(0.2f, pick(full)!!.ownerScore, 0.00001f)
        assertNull(pick(full + obs(6000, null)))
        assertNull(pick(full + obs(6000, vector(0.21f), 1600)))
        assertNull(pick(full.take(1)))
        assertNull(pick(full + obs(6000, vector(0f, 1f))))
        assertNull(OtherReferences.automatic(segment.copy(playbackMillis = 1), listOf(line), full, me))
        assertNull(OtherReferences.automatic(segment, listOf(line.copy(speakerManual = true)), full, me))
    }

    @Test fun syntheticCohort294ThresholdsAndLineVotes() {
        val observations = listOf(obs(0, vector(.45f)), obs(3000, vector(.60f, .45f)), obs(6000, vector(.51f)))
        val references = List(5) { vector(0f, 1f) }
        val candidates = listOf(me)
        fun votes(n: Int): List<Long?> {
            val refs = references.take(n)
            val enabled = OtherReferences.enabled(candidates, refs)
            val scores = WindowedVoiceprint.prepare(observations, candidates, enabled, refs)
            return (observations.map { line.copy(startAt = it.window.start, endAt = it.window.end) } + line)
                .map { WindowedVoiceprint.votePrepared(it, scores, candidates, enabled).personId }
        }
        assertEquals(listOf(null, 0L, 0L, null), votes(4))
        assertEquals(listOf(0L, null, 0L, null), votes(5))
        val thresholds = observations.map { obs ->
            SpeakerIdentity.ownerThreshold(references.map { VoiceprintMath.cosine(it, obs.feature!!.vector!!) })
        }
        assertArrayEquals(floatArrayOf(.40f, .65f, .40f), thresholds.toFloatArray(), .00001f)
        assertEquals(.8656854f, SpeakerIdentity.ownerThreshold(listOf(0f,.1f,.2f,.3f,.4f,.5f)), .00001f)
    }

    @Test fun namedAndAnonymousTogetherRaiseThresholdWithoutAddingCandidates() {
        val other = SpeakerIdentity.Candidate(1, "合成人物", vector(0f, 1f), threshold = .50f)
        val refs = List(4) { vector(0f, 1f) }
        val candidates = listOf(me, other)
        assertTrue(OtherReferences.enabled(candidates, refs))
        assertNull(SpeakerIdentity.match(vector(.60f, .45f), candidates, true, refs).personId)
        assertEquals(1L, SpeakerIdentity.match(other.vector, candidates, true, refs).personId)
        assertNull(SpeakerIdentity.match(other.vector, listOf(me), true, refs + listOf(other.vector)).personId)
    }
}
