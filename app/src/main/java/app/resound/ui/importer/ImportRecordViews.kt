package app.resound.ui.importer

import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.datetime.toKotlinLocalDate
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.resound.AppGraph
import app.resound.digest.MemoryEvent
import app.resound.importer.ImportKind
import app.resound.importer.ImportRecord
import app.resound.importer.ImportRecordStatus
import app.resound.skills.SkillCard
import app.resound.transcribe.SegmentTranscript
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.formatClock
import app.resound.ui.verify.springClick
import app.resound.importer.changeStart
import app.resound.importer.eventIds
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private fun kindIcon(k: ImportKind) = when (k) { ImportKind.Meeting -> "meeting"; ImportKind.Training -> "bulb"; ImportKind.Call -> "chat"; ImportKind.Normal -> "mic" }

private fun statusText(r: ImportRecord): String? = when (r.status) {
    ImportRecordStatus.Transcribing -> "转写中"
    // 断网、太忙这类暂时的失败会自己接着整理，整理好的部分不重来
    ImportRecordStatus.Summarizing -> if (r.error != null) "稍后自动重试" else "整理中"
    ImportRecordStatus.Failed -> "没完成"
    ImportRecordStatus.Done -> null
}

/** 卡 324：事件 id → 它属于哪次导入（按原话来源，不按时间） */
internal fun importEventOwners(records: List<Long>): kotlinx.coroutines.flow.Flow<Map<Long, Long>> =
    if (records.isEmpty()) kotlinx.coroutines.flow.flowOf(emptyMap())
    else kotlinx.coroutines.flow.combine(records.map { id -> AppGraph.importKinds.eventIds(id).map { ids -> ids.map { it to id } } }) { parts ->
        parts.flatMap { it }.toMap()
    }

private fun length(ms: Long): String {
    val m = (ms / 60_000).coerceAtLeast(1)
    return if (m < 60) "$m 分钟" else "${m / 60} 小时" + if (m % 60 > 0) " ${m % 60} 分" else ""
}

/**
 * 时间线上的一份导入录音，和其他事件卡同一个样子：
 * 标题用纪要的标题（没有纪要就用整理出的第一件事），后面一个“导入·通话”小标签；
 * 下面两行摘要；最后一行小字是文件名 · 时长 · 几件事。还没处理完时标题照旧、显示进度。
 */
