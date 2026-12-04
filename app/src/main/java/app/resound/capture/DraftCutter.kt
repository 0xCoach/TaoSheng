package app.resound.capture

import app.resound.audio.AudioSource

/** 和正式切段共用 VAD 帧。仅在录音线程使用，跨越切点的帧按样本拆开。 */
internal class DraftCutter(
    private val emit: (Utterance) -> Unit,
    private val dropped: (Long, String) -> Unit = { _, _ -> },
) {
    data class Utterance(val startAt: Long, val endAt: Long, val pcm: ShortArray)

    private val samples = ShortArray(PRE_ROLL + MAX_SENTENCE)
    private val playbackFlags = BooleanArray(samples.size)
    private var size = 0
    private var preRoll = 0
    private var voiced = 0
    private var quiet = 0
    private var played = 0
    private var playedAtSpeech = 0
    private var endSize = 0
    private var startAt = 0L
    private var endAt = 0L

    fun accept(pcm: ShortArray, speech: Boolean, playback: Boolean, frameAt: Long) {
        var offset = 0
        while (offset < pcm.size) {
            if (voiced == 0) {
                if (!speech) {
                    val count = minOf(pcm.size - offset, PRE_ROLL)
                    keepTail(PRE_ROLL - count)
                    append(pcm, pcm.size - count, count, playback)
                    return
                }
                startAt = frameAt + millis(offset) - millis(size)
                preRoll = size
                played = (0 until size).count { playbackFlags[it] }
            }
            val untilQuiet = if (speech) Int.MAX_VALUE else END_QUIET - quiet
            val count = minOf(pcm.size - offset, preRoll + MAX_SENTENCE - size, untilQuiet)
            append(pcm, offset, count, playback)
            offset += count
            if (playback) played += count
            if (speech) {
                voiced += count
                quiet = 0
                endSize = size
                endAt = frameAt + millis(offset)
                playedAtSpeech = played
            } else quiet += count
            if (quiet == END_QUIET || size == preRoll + MAX_SENTENCE) {
                emitSentence()
                keepTail(PRE_ROLL)
                voiced = 0
                quiet = 0
            }
        }
    }

    fun finish() {
        emitSentence()
        reset()
    }

    fun discard() {
        if (voiced > 0) dropped(millis(endSize), "discarded")
        samples.fill(0)
        reset()
    }

    private fun reset() {
        size = 0
        voiced = 0
        quiet = 0
    }

    private fun emitSentence() {
        if (voiced == 0) return
        when {
            voiced < MIN_SPEECH -> dropped(millis(endSize), "short")
            playedAtSpeech * 2 > endSize -> dropped(millis(endSize), "playback")
            else -> emit(Utterance(startAt, endAt, samples.copyOf(endSize)))
        }
    }

    private fun keepTail(max: Int) {
        val count = minOf(max, size)
        samples.copyInto(samples, 0, size - count, size)
        playbackFlags.copyInto(playbackFlags, 0, size - count, size)
        size = count
    }

    private fun append(pcm: ShortArray, offset: Int, count: Int, playback: Boolean) {
        pcm.copyInto(samples, size, offset, offset + count)
        playbackFlags.fill(playback, size, size + count)
        size += count
    }

    private companion object {
        const val SAMPLES_PER_MS = AudioSource.SAMPLE_RATE / 1000
        const val PRE_ROLL = 200 * SAMPLES_PER_MS
        const val MIN_SPEECH = 400 * SAMPLES_PER_MS
        const val END_QUIET = 700 * SAMPLES_PER_MS
        const val MAX_SENTENCE = 12_000 * SAMPLES_PER_MS
        fun millis(samples: Int) = samples.toLong() / SAMPLES_PER_MS
    }
}
