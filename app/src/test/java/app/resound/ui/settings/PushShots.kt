package app.resound.ui.settings

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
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

    private fun shot(name: String, kind: String, dark: Boolean, expand: Boolean = false) {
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
        if (expand) { compose.onNodeWithText("更多设置").performClick(); compose.waitForIdle() }
        val bmp = compose.runOnUiThread {
            val v = ShadowDialog.getLatestDialog().window!!.decorView
            Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888).also { v.draw(android.graphics.Canvas(it)) }
        }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    @Test fun localFolder() = shot("push-local", "手机文件夹", false)
    @Test fun localFolderMore() = shot("push-local-more", "手机文件夹", true, expand = true)
    @Test fun notion() = shot("push-notion", "Notion", false)
}
