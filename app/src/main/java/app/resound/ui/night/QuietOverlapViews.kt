package app.resound.ui.night

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.resound.capture.QuietRule
import app.resound.night.QuietOverlap
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.daysText
import app.resound.ui.verify.spanText
import app.resound.ui.verify.springClick
import kotlinx.datetime.DayOfWeek

/** “23:00 – 次日 07:00”；不是每天的前面写上“工作日” */
private fun ruleSpan(r: QuietRule): String =
    (if (r.days == DayOfWeek.entries.toSet()) "" else daysText(r.days) + " ") + spanText(r.startMinute, r.endMinute)

/** 对话框正文：哪段不录、少了什么。停录时手机仍能从亮屏和动静估起止，所以只说“不准”。 */
internal fun overlapMessage(overlaps: List<QuietOverlap>): String {
    val rules = overlaps.map { it.rule }.distinctBy { it.id }
    val windows = overlaps.map { it.window.name }.distinct().joinToString("、") { "“$it”" }
    return rules.joinToString("；") { "“${it.name}”${ruleSpan(it)} 不录音" } +
        "，和睡眠时段${windows}重叠。\n\n重叠的时间记不到打鼾、咳嗽和梦话，几点睡、几点起也不准。"
}

/** 停录那一行下面的小字 */
internal const val QUIET_ROW_NOTE = "和夜间睡眠重叠，记不到鼾声和梦话"

/** 睡眠时段那一行下面的小字，点了可以再选一次 */
internal fun windowNote(overlaps: List<QuietOverlap>): String =
    overlaps.map { it.rule }.distinctBy { it.id }.joinToString("、") { ruleSpan(it) } + " 停录 ›"

/** 卡 331：停录和夜间睡眠撞上时当场问一次。点外面 = 取消。 */
@Composable
internal fun QuietOverlapDialog(overlaps: List<QuietOverlap>, onKeepNight: () -> Unit, onKeepQuiet: () -> Unit, onDismiss: () -> Unit) {
    val c = Rs.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.card,
        title = { Text("和夜间睡眠冲突", style = RsType.headline, color = c.text) },
        text = { Text(overlapMessage(overlaps), style = RsType.body, color = c.textSecondary) },
        confirmButton = {
            Text("保留夜间睡眠", style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.accent,
                modifier = Modifier.springClick(onKeepNight).padding(12.dp))
        },
        dismissButton = {
            Text("仍然停录", style = RsType.body, color = c.textSecondary, modifier = Modifier.springClick(onKeepQuiet).padding(12.dp))
        },
    )
}
