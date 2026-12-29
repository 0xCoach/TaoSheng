package app.resound.transcribe.local

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CpuChunksTest {
    @Test fun limitsForHeadroomAndEnergy() {
        fun width(cores: Int = 8, spare: Int = 8, tight: Boolean = false, warm: Boolean = false,
            charging: Boolean = false, percent: Int = 70) = cpuCeiling(cores, spare, tight, warm, charging, percent)
        assertEquals(1, width(cores = 2))
        assertEquals(1, width(spare = 2))
        assertEquals(1, width(tight = true, charging = true))
        assertEquals(1, width(percent = 12))
        assertEquals(2, width(warm = true))
        assertEquals(3, width())
        assertEquals(4, width(charging = true))
        assertEquals(1, cpuStreams(3, 2))
        assertEquals(2, cpuStreams(4, 2))
        assertEquals(4, cpuStreams(4, 1))
    }

    @Test fun avoidsExtraWorkersWithoutBenefitOrAtHigherCpuCost() {
        val tuning = CpuTuning()
        val frames = IntArray(12) { 300 }
        assertEquals(1, tuning.choose(intArrayOf(40), 4))
        assertEquals(3, tuning.choose(frames, 4))
        tuning.observe(3, 3600, 3000, 8500)
        assertEquals(4, tuning.choose(frames, 4))
        assertEquals(3, tuning.choose(IntArray(9) { 300 }, 4))
        tuning.observe(4, 3600, 2500, 9000)
        assertEquals(3, tuning.choose(frames, 4))
    }

    @Test fun commitsInOrderAndStopsAtSavedPrefix() = runBlocking {
        val secondDone = CountDownLatch(1)
        val saved = mutableListOf<Int>()
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        decodeCpuChunks(2, 10, 2, stop::get, { 1 }, decode = { index ->
            if (index == 2) check(secondDone.await(3, TimeUnit.SECONDS))
            if (index == 3) secondDone.countDown()
            index
        }, commit = { index, value ->
            assertEquals(index, value)
            saved.add(value)
            if (index == 5) stop.set(true)
        })
        assertEquals(listOf(2, 3, 4, 5), saved)
    }

    @Test fun streamFailureDrainsWorkersBeforeSerialFallback() = runBlocking {
        val active = java.util.concurrent.atomic.AtomicInteger()
        val saved = mutableListOf<Int>()
        try {
            decodeCpuChunks(0, 8, 2, { false }, { 2 }, decode = { index ->
                active.incrementAndGet()
                try {
                    if (index == 3) throw IllegalStateException("decode")
                    index
                } finally { active.decrementAndGet() }
            }, commit = { _, value -> saved.add(value) })
            fail("失败应交回串行入口")
        } catch (e: CpuStreamFailure) {
            assertEquals(0, active.get())
            assertTrue(saved.size <= 3)
            assertEquals((0 until saved.size).toList(), saved)
        }
    }
}
