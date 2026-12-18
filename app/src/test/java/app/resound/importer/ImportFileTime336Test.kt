package app.resound.importer

import java.time.Instant
import java.time.ZoneId
import kotlinx.datetime.TimeZone
import org.junit.Assert.*
import org.junit.Test

class ImportFileTime336Test {
    private val utc = ZoneId.of("UTC")
    private fun at(iso: String) = Instant.parse(iso).toEpochMilli()

    @Test fun explicitOffsetWinsAcrossDateBoundaryAndDoesNotPolluteCaller() {
        val name = "20261217_001010.123+0800_in_+8613800138000_李四.oga"
        val expected = at("2026-12-16T16:10:10.123Z")
        val call = CallFileNames.parse(name, null, null, 1234, TimeZone.UTC)
        assertEquals(expected, call.startAt)
        assertEquals("13800138000", call.number)
        assertEquals("李四", call.name)
        assertEquals(CallDirection.Incoming, call.direction)
        for (isCall in listOf(false, true)) {
            val info = importInfo(name, 1234, null, null, isCall, zone = utc)
            assertEquals(expected, info.suggestedStartAt)
            assertFalse(info.startEstimated)
        }
    }

    @Test fun fractionRequiresSecondsAndLocalTimesMustBeUnambiguous() {
        val zone = ZoneId.of("America/New_York")
        assertEquals(at("2026-12-17T20:00:10.100Z"), fileStart("2026-12-17 15:00:10.1.wav", zone))
        assertEquals(at("2026-12-17T20:00:00Z"), fileStart("20261217_1500-05:00.wav", utc))
        assertEquals(at("2026-12-17T15:00:10Z"), fileStart("20261217_150010.3gp", utc))
        assertNull(fileStart("20260308_023000.wav", zone))
        assertNull(fileStart("20261101_013000.wav", zone))
        assertEquals(at("2026-11-01T06:30:00Z"), fileStart("20261101_013000-0500.wav", zone))
    }

    @Test fun incompleteInvalidOrAmbiguousNamesDoNotBecomeMidnight() {
        for (file in listOf("19700101_000000Z", "2026-12-17", "2026年12月17日", "20261217_1500.123", "20261217_150010.1234",
            "20261217_150010+2400", "20260230_150010Z", "20261217_1500_20261217_1600",
            "+8613800138000", "1796999999000", "261217_150010")) {
            for (call in listOf(false, true)) {
                assertNull(file, importInfo("$file.oga", 1000, 0L, 0L, call, fallback = 0L).suggestedStartAt)
            }
        }
        val clock = at("2026-12-17T15:01:00Z")
        val estimate = importInfo("2026-12-17.oga", 60_000, null, clock, true)
        assertTrue(estimate.startEstimated)
        assertFalse(estimate.atReception(clock + 1000).importTime)
        assertEquals(clock - 60_000, estimate.suggestedStartAt)
        assertEquals(at("2026-12-17T00:00:00Z"), fileStart("20261217_000000Z.oga", utc))
    }
}