@Composable
internal fun ImportLine(r: ImportRecord, events: List<MemoryEvent>, onOpen: () -> Unit) {
    val c = Rs.colors
    val day = remember(r.startAt) { java.time.Instant.ofEpochMilli(r.startAt).atZone(java.time.ZoneId.systemDefault()).toLocalDate() }
    val skills = remember { app.resound.ui.skills.skillRepo() }
    val card = if (r.cardId == null) null else remember(day) { skills.cards(day.toKotlinLocalDate()) }
        .collectAsStateWithLifecycle(initialValue = emptyList()).value.firstOrNull { it.id == r.cardId }
    val first = events.minByOrNull { it.startAt }
    val kindName = r.kind.title.substringBefore(" ")
    val done = r.status == ImportRecordStatus.Done
    val title = (card?.title ?: first?.title)?.takeIf { done && it.isNotBlank() } ?: r.defaultTitle ?: if (r.kind == ImportKind.Normal) "导入的录音" else "导入的$kindName"
    val summary = (card?.summary ?: first?.summary)?.takeIf { done && it.isNotBlank() }
    val ink = app.resound.ui.skills.skillInk(kindIcon(r.kind))
    Row(Modifier.fillMaxWidth().springClick(onOpen).padding(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 12.dp)) {
        Text(formatClock(r.startAt), style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = c.textSecondary,
            modifier = Modifier.widthIn(min = 58.dp).padding(top = 1.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                app.resound.ui.skills.SkillIcon(kindIcon(r.kind), 20.dp)
                Spacer(Modifier.width(6.dp))
                Text(title, style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(6.dp))
                Text(if (r.kind == ImportKind.Normal) "导入" else "导入·$kindName", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = ink, maxLines = 1,
                    modifier = Modifier.clip(androidx.compose.foundation.shape.CircleShape).background(ink.copy(alpha = 0.12f))
                        .padding(horizontal = 7.dp, vertical = 1.dp))
            }
            if (summary != null) {
                Spacer(Modifier.height(2.dp))
                Text(summary, style = RsType.caption.copy(lineHeight = 18.sp), color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(3.dp))
            val st = statusText(r)
            Text(listOfNotNull(if (r.startEstimated) "时间为估算" else null, r.fileName.substringBeforeLast('.'), length(r.endAt - r.startAt), st ?: if (events.size > 1) "${events.size} 件事" else null)
                .joinToString(" · "), style = RsType.caption, color = if (r.status == ImportRecordStatus.Failed) c.critical else c.textTertiary,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text("›", style = RsType.title, color = c.textTertiary, modifier = Modifier.padding(start = 6.dp))
    }
}

/**
 * 一份导入录音的详情：纪要入口、整理出的事、播放整段（就在面板里展开播放器）、改类型、重新生成。
 * 自己按记录那天加载纪要卡、原话、事件，所以从播放条“回到这次导入”也能在任何页面打开。
 */
@Composable
fun ImportRecordSheet(id: Long, onOpenEvent: (MemoryEvent) -> Unit, onDismiss: () -> Unit) {
    if (!AppGraph.isImportKindsReady || !AppGraph.isMemoryReady || !AppGraph.isTranscribeReady) return
    val c = Rs.colors
    val context = LocalContext.current
    val kinds = AppGraph.importKinds
    val r = remember(id) { kinds.record(id) }.collectAsStateWithLifecycle(initialValue = null).value ?: return
    val date = remember(r.startAt) { java.time.Instant.ofEpochMilli(r.startAt).atZone(java.time.ZoneId.systemDefault()).toLocalDate() }
    val skills = remember { app.resound.ui.skills.skillRepo() }
    val cards by remember(date) { skills.cards(date.toKotlinLocalDate()) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val segments by remember(date) { AppGraph.transcripts.day(date.toKotlinLocalDate()) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val events = remember(date) { AppGraph.memory.events(date.toKotlinLocalDate()) }.collectAsStateWithLifecycle(initialValue = null).value.orEmpty()
    var openedCard by remember { mutableStateOf<SkillCard?>(null) }
    val onOpenCard: (SkillCard) -> Unit = { openedCard = it }
    openedCard?.let { card -> app.resound.ui.skills.SkillCardSheet(card, skills) { openedCard = null } }
    val card = cards.firstOrNull { it.id == r.cardId }
    val owned by remember(id) { kinds.eventIds(id) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val mine = events.filter { it.id in owned }.sortedBy { it.startAt }
    val lines = segments.filter { it.segmentId in r.segmentIds }.sortedBy { r.segmentIds.indexOf(it.segmentId) }.flatMap { it.lines }
    var changing by remember { mutableStateOf<ImportKind?>(null) }
    var exporting by remember(id) { mutableStateOf(false) }
    if (exporting) app.resound.ui.transcript.ExportSheet(r.segmentIds,
        app.resound.ui.transcript.safeName(r.fileName.substringBeforeLast('.'))) { exporting = false }
    RsSheet(r.defaultTitle ?: r.fileName.substringBeforeLast('.'), "${r.kind.title} · ${formatClock(r.startAt)} 开始 · ${length(r.endAt - r.startAt)}" +
        (if (r.byChannel) " · 按左右声道分人" else ""), onDismiss = onDismiss) {
        val playingHere = (app.resound.ui.transcript.LinePlayer.source as? app.resound.ui.transcript.PlaySource.Import)?.recordId == r.id
        if (playingHere) app.resound.ui.transcript.InlinePlayer()
        statusText(r)?.let { Text(it + (r.error?.let { e -> "：$e" } ?: ""), style = RsType.subhead, color = if (r.status == ImportRecordStatus.Failed) c.critical else c.textSecondary) }
        StartTimeRow(r)
        // 纪要
        RsCard(color = c.fill, padding = PaddingValues(16.dp)) {
            if (card != null) Row(Modifier.fillMaxWidth().springClick { onOpenCard(card) }, verticalAlignment = Alignment.CenterVertically) {
                app.resound.ui.skills.SkillIcon(card.icon, 36.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(card.title, style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text, maxLines = 2)
                    Text(card.summary, style = RsType.caption, color = c.textSecondary, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                Text("›", style = RsType.title, color = c.textTertiary)
            } else Text(when {
                r.status == ImportRecordStatus.Failed -> "还没整理好，可以点下面“重新整理”"
                r.status != ImportRecordStatus.Done -> "转写完会自动整理成一件事"
                mine.isNotEmpty() -> "这是以前按几件事整理的，点下面“重新整理”可以合成一件"
                else -> "没有整理出内容。如果已设为专题，请到专题里看"
            },
                style = RsType.subhead, color = c.textTertiary)
        }
        // 播放整段
        if (lines.isNotEmpty() && !playingHere) ActionButton("▶ 播放整段", ActionKind.Secondary) {
            app.resound.ui.transcript.LinePlayer.play(context, lines, 0, app.resound.ui.transcript.PlaySource.Import(r.id))
        }
        if (r.segmentIds.isNotEmpty()) ActionButton("导出录音", ActionKind.Secondary) { exporting = true }
        // 整理出的事
        if (mine.isNotEmpty()) {
            Text(if (mine.size == 1 && card != null) "待办、原话和修改" else "整理出的 ${mine.size} 件事", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.textTertiary)
            RsCard(color = c.fill, padding = PaddingValues(vertical = 4.dp)) {
                mine.forEachIndexed { i, e ->
                    if (i > 0) androidx.compose.foundation.layout.Box(Modifier.padding(start = 16.dp).fillMaxWidth().height(0.5.dp).background(c.separator))
                    Row(Modifier.fillMaxWidth().springClick { onOpenEvent(e) }.padding(horizontal = 16.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(formatClock(e.startAt), style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = c.accent, modifier = Modifier.widthIn(min = 46.dp))
                        Text(e.title, style = RsType.subhead, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text("›", style = RsType.subhead, color = c.textTertiary)
                    }
                }
            }
        }
        // 改类型 / 重新生成
        Text("类型不对？改了会重新整理", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.textTertiary)
        KindChoice(changing ?: r.kind) { changing = if (it == r.kind) null else it }
        val busy = r.status == ImportRecordStatus.Transcribing || r.status == ImportRecordStatus.Summarizing && r.error == null
        changing?.let { k ->
            ActionButton("改成“${k.title}”并重新整理", ActionKind.Primary, enabled = !busy) { kinds.changeKind(r.id, k); changing = null }
        } ?: ActionButton("重新整理", ActionKind.Secondary, enabled = !busy) { kinds.regenerate(r.id) }
        // 删除整次导入：录音、原话、整理出的事和待办、纪要一起删；点两次确认
        if (AppGraph.isPrivacyReady) {
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            var armed by remember(r.id) { mutableStateOf(false) }
            var deleting by remember { mutableStateOf(false) }
            androidx.compose.runtime.LaunchedEffect(armed) { if (armed) { kotlinx.coroutines.delay(4000); armed = false } }
            ActionButton(when { deleting -> "正在删除…"; armed -> "确定删除？再点一次"; else -> "删除这次导入" }, ActionKind.Danger, enabled = !deleting) {
                if (!armed) { armed = true; return@ActionButton }
                deleting = true
                scope.launch {
                    app.resound.ui.transcript.LinePlayer.stop()
                    val ok = runCatching { r.segmentIds.forEach { AppGraph.privacy.forgetSegment(it) } }.isSuccess
                    deleting = false
                    android.widget.Toast.makeText(context, if (ok) "已删除这次导入" else "没删完，请再试一次", android.widget.Toast.LENGTH_SHORT).show()
                    if (ok) onDismiss()
                }
            }
            // 卡 210：删的只是涛声里的副本和结果；文件夹（如通话录音）只有读权限，原录音从不动，删后回到“未转写”可再转
            val fromFolder by remember(r.id) { AppGraph.folderRecordings.byImport(r.id) }.collectAsStateWithLifecycle(initialValue = null)
            Text(if (fromFolder != null) "原话、整理出的事和待办、纪要会删除，涛声里存的录音副本也删掉。手机里的原录音不动，这条会回到“未转写”，想要可以再转。"
                else "涛声里存的录音、原话、整理出的事和待办、纪要会一起删除，无法恢复；你分享进来的原文件不受影响。", style = RsType.caption, color = c.textTertiary)
        }
    }
}

/** 卡 324：录音开始时间，点“修改”改；时间是估出来的就说清楚依据不足。改完原话、事件一起挪过去 */
@Composable
internal fun StartTimeRow(r: ImportRecord) {
    val c = Rs.colors
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var editing by remember(r.id) { mutableStateOf(false) }
    var saving by remember(r.id) { mutableStateOf(false) }
    var problem by remember(r.id) { mutableStateOf<String?>(null) }
    val busy = r.status == ImportRecordStatus.Transcribing || r.status == ImportRecordStatus.Summarizing && r.error == null
    RsCard(color = c.fill, padding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("录于 ${startLabel(r.startAt)}", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.text)
                if (r.startEstimated) Text("文件里没有录制时间，这是按保存时间估的", style = RsType.caption, color = c.warning)
            }
            Text(when { saving -> "正在保存…"; editing -> "收起"; else -> "修改" }, style = RsType.subhead.copy(fontWeight = FontWeight.Medium),
                color = if (busy || saving) c.textTertiary else c.accent,
                modifier = Modifier.clip(CircleShape).springClick { if (!busy && !saving) { editing = !editing; problem = null } }.padding(horizontal = 8.dp, vertical = 4.dp))
        }
        if (busy) Text("处理完再改时间", style = RsType.caption, color = c.textTertiary)
        problem?.let { Text(it, style = RsType.caption, color = c.critical, modifier = Modifier.padding(top = 4.dp)) }
        if (editing && !busy) StartEditor(r.startAt) { at ->
            if (saving) return@StartEditor
            saving = true
            scope.launch {
                val result = AppGraph.importKinds.changeStart(r.id, at)
                saving = false
                result.onSuccess { editing = false }.onFailure { problem = it.message ?: "没改成，请再试一次" }
            }
        }
    }
}
