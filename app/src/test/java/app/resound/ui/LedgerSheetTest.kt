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
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 设 SCREEN_SHOTS=目录 时顺便存图，人工看排版。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35])
class LedgerSheetTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private fun amount(vararg sources: Pair<CreditSource, Long>, unfinished: Int = 0) = LedgerAmount(sources.sumOf { it.second }, sources.toMap(), unfinished)
    private fun run(id: String, title: String, trigger: RunTrigger?, charge: LedgerAmount, parts: Int = 1, kind: LedgerKind = LedgerKind.Charge) =
        LedgerRunRow(id, id, 1_797_500_000_000, kind, title, trigger, charge, parts)
    private val rows = listOf(
        run("a", "会议速记", RunTrigger.Auto, amount(CreditSource.Subscription to -382L)),
        run("b", "导入会议纪要", RunTrigger.Manual, amount(CreditSource.Trial to -3000L, CreditSource.Pack to -1217L), 3),
        run("c", "把每天的客户沟通整理成跟进清单并标出风险的技能", RunTrigger.Redo, amount(CreditSource.Pack to -40L, unfinished = 1)),
        LedgerRunRow("9", null, 1_797_400_000_000, LedgerKind.Charge, "技能（未记录名称）", null, amount(CreditSource.Pack to -1500L), 0),
        LedgerRunRow("8", null, 1_797_300_000_000, LedgerKind.Redeem, "兑换码", null, amount(CreditSource.Pack to 350_000L), 0))
    private val parts = PartsState.Ready(listOf(LedgerPart("第1/2段", amount(CreditSource.Trial to -2000L)),
        LedgerPart("第2/2段", amount(CreditSource.Trial to -1000L, CreditSource.Pack to -786L)), LedgerPart("汇总", amount(CreditSource.Pack to -431L))))

    @Test fun exactNumbers() {
        assertEquals(listOf("0.04", "1.217", "1.5", "100", "0"), listOf(40L, 1217L, 1500L, 100_000L, 0L).map(::exactPoints))
        assertEquals(listOf("−0.04", "+350", "0"), listOf(-40L, 350_000L, 0L).map(::signed))
    }

    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun light() = show("light", ThemeMode.Light)
    @Test @Config(qualifiers = "w320dp-h852dp-xhdpi") fun smallDark() = show("small-dark", ThemeMode.Dark)

    private fun show(name: String, theme: ThemeMode) {
        val toggled = mutableListOf<String>()
        compose.setContent { ResoundTheme(theme) {
            Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(18.dp)) {
                LedgerRows(rows, emptyList(), mapOf("b" to parts)) { toggled += it.id }
            }
        } }
        compose.onNodeWithText("导入会议纪要 · 手动").performClick()
        compose.onNodeWithText("会议速记 · 自动").assertHasNoClickAction()
        assertEquals(listOf("b"), toggled)
        compose.onNodeWithText("−0.04").assertExists()
        compose.onNodeWithText("体验 1 ＋ 加量包 0.786").assertExists()
        compose.onNodeWithText("含未完成的请求，已产生用量").assertExists()
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val bitmap = compose.runOnUiThread { val view = compose.activity.window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) } }
        File(dir, "ledger-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
