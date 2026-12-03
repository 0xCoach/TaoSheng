package app.resound.voiceprint

import app.resound.data.TranscriptLineEntity
import app.resound.official.strategy.Metadata
import app.resound.official.strategy.sha256
import app.resound.official.strategy.validateBody
import org.junit.Assert.*
import org.junit.Test

class OwnerRecognition261Test {
    private val me = SpeakerIdentity.Candidate(0, "我", floatArrayOf(1f, 0f, 0f), threshold = 0.50f)
    private val other = SpeakerIdentity.Candidate(1, "其他", floatArrayOf(0f, 1f, 0f),
        templates = List(5) { floatArrayOf(0f, 1f, 0f) }, threshold = 0.50f)

    @Test fun normalizedOwnerStillRequiresRawFloorAndLeadOverOthers() {
        val candidates = listOf(me, other)
        val v = floatArrayOf(0.45f, 0f, 0.893f)
        assertNull(SpeakerIdentity.match(v, candidates).personId)
        assertEquals(0L, SpeakerIdentity.match(v, candidates, true).personId)
        assertNull(SpeakerIdentity.match(floatArrayOf(0.35f, 0f, 0.937f), candidates, true).personId)
        assertNull(SpeakerIdentity.match(floatArrayOf(0.72f, 0.69f, 0f), candidates, true).personId)
        assertEquals(1L, SpeakerIdentity.match(other.vector, candidates, true).personId)
        assertNull(SpeakerIdentity.match(v, listOf(me), true).personId)
    }

    @Test fun clearDurationOnlyChangesOwnerAndRollbackRestoresWholeLineDenominator() {
        fun result(first: FloatArray, start: Long, improved: Boolean): Long? {
            val candidates = listOf(me, other)
            val obs = listOf(WindowedVoiceprint.Observation(WindowedVoiceprint.Window(0, 3000),
                VoiceprintFeatureCache.Feature(first, 3000)))
            val line = TranscriptLineEntity(segmentId = 1, startAt = start, endAt = 6000, text = "", speakerTag = "0")
            val windows = WindowedVoiceprint.prepare(obs, candidates, improved)
            return WindowedVoiceprint.votePrepared(line, windows, candidates, improved).personId
        }
        assertEquals(0L, result(me.vector, 0, true))
        assertNull(result(me.vector, 1501, true))
        assertNull(result(other.vector, 0, true))
        assertNull(result(me.vector, 0, false))
    }

    @Test fun signedStrategySchemaAllowsBooleanRollbackOnly() {
        fun read(value: String): String? {
            val bytes = """{"schema":1,"version":"v1","prompts":{},"params":{},"switches":{"improveOwner":$value}}""".encodeToByteArray()
            val meta = Metadata("v1", 1, 1, "zh", bytes.sha256().toHexString())
            return validateBody("voiceprint", meta, bytes).switches["improveOwner"]?.content
        }
        assertEquals("false", read("false"))
        assertTrue(runCatching { read("\"false\"") }.isFailure)
    }
}
