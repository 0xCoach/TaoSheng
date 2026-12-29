package app.resound.ui.today

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.AppGraph
import app.resound.marks.DayMark
import app.resound.transcribe.TranscriptLine
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.transcript.LinePlayer
import app.resound.ui.transcript.PlaySource
import app.resound.ui.transcript.markClock
import app.resound.ui.verify.SheetInput
import app.resound.ui.verify.StableBottomSheet
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TodayMarksSheet(onDismiss: () -> Unit) {
    val c = Rs.colors
    val context = LocalContext.current
    val zone = ZoneId.systemDefault()
    val day = LocalDate.now(zone)
    key(day, zone) {
        val rows by remember {
            AppGraph.marks.dayMarks(day.atStartOfDay(zone).toInstant().toEpochMilli(),
                day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
        }.collectAsStateWithLifecycle(initialValue = null)
        var selected by remember { mutableStateOf<DayMark?>(null) }
        var removing by remember { mutableStateOf(false) }
        StableBottomSheet(onDismissRequest = onDismiss,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = c.elevated, dragHandle = { BottomSheetDefaults.DragHandle(color = c.separator) }) {
            Text("今日标记", style = RsType.title, color = c.text, modifier = Modifier.padding(horizontal = 20.dp))
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 540.dp),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp)) {
                if (rows.isNullOrEmpty()) item {
                    Text(if (rows == null) "正在读取…" else "今天还没有标记。听到重点时，轻点星星就能记下。",
                        style = RsType.body, color = c.textSecondary, modifier = Modifier.padding(bottom = 16.dp))
                }
                items(rows.orEmpty(), key = { it.id }) { mark ->
                    HorizontalDivider(color = c.separator)
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text(markClock(mark.at), style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold),
                            color = c.text, modifier = Modifier.weight(1f))
                        mark.line?.let { line ->
                            TextButton(onClick = {
                                val sentence = TranscriptLine(line.lineId, line.startAt, line.endAt, line.text,
                                    speakerTag = null, segmentId = line.segmentId)
                                val date = Instant.ofEpochMilli(line.startAt).atZone(zone).toLocalDate()
                                onDismiss()
                                LinePlayer.play(context, listOf(sentence), 0, PlaySource.Transcript(date))
                            }) { Text("回听", color = c.accent) }
                        }
                        TextButton(onClick = { removing = false; selected = mark }) {
                            Text(if (mark.label == null) "备注" else "编辑", color = c.accent)
                        }
                        TextButton(onClick = { removing = true; selected = mark }) {
                            Text("取消标记", color = c.textSecondary)
                        }
                    }
                    mark.label?.let {
                        Text(it, style = RsType.body, color = c.text, modifier = Modifier.padding(bottom = 4.dp))
                    }
                    Text(mark.line?.text ?: "暂无对应原话", style = RsType.subhead, color = c.textSecondary,
                        maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(bottom = 16.dp))
                }
            }
        }
        selected?.let { mark -> MarkDialog(mark, removing) { selected = null } }
    }
}

@Composable
private fun MarkDialog(mark: DayMark, removing: Boolean, close: () -> Unit) {
    val c = Rs.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var draft by remember(mark.id) { mutableStateOf(mark.label.orEmpty()) }
    var saving by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = { if (!saving) close() }, containerColor = c.elevated,
        title = { Text(if (removing) "取消这条标记？" else "标记备注", style = RsType.title, color = c.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(markClock(mark.at), style = RsType.subhead, color = c.textSecondary)
                if (removing) {
                    Text("将移除标记和备注，保留录音和原话。", style = RsType.body, color = c.text)
                } else {
                    SheetInput(draft, "写下想记住的事", wrap = true) { if (it.length <= 80) draft = it }
                    Text("${draft.length}/80", style = RsType.caption, color = c.textSecondary,
                        modifier = Modifier.align(Alignment.End))
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = close) { Text(if (removing) "保留" else "取消", color = c.textSecondary) }
        },
        confirmButton = {
            TextButton(enabled = !saving, onClick = {
                saving = true
                scope.launch {
                    try {
                        if (removing) AppGraph.marks.undo(mark.id) else AppGraph.marks.setLabel(mark.id, draft)
                        close()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        saving = false
                        Toast.makeText(context, "操作失败，请重试", Toast.LENGTH_SHORT).show()
                    }
                }
            }) { Text(if (removing) "取消标记" else "保存", color = if (removing) c.critical else c.accent) }
        })
}
