package app.resound.transcribe.local

import org.junit.Assert.*
import org.junit.Test

class DiarizationProgressTest {
    @Test fun retainsFirstAndLastAndCoalescesUpdatesByTimeAndPercentage() {
        val progress = DiarizationProgress()
        assertTrue(progress.shouldSend(1, 300, 0))
        assertFalse(progress.shouldSend(2, 300, 250))
        assertTrue(progress.shouldSend(3, 300, 251))
        assertFalse(progress.shouldSend(299, 300, 300))
        assertTrue(progress.shouldSend(300, 300, 301))
        assertFalse(progress.shouldSend(300, 300, 600))
        assertTrue(DiarizationProgress().shouldSend(1, 1, 0))
    }
}
