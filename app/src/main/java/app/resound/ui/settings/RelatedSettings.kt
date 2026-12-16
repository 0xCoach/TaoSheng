package app.resound.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.resound.ui.ShellNav
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.springClick

/**
 * 说明里提到另一项设置时用这一行：左边灰色小字，右边橙色“页名 ›”，整行可点，返回时回到来源页。
 * 不要只在文字里写“在某某里设置”，用户看不出能点，还得自己去找。[anchor] 是目标页里要闪一下的位置。
 */
@Composable
fun RelatedSetting(text: String, page: SettingsPage, anchor: String? = null, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().springClick { openRelated(page, anchor) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = RsType.caption, color = Rs.colors.textTertiary, modifier = Modifier.weight(1f))
        Text("${page.title} ›", style = RsType.subhead, color = Rs.colors.accent, maxLines = 1, modifier = Modifier.padding(start = 12.dp))
    }
}

/** 一句说明牵涉好几项设置：说明下面并排列出，各自可点 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RelatedSettings(text: String, pages: List<SettingsPage>, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        Text(text, style = RsType.caption, color = Rs.colors.textTertiary)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            pages.forEach { page ->
                Text("${page.title} ›", style = RsType.subhead, color = Rs.colors.accent, maxLines = 1,
                    modifier = Modifier.springClick { openRelated(page, null) }.padding(vertical = 8.dp))
            }
        }
    }
}

private fun openRelated(page: SettingsPage, anchor: String?) {
    SettingsHighlight.anchor = anchor
    ShellNav.openSettings(page)
}
