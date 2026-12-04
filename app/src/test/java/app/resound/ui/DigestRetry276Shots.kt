package app.resound.ui

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.resound.PipelineProgress
import app.resound.digest.MemoryRepository
import app.resound.ui.preview.*
import app.resound.ui.theme.*
import app.resound.ui.today.OverviewCard
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w320dp-h568dp-xhdpi")
class DigestRetry276Shots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun retryRemainsClickableDuringTranscription() {
        var clicks = 0
        val paused = kotlinx.coroutines.flow.MutableStateFlow(app.resound.digest.DigestState(5722, false, null,
            "上次整理结果未能保存，已暂停自动请求", 0))
        val memory = object : MemoryRepository by FakeMemoryRepository() {
            override val state = paused
            override fun runNow() { clicks++ }
        }
        val capture = FakeCaptureController()
        val transcripts = FakeTranscriptRepository()
        PipelineProgress.stage(PipelineProgress.Stage.Transcribe)
        try {
            compose.mainClock.autoAdvance = false
            compose.setContent {
                ResoundTheme(ThemeMode.Light) {
                    OverviewCard(capture, memory, transcripts, true, 20000, 0, 0, null, {}, {})
                }
            }
            compose.mainClock.advanceTimeBy(800)
            compose.onNodeWithText("重试整理").assertIsDisplayed().performClick()
            Assert.assertEquals(1, clicks)
            // 没有整理错误时，转写中的按钮显示进度，不显示“重试整理”。
            paused.value = paused.value.copy(lastError = null)
            compose.mainClock.advanceTimeBy(800)
            Assert.assertTrue(compose.onAllNodesWithText("重试整理").fetchSemanticsNodes().isEmpty())
            paused.value = paused.value.copy(lastError = "上次整理结果未能保存，已暂停自动请求")
            compose.mainClock.advanceTimeBy(800)
            val bitmap = compose.runOnUiThread {
                val root = compose.activity.window.decorView
                Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888).also { root.draw(android.graphics.Canvas(it)) }
            }
            val output = File("build/screenshots/276/转写中重试整理.png")
            output.parentFile!!.mkdirs()
            output.outputStream().use { Assert.assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { PipelineProgress.finish() }
    }
}
