package app.resound.voiceprint

import app.resound.capture.CaptureTuning.SAMPLE_RATE
import org.junit.Assert.*
import org.junit.Test

class DiarizationPolicyTest {
    @Test fun aSingleWindowReusesTheCurrentModelAndShortDialoguesStayDense() {
        with(DiarizationPolicy) {
            assertEquals(WIDE, shift(10 * SAMPLE_RATE, -1, WIDE), 0f)
            assertEquals(DENSE, shift(10 * SAMPLE_RATE + 1, -1, WIDE), 0f)
            assertEquals(DENSE, shift(30 * SAMPLE_RATE, -1, WIDE), 0f)
            assertEquals(WIDE, shift(30 * SAMPLE_RATE + 1, -1, DENSE), 0f)
        }
    }

    @Test fun manualCountsAlwaysKeepDenseSegmentationAndAutoDoesNotSkipInterruptions() {
        with(DiarizationPolicy) {
            assertEquals(DENSE, shift(120 * SAMPLE_RATE, 2, WIDE), 0f)
            assertEquals(DENSE, shift(5 * SAMPLE_RATE, 2, WIDE), 0f)
            assertFalse(SpeakerPrecheck.ENABLED)
        }
    }

    @Test fun leaveCpuTimeForRecordingOnBothSmallAndLargeDevices() {
        assertEquals(listOf(1, 1, 2, 2), listOf(1, 2, 4, 8).map(DiarizationPolicy::threads))
    }
}
