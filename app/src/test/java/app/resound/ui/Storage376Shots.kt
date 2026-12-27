package app.resound.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.storage.*
import app.resound.transcribe.local.LocalBackend
import app.resound.ui.settings.*
import app.resound.ui.theme.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import java.io.File

/** 卡 376：存储空间页。SCREEN_SHOTS=目录 时另存图片 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h852dp-xhdpi")
class Storage376Shots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    // 合成数字
    private val report = StorageReport(mapOf(StorageKind.Audio to 640_000_000L, StorageKind.Models to 480_000_000L, StorageKind.Records to 200_000_000L,
        StorageKind.Safety to 190_000_000L, StorageKind.Cache to 3_000_000L, StorageKind.Other to 60_000_000L), 82_000_000_000L)

    @Test fun light() = shot(ThemeMode.Light)
    @Test fun dark() = shot(ThemeMode.Dark)

    private fun shot(mode: ThemeMode) {
        val opened = mutableListOf<StorageKind>(); var cache = 0
        show(mode) { StorageContent(report, false, 0.dp, "/data/user/0/app.resound", { cache++ }, { opened += it }) }
        compose.onNodeWithText("1.6 GB").assertExists()
        save("376-存储空间-$mode")
        compose.onNodeWithText("缓存").performClick(); compose.onNodeWithText("录音").performClick(); compose.onNodeWithText("其他").performClick()
        compose.runOnIdle { assertEquals(1, cache); assertEquals(listOf(StorageKind.Audio), opened) }
    }

    @Test fun modelsAskTwiceAndProtectTheOneInUse() {
        var asking by mutableStateOf<LocalBackend?>(null); val deleted = mutableListOf<LocalBackend>()
        show(ThemeMode.Light) { Column(Modifier.padding(20.dp)) {
            ModelRows(mapOf(LocalBackend.Npu to (240_000_000L to ModelRemoval.Blocked), LocalBackend.Cpu to (230_000_000L to ModelRemoval.Spare)), asking, { asking = it }) { deleted += it } } }
        compose.onAllNodesWithText("删除").assertCountEquals(1)
        compose.onNodeWithText("删除").performClick()
        compose.runOnIdle { assertTrue(deleted.isEmpty()) }
        save("376-模型")
        compose.onNodeWithText("确定删除").performClick()
        compose.runOnIdle { assertEquals(listOf(LocalBackend.Cpu), deleted) }
    }

    private fun show(mode: ThemeMode, content: @Composable () -> Unit) = compose.setContent {
        ResoundTheme(mode) { Box(Modifier.fillMaxSize().background(Rs.colors.background)) { content() } }
    }
    private fun save(name: String) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val bitmap = compose.runOnUiThread { compose.activity.window.decorView.let { view ->
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) } } }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
