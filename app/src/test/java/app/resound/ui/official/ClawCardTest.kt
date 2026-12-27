package app.resound.ui.official

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.claw.ClawService
import app.resound.claw.ClawState
import app.resound.claw.Phase
import app.resound.link.opening
import app.resound.link.AgentLink
import app.resound.link.AgentLinkState
import app.resound.link.LinkAccess
import app.resound.ui.link.AgentLinkCard
import app.resound.ui.verify.RsCard
import org.junit.Assert.assertEquals
import androidx.compose.runtime.mutableStateOf
import app.resound.digest.SecretStore
import app.resound.ui.theme.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h852dp-xhdpi")
class ClawCardTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private fun snapshot(name: String) {
        System.getenv("SCREEN_SHOTS")?.let { dir ->
            val image = compose.runOnUiThread {
                val view = compose.activity.window.decorView
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    .also { view.draw(android.graphics.Canvas(it)) }
            }
            File(dir, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test fun pairedSwitchExplainsAndControlsOpening() {
        val off = ClawState(Phase.Paused, true)
        val state = mutableStateOf(off)
        compose.setContent {
            ResoundTheme(ThemeMode.Light) {
                Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp)) {
                    RsCard(padding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                        PairedWeChatRow(state.value, open = {
                            state.value = ClawState(Phase.Online, true, opening = opening(android.os.SystemClock.elapsedRealtime(), null))
                        }, close = { state.value = off })
                    }
                }
            }
        }
        val switch = compose.onNodeWithContentDescription("微信连接", substring = true)
        switch.assertIsOff().assert(hasContentDescription("先开放 30 分钟，再去微信发消息", substring = true))
        snapshot("wechat-off.png")
        switch.performClick()
        switch.assertIsOn().assert(hasContentDescription("30 分钟后关闭", substring = true))
        snapshot("wechat-on.png")
        switch.performClick()
        switch.assertIsOff()
    }

    @Test fun firstUseGoesToDetailsAndOnlyPairedEligibleCardsOpenDirectly() {
        val paired = mutableStateOf(false)
        val allowed = mutableStateOf(true)
        val weChat = mutableStateOf(false)
        val agent = mutableStateOf(false)
        var visits = 0
        val now = android.os.SystemClock.elapsedRealtime()
        val session = opening(now, null)
        compose.setContent {
            ResoundTheme(ThemeMode.Light) {
                Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    val state = if (weChat.value) ClawState(Phase.Online, true, opening = session)
                        else if (paired.value) ClawState(Phase.Paused, true) else ClawState()
                    WeChatEntryCard(state, allowed.value, { weChat.value = true }, { weChat.value = false }) { visits++ }
                    val links = if (paired.value) listOf(AgentLink("one", "助手", now, now, now)) else emptyList()
                    AgentLinkCard(AgentLinkState(true, if (allowed.value) LinkAccess.Member else LinkAccess.NonMember,
                        links = links, opening = session.takeIf { agent.value }), now, onStart = { agent.value = true }, onClose = { agent.value = false }) { visits++ }
                }
            }
        }
        compose.onAllNodesWithText("去连接").assertCountEquals(2).apply { get(0).performClick(); get(1).performClick() }
        compose.runOnIdle { assertEquals(2, visits); paired.value = true; allowed.value = false }
        compose.onNodeWithText("一键打开").assertDoesNotExist()
        compose.runOnIdle { allowed.value = true }
        val wx = compose.onNodeWithContentDescription("微信连接，", substring = true)
        val link = compose.onNodeWithContentDescription("智能体连接，", substring = true)
        wx.assertIsOff()
        link.assertIsOff()
        snapshot("connections-closed.png")
        wx.performClick().assertIsOn()
        link.assertIsOff().performClick().assertIsOn()
        snapshot("connections-open.png")
        link.performClick().assertIsOff()
        wx.assertIsOn().performClick().assertIsOff()
        compose.runOnIdle { assertEquals(2, visits) }
    }

    @Test fun connectRequiresExplicitConsent() {
        val service = ClawService(CoroutineScope(Dispatchers.Default),
            SecretStore(compose.activity, "test-claw", "mock"), { error("不应调用网络") })
        compose.setContent {
            ResoundTheme(ThemeMode.Light) {
                Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp)) {
                    ClawEntry(true, service)
                }
            }
        }
        compose.onNodeWithText("微信连接").assertIsDisplayed()
        compose.onNodeWithText("去连接").performClick()
        compose.onNodeWithText("微信 ClawBot", substring = true).assertIsDisplayed()
        compose.onNodeWithText("首次配对后自动开放", substring = true).assertIsDisplayed()
        compose.onNodeWithText("同意并获取二维码").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("仅响应配对微信", substring = true).assertExists()
        System.getenv("SCREEN_SHOTS")?.let { dir ->
            val image = compose.runOnUiThread {
                val view = requireNotNull(org.robolectric.shadows.ShadowDialog.getLatestDialog().window).decorView
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    .also { view.draw(android.graphics.Canvas(it)) }
            }
            File(dir, "claw.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
