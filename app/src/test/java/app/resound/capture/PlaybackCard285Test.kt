package app.resound.capture

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.resound.AppGraph
import app.resound.transcribe.*
import app.resound.ui.theme.ResoundTheme
import app.resound.ui.theme.ThemeMode
import app.resound.ui.transcript.PlaybackSkipCard
import app.resound.ui.verify.RsCard
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
class PlaybackCard285Test {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun normalFont() = checkCard(1f, listOf(4))
    @Test fun largestFont() = checkCard(2f, listOf(2, 2))

    private fun checkCard(scale: Float, rowSizes: List<Int>) {
        AppGraph.playbackSettings = PlaybackSettingsStore(PlaybackPreferences(PlaybackMode.NoRecord)) {}
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                ResoundTheme(ThemeMode.Light) {
                    Box(Modifier.padding(16.dp)) {
                        RsCard(padding = PaddingValues(horizontal = 20.dp, vertical = 18.dp)) {
                            PlaybackSkipCard(local = true, topDivider = false)
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("本机外放的声音").assertExists()
        val bounds = listOf("不录", "不转", "不整理", "转写并整理").map { label ->
            val node = compose.onNodeWithText(label, useUnmergedTree = true)
            val layouts = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            // 单行不换行时 didOverflowWidth 总是 true（段落按容器宽排版），改为比较文字实际宽度和可用宽度
            val l = layouts.single()
            assertTrue(label, l.lineCount == 1 && l.multiParagraph.intrinsics.maxIntrinsicWidth <= l.multiParagraph.width)
            node.fetchSemanticsNode().boundsInRoot
        }
        val rows = bounds.groupBy { it.top }
        assertEquals(rowSizes, rows.values.map { it.size })
        rows.values.forEach { row -> assertEquals(row.sortedBy { it.left }, row) }

        val dir = System.getenv("PLAYBACK_285_SHOTS")?.let(::File) ?: return
        dir.mkdirs()
        val bitmap = compose.runOnUiThread {
            val view = compose.activity.window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) }
        }
        File(dir, if (scale == 1f) "普通字体.png" else "最大字体.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }
}
