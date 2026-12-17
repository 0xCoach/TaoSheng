package app.resound.ui.official

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import app.resound.official.*
import app.resound.ui.theme.ResoundTheme
import app.resound.ui.theme.Rs
import app.resound.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 卡 323：余额按自己的用量估算，规则由后台下发，公告只显示最新一条 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h900dp-xhdpi")
class CreditsPage323Test {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private fun catalog(store: Storefront?, notices: List<Notice> = emptyList()) =
        Catalog(emptyList(), emptySet(), mapOf(OfficialFeature.Digest to 2), null, notices, 0, store)
    private fun store(rules: List<String> = emptyList(), rate: Double? = null, line: String? = null) =
        Storefront("", "", "", "", "", "", emptyMap(), false, "", "", digestMinutesPerCredit = rate, balanceLine = line, rules = rules)

    @Test fun balancePrefersOwnUsageThenServerThenOldRate() {
        assertEquals("约够整理 200 分钟的说话", balanceLine(100_000, catalog(null), null))
        assertEquals("约 250 分钟", balanceLine(100_000, catalog(store(rate = 2.5, line = "约 {minutes} 分钟")), null))
        assertEquals("按你最近的用法，约够整理 300 分钟的说话", balanceLine(100_000, catalog(store(rate = 2.5)), UsageEstimate(3.0, null)))
        assertEquals("最近约 3,000 分钟", balanceLine(1_000_000, catalog(null), UsageEstimate(3.0, "最近约 {minutes} 分钟")))
        assertNull(balanceLine(0, catalog(null), null))
        assertNull(balanceLine(100_000, null, null))
    }

    @Test fun rulesFollowServerAndOlderNoticesFold() {
        val day = 86_400_000L; val now = System.currentTimeMillis()
        show {
            BalanceHero(Wallet(0, 500_000, null, 1, null, false, true), catalog(null), UsageEstimate(3.0, null), null, false) {}
            RulesCard(catalog(store(rules = listOf("后台写的规则")), listOf(Notice("old", "较早的公告", now - 9 * day), Notice("new", "最新的公告", now - day))), null)
        }
        compose.onNodeWithText("· 后台写的规则").assertExists()
        compose.onNodeWithText("· 服务出故障、或整理没写完被截断时不扣点。").assertDoesNotExist()
        compose.onNodeWithText("公告：最新的公告").assertExists()
        compose.onNodeWithText("公告：较早的公告").assertDoesNotExist()
        shot("credits-folded")
        compose.onNodeWithText("历史公告（1）").performClick()
        compose.onNodeWithText("公告：较早的公告").assertExists()
        shot("credits-open")
    }

    @Test fun builtInRulesWithoutCatalog() {
        show { RulesCard(null, null) }
        compose.onNodeWithText("· 服务出故障、或整理没写完被截断时不扣点。").assertExists()
    }

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) = compose.setContent {
        ResoundTheme(ThemeMode.Light) {
            Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) { content() }
        }
    }

    /** SCREEN_SHOTS=目录 时才画 */
    private fun shot(name: String) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(android.graphics.Canvas(bitmap)) }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
