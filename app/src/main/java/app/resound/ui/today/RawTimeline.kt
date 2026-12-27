package app.resound.ui.today

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.resound.digest.MemoryEvent
import app.resound.digest.MemoryRepository
import androidx.compose.runtime.produceState
import androidx.compose.runtime.key
import java.time.Instant
import java.time.ZoneId
import app.resound.transcribe.SegmentDigestRules
import app.resound.transcribe.SegmentTranscript
import app.resound.transcribe.TranscriptRepository
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.transcript.LocalPlaySource
import app.resound.ui.transcript.LinePlayer
import app.resound.ui.transcript.PlaySource
import app.resound.ui.transcript.PlayerNav
import app.resound.ui.transcript.SegmentActions
import app.resound.ui.transcript.SegmentCard
import app.resound.ui.transcript.SegmentPlace
import app.resound.ui.transcript.copySegment
import app.resound.ui.verify.springClick
import java.time.LocalDate

/**
 * 卡 297（#99）：首页时间线的第二种看法——“原话”。同一条时间轴、同样按时段分组，事件换成一段段录音的原话。
 * 段落卡、菜单、原话列表（播放、改说话人、改字）都和原话页是同一个组件；首页只是收起长原话、标出整理状态。
 * 只读显示，不会触发整理。
 */

/** 时间线标题即切换：“事件 34 · 原话 612”，选中的深色，另一个浅色 */
@Composable
internal fun TimelineModeSwitch(events: Int, lines: Int, raw: Boolean, onChange: (Boolean) -> Unit) {
    val c = Rs.colors
    @Composable
    fun Tab(label: String, count: Int, on: Boolean, pick: Boolean) {
        val color by animateColorAsState(if (on) c.text else c.textTertiary, label = "timelineTab")
        Text(if (count > 0) "$label $count" else label, style = RsType.section.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal),
            color = color, modifier = Modifier.clip(CircleShape).springClick { if (!on) onChange(pick) }.padding(horizontal = 4.dp, vertical = 2.dp))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Tab("事件", events, !raw, false)
        Text("·", style = RsType.section, color = c.textTertiary, modifier = Modifier.padding(horizontal = 2.dp))
        Tab("原话", lines, raw, true)
    }
}

/** 原话视图在列表里的一项：时段标题，或一段对话（几段挨着的录音合成一张卡）。每项单独进懒加载列表，滑到才画 */
internal sealed interface RawItem {
    val key: String
    val part: String
    data class Header(override val part: String, val count: Int) : RawItem { override val key get() = "raw-h-$part" }
    data class Span(override val part: String, val segments: List<SegmentTranscript>) : RawItem {
        /** 合成一张卡显示用（时间取首尾、原话按时间排）；只算一次 */
        val shown: SegmentTranscript = SegmentDigestRules.merged(segments)
        override val key get() = "raw-s-${segments.first().segmentId}"
    }
}

/** 一天的原话排成列表项：按时段分组，组内和事件同方向（新的在前或在后） */
internal fun rawItems(day: List<SegmentTranscript>, newestFirst: Boolean): List<RawItem> {
    val spans = SegmentDigestRules.spans(day).let { if (newestFirst) it.reversed() else it }
    return spans.groupBy { partOfDay(it.first().startAt) }.flatMap { (part, list) ->
        listOf<RawItem>(RawItem.Header(part, list.size)) + list.map { RawItem.Span(part, it) }
    }
}

@Composable
internal fun RawHeader(item: RawItem.Header, modifier: Modifier = Modifier) {
    Text("${item.part} · ${item.count} 段", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = Rs.colors.textTertiary,
        modifier = modifier.padding(start = 4.dp))
}

