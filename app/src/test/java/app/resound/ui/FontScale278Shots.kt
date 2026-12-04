package app.resound.ui

import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import app.resound.PipelineProgress
import app.resound.digest.DigestState
import app.resound.digest.MemoryRepository
import app.resound.ui.preview.*
import app.resound.ui.theme.*
import app.resound.ui.today.OverviewCard
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import java.io.File

/** 今天页状态卡在系统字体放大时的样子：正在转写、整理出错两种状态。只在设置 SCREEN_SHOTS 时出图。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w360dp-h780dp-xhdpi")
class FontScale278Shots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun overviewCardAcrossFontScales() {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val state = MutableStateFlow(DigestState(120, false, null, null, 0))
        val memory = object : MemoryRepository by FakeMemoryRepository() { override val state = state }
        var scale by androidx.compose.runtime.mutableFloatStateOf(1f)
        PipelineProgress.stage(PipelineProgress.Stage.Transcribe)
        try {
            compose.mainClock.autoAdvance = false
            compose.setContent {
                val d = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(d.density, scale)) {
                    ResoundTheme(ThemeMode.Light) {
                        OverviewCard(FakeCaptureController(), memory, FakeTranscriptRepository(), true, 20000, 3, 0, null, {}, {})
                    }
                }
            }
            for (s in listOf(1.3f, 1.5f, 2f)) for (error in listOf(null, "上次整理结果未能保存，已暂停自动请求")) {
                scale = s; state.value = state.value.copy(lastError = error)
                compose.mainClock.advanceTimeBy(800)
                val bitmap = compose.runOnUiThread {
                    val root = compose.activity.window.decorView
                    Bitmap.createBitmap(root.width, root.height / 2, Bitmap.Config.ARGB_8888).also { root.draw(android.graphics.Canvas(it)) }
                }
                File(dir, "状态卡-${s}倍-${if (error == null) "转写中" else "出错"}.png").outputStream()
                    .use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        } finally { PipelineProgress.finish() }
    }
}
