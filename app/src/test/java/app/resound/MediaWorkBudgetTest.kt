package app.resound

import org.junit.Assert.*
import org.junit.Test

class MediaWorkBudgetTest {
    @Test fun asrPressureUsesItsOwnHeapAndExpiresOrEndsAtDisconnect() {
        val pressure = RemotePressure()
        pressure.observe(90, 100, 0)
        pressure.observe(71, 100, 10)
        assertTrue(pressure.active(60_000))
        assertFalse(pressure.active(90_010))
        pressure.observe(80, 100, 90_020)
        assertFalse(pressure.active(90_021))
        pressure.observe(90, 100, 91_000)
        pressure.clear()
        assertFalse(pressure.active(91_001))
    }

    @Test fun heapPressureMustSubsideBeforeResuming() {
        assertFalse(MediaWorkBudget.limit(80, 100, false))
        assertTrue(MediaWorkBudget.limit(85, 100, false))
        assertTrue(MediaWorkBudget.limit(80, 100, true))
        assertFalse(MediaWorkBudget.limit(69, 100, true))
    }
}
