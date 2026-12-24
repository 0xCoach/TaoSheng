package app.resound.ui.verify

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.resound.devices.driver.RecordingFile
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType

/** 卡 374：设备里的录音，勾选后同步或删除。[synced] 是已经整份存进涛声的 */
internal data class DeviceFileList(val files: List<RecordingFile>, val synced: Set<String>, val canDelete: Boolean)

@Composable
internal fun DeviceFilesDialog(list: DeviceFileList, keepDays: Int?, onSync: (Set<String>) -> Unit, onDelete: (List<RecordingFile>) -> Unit, onDismiss: () -> Unit) {
    val c = Rs.colors
    var selected by remember(list) { mutableStateOf(emptySet<String>()) }
    var confirming by remember(list) { mutableStateOf(false) }
    val chosen = list.files.filter { it.id in selected }
    if (confirming) AlertDialog(onDismissRequest = { confirming = false }, title = { Text("从卡里删除 ${chosen.size} 段录音？") },
        text = { DeviceDeleteWarning(chosen, list.synced, keepDays) },
        confirmButton = { TextButton(onClick = { onDelete(chosen) }) { Text("删除", color = c.critical) } },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text("取消") } })
    else AlertDialog(onDismissRequest = onDismiss, title = { Text("卡里的录音") },
        text = { DeviceFilesBody(list, selected) { selected = it } },
        confirmButton = { Row {
            if (list.canDelete) TextButton(enabled = chosen.isNotEmpty(), onClick = { confirming = true }) { Text("删除所选", color = if (chosen.isEmpty()) c.textTertiary else c.critical) }
            TextButton(enabled = chosen.isNotEmpty() && fitsOneSync(selected), onClick = { onSync(selected) }) { Text("同步所选") }
        } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

/** 一次同步带的编号有长度上限 */
internal fun fitsOneSync(ids: Set<String>) = ids.sumOf { it.encodeToByteArray().size } <= 6000

@Composable
internal fun DeviceFilesBody(list: DeviceFileList, selected: Set<String>, onSelect: (Set<String>) -> Unit) {
    val c = Rs.colors
    if (list.files.isEmpty()) { Text("卡里没有录音。", style = RsType.body, color = c.textSecondary); return }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val chosen = list.files.filter { it.id in selected }
        Text(if (chosen.isEmpty()) "共 ${list.files.size} 段，${list.synced.size} 段已同步到涛声。"
            else "已选 ${chosen.size} 段" + (totalBytes(chosen)?.let { "，${formatBytes(it)}" } ?: "") + "。", style = RsType.subhead, color = c.textSecondary)
        if (!fitsOneSync(selected)) Text("要同步的话，一次少选一些，分几次同步。", style = RsType.caption, color = c.warning)
        if (list.canDelete && list.synced.isNotEmpty()) Row {
            val all = selected == list.synced
            Pill(if (all) "取消选择" else "选中已同步的", filled = false) { onSelect(if (all) emptySet() else list.synced) }
        }
        LazyColumn(Modifier.heightIn(max = 380.dp)) {
            items(list.files, key = { it.id }) { file ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = file.id in selected, onCheckedChange = { onSelect(if (it) selected + file.id else selected - file.id) })
                    Column(Modifier.weight(1f)) {
                        Text(file.start.epochMillis?.let { android.text.format.DateFormat.format("yyyy-MM-dd HH:mm", it).toString() } ?: "时间未知", style = RsType.body, color = c.text)
                        Text(lengthText(file.durationMillis ?: 0) + (file.bytes?.let { " · ${formatBytes(it)}" } ?: ""), style = RsType.caption, color = c.textSecondary)
                    }
                    Text(if (file.id in list.synced) "已同步" else "未同步", style = RsType.caption, color = if (file.id in list.synced) c.good else c.textTertiary)
                }
            }
        }
    }
}

@Composable
internal fun DeviceDeleteWarning(chosen: List<RecordingFile>, synced: Set<String>, keepDays: Int?) {
    val c = Rs.colors
    val missing = chosen.count { it.id !in synced }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("删掉后找不回来" + (totalBytes(chosen)?.let { "，能腾出 ${formatBytes(it)}" } ?: "") + "。", style = RsType.body, color = c.text)
        if (missing > 0) Text(if (missing == chosen.size) "这些录音都还没同步到涛声，删掉就彻底没有了。" else "其中 $missing 段还没同步到涛声，删掉就彻底没有了。",
            style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.critical)
        if (missing < chosen.size && keepDays != null) Text("已同步的，涛声里的原声保留 $keepDays 天，过后只剩文字。想长期留着原声，请先另存一份。", style = RsType.subhead, color = c.textSecondary)
    }
}

/** 有一段不知道大小就不报总数 */
private fun totalBytes(files: List<RecordingFile>): Long? = files.map { it.bytes ?: return null }.sum()
private fun lengthText(millis: Long): String { val s = millis / 1000; return when { s < 60 -> "$s 秒"; s < 3600 -> "${s / 60} 分钟"; else -> "${s / 3600} 小时 ${s % 3600 / 60} 分" } }
