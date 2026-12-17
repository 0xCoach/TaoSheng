package app.resound.transcribe

/**
 * 卡 297：首页“原话”视图里，一段录音的整理状态。
 * [waiting] 是这一天还等着整理的句子（和“N 句等着整理”同一口径，不含专题里、外放待确认的）。
 */
object SegmentDigestRules {
    sealed interface State {
        /** 有句子还等着整理 */
        data class Waiting(val lines: Int) : State
        /** 已整理，整理进了这些事（按先后，去重） */
        data class Digested(val eventIds: List<Long>) : State
        /** 不用标：没句子、专题里的、外放待确认的，或整理后没成事 */
        data object None : State
    }

    fun of(seg: SegmentTranscript, waiting: Set<Long>): State {
        val n = seg.lines.count { it.id in waiting }
        if (n > 0) return State.Waiting(n)
        val events = seg.lines.sortedBy { it.startAt }.mapNotNull { it.eventId }.distinct()
        return if (events.isEmpty()) State.None else State.Digested(events)
    }

    /**
     * 首页“原话”视图：转好、有原话的录音段，前后相隔不到 [gapMs] 的并成一段对话（全天录音会切成很多几秒到几分钟的小段）。
     * 外放待确认的单独成段（它有自己的“参与整理”按钮）。返回按时间先后。
     */
    fun spans(day: List<SegmentTranscript>, gapMs: Long = 5 * 60_000L): List<List<SegmentTranscript>> {
        val done = day.filter { it.status == TranscriptStatus.Done && it.lines.isNotEmpty() }.sortedBy { it.startAt }
        val groups = done.groupBy { it.importRecordId }
        val imports = groups.filterKeys { it != null }.values
        val out = mutableListOf<MutableList<SegmentTranscript>>()
        for (seg in groups[null].orEmpty()) {
            val last = out.lastOrNull()
            val held = seg.playbackDigestReview == PlaybackDigestReview.AwaitingApproval
            val lastHeld = last?.any { it.playbackDigestReview == PlaybackDigestReview.AwaitingApproval } == true
            if (last != null && !held && !lastHeld && seg.startAt - last.maxOf { it.endAt } <= gapMs) last += seg else out += mutableListOf(seg)
        }
        return (out + imports).sortedBy { it.first().startAt }
    }

    /** 一段对话合成一张卡显示：时间取首尾，原话按时间排，有一段还有原声就能播放 */
    fun merged(span: List<SegmentTranscript>): SegmentTranscript {
        if (span.size == 1) return span.single()
        val first = span.minBy { it.startAt }
        return first.copy(endAt = span.maxOf { it.endAt }, lines = span.flatMap { it.lines }.sortedWith(compareBy({ it.startAt }, { it.id })),
            audioAvailable = span.any { it.audioAvailable }, playbackDigestReview = PlaybackDigestReview.NotRequired)
    }

    /** 还没转完的段数（等着转、正在转），首页只用一行带过 */
    fun untranscribed(day: List<SegmentTranscript>): Int = day.count { it.status == TranscriptStatus.Pending || it.status == TranscriptStatus.Running }
}
