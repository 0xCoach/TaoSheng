package app.resound.transcribe

import app.resound.transcribe.SegmentDigestRules.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentDigestRulesTest {
    private fun line(id: Long, at: Long, event: Long? = null) = TranscriptLine(id, at, at + 1000, "第 $id 句", null, segmentId = 1, eventId = event)
    private fun seg(vararg lines: TranscriptLine, status: TranscriptStatus = TranscriptStatus.Done) =
        SegmentTranscript(1, 0, 10_000, status, lines.toList(), audioAvailable = true)

    @Test fun waitingWinsWhileAnyLineIsPending() {
        // 前半段已整理成事、后半段还在等：标“等着整理”，数等着的句数
        val s = seg(line(1, 0, event = 9), line(2, 1000), line(3, 2000))
        assertEquals(State.Waiting(2), SegmentDigestRules.of(s, waiting = setOf(2, 3)))
    }

    @Test fun digestedListsEventsInOrderWithoutRepeats() {
        val s = seg(line(1, 2000, event = 5), line(2, 0, event = 7), line(3, 1000, event = 7))
        assertEquals(State.Digested(listOf(7, 5)), SegmentDigestRules.of(s, waiting = emptySet()))
    }

    @Test fun noMarkWhenNothingWaitingAndNoEvent() {
        // 专题里的、外放待确认的不在 waiting 里，也没整理成事：不标，免得永远显示“等着整理”
        assertEquals(State.None, SegmentDigestRules.of(seg(line(1, 0), line(2, 1000)), waiting = emptySet()))
    }

    private fun s(id: Long, start: Long, end: Long, lines: Int = 1, status: TranscriptStatus = TranscriptStatus.Done,
                  review: PlaybackDigestReview = PlaybackDigestReview.NotRequired) =
        SegmentTranscript(id, start, end, status, (1..lines).map { TranscriptLine(id * 100 + it, start + it, start + it + 1, "句", null, segmentId = id) },
            audioAvailable = id != 2L, playbackDigestReview = review)

    @Test fun nearbySegmentsMergeIntoOneConversation() {
        val min = 60_000L
        val day = listOf(s(3, 20 * min, 21 * min), s(1, 0, 1 * min), s(2, 3 * min, 4 * min),     // 1、2 相隔 2 分钟：一段
            s(4, 22 * min, 23 * min, lines = 0), s(5, 24 * min, 25 * min, status = TranscriptStatus.Pending))  // 没原话、没转完的不算
        val spans = SegmentDigestRules.spans(day)
        assertEquals(listOf(listOf(1L, 2L), listOf(3L)), spans.map { sp -> sp.map { it.segmentId } })
        val m = SegmentDigestRules.merged(spans[0])
        assertEquals(0L, m.startAt); assertEquals(4 * min, m.endAt); assertEquals(2, m.lines.size); assertTrue(m.audioAvailable)
        assertEquals(1, SegmentDigestRules.untranscribed(day))
    }

    @Test fun interleavedImportsKeepEveryLineAndIgnoreLongSilences() {
        val day = listOf(s(1, 0, 1000), s(2, 500, 900).copy(importRecordId = 7, importName = "文件甲"),
            s(3, 901, 2000).copy(importRecordId = 8), s(4, 2100, 3000),
            s(5, 1_201_000, 1_202_000).copy(importRecordId = 7))
        val spans = SegmentDigestRules.spans(day.reversed())
        assertEquals(listOf(listOf(1L, 4L), listOf(2L, 5L), listOf(3L)), spans.map { it.map { s -> s.segmentId } })
        val merged = spans.map(SegmentDigestRules::merged)
        assertEquals("文件甲", merged[1].importName)
        assertEquals(day.flatMap { it.lines }.sortedBy { it.id }, merged.flatMap { it.lines }.sortedBy { it.id })
    }

    @Test fun heldPlaybackSegmentStaysAlone() {
        val day = listOf(s(1, 0, 1000), s(2, 2000, 3000, review = PlaybackDigestReview.AwaitingApproval), s(3, 4000, 5000))
        assertEquals(listOf(listOf(1L), listOf(2L), listOf(3L)), SegmentDigestRules.spans(day).map { sp -> sp.map { it.segmentId } })
    }
}
