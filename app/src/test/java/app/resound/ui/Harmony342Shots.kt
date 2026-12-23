package app.resound.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.resound.importer.*
import app.resound.ui.theme.*
import app.resound.ui.verify.FolderImportSection
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** 卡 342：卓易通里主推直接选文件，并说清手机文件的入口；普通安卓不受影响。SCREEN_SHOTS=目录 时另存图片 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h900dp-xhdpi")
class Harmony342Shots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val imports = object : FolderImports {
        override val state = MutableStateFlow(FolderImportState(emptyList(), false))
        override suspend fun preview(tree: Uri): FolderPreview = error("unused")
        override fun add(tree: Uri, kind: ImportKind, history: FolderHistory) {}
        override fun add(tree: Uri, kind: ImportKind, importExisting: Boolean) {}
        override fun setHistory(id: String, history: FolderHistory) {}
        override fun remove(id: String) {}
        override fun setKind(id: String, kind: ImportKind) {}
        override fun setEnabled(id: String, enabled: Boolean) {}
        override fun scanNow() {}
    }
    private fun open(container: Boolean) {
        compose.setContent { ResoundTheme(ThemeMode.Light) { Box(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp())) { FolderImportSection(imports, container) } } }
        compose.onNodeWithText("+").performClick()
        compose.waitForIdle()
    }
    private fun Int.dp() = androidx.compose.ui.unit.Dp(toFloat())

    @Test fun containerLeadsToFiles() {
        open(true)
        compose.onNodeWithText("分享给涛声", substring = true).assertDoesNotExist()
        shoot("1-选来源")
        compose.onNodeWithText("直接选录音文件").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("我的设备（鸿蒙）", substring = true).assertExists()
        compose.onNodeWithText("兼容应用数据", substring = true).assertExists()
        shoot("2-怎么选")
    }
    @Test fun containerCallGuide() {
        open(true)
        compose.onNodeWithText("通话录音", substring = false).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("我的设备（鸿蒙）", substring = true).assertExists()
        compose.onNodeWithText("兼容应用数据", substring = true).assertExists()
        shoot("3-通话录音")
    }
    @Test fun ordinaryAndroidUnchanged() {
        open(false)
        compose.onNodeWithText("直接选录音文件").assertDoesNotExist()
        compose.onNodeWithText("分享给涛声", substring = true).assertExists()
        shoot("4-普通安卓选来源")
    }

    private fun shoot(name: String) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val bitmap = compose.runOnUiThread {
            val view = (ShadowDialog.getLatestDialog()?.window ?: compose.activity.window).decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) }
        }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
