package app.resound.capture

import app.resound.audio.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CaptureTailTest {
    private fun capture(count: Int, cause: Exception?, discard: Boolean = false,
                        profile: VadSensitivity = VadSensitivity.DEFAULT) = runBlocking {
        var written = 0
        var saved = false
        var flushes = 0
        val cutter = SpeechSegmenter(object : SpeechSegmenter.Sink {
            override fun begin(startSample: Long) = Unit
            override fun write(samples: ShortArray) { written += samples.size }
            override fun end(endSample: Long, keep: Boolean) { saved = keep }
        }, profile.minSpeechSamples)
        val vad = StreamingVad(profile) { _, _ -> 1f }
        val consume = StreamingVad.FrameConsumer { pcm, speech, _ -> cutter.accept(pcm, speech) }
        val events = flow<AudioEvent> {
            emit(AudioEvent.Frame(ShortArray(count) { 900 }))
            if (cause != null) throw cause
        }
        val error = runCatching {
            events.withCaptureTail({ discard }) { flushes++; vad.finish(consume) }
                .collect { vad.accept((it as AudioEvent.Frame).samples, consume) }
        }.exceptionOrNull()
        assertEquals(cause?.javaClass, error?.javaClass)
        if (discard) cutter.discard() else cutter.finish()
        Triple(saved, written, flushes)
    }

    @Test fun stopAndDisconnectCountOnlyRealTailSamplesTowardsOneSecond() {
        assertEquals(Triple(true, 16000, 1), capture(16000, CancellationException()))
        assertEquals(Triple(true, 16000, 1), capture(16000, AudioSourceException(AudioSourceException.Reason.Disconnected)))
        assertEquals(Triple(false, 15999, 1), capture(15999, null))
    }

    @Test fun phoneTailCountsRealSamplesAtHalfSecondWhenInterrupted() {
        val phone = liveCaptureSensitivity(InputKind.Phone)
        assertEquals(Triple(true, 8000, 1), capture(8000, CancellationException(), profile = phone))
        assertEquals(Triple(false, 7999, 1), capture(7999, CancellationException(), profile = phone))
    }

    @Test fun deletionAndFailedConsumerNeverFlushAgain() {
        assertEquals(Triple(false, 15872, 0), capture(16000, CancellationException(), discard = true))
        assertEquals(Triple(false, 15872, 0), capture(16000, IllegalStateException()))
    }
}
