package app.resound

import org.junit.Assert.*
import org.junit.Test

class MediaWorkBudgetTest {
    @Test fun heapPressureMustSubsideBeforeResuming() {
        assertFalse(MediaWorkBudget.limit(80, 100, false))
        assertTrue(MediaWorkBudget.limit(85, 100, false))
        assertTrue(MediaWorkBudget.limit(80, 100, true))
        assertFalse(MediaWorkBudget.limit(69, 100, true))
    }
}
