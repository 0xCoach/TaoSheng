package app.resound.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.official.*
import app.resound.ui.official.*
import app.resound.ui.theme.ResoundTheme
import app.resound.ui.theme.Rs
import app.resound.ui.theme.ThemeMode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate

/** 设 SCREEN_SHOTS=目录 时顺便存图，人工看排版。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35])
class LedgerSheetTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val at = 1_797_500_000_000
    private fun amount(vararg sources: Pair<CreditSource, Long>, unfinished: Int = 0) = LedgerAmount(sources.sumOf { it.second }, sources.toMap(), unfinished)
    private fun usage(category: LedgerCategory, title: String, charge: LedgerAmount, vararg times: Pair<RunTrigger, Int>, custom: Boolean = false) =
        LedgerUsage(category, title, custom, charge, times.toMap(), at, at.takeIf { charge.unfinished > 0 })
    private val digest = usage(LedgerCategory.Digest, "整理", amount(CreditSource.Trial to -3000L, CreditSource.Pack to -2217L, unfinished = 1),
        RunTrigger.Auto to 6, RunTrigger.Manual to 1)
    private val custom = usage(LedgerCategory.Skill, "把每天的客户沟通整理成跟进清单", amount(CreditSource.Pack to -40L), RunTrigger.Redo to 1, custom = true)
    private val days = listOf(
        LedgerDay("2026-12-17", 12_674, listOf(digest, usage(LedgerCategory.Transcribe, "转写", amount(CreditSource.Pack to -4017L), RunTrigger.Auto to 1),
            usage(LedgerCategory.Import, "导入", amount(CreditSource.Pack to -2300L), RunTrigger.Manual to 1),
            usage(LedgerCategory.Skill, "会议速记", amount(CreditSource.Pack to -1100L), RunTrigger.Auto to 2), custom), emptyList()),
        LedgerDay("2026-12-16", 900, listOf(usage(LedgerCategory.Ask, "问问", amount(CreditSource.Pack to -400L), RunTrigger.Manual to 3),
            usage(LedgerCategory.Topic, "专题", amount(CreditSource.Pack to -300L)), usage(LedgerCategory.Review, "回顾", amount(CreditSource.Pack to -200L))),
            listOf(LedgerCredit("8", at, LedgerKind.Redeem, "兑换码", amount(CreditSource.Pack to 350_000L)))))

    @Test fun numbersAndDays() {
        assertEquals(listOf("0.0", "不到 0.1", "0.1", "5.2", "100.0"), listOf(0L, 99L, 100L, 5217L, 100_000L).map(::shortPoints))
        val today = LocalDate.of(2026, 12, 17)
        assertEquals(listOf("今天" to "12 月 17 日", "昨天" to "12 月 16 日", "12 月 14 日" to "周一", "2025 年 12 月 31 日" to "周三"),
            listOf(today, today.minusDays(1), today.minusDays(3), LocalDate.of(2025, 12, 31)).map { dayLabel(it, today) })
    }

    @Test fun feedbackHasNoLocalNames() {
        val text = ledgerFeedback("TS-ABCD-1234", "2026-12-17", custom)
        assertTrue(text.startsWith("涛声支持编号 TS-ABCD-1234\n日期 2026-12-17\n功能 技能 · 自定义技能\n点数 不到 0.1\n最近一次 "))
        assertFalse(custom.title in text)
        assertTrue("未完成 1 次，最近 " in ledgerFeedback(null, "2026-12-17", digest))
    }

    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun light() = show("light", ThemeMode.Light)
    @Test @Config(qualifiers = "w320dp-h852dp-xhdpi") fun smallDark() = show("small-dark", ThemeMode.Dark)

    private fun show(name: String, theme: ThemeMode) {
        val copied = mutableListOf<String>()
        compose.setContent { ResoundTheme(theme) {
            Column(Modifier.fillMaxSize().background(Rs.colors.elevated).padding(20.dp)) {
                LedgerDays(days, emptyList(), LocalDate.of(2026, 12, 17)) { day, usage -> copied += day.date + usage.title }
            }
        } }
        compose.onNodeWithText("共 12.7 点").assertExists()
        compose.onNodeWithText("不到 0.1").assertExists()
        compose.onNodeWithText("+350.0").assertExists()
        compose.onNodeWithText("转写").performClick()
        compose.onNodeWithText("录音时自动转写", substring = true).assertExists()
        compose.onNodeWithText("整理").performClick()
        compose.onNodeWithText("录音时自动转写", substring = true).assertDoesNotExist()
        compose.onNodeWithText("自动 6 次，手动 1 次", substring = true).assertExists()
        compose.onNodeWithText("扣自体验点 3.0，加量包 2.2").assertExists()
        compose.onNodeWithText("复制反馈信息").performClick()
        assertEquals(listOf("2026-12-17整理"), copied)
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val bitmap = compose.runOnUiThread { val view = compose.activity.window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) } }
        File(dir, "ledger-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
