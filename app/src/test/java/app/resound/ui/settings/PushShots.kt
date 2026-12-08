package app.resound.ui.settings

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import app.resound.push.AndroidPushChannels
import app.resound.push.PushSecrets
import app.resound.push.PushTransport
import app.resound.ui.theme.ResoundTheme
import app.resound.ui.theme.ThemeMode
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** SCREEN_SHOTS=目录 时画出“添加推送通道”面板 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h1400dp-xxhdpi")
class PushShots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private fun shot(name: String, kind: String, dark: Boolean, expand: String? = null) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val context = compose.activity
        val repo = AndroidPushChannels(context.getSharedPreferences("p", Context.MODE_PRIVATE), context.getSharedPreferences("o", Context.MODE_PRIVATE),
            object : PushSecrets {
                override fun read(ref: String) = ""
                override fun write(ref: String, value: String) = Unit
                override fun remove(ref: String) = Unit
            }, PushTransport(), {})
        compose.setContent { ResoundTheme(if (dark) ThemeMode.Dark else ThemeMode.Light) { PushPage(repo, 0.dp) } }
        compose.onNodeWithText("添加通道").performClick(); compose.waitForIdle()
        compose.onNodeWithText(kind).performClick(); compose.waitForIdle()
        expand?.let { compose.onNodeWithText(it).performClick(); compose.waitForIdle() }
        val bmp = compose.runOnUiThread {
            val v = ShadowDialog.getLatestDialog().window!!.decorView
            Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888).also { v.draw(android.graphics.Canvas(it)) }
        }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    @Test fun localFolder() = shot("push-local", "手机文件夹", false)
    @Test fun localFolderDark() = shot("push-local-dark", "手机文件夹", true)
    @Test fun notion() = shot("push-notion", "Notion", false)
    @Test fun email() = shot("push-email", "邮件", false)
    @Test fun emailRecordsOpen() = editor("push-editor-email", app.resound.push.PushKind.Email, "整理结果")
    @Test fun folderEditor() = editor("push-editor-folder", app.resound.push.PushKind.MarkdownFolder, null)
    @Test fun webhookEditor() = editor("push-editor-webhook", app.resound.push.PushKind.Webhook, "原话")

    /** 只画“推什么”设置区，整段完整，可选先展开某一行 */
    private fun editor(name: String, kind: app.resound.push.PushKind, expand: String?) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val context = compose.activity
        val repo = AndroidPushChannels(context.getSharedPreferences("p", Context.MODE_PRIVATE), context.getSharedPreferences("o", Context.MODE_PRIVATE),
            object : PushSecrets {
                override fun read(ref: String) = ""
                override fun write(ref: String, value: String) = Unit
                override fun remove(ref: String) = Unit
            }, PushTransport(), {})
        compose.setContent {
            ResoundTheme(ThemeMode.Light) {
                var sub by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(app.resound.push.PushSubscription.defaults(kind)) }
                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.background(app.resound.ui.theme.Rs.colors.background).padding(16.dp),
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp)) {
                    SubscriptionEditor(sub, repo.capabilities(kind), app.resound.push.PushFormat.Markdown, kind, isNew = true) { sub = it }
                }
            }
        }
        compose.waitForIdle()
        expand?.let { compose.onNodeWithText(it).performClick(); compose.waitForIdle() }
        val bmp = compose.runOnUiThread {
            val v = compose.activity.window.decorView
            Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888).also { v.draw(android.graphics.Canvas(it)) }
        }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    @Test fun wecom() = shot("push-wecom", "企业微信", false)
}
