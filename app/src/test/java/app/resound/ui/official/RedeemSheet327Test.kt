package app.resound.ui.official

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.official.*
import app.resound.ui.theme.ResoundTheme
import app.resound.ui.theme.ThemeMode
import app.resound.ui.verify.RsSheet
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.lang.reflect.Proxy

/** 327：不让关的面板被划走后要回来，不能留下看不见的窗口挡住整页；兑换成功要明确告诉用户。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h852dp-xhdpi")
class RedeemSheet327Test {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private fun wallet(paid: Long, member: Membership? = null) = Wallet(335_000, paid, null, 1, null, true, false, member)

    private fun service(before: Wallet?, after: Wallet) = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(OfficialService::class.java)) { _, m, _ ->
        when (m.name) { "getWallet" -> MutableStateFlow(before); "redeem" -> after; else -> throw UnsupportedOperationException(m.name) }
    } as OfficialService

    private fun swipeAway(title: String) {
        compose.onNodeWithText(title).performTouchInput { swipeDown(startY = 0f, endY = 1800f, durationMillis = 150) }
        compose.mainClock.advanceTimeBy(3_000)
        compose.waitForIdle()
    }

    @Test fun refusedDismissBringsTheSheetBack() {
        var asked = 0
        compose.setContent { ResoundTheme(ThemeMode.Light) { RsSheet("不能关", onDismiss = { asked++ }) { Text("内容"); Spacer(Modifier.height(200.dp)) } } }
        compose.waitForIdle()
        swipeAway("不能关")
        assertEquals(1, asked)
        compose.onNodeWithText("不能关").assertIsDisplayed()
    }

    @Test fun redeemShowsWhatArrivedThenContinues() {
        var done: Wallet? = null
        val after = wallet(150_000)
        compose.setContent { ResoundTheme(ThemeMode.Light) { RedeemSheet(service(wallet(0), after), { done = it }, { fail("不该当成取消") }) } }
        shot("redeem-empty")
        compose.onNode(hasSetTextAction()).performTextInput("ABCD-EFGH-JKLM-NPQR-STUV")
        compose.waitForIdle(); shot("redeem-filled")
        compose.mainClock.autoAdvance = false
        compose.onAllNodesWithText("兑换").onLast().performClick()
        listOf(400L, 400L, 600L).forEachIndexed { i, ms -> compose.mainClock.advanceTimeBy(ms); shot("redeem-success-$i") }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNodeWithText("+150 点").assertIsDisplayed()
        assertNull(done)
        swipeAway("兑换成功")
        assertSame(after, done)
    }

    @Test fun pullsCodeOutOfPastedMessage() {
        assertEquals("ABCDEFGHJKLMNPQR", redeemCode("你的涛声兑换码：abcd-efgh-jklm-npqr，30 天内有效"))
        assertEquals("ABCDEFGHJKLMNPQRSTUV", redeemCode("ABCDEFGHJKLMNPQRSTUV"))
        assertEquals("ABCDEFGHJKLMNPQRSTUV", redeemCode("ABCD EFGH JKLM NPQR STUV\n"))
        assertEquals("ABCDE", redeemCode("abcd-e"))
        assertEquals("", redeemCode("兑换码"))
    }

    @Test fun gainNeverGuesses() {
        val member = Membership(MemberTier.Plus, "月卡", 0, 1, 0, 1, 9)
        assertEquals("已到账", redeemGain(null, wallet(150_000)))
        assertEquals("月卡已到账", redeemGain(wallet(0), wallet(0, member)))
        assertEquals("+150 点", redeemGain(wallet(0, member), wallet(150_000, member)))
    }

    private fun shot(name: String) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val view = org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(android.graphics.Canvas(bitmap)) }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
