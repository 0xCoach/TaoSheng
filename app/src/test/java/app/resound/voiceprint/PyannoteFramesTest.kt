package app.resound.voiceprint

import app.resound.capture.CaptureTuning.SAMPLE_RATE
import org.junit.Assert.*
import org.junit.Test
import java.nio.FloatBuffer

class PyannoteFramesTest {
    private fun classify(vararg blocks: Pair<Int, Int>): List<SpeakerTurns.Turn> {
        val scores = FloatBuffer.allocate(blocks.sumOf { it.second } * 7)
        for ((label, count) in blocks) repeat(count) {
            repeat(7) { scores.put(if (it == label) 0f else -1f) }
        }
        scores.rewind()
        return PyannoteFrames.turns(scores, 2 * SAMPLE_RATE)
    }

    @Test fun paddingKeepsAllSamplesAndPreservesTheFullWindowOutsideTheShortRange() {
        with(PyannoteFrames) {
            assertEquals(WINDOW, paddedSize(2 * SAMPLE_RATE - 1))
            assertEquals(5 * SAMPLE_RATE / 2, paddedSize(2 * SAMPLE_RATE))
            assertEquals(11 * SAMPLE_RATE / 2, paddedSize(5 * SAMPLE_RATE))
            assertEquals(WINDOW, paddedSize(5 * SAMPLE_RATE + 1))
            assertEquals(WINDOW, paddedSize(WINDOW))
        }
    }

    @Test fun overlappingVoicesStayUnassignedAndSpeakerNumbersFollowFirstAppearance() {
        val turns = classify(3 to 30, 5 to 10, 1 to 35, 0 to 40)
        assertEquals(listOf(0, null, 1), turns.map { it.speaker })
        assertEquals(0, turns.first().start)
        assertEquals(2 * SAMPLE_RATE, turns.last().end)
        assertTrue(turns.zipWithNext().all { (a, b) -> a.end == b.start })
    }

    @Test fun joinsBriefGapsBeforeDroppingShortDetectionsAndKeepsSilenceUnknown() {
        assertEquals(null, classify(0 to 120).single().speaker)
        assertEquals(0, classify(2 to 10, 0 to 6, 2 to 10, 0 to 80).single().speaker)
        assertEquals(null, classify(2 to 10, 0 to 30, 2 to 10, 0 to 50).single().speaker)
    }
}
