package app.resound.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.digest.DigestState
import app.resound.digest.MemoryRepository
import app.resound.ui.preview.*
import app.resound.ui.theme.*
import app.resound.ui.today.EmptyTimeline
import app.resound.ui.today.OverviewCard
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import java.io.File
import java.time.LocalDate

/** 328：看前几天时也能直接整理，句数只算那一天。SCREEN_SHOTS=目录 时另存截图 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h852dp-xhdpi")
class PastDigest328Test {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun pastDayCanStartDigestAndShowsItsOwnCount() {
        var clicks = 0
        val state = MutableStateFlow(DigestState(621, false, null, "额度不够了", 0))
        val memory = object : MemoryRepository by FakeMemoryRepository() {
            override val state = state
            override fun runNow() { clicks++ }
        }
        val capture = FakeCaptureController(); val transcripts = FakeTranscriptRepository()
        compose.setContent { ResoundTheme(ThemeMode.Light) {
            Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                OverviewCard(capture, memory, transcripts, true, 5_400_000, 0, 0, LocalDate.of(2026, 12, 16), {}, {}, waitingLines = 559)
                OverviewCard(capture, memory, transcripts, false, 5_400_000, 0, 0, LocalDate.of(2026, 12, 15), {}, {}, waitingLines = 12)
                OverviewCard(capture, memory, transcripts, true, 5_400_000, 8, 0, LocalDate.of(2026, 12, 14), {}, {})
                EmptyTimeline(559) {}
            }
        } }
        compose.onNodeWithText("还有 559 句原话没整理 · 额度不够了").assertIsDisplayed()
        compose.onNodeWithText("重试整理").performClick()
        Assert.assertEquals(1, clicks)
        compose.onAllNodesWithText("句原话没整理", substring = true).assertCountEquals(2)
        compose.onNodeWithText("设置模型").assertIsDisplayed()
        compose.onNodeWithText("这一天有 559 句原话等着整理").assertIsDisplayed()
        System.getenv("SCREEN_SHOTS")?.let { dir ->
            val view = compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            compose.runOnUiThread { view.draw(android.graphics.Canvas(bitmap)) }
            File(dir).mkdirs(); File(dir, "past-digest.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
