package app.resound.ui.settings

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.resound.ui.theme.*
import app.resound.ui.verify.springClick

/** 密钥框的内容区：空着时右侧给一个“粘贴”。部分系统在密码框弹安全键盘，长按菜单和键盘剪贴板都用不了。
 * 只在点的时候读剪贴板。 */
@Composable
internal fun PasteKeyBox(value: String, hint: String, secret: Boolean, onPaste: (String) -> Unit, inner: @Composable () -> Unit) {
    val c = Rs.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Text(hint, style = RsType.body, color = c.textTertiary)
            inner()
        }
        if (secret && value.isEmpty()) {
            val clipboard = LocalClipboardManager.current
            val context = LocalContext.current
            Text("粘贴", style = RsType.body.copy(fontWeight = FontWeight.Medium), color = c.accent, maxLines = 1, softWrap = false,
                modifier = Modifier.springClick {
                    val text = clipboard.getText()?.text?.replace("\n", "")?.replace("\r", "")?.trim().orEmpty()
                    if (text.isEmpty()) Toast.makeText(context, "剪贴板里没有文字", Toast.LENGTH_SHORT).show() else onPaste(text)
                }.padding(start = 12.dp))
        }
    }
}
