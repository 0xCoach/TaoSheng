package app.resound.envsound

import org.junit.Assert.*
import org.junit.Test

class TinyAudibilityTest {
    private val cry = TinyHit("Baby cry, infant cry", .97f, 0, 48000)
    private fun audio(level: Int = 1600, n: Int = 96000): EnvSoundGaps.Result {
        val pcm = ShortArray(n) { (if (it % 2 == 0) level else -level).toShort() }
        return EnvSoundGaps.extract(pcm, listOf(pcm.indices))
    }

    @Test fun loudnessAndAlignmentMatterEvenWithHighConfidence() {
        fun check(raw: TinyHit, input: EnvSoundGaps.Result) =
            TinyAudibility.select(listOf(raw), listOf(cry), input)
        assertNull(check(cry, audio(32)))
        assertNull(check(cry, audio(480))) // 接近稳定底噪
        assertNull(check(cry.copy(score = .94f), audio()))
        assertNull(check(cry.copy(start = 96000, end = 144000), audio(n = 144000)))
        val quiet = audio(32)
        quiet.pcm.fill(600, 0, 8000)
        assertEquals(1600, check(cry, quiet)?.start)
    }

    @Test fun shortFragmentsCannotFormAContinuousSound() {
        val pcm = ShortArray(96000) { 1600 }
        val chopped = EnvSoundGaps.extract(pcm, List(8) { it * 12000 until it * 12000 + 8000 })
        assertTrue(chopped.pcm.size >= EnvSoundGaps.MIN_SAMPLES)
        assertNull(TinyAudibility.select(listOf(cry), listOf(cry), chopped))
    }

    @Test fun sustainedSoundsNeedDistinctNeighbourAndOnlyStrongestIsKept() {
        for (key in listOf("Water", "Train", "Vehicle", "Typing", "Music")) {
            val a = cry.copy(key = key)
            val b = a.copy(start = 48000, end = 96000, score = .85f)
            val gaps = listOf(a, cry.copy(score = .91f))
            assertNull(TinyAudibility.select(listOf(a, a), gaps, audio()))
            val input = audio()
            input.pcm.fill(0, 6400, 8000)
            val sound = TinyAudibility.select(listOf(a, b, cry), gaps, input)
            assertEquals(key, sound?.key)
            assertEquals(1600, sound?.start)
        }
    }

    @Test fun thirtySecondSamplingRetainsOriginalOffsets() {
        val x = audio(n = 16000 * 61)
        val last = x.slices.last()
        assertEquals(16000 * 60 - 1600, last.source)
        val raw = cry.copy(start = last.source, end = last.source + 16000)
        val tail = cry.copy(start = last.offset, end = x.pcm.size)
        assertEquals(last.source, TinyAudibility.select(listOf(raw), listOf(tail), x)?.start)
    }
}
