package app.resound.ui.transcript

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.AppGraph
import app.resound.recordings.PackRestoreState
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.formatBytes

/** 录音管理和备份页共用一个任务。页面只负责选择文件和确认，不持有录音包。 */
@Composable
internal fun RecordingRestoreEntry(row: @Composable (summary: String, open: () -> Unit) -> Unit) {
    val restore = AppGraph.recordingRestore ?: return
    val state by restore.state.collectAsStateWithLifecycle()
    var open by rememberSaveable { mutableStateOf(false) }
    val summary = when (val s = state) {
        PackRestoreState.Idle -> "从录音包补回已有原话的声音"
        is PackRestoreState.Scanning -> "正在检查录音包…"
        is PackRestoreState.Preview -> "可恢复 ${s.matched} 段 · 查看详情"
        is PackRestoreState.Restoring -> "正在恢复 ${s.done}/${s.total} 段"
        is PackRestoreState.Finished -> if (s.cancelled) "已取消 · 查看结果" else "已恢复 ${s.restored} 段"
        is PackRestoreState.Failed -> "恢复未完成 · 查看原因"
    }
    row(summary) { open = true }
    if (!open) return

    val c = Rs.colors
    var pickerFailed by rememberSaveable { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) restore.scan(uri)
    }
    fun close() {
        when (state) {
            is PackRestoreState.Preview -> restore.cancel()
            is PackRestoreState.Finished, is PackRestoreState.Failed -> restore.reset()
            else -> Unit
        }
        open = false
    }
    RsSheet("恢复历史录音", onDismiss = ::close) {
        when (val s = state) {
            PackRestoreState.Idle -> {
                Text("换机后，请先恢复数据备份，再选择旧手机从涛声导出的录音包（ZIP）。无需解压。", style = RsType.body, color = c.text)
                Text("只给已有原话补回声音，不覆盖现有录音，也不会重新转写或整理。选好后可以先看匹配结果。",
                    style = RsType.subhead, color = c.textSecondary)
                Text("请只选择自己导出的原始 ZIP。检查时需临时留出一份录音包的空间。旧版录音包需要附有原话文字。检查时会临时占用一份录音包的空间。", style = RsType.caption, color = c.textSecondary)
                if (pickerFailed) Text("无法打开文件选择器，请检查系统的文件管理应用。", style = RsType.caption, color = c.warning)
                ActionButton("选择录音包", ActionKind.Primary) {
                    pickerFailed = false
                    try {
                        picker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                    } catch (_: ActivityNotFoundException) {
                        pickerFailed = true
                    }
                }
            }
            is PackRestoreState.Scanning -> {
                Text(if (s.bytes > 0) "已读取 ${formatBytes(s.bytes)}，正在检查录音包…" else "正在读取录音包…",
                    style = RsType.body, color = c.text)
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = c.accent, trackColor = c.accentSoft)
                Text("请保持涛声在前台。确认恢复前不会写入原声。", style = RsType.caption, color = c.textSecondary)
                ActionButton("取消检查", ActionKind.Secondary) { restore.cancel() }
            }
            is PackRestoreState.Preview -> {
                Text("找到 ${s.total} 段普通录音", style = RsType.body, color = c.text)
                RestoreCounts("可恢复", s.matched, s.existing, s.skipped)
                if (s.legacy) Text("旧版录音包需要核对原话、时间、时长和文件大小。缺少文字或无法唯一匹配的录音会跳过。",
                    style = RsType.caption, color = c.textSecondary)
                else if (s.skipped > 0) Text("无法确认对应原话的录音会跳过。", style = RsType.caption, color = c.textSecondary)
                when {
                    s.matched == 0 -> Text(if (s.existing == s.total && s.total > 0) "这些录音都已在手机上，无需恢复。"
                        else "没有可补回的录音。请检查是否已恢复同一台手机的数据备份。", style = RsType.subhead, color = c.textSecondary)
                    !s.enoughSpace -> Text("手机空间不足。恢复约需 ${formatBytes(s.bytes)}，请先腾出空间，再重新选择录音包。",
                        style = RsType.subhead, color = c.warning)
                    else -> {
                        if (s.skipped > 0) Text("没有对应原话或匹配不确定的录音将跳过。写入前还会逐段核验文件。", style = RsType.caption, color = c.textSecondary)
                        Text("预计占用 ${formatBytes(s.bytes)}。恢复的原声不会按天数自动删除，可在「录音管理 › 原声」里手动清除。",
                            style = RsType.subhead, color = c.textSecondary)
                        ActionButton("恢复 ${s.matched} 段", ActionKind.Primary) { restore.restore() }
                    }
                }
                ActionButton(if (s.matched > 0 && s.enoughSpace) "取消" else "关闭", ActionKind.Secondary) { close() }
            }
            is PackRestoreState.Restoring -> {
                Text("正在恢复 ${s.done}/${s.total} 段", style = RsType.body, color = c.text)
                LinearProgressIndicator(progress = { s.done.toFloat() / s.total.coerceAtLeast(1) },
                    modifier = Modifier.fillMaxWidth(), color = c.accent, trackColor = c.accentSoft)
                Text("请保持涛声在前台。关闭面板会继续恢复，取消会保留已恢复的录音。",
                    style = RsType.caption, color = c.textSecondary)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ActionButton("取消恢复", ActionKind.Danger, Modifier.weight(1f)) { restore.cancel() }
                    ActionButton("收起", ActionKind.Secondary, Modifier.weight(1f)) { close() }
                }
            }
            is PackRestoreState.Finished -> {
                Text(if (s.cancelled) "已取消恢复" else "恢复完成", style = RsType.body, color = c.text)
                RestoreCounts("已恢复", s.restored, s.existing, s.skipped)
                if (s.restored > 0) Text("打开对应日期的原话，点句子就能回听。", style = RsType.subhead, color = c.textSecondary)
                if (!s.cancelled && s.skipped > 0) Text("已跳过无法匹配、已变更或未通过文件校验的录音。", style = RsType.caption, color = c.textSecondary)
                if (s.cancelled) Text("重新选择同一个录音包可继续，已恢复的录音会自动跳过。", style = RsType.caption, color = c.textSecondary)
                ActionButton("完成", ActionKind.Primary) { close() }
            }
            is PackRestoreState.Failed -> {
                Text(s.message, style = RsType.body, color = c.warning)
                ActionButton("返回选择", ActionKind.Secondary) { restore.reset() }
            }
        }
    }
}

@Composable
private fun RestoreCounts(label: String, count: Int, existing: Int, skipped: Int) {
    val c = Rs.colors
    Column(Modifier.fillMaxWidth().background(c.fill, RoundedCornerShape(16.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((title, segments) in listOf(label to count, "已有原声" to existing, "跳过" to skipped)) {
            Row {
                Text(title, style = RsType.subhead, color = c.textSecondary, modifier = Modifier.weight(1f))
                Text("$segments 段", style = RsType.subhead, color = if (title == label) c.accent else c.text)
            }
        }
    }
}
