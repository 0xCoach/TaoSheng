package app.resound.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.digest.DigestHealthLog
import app.resound.digest.core.DigestHealthTotals
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.RsCard

/**
 * 卡 260：整理体检。最近 7 天每个模型整理结果的结构检查（漏行、未命名、场景、碎片、格式失败、待办密度），
 * 不看内容，任何服务商都一样算。超出常见范围的数字标成提醒色。
 */
@Composable
fun DigestHealthCard() {
    val context = LocalContext.current
    val rows by remember { DigestHealthLog.rows(context.applicationContext) }.collectAsStateWithLifecycle()
    val models = remember(rows) { DigestHealthLog.summary(rows) }
    if (models.isEmpty()) return
    val c = Rs.colors
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
        Text("整理体检", style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text)
        Text("最近 7 天，按模型检查整理结果的结构，不看内容。换了模型或设置后，可以在这里看哪里不对。",
            style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 4.dp))
        for ((model, t) in models) {
            Spacer(Modifier.height(12.dp))
            Column {
                Text(model, style = RsType.subhead, color = c.text)
                Spacer(Modifier.height(2.dp))
                Text(healthLine(t, c.textSecondary, c.warning), style = RsType.caption)
            }
        }
    }
}

private fun percent(v: Double) = if (v > 0 && v < 0.01) "<1%" else "%.0f%%".format(v * 100)

private fun healthLine(t: DigestHealthTotals, normal: androidx.compose.ui.graphics.Color, warn: androidx.compose.ui.graphics.Color) =
    buildAnnotatedString {
        fun part(text: String, bad: Boolean, first: Boolean = false) {
            if (!first) withStyle(SpanStyle(color = normal)) { append(" · ") }
            withStyle(SpanStyle(color = if (bad) warn else normal)) { append(text) }
        }
        part("${t.batches} 批", false, first = true)
        part("漏行 ${percent(t.uncoveredRate)}", t.uncoveredRate > 0.05)
        part("碎片 ${percent(t.fragmentRate)}", t.fragmentRate > 0.4)
        if (t.untitled > 0) part("没标题 ${t.untitled}", true)
        if (t.invented > 0) part("场景不规范 ${t.invented}", true)
        if (t.formatFailures > 0) part("格式失败 ${t.formatFailures}", t.formatFailures * 5 > t.batches.coerceAtLeast(1))
        part("待办 %.1f 条/小时".format(t.todosPerHour), t.todosPerHour > 3)
    }
