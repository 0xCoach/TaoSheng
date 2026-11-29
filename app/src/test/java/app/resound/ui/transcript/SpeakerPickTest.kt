package app.resound.ui.transcript

import app.resound.transcribe.SegmentTranscript
import app.resound.transcribe.TranscriptLine
import app.resound.transcribe.TranscriptStatus
import app.resound.transcribe.VoiceInputMeta
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeakerPickTest {
    private val at = 1_794_900_000_000L
    private fun line(id: Long, seg: Long, tag: String?, voice: VoiceInputMeta? = null) =
        TranscriptLine(id, at + id * 1000, at + id * 1000 + 900, "话$id", tag, segmentId = seg, voiceInput = voice)
    private fun seg(id: Long, vararg lines: TranscriptLine) =
        SegmentTranscript(id, at, at + 10_000, TranscriptStatus.Done, lines.toList(), audioAvailable = true)

    @Test fun sameSpeakerInARowIsOneGroup() {
        val groups = speakerGroups(listOf(line(1, 1, "0"), line(2, 1, "0"), line(3, 1, "1"), line(4, 2, "1"), line(5, 2, null), line(6, 2, null)))
        assertEquals(listOf(listOf(1L, 2L), listOf(3L), listOf(4L), listOf(5L), listOf(6L)), groups.map { g -> g.map { it.id } })
    }

    @Test fun pickOrderListsShownGroupsAcrossSegmentsWithoutVoiceInput() {
        val voice = VoiceInputMeta("微信", "com.tencent.mm", null, null, null)
        // 还在转写的录音不显示原话，不给选
        val transcribing = SegmentTranscript(3, at, at + 10_000, TranscriptStatus.Running, listOf(line(8, 3, "0")), audioAvailable = true)
        val order = speakerPickOrder(listOf(
            seg(1, line(1, 1, "0"), line(2, 1, "0"), line(3, 1, "1")),
            seg(2, line(4, 2, "0"), line(5, 2, null, voice), line(6, 2, null, voice), line(7, 2, "1")),
            transcribing,
        ))
        assertEquals(listOf(1L, 3L, 4L, 7L), order)
    }
}