/** 一段对话的卡：和原话页同一个段落卡组件，长原话先收起 */
@Composable
internal fun RawSpanCard(item: RawItem.Span, waiting: Set<Long>, events: List<MemoryEvent>, date: LocalDate, transcripts: TranscriptRepository, memory: MemoryRepository,
                         modifier: Modifier = Modifier, onExport: (List<Long>, SegmentTranscript) -> Unit, onOpenEvent: (MemoryEvent) -> Unit) {
    val context = LocalContext.current
    val seg = item.shown
    val ids = remember(item) { item.segments.map { it.segmentId } }
    val state = remember(seg, waiting) { SegmentDigestRules.of(seg, waiting) }
    CompositionLocalProvider(LocalPlaySource provides PlaySource.Transcript(date)) {
        SegmentCard(seg, modifier, realtime = false,
            onPlaybackAction = { transcripts.applyPlaybackAction(seg.segmentId, it) },
            place = SegmentPlace.Home,
            actions = SegmentActions(
                play = { LinePlayer.play(context, seg.lines, 0, PlaySource.Transcript(date)) },
                copy = { copySegment(context, seg) },
                export = { onExport(ids, seg) },
                // 多选在原话页做：跳过去、停在这段并已勾上，接着点选或“选到这儿”，再导出
                select = { openTranscriptPage(date, ids, select = true) },
                openPage = { openTranscriptPage(date, ids, select = false) }),
            collapsedLines = 3,
            footer = { DigestFooter(state, events, date, memory, onOpenEvent) })
    }
}

private fun openTranscriptPage(date: LocalDate, segmentIds: List<Long>, select: Boolean) {
    PlayerNav.transcriptFocus = date to segmentIds.first()
    PlayerNav.transcriptSelect = if (select) segmentIds.toSet() else null
    app.resound.ui.ShellNav.openSettings(app.resound.ui.settings.SettingsPage.Transcript)
}

/** 卡底一行：还等着整理的标小圆点；已整理的写整理成了哪件事，点了打开那件事 */
@Composable
private fun DigestFooter(state: SegmentDigestRules.State, events: List<MemoryEvent>, date: LocalDate, memory: MemoryRepository, onOpenEvent: (MemoryEvent) -> Unit) {
    val c = Rs.colors
    when (state) {
        is SegmentDigestRules.State.Waiting -> Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(c.warning))
            Text("${state.lines} 句等着整理", style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(start = 6.dp))
        }
        is SegmentDigestRules.State.Digested -> key(date, state.eventIds, memory) {
            val local = events.firstOrNull { it.id == state.eventIds.first() }
            val linked by produceState<MemoryEvent?>(null, events) {
                value = null
                if (local == null) value = linkedEvent(state.eventIds, events, memory::eventById)
            }
            val first = local ?: linked
            if (first == null) Text("已整理", style = RsType.caption, color = c.textTertiary)
            else Text(linkTitle(first, date) + (if (state.eventIds.size > 1) " 等 ${state.eventIds.size} 件事" else "") + " ›",
                style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.accent, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clip(CircleShape).springClick { onOpenEvent(first) }.padding(vertical = 2.dp))
        }
        SegmentDigestRules.State.None -> Unit
    }
}

/** 凌晨的原话可能并入昨天开始的事件。只对可见卡片缺失的关联按编号查询。 */
internal suspend fun linkedEvent(ids: List<Long>, events: List<MemoryEvent>, lookup: suspend (Long) -> MemoryEvent?): MemoryEvent? {
    for (id in ids) {
        events.firstOrNull { it.id == id }?.let { return it }
        try {
            lookup(id)?.let { return it }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { app.resound.diagnostics.FailureNotes.record("timeline/linked-event", e) }
    }
    return null
}

internal fun linkTitle(event: MemoryEvent, date: LocalDate): String {
    val start = Instant.ofEpochMilli(event.startAt).atZone(ZoneId.systemDefault()).toLocalDate()
    val day = when (start) {
        date -> ""
        date.minusDays(1) -> "前一天的"
        else -> "${start.monthValue}月${start.dayOfMonth}日的"
    }
    return "已整理成$day「${event.title}」"
}
