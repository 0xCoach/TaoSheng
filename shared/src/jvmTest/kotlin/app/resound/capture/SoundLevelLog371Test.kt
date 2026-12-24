package app.resound.capture

import org.junit.Assert.*
import org.junit.Test

class SoundLevelLog371Test {
    @Test fun quietAndNormalSoundAreToldApartAndEachWindowStartsFresh() {
        val meter = SoundLevelMeter()
        assertNull(meter.take())
        repeat(600) { meter.accept("Phone", 16_000, 0.0005f, 0.002f, false) }
        assertEquals(SoundLevel("Phone", -66, -66, 0, 0, 600), meter.take())
        repeat(300) { meter.accept("Phone", 16_000, 0.1f, 0.002f, true); meter.accept("Phone", 16_000, 0f, 0.002f, false) }
        assertEquals(SoundLevel("Phone", -23, -20, 50, 300, 600), meter.take())
        meter.accept("Phone", 16_000, 0f, 0.002f, false)
        assertEquals(SoundLevel("Phone", -100, -100, 0, 0, 1), meter.take())
        assertNull(meter.take())
    }

    @Test fun reportKeepsOneLinePerHourAndMarksGaps() {
        val level = SoundLevel("Phone", -66, -40, 3, 2, 600)
        assertEquals(level, SoundLevel.decode(level.encode()))
        assertNull(SoundLevel.decode("")); assertNull(SoundLevel.decode("Phone,a,1,1,1,1"))
        val lines = SoundLevelReport.lines(listOf(SoundLevelReport.Row("12-24 08", "04", level),
            SoundLevelReport.Row("12-24 08", "14", level.copy(seconds = 120)), SoundLevelReport.Row("12-24 09", "04", null)))
        assertEquals(listOf("12-24 08时 Phone 04=-66/-40/3%/2s 14=-66/-40/3%/2s(120s)", "12-24 09时 没有收音 04"), lines)
        assertFalse(lines.any { Regex("[0-9]{13}").containsMatchIn(it) })
    }
}
