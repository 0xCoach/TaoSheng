package app.resound.ui.verify

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** 接近满屏的底部面板：往上甩一下，要自己停下来 */
@OptIn(ExperimentalMaterial3Api::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h852dp-xhdpi")
class SheetBounce350Test {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val insets = WindowInsets(top = 40.dp, bottom = 20.dp)

    /** 甩动后第 1～3 秒里面板还在动的帧数 */
    private fun movingFrames(contentHeight: Int, sheet: @Composable (SheetState, @Composable ColumnScope.() -> Unit) -> Unit): Int {
        lateinit var state: SheetState
        rule.mainClock.autoAdvance = false
        rule.setContent {
            state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            sheet(state) { Box(Modifier.fillMaxWidth().height(contentHeight.dp).testTag("body")) { Text("内容") } }
        }
        rule.mainClock.advanceTimeBy(1_500)
        rule.onNodeWithTag("body").performTouchInput {
            down(center); repeat(4) { moveBy(Offset(0f, 30f), 16) }; repeat(6) { moveBy(Offset(0f, -60f), 8) }; up()
        }
        rule.mainClock.advanceTimeBy(1_000)
        var last = state.requireOffset(); var moved = 0
        repeat(120) { rule.mainClock.advanceTimeByFrame(); val now = state.requireOffset(); if (kotlin.math.abs(now - last) > 0.5f) moved++; last = now }
        return moved
    }

    @Test fun systemSheetKeepsBouncing() {
        val moved = movingFrames(770) { state, body ->
            ModalBottomSheet(onDismissRequest = {}, sheetState = state, dragHandle = null, contentWindowInsets = { insets }, content = body)
        }
        println("SYSTEM moved=$moved")
        assertTrue("系统组件已不再反复弹（$moved 帧），可以考虑去掉 StableBottomSheet", moved > 30)
    }

    @Test fun ourSheetSettles() {
        val moved = movingFrames(770) { state, body ->
            StableBottomSheet(onDismissRequest = {}, sheetState = state, containerColor = Color.White, dragHandle = {}, insets = insets, content = body)
        }
        println("OURS moved=$moved")
        assertTrue("松手 1 秒后还在动：$moved 帧", moved == 0)
    }

    @Test fun everySheetUsesTheStableOne() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.exists() }
        val direct = root.walk().filter { it.extension == "kt" && it.name != "Sheets.kt" }
            .filter { Regex("(?<!\\w)ModalBottomSheet\\(").containsMatchIn(it.readText()) }.map { it.name }.toList()
        assertTrue("直接用了系统面板：$direct", direct.isEmpty())
    }
}
