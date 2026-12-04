package app.resound.capture

import org.junit.Assert.*
import org.junit.Test

class DraftCutterTest {
    private val output = mutableListOf<DraftCutter.Utterance>()
    private val drops = mutableListOf<String>()
    private val cutter = DraftCutter(output::add) { _, reason -> drops += reason }
    private var at = 10_000L

    private fun frame(ms: Int, speech: Boolean = false, playback: Boolean = false, value: Short = 1) {
        cutter.accept(ShortArray(ms * 16) { value }, speech, playback, at)
        at += ms
    }

    @Test fun cutsAtSevenHundredMsAndKeepsOnlyTwoHundredMsBeforeSpeech() {
        frame(300, value = 2)
        frame(400, speech = true, value = 3)
        frame(700, value = 4)
        val sentence = output.single()
        assertEquals(10_100L, sentence.startAt)
        assertEquals(10_700L, sentence.endAt)
        assertArrayEquals(ShortArray(600 * 16) { if (it < 200 * 16) 2 else 3 }, sentence.pcm)
    }

    @Test fun shortPauseStaysInSameSentence() {
        frame(400, speech = true)
        frame(699)
        assertTrue(output.isEmpty())
        frame(400, speech = true)
        frame(700)
        assertEquals(11_499L, output.single().endAt)
        assertEquals(1499 * 16, output.single().pcm.size)
    }

    @Test fun splitsContinuousSpeechMidFrameAndCarriesPreroll() {
        frame(200)
        frame(12_400, speech = true)
        assertEquals(22_200L, output.single().endAt)
        assertEquals(12_200 * 16, output.single().pcm.size)
        cutter.finish()
        assertEquals(22_000L, output.last().startAt)
        assertEquals(22_600L, output.last().endAt)
        assertEquals(600 * 16, output.last().pcm.size)
    }

    @Test fun ignoresPlaybackThatCoversMoreThanHalfOfOutput() {
        frame(300, speech = true, playback = true)
        frame(200, speech = true)
        frame(700)
        assertTrue(output.isEmpty())
        assertEquals(listOf("playback"), drops)
    }

    @Test fun discardClearsSpeechAndPreroll() {
        frame(600, speech = true)
        cutter.discard()
        cutter.finish()
        assertTrue(output.isEmpty())
        frame(400, speech = true)
        cutter.finish()
        assertEquals(10_600L, output.single().startAt)
    }

    @Test fun finishUsesVoicedSamplesAndTrimsTrailingSilence() {
        frame(399, speech = true)
        frame(200)
        cutter.finish()
        assertTrue(output.isEmpty())
        frame(400, speech = true)
        frame(200)
        cutter.finish()
        assertEquals(10_999L, output.single().endAt)
        assertEquals(400 * 16, output.single().pcm.size)
    }
}
