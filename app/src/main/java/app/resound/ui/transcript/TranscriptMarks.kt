package app.resound.ui.transcript

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.AppGraph
import app.resound.marks.LineMark
import app.resound.transcribe.SegmentTranscript
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.springClick
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch

// 逐字稿列表只订阅一次。事件详情和导入预览共用原话组件，按实际可见时间取标记。
internal val LocalLineMarks = compositionLocalOf<Map<Long?, List<LineMark>>?> { null }

@Composable
internal fun observeLineMarks(start: Long, until: Long): List<LineMark> =
    remember(start, until) { AppGraph.marks.lineMarks(start, until) }
        .collectAsStateWithLifecycle(initialValue = emptyList()).value

private val markFormat = DateTimeFormatter.ofPattern("HH:mm:ss")
internal fun markClock(at: Long): String = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).format(markFormat)

internal suspend fun removeMark(context: Context, id: Long) {
    val message = runCatching { AppGraph.marks.undo(id) }.fold({ "已取消标记" }, { "取消失败，请重试" })
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}

@Composable
internal fun DayMarkList(date: LocalDate, marks: List<LineMark>, segments: List<SegmentTranscript>, jump: (Int) -> Unit) {
    val day = remember(date, marks) {
        marks.filter { Instant.ofEpochMilli(it.at).atZone(ZoneId.systemDefault()).toLocalDate() == date }
    }
    if (day.isEmpty()) return
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var selected by remember(date) { mutableStateOf<Long?>(null) }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        day.forEach { mark ->
            key(mark.id) {
                Box {
                    Text("标记 ${markClock(mark.at)}", style = RsType.caption, color = c.accent,
                        modifier = Modifier.clip(CircleShape).background(c.accentSoft)
                            .springClick { selected = mark.id }.padding(horizontal = 12.dp, vertical = 10.dp))
                    if (selected == mark.id) {
                        val index = segments.indexOfFirst { seg -> seg.lines.any { it.id == mark.lineId } }
                        DropdownMenu(expanded = true, onDismissRequest = { selected = null }, containerColor = c.card) {
                            DropdownMenuItem(text = { Text(if (index >= 0) "查看原话" else "当天暂无对应原话") },
                                enabled = index >= 0, onClick = { selected = null; jump(index) })
                            DropdownMenuItem(text = { Text("取消标记") }, onClick = {
                                selected = null
                                scope.launch { removeMark(context, mark.id) }
                            })
                        }
                    }
                }
            }
        }
    }
}
