package app.resound.ui.link

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.unit.dp
import app.resound.link.*
import app.resound.ui.theme.ResoundTheme
import app.resound.ui.theme.ThemeMode
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h1050dp-xhdpi")
class AgentLinkCountdownTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    /** 智能体一读取就续到 30 分钟，不能因为页面上的时间旧了几秒而显示 31 */
    @Test fun renewalNeverShowsMoreThanThirtyMinutes() {
        val start = System.currentTimeMillis()
        val link = AgentLink("a", "Muse", start, start, start)
        fun opened(at: Long) = AgentLinkState(true, LinkAccess.Member, links = listOf(link), opening = LinkOpening(at + 30 * 60_000, at + 120 * 60_000, "a"))
        var state by mutableStateOf(opened(start))
        compose.mainClock.autoAdvance = false
        compose.setContent { ResoundTheme(ThemeMode.Light) { AgentLinkContent(state, false, null, 0.dp, AgentLinkActions()) } }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithContentDescription("还剩 30 分钟").assertExists()
        // 页面上的时间旧了一点，还没到下一次刷新
        Thread.sleep(60)
        state = opened(System.currentTimeMillis())
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        compose.onNodeWithContentDescription("还剩 30 分钟").assertExists()
        compose.onNodeWithContentDescription("还剩 31 分钟").assertDoesNotExist()
    }
}
