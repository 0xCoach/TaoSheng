package app.resound.capture

import app.resound.audio.PlaybackSource

/** 纯 Kotlin，保留精确的 1 秒前滚；五分钟硬切保留一秒重叠，不丢样本。 */
class SpeechSegmenter(private val sink: Sink, private val minSpeechSamples: Int = CaptureTuning.MIN_SPEECH_SAMPLES) {
    init { require(minSpeechSamples > 0) }
    interface Sink {
        fun begin(startSample: Long)
        fun write(samples: ShortArray)
        /** 同步写入 PCM 源区间。完整帧、切段边界和写入后都不能持有原缓冲。 */
        fun write(samples: ShortArray, offset: Int, count: Int) {
            write(if (offset == 0 && count == samples.size) samples else samples.copyOfRange(offset, offset + count))
        }
        fun confirmed() {}
        fun playback(samples: Long) {}
        fun speakerRange(fromSample: Long, untilSample: Long) {}
        fun speakerRange(fromSample: Long, untilSample: Long, source: PlaybackSource) = speakerRange(fromSample, untilSample)
        fun end(endSample: Long, keep: Boolean)
    }
    private val preRoll = PreRoll()
    private var playbackSamples = 0L
    private var newSamples = 0L
    private var continuationSegment = false
    private var trailingSpeech = 0
    private var confirmed = false
    private var cursor = 0L
    private var start = 0L
    private var voiced = 0
    private var silence = 0
    var active = false
        private set

    fun accept(pcm: ShortArray, speech: Boolean, playback: Boolean = false) =
        accept(pcm, speech, PlaybackSource.Unknown.takeIf { playback })

    fun accept(pcm: ShortArray, speech: Boolean, playbackSource: PlaybackSource?) {
        require(pcm.isNotEmpty())
        if (!active && speech) {
            start = cursor - preRoll.size
            active = true
            sink.begin(start)
            if (preRoll.size > 0) sink.write(preRoll.audio())
            reportPreRoll()
            sink.playback(playbackSamples)
            preRoll.clear()
        }
        if (!active) {
            preRoll.append(pcm, 0, pcm.size, playbackSource)
            cursor += pcm.size
            return
        }
        var offset = 0
        while (offset < pcm.size) {
            val room = (CaptureTuning.MAX_SEGMENT_SAMPLES - (cursor - start)).toInt()
            val untilSilence = if (speech) Int.MAX_VALUE else CaptureTuning.END_SILENCE_SAMPLES - silence
            val count = minOf(pcm.size - offset, room, untilSilence)
            sink.write(pcm, offset, count)
            newSamples += count
            if (playbackSource != null) {
                playbackSamples += count
                sink.speakerRange(cursor, cursor + count, playbackSource)
            }
            sink.playback(playbackSamples)
            trailingSpeech = if (speech) (trailingSpeech + count).coerceAtMost(CaptureTuning.PRE_ROLL_SAMPLES) else 0
            preRoll.append(pcm, offset, count, playbackSource)
            cursor += count
            offset += count
            if (speech) {
                voiced += count
                if (!confirmed && voiced >= minSpeechSamples) { sink.confirmed(); confirmed = true }
                silence = 0
            } else silence += count
            if (cursor - start == CaptureTuning.MAX_SEGMENT_SAMPLES.toLong() || silence == CaptureTuning.END_SILENCE_SAMPLES) {
                val continuation = silence < CaptureTuning.END_SILENCE_SAMPLES
                val tailSpeech = trailingSpeech
                closeSegment(clearHistory = false)
                if (continuation && (speech || offset < pcm.size)) {
                    start = cursor - preRoll.size
                    active = true
                    continuationSegment = true
                    voiced = tailSpeech
                    sink.begin(start)
                    sink.write(preRoll.audio())
                    reportPreRoll()
                    sink.playback(playbackSamples)
                } else if (offset < pcm.size) {
                    preRoll.append(pcm, offset, pcm.size - offset, playbackSource)
                    cursor += pcm.size - offset
                    return
                }
            }
        }
    }

    /** 暂停、麦克风占用、停止时收尾；不足 1 秒实际人声不被前滚和尾静音凑长。 */
    fun finish() = closeSegment(clearHistory = true)

    /** 隐私删除不保留当前人声，连前滚也清空。 */
    fun discard() {
        if (active) sink.end(cursor, false)
        active = false
        closeSegment(clearHistory = true)
    }

    private fun closeSegment(clearHistory: Boolean) {
        if (active) sink.end(cursor, voiced >= minSpeechSamples && (!continuationSegment || newSamples > 0))
        active = false
        voiced = 0
        silence = 0
        playbackSamples = 0; newSamples = 0; continuationSegment = false; confirmed = false
        if (clearHistory) { preRoll.clear(); trailingSpeech = 0 }
    }

    private fun reportPreRoll() {
        playbackSamples = 0L
        var run = 0
        var previous: PlaybackSource? = null
        for (i in 0 until preRoll.size) {
            val source = preRoll.sourceAt(i)
            if (source != null) playbackSamples++
            if (source != previous) {
                previous?.let { sink.speakerRange(start + run, start + i, it) }
                run = i
                previous = source
            }
        }
        previous?.let { sink.speakerRange(start + run, start + preRoll.size, it) }
    }

    /** 原始 PCM 和外放来源共用环形游标，按帧批量写入。 */
    private class PreRoll {
        private val pcm = ShortArray(CaptureTuning.PRE_ROLL_SAMPLES)
        private val playback = arrayOfNulls<PlaybackSource>(pcm.size)
        private var next = 0
        var size = 0
            private set
        private val first get() = (next - size + pcm.size) % pcm.size

        fun append(source: ShortArray, offset: Int, count: Int, playbackSource: PlaybackSource?) {
            val kept = minOf(count, pcm.size)
            val start = offset + count - kept
            val tail = minOf(kept, pcm.size - next)
            source.copyInto(pcm, next, start, start + tail)
            playback.fill(playbackSource, next, next + tail)
            source.copyInto(pcm, 0, start + tail, start + kept)
            playback.fill(playbackSource, 0, kept - tail)
            next = (next + kept) % pcm.size
            size = minOf(size + kept, pcm.size)
        }

        fun audio(): ShortArray {
            val start = first
            val tail = minOf(size, pcm.size - start)
            return ShortArray(size).also { output ->
                pcm.copyInto(output, 0, start, start + tail)
                pcm.copyInto(output, tail, 0, size - tail)
            }
        }

        fun sourceAt(index: Int) = playback[(first + index) % pcm.size]

        fun clear() {
            size = 0
            next = 0
        }
    }
}
