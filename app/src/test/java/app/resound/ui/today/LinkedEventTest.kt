package app.resound.ui.today

import app.resound.digest.MemoryEvent
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LinkedEventTest {
    private val day = LocalDate.of(2026, 1, 1)
    private val midnight = day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val event = MemoryEvent(1L, midnight - 60_000, midnight + 120_000, "闲聊", "跨年",
        "", emptyList(), emptyList(), null, null, null, false, emptyList())

    @Test fun previousDayOpensById() = runBlocking {
        val result = linkedEvent(listOf(1L), emptyList()) { assertEquals(1L, it); event }
        assertSame(event, result)
        assertEquals("已整理成前一天的「跨年」", linkTitle(requireNotNull(result), day))
    }

    @Test fun unavailableLinkFallsThroughToToday() = runBlocking {
        val today = event.copy(id = 2L, startAt = midnight)
        val result = linkedEvent(listOf(1L, 2L), listOf(today)) { assertEquals(1L, it); null }
        assertSame(today, result)
        assertEquals("已整理成「跨年」", linkTitle(today, day))
        assertNull(linkedEvent(listOf(1L), emptyList()) { null })
    }
}
