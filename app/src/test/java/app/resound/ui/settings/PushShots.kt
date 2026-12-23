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
    @Test fun emailEditor() = editor("push-editor-email", app.resound.push.PushKind.Email, null)
    @Test fun emailRecordsDetail() = editor("push-detail-records", app.resound.push.PushKind.Email, PushDetail.Records)
    @Test fun todayTimeDetail() = editor("push-detail-today", app.resound.push.PushKind.Notion, PushDetail.RecordsTime,
        app.resound.push.PushTiming.Today(listOf(12 * 60, 22 * 60), setOf(1, 2, 3, 4, 5)))
    @Test fun audioDetail() = editor("push-detail-audio", app.resound.push.PushKind.MarkdownFolder, PushDetail.Audio)
    @Test fun folderEditor() = editor("push-editor-folder", app.resound.push.PushKind.MarkdownFolder, null)
    @Test fun webhookEditor() = editor("push-editor-webhook", app.resound.push.PushKind.Webhook, null)
    @Test fun wecomEditor() = editor("push-editor-wecom", app.resound.push.PushKind.WeCom, null)
    @Test fun emailEditorDark() = editor("push-editor-email-dark", app.resound.push.PushKind.Email, null, dark = true)

    /** 只画“推什么”设置区，整段完整，可选先展开某一行 */
    private fun editor(name: String, kind: app.resound.push.PushKind, detail: PushDetail?, timing: app.resound.push.PushTiming? = null, dark: Boolean = false) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val context = compose.activity
        val repo = AndroidPushChannels(context.getSharedPreferences("p", Context.MODE_PRIVATE), context.getSharedPreferences("o", Context.MODE_PRIVATE),
            object : PushSecrets {
                override fun read(ref: String) = ""
                override fun write(ref: String, value: String) = Unit
                override fun remove(ref: String) = Unit
            }, PushTransport(), {})
        compose.setContent {
            ResoundTheme(if (dark) ThemeMode.Dark else ThemeMode.Light) {
                var sub by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(app.resound.push.PushSubscription.defaults(kind)
                    .let { s -> timing?.let { s.copy(recordsTiming = it) } ?: s }.let { s -> if (kind == app.resound.push.PushKind.MarkdownFolder) s.copy(audio = app.resound.push.AudioPush.Speech, audioLayout = app.resound.push.AudioLayout.Bundled, footprint = true, topics = true, things = true, sleep = true) else s }) }
                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.background(app.resound.ui.theme.Rs.colors.elevated).padding(20.dp),
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
                    if (detail != null) SubscriptionDetail(detail, sub, kind) { sub = it }
                    else SubscriptionEditor(sub, repo.capabilities(kind), app.resound.push.PushFormat.Markdown, kind, isNew = true) { sub = it }
                }
            }
        }
        compose.waitForIdle()
        val bmp = compose.runOnUiThread {
            val v = compose.activity.window.decorView
            Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888).also { v.draw(android.graphics.Canvas(it)) }
        }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    @Test fun wecom() = shot("push-wecom", "企业微信", false)
}
