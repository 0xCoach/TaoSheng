package app.resound.ui.settings

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import app.resound.ui.theme.*
import app.resound.ui.verify.springClick

/** 密钥框现在是不是明文；只在这个输入框还开着时记着，离开就恢复成圆点 */
@Stable
internal class SecretReveal { var shown by mutableStateOf(false) }

@Composable
internal fun rememberSecretReveal() = remember { SecretReveal() }

internal fun secretTransformation(secret: Boolean, reveal: SecretReveal): VisualTransformation =
    if (secret && !reveal.shown) PasswordVisualTransformation() else VisualTransformation.None

/** 卡 366：显示时换成普通键盘，华为等系统的安全键盘才会让开，输入法自带的剪贴板才能用；仍不联想、不纠错 */
internal fun secretKeyboard(secret: Boolean, reveal: SecretReveal, plain: KeyboardOptions): KeyboardOptions = when {
    !secret -> plain
    reveal.shown -> plain.copy(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false, capitalization = KeyboardCapitalization.None)
    else -> plain.copy(keyboardType = KeyboardType.Password)
}

/** 密钥框的内容区：空着时右侧给一个“粘贴”，旁边可以切换明文。部分系统在密码框弹安全键盘，长按菜单和键盘剪贴板都用不了；
 * 卓易通里应用还读不到鸿蒙的剪贴板，只能切成明文后用输入法的剪贴板填。只在点的时候读剪贴板。 */
@Composable
internal fun PasteKeyBox(value: String, hint: String, secret: Boolean, reveal: SecretReveal, onPaste: (String) -> Unit, inner: @Composable () -> Unit) {
    val c = Rs.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Text(hint, style = RsType.body, color = c.textTertiary)
            inner()
        }
        if (!secret) return@Row
        if (value.isEmpty()) {
            val clipboard = LocalClipboardManager.current
            val context = LocalContext.current
            BoxAction("粘贴") {
                val text = clipboard.getText()?.text?.replace("\n", "")?.replace("\r", "")?.trim().orEmpty()
                if (text.isEmpty()) Toast.makeText(context, PASTE_EMPTY, Toast.LENGTH_LONG).show() else onPaste(text)
            }
        }
        BoxAction(if (reveal.shown) "隐藏" else "显示") { reveal.shown = !reveal.shown }
    }
}

internal const val PASTE_EMPTY = "没读到剪贴板里的文字。可以点“显示”，再用输入法的剪贴板填进来"

@Composable
private fun BoxAction(text: String, onClick: () -> Unit) = Text(text, style = RsType.body.copy(fontWeight = FontWeight.Medium),
    color = Rs.colors.accent, maxLines = 1, softWrap = false, modifier = Modifier.springClick(onClick).padding(start = 12.dp))
