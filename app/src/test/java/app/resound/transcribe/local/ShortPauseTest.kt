package app.resound.transcribe.local

import com.k2fsa.sherpa.onnx.OfflineRecognizerResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ShortPauseTest {
    private fun clip(left: Int, pause: Int, right: Int) = FloatArray((left+pause+right)*16) {
        if (it in left*16 until (left+pause)*16) 0.001f else 0.1f
    }

    @Test fun onlySplitsWhenBothSidesFit() {
        assertEquals(84000, ShortPause.cut(clip(5000,500,5500)))
        assertNull(ShortPause.cut(clip(3000,500,3000)))
        assertNull(ShortPause.cut(clip(7000,500,4000)))
        assertNull(ShortPause.cut(clip(7200,400,7200)))
    }

    @Test fun leavesTheSameSpeechAloneWhenItIsAMeetingTail() {
        val pcm = clip(4600, 600, 4700)
        assertNotNull(ShortPause.cut(pcm, 1))
        assertNull(ShortPause.cut(pcm, 2))
    }

    @Test fun noForcedCutAtBriefBreakOrInContinuousSpeech() {
        assertNull(ShortPause.cut(clip(5500,180,5500)))
        assertNull(ShortPause.cut(clip(5500,0,5500)))
        assertNull(ShortPause.cut(FloatArray(160000)))
        assertNull(ShortPause.cut(clip(0,4000,5000)))
    }

    private fun result(word: String) = OfflineRecognizerResult(word,arrayOf(word),
        floatArrayOf(0.1f),"zh","","",floatArrayOf())

    @Test fun accountsForEverySampleAndShiftsTimeFromActualCut() = runBlocking {
        val pcm = clip(5000,500,5500)
        val calls = mutableListOf<FloatArray>()
        val joined = decodeShortPair(pcm,ShortPause.cut(pcm)!!) {
            calls.add(it)
            result(if(calls.size == 1) "早" else "安")
        }!!
        assertArrayEquals(pcm, calls[0] + calls[1], 0f)
        assertEquals("早安",joined.text)
        assertArrayEquals(floatArrayOf(0.1f,5.35f), joined.timestamps,0.0001f)
    }

    @Test fun emptyOrFailedSecondHalfDoesNotCommitFirstHalf() = runBlocking {
        val pcm = clip(5000,500,5500)
        for (throws in listOf(false,true)) {
            var calls = 0
            val pair = tryShortOrBase(short = {
                decodeShortPair(pcm,84000) {
                    if (++calls == 1) result("早") else if (throws) error("failure") else result("")
                }
            }, disable = {}, base = { null })
            assertNull(pair)
            assertEquals(2,calls)
        }
    }

    @Test fun onlyTrailingPunctuationCanExceedAudioDuration() = runBlocking {
        val pcm = clip(5000, 500, 5500)
        fun padded(tail: String) = result("字$tail").copy(
            tokens = arrayOf("字", tail), timestamps = floatArrayOf(1f, 7.92f))
        val joined = decodeShortPair(pcm, 84000) { padded("。") }!!
        assertEquals("字。字。", joined.text)
        assertArrayEquals(floatArrayOf(1f, 1f, 6.25f, 6.25f), joined.timestamps, 0.0001f)
        assertNull(decodeShortPair(pcm, 84000) { padded("词") })
    }
}
