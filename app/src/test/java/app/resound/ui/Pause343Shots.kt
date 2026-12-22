package app.resound.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.capture.*
import app.resound.ui.theme.*
import app.resound.ui.today.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** 卡 343：暂停面板的自定义与停止。SCREEN_SHOTS=目录 时另存图片 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h700dp-xhdpi")
class Pause343Shots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val calls = mutableListOf<String>()
    private var until = 0L
    private val capture = object : CaptureController {
        override val status = MutableStateFlow(CaptureStatus(CaptureState.Listening, 0))
        override fun start() { calls += "start"; status.value = CaptureStatus(CaptureState.Listening, 0) }
        override fun stop() { calls += "stop"; status.value = CaptureStatus(CaptureState.Stopped, 0) }
        override fun pause(minutes: Int) { calls += "pause$minutes" }
        override fun pauseUntil(at: Long) { calls += "until"; until = at }
        override fun resume() { calls += "resume" }
    }
    @After fun clear() { HomeSnacks.current = null }
    private fun sheet(mode: ThemeMode = ThemeMode.Light) = compose.setContent { ResoundTheme(mode) {
        Box(Modifier.fillMaxSize().background(Rs.colors.background)) { ListenSheet(capture) {} } } }

    // 别的测试可能已装好 AppGraph.privacy，删除区块随之出现同名选项；暂停时长排在它上面
    private fun pauseChoice(text: String) = compose.onAllNodesWithText(text).onFirst()

    @Test fun fixedChoices() {
        sheet()
        compose.onNodeWithText("15 分钟").assertDoesNotExist()
        shoot("1-面板")
        pauseChoice("1 小时").performClick()
        compose.onNodeWithText("暂停").performClick()
        compose.runOnIdle { assertEquals(listOf("pause60"), calls) }
    }
    @Test fun customPausesToExactTime() {
        sheet()
        pauseChoice("自定义").performClick(); compose.waitForIdle()
        compose.onNodeWithText("后自动恢复", substring = true).assertExists()
        shoot("2-自定义")
        compose.onNodeWithText("暂停").performClick()
        compose.runOnIdle {
            assertEquals(listOf("until"), calls)
            assertEquals("正好是整点或半点", 0L, until % 1_800_000)
            assertTrue(until > System.currentTimeMillis())
        }
    }
    @Test fun customDark() { sheet(ThemeMode.Dark); pauseChoice("自定义").performClick(); shoot("3-深色") }

    @Test fun stopCanBeUndone() {
        sheet()
        compose.onNodeWithText("停止聆听，直到我手动开启").performClick()
        compose.runOnIdle { assertEquals(listOf("stop"), calls); runBlocking { HomeSnacks.current!!.onAction() }; assertEquals("start", calls.last()) }
    }
    @Test fun undoReturnsToManualPause() {
        val at = System.currentTimeMillis() + 3_600_000
        capture.status.value = CaptureStatus(CaptureState.Paused, 0, at)
        sheet(); shoot("4-已暂停")
        compose.onNodeWithText("停止聆听，直到我手动开启").performClick()
        compose.runOnIdle { runBlocking { HomeSnacks.current!!.onAction() }; assertEquals(listOf("stop", "until"), calls); assertEquals(at, until) }
    }
    @Test fun changeLengthSheet() {
        compose.setContent { ResoundTheme(ThemeMode.Light) { Box(Modifier.fillMaxSize().background(Rs.colors.background)) {
            PauseLengthSheet(capture, 30, { calls += "pick$it" }, { calls += "custom" }, {}) {} } } }
        compose.onNodeWithText("自定义").performClick(); compose.waitForIdle()
        shoot("5-改时长")
        compose.onNodeWithText("暂停到这个时间").performClick()
        compose.runOnIdle { assertEquals(listOf("custom"), calls) }
    }
    @Test fun stoppedSnack() {
        compose.setContent { ResoundTheme(ThemeMode.Light) { Box(Modifier.fillMaxSize().background(Rs.colors.background)) { HomeSnackBar(0.dp) } } }
        compose.runOnIdle { stopListening(capture) }
        compose.waitForIdle()
        compose.onNodeWithText("已停止聆听").assertExists()
        compose.onNodeWithText("撤销").performClick()
        compose.runOnIdle { assertEquals(listOf("stop", "start"), calls) }
    }

    private fun shoot(name: String) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        compose.waitForIdle()
        val bitmap = compose.runOnUiThread {
            val view = (ShadowDialog.getLatestDialog()?.window ?: compose.activity.window).decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) }
        }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
