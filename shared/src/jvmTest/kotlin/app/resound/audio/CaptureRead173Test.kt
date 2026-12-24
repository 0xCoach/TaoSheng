package app.resound.audio

import org.junit.Assert.*
import org.junit.Test

class CaptureRead173Test {
    @Test fun onlyVisibleWaveformKeepsShortReads() {
        assertEquals(20, CaptureReadPolicy.durationMillis(screenInteractive = true, levelObserved = true))
        assertEquals(240, CaptureReadPolicy.durationMillis(screenInteractive = false, levelObserved = true))
        assertEquals(240, CaptureReadPolicy.durationMillis(screenInteractive = true, levelObserved = false))
        for (rate in listOf(8000, 16000, 44100, 48000)) for (channels in 1..2) {
            assertEquals(maxOf(960, rate * channels / 50), CaptureReadPolicy.samples(rate, channels, 20)) // 与改前读取长度相同
            assertEquals(maxOf(960, rate * channels * 240 / 1000), CaptureReadPolicy.samples(rate, channels, 240))
        }
    }

    @Test fun firstFrameIncludesConverterRemainderAndIsIndependentOfReadSize() {
        fun times(ms: Int): List<Long> {
            var now = 1_000_000L
            val clock = PcmBatchClock(16000, 1) { now }
            var pending = 0
            return buildList {
                repeat(12_000 / ms) {
                    now += ms
                    val n = ms * 16
                    clock.readCompleted(n)
                    pending += n
                    while (pending >= 480) { add(clock.nextFrame(480)); pending -= 480 }
                }
            }
        }
        val interactive = times(60)
        assertEquals(times(240), interactive)
        assertEquals(1_000_000L, interactive.first())
        assertEquals(1_000_000L + (interactive.size - 1) * 30, interactive.last())
    }

    @Test fun clockResetsForRouteAndIgnoresSmallWallClockJumps() {
        var now = 200L
        val clock = PcmBatchClock(48000, 2) { now }
        clock.readCompleted(19200)
        assertEquals(0L, clock.nextFrame(480))
        now = 4_000L
        assertFalse(clock.readCompleted(1920))
        assertEquals(30L, clock.nextFrame(480))
        clock.reset()
        clock.readCompleted(1920)
        assertEquals(3980L, clock.nextFrame(480))
    }

    /** 卡 372：后台被暂停 7 小时，恢复后马上回到正确时间，之后不再反复对时 */
    @Test fun lostAudioReanchorsTheClockOnce() {
        val batch = 3840; val base = 1_700_000_000_000L; val frozen = 7 * 3_600_000L
        var now = base
        val clock = PcmBatchClock(16000, 1) { now }
        fun read(): Boolean { now += 240; return clock.readCompleted(batch).also { if (!it) clock.nextFrame(batch) } }
        repeat(100) { assertFalse(read()) }
        now += frozen
        assertTrue(read())
        assertEquals(frozen, clock.lastDriftMillis)
        assertEquals(now - 240, clock.nextFrame(batch))
        // 缓冲里积着的约 1 秒会很快读完，不算又一次偏差
        repeat(4) { assertFalse(clock.readCompleted(batch)); clock.nextFrame(batch) }
        repeat(100) { assertFalse(read()) }
        now -= 3_600_000 // 手机时间被调早
        assertTrue(read())
        assertEquals(now - 240, clock.nextFrame(batch))
    }

    /** 每次只少收一点，累计起来也会对回来，误差始终在几秒内 */
    @Test fun smallLossesNeverAddUp() {
        var now = 0L
        val clock = PcmBatchClock(48000, 2) { now }
        var again = 0
        repeat(2_000) {
            now += 240 + 50
            if (clock.readCompleted(23_040)) again++
            assertTrue(now - 240 - clock.nextFrame(3_840) in 0..PcmBatchClock.DRIFT_LIMIT_MS)
        }
        assertTrue(again in 15..20)
    }
}
