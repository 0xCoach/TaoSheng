package app.resound.ui.transcript

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.transcribe.TranscriptLine
import app.resound.ui.theme.*
import app.resound.ui.today.TimelineSelection
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import java.io.File

/** 原话多选（勾选几组话，一起指定是谁说的）：平时和多选时的样子，只供人工查看 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h852dp-xhdpi")
class SpeakerPickShotsTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    @Test fun pickModeAndBar() {
        val dir = File(System.getenv("PICK_SHOTS") ?: File(compose.activity.cacheDir, "speaker-pick").path).apply { mkdirs() }
        val at = 1_794_900_000_000L
        val lines = listOf(
            TranscriptLine(1, at, at + 3000, "明天上午找张伟把方案过一遍", "0", segmentId = 1),
            TranscriptLine(2, at + 3000, at + 6000, "好的，我把材料先发你", "1", segmentId = 1),
            TranscriptLine(3, at + 6000, at + 9000, "预算大概二十万左右", "1", segmentId = 1),
            TranscriptLine(4, at + 9000, at + 12000, "行，下个月十五号前定下来", "0", segmentId = 1),
        )
        val order = speakerGroups(lines).map { it.first().id }
        val pick = TimelineSelection()
        var theme by mutableStateOf(ThemeMode.Light)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ResoundTheme(theme) {
                CompositionLocalProvider(LocalSpeakerPick provides SpeakerPick(pick, order)) {
                    Box(Modifier.fillMaxSize().background(Rs.colors.elevated)) {
                        Column(Modifier.padding(20.dp)) { SpeakerLines(lines) }
                        SpeakerPickBar(pick, 0.dp) { }
                    }
                }
            }
        }
        fun shot(name: String) {
            repeat(4) { compose.mainClock.advanceTimeBy(300); org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle() }
            val bitmap = compose.runOnUiThread {
                val view = compose.activity.window.decorView
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) }
            }
            File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        shot("Light-normal")
        compose.runOnIdle { pick.start(1) }
        shot("Light-pick-1")
        compose.runOnIdle { pick.toggle(1, order) }
        shot("Light-pick-0")
        compose.runOnIdle { pick.start(1); pick.toggle(4, order); theme = ThemeMode.Dark }
        shot("Dark-pick-2")
    }
}
