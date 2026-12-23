package app.resound.ui.link

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.resound.ui.theme.ResoundTheme
import app.resound.ui.theme.ThemeMode
import app.resound.ui.verify.RsSheet
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** 智能体请求授权：误碰外面、下滑、返回都不能关掉，只有两个按钮能作决定 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h852dp-xhdpi")
class AgentLinkRequestTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val title = "Muse 想继续同步你的记忆"

    private fun settle() { compose.mainClock.advanceTimeBy(2_000); compose.waitForIdle() }
    private fun tapOutside() { compose.onAllNodes(isRoot()).onLast().performTouchInput { click(Offset(width / 2f, height * 0.15f)) }; settle() }
    @Suppress("DEPRECATION")
    private fun pressBack() { compose.runOnUiThread { (ShadowDialog.getLatestDialog() as androidx.activity.ComponentDialog).onBackPressedDispatcher.onBackPressed() }; settle() }
    private fun swipe(text: String) { compose.onNodeWithText(text).performTouchInput { swipeDown(startY = 0f, endY = 1500f, durationMillis = 150) }; settle() }

    @Test fun onlyTheButtonsClose() {
        var later = 0; var allowed = 0; var shown by mutableStateOf(true)
        compose.setContent { ResoundTheme(ThemeMode.Light) { if (shown) RequestSheet("Muse", true, false, null, { later++; shown = false }) { allowed++ } } }
        settle()
        compose.onNodeWithText(title).assertIsDisplayed()
        val top = compose.onNodeWithText(title).getUnclippedBoundsInRoot().top
        shot()
        for (act in listOf({ tapOutside() }, { pressBack() }, { swipe(title) })) {
            act()
            compose.onNodeWithText(title).assertIsDisplayed()
            assertEquals(top, compose.onNodeWithText(title).getUnclippedBoundsInRoot().top)
        }
        assertEquals(0, later)
        compose.onNodeWithText("允许 30 分钟").performClick(); settle()
        assertEquals(1, allowed)
        compose.onNodeWithText("这次不用").performClick(); settle()
        assertEquals(1, later)
        compose.onNodeWithText(title).assertDoesNotExist()
    }

    /** 别的面板照旧能点外面、按返回关；也证明上面的动作确实点到了外面 */
    @Test fun otherSheetsStillCloseFromOutside() {
        var closed = 0; var shown by mutableStateOf(true)
        compose.setContent { ResoundTheme(ThemeMode.Light) { if (shown) RsSheet("普通面板", onDismiss = { closed++; shown = false }) {} } }
        settle(); tapOutside(); assertEquals(1, closed)
        compose.runOnUiThread { shown = true }
        settle(); pressBack(); assertEquals(2, closed)
    }

    private fun shot() {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val view = ShadowDialog.getLatestDialog().window!!.decorView
        val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(android.graphics.Canvas(bitmap)) }
        File(dir, "request.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }
}
