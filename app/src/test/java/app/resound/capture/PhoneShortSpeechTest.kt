package app.resound.capture

import app.resound.audio.InputKind
import app.resound.audio.VadSensitivity
import org.junit.Assert.*
import org.junit.Test

class PhoneShortSpeechTest {
    @Test fun onlyPhoneCaptureChangesItsMinimum() {
        assertEquals(VadSensitivity.DEFAULT.copy(minSpeechSamples = 8_000), liveCaptureSensitivity(InputKind.Phone))
        for (kind in InputKind.entries.filterNot { it == InputKind.Phone }) {
            assertEquals(VadSensitivity.forInput(kind), liveCaptureSensitivity(kind))
        }
    }

    @Test fun onlyVoicedSamplesCountTowardsConfirmationAndSaving() {
        val sink = object : SpeechSegmenter.Sink {
            var confirmations = 0
            val decisions = mutableListOf<Boolean>()
            override fun begin(startSample: Long) {}
            override fun write(samples: ShortArray) {}
            override fun confirmed() { confirmations++ }
            override fun end(endSample: Long, keep: Boolean) { decisions += keep }
        }
        val cutter = SpeechSegmenter(sink, liveCaptureSensitivity(InputKind.Phone).minSpeechSamples)
        cutter.accept(ShortArray(16_000), false)
        cutter.accept(ShortArray(7_999), true)
        cutter.accept(ShortArray(32_000), false)
        assertEquals(0, sink.confirmations)
        assertEquals(listOf(false), sink.decisions)

        cutter.accept(ShortArray(4_000), true)
        cutter.accept(ShortArray(8_000), false)
        cutter.accept(ShortArray(4_000), true)
        assertEquals(1, sink.confirmations)
        cutter.finish()
        assertEquals(listOf(false, true), sink.decisions)
    }
}
