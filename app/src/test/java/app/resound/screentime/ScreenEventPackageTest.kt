package app.resound.screentime

import org.junit.Assert.*
import org.junit.Test

class ScreenEventPackageTest {
    @Test fun lockAndPowerEventsSurviveMissingPackageWithoutCreatingAnApp() {
        for (type in listOf(15,16,17,18,26,27)) assertEquals("", AndroidScreenEventSource.eventPackage(type, null))
        assertNull(AndroidScreenEventSource.eventPackage(1, null))
        assertEquals("player", AndroidScreenEventSource.eventPackage(1, "player"))
    }
}
