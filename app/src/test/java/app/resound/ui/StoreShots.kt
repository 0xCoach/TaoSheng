package app.resound.ui

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.official.*
import app.resound.ui.theme.ResoundTheme
import app.resound.ui.theme.ThemeMode
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 购买页布局截图，人工看三档会员与加量包有没有挤压。只在需要时手动跑：SCREEN_SHOTS=目录 ./gradlew testDebugUnitTest --tests '*StoreShots*' */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35])
class StoreShots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private fun plan(id: String, tier: String, name: String, rank: Int, fen: Long, credits: Int, local: Int, cloud: Int, featured: Boolean = false) =
        Product(id, fen, 0, 0, null, ProductKind.Plan, MemberTier(tier), 1, credits, "$name 月卡", featured, name, rank, "月卡", 30,
            "本机转写加整理约 %,d 分钟，或云端转写加整理约 %,d 分钟".format(local, cloud))
    private fun pack(id: String, name: String, fen: Long, credits: Int, local: Int, cloud: Int) =
        Product(id, fen, credits, 0, null, name = name, usageLine = "本机约 %,d 分钟 · 云端约 %,d 分钟".format(local, cloud))
    private val products = listOf(
        plan("p", "plus", "Plus", 1, 1990, 1500, 2700, 900), plan("s", "standard", "Pro", 2, 2990, 2500, 4500, 1500, featured = true),
        plan("x", "pro", "Max", 3, 3990, 4000, 7200, 2400),
        pack("a", "加量包 · 应急", 490, 150, 270, 90), pack("b", "加量包 · 小", 990, 350, 630, 210),
        pack("c", "加量包 · 中", 2900, 1100, 1980, 660), pack("d", "加量包 · 大", 9900, 4000, 7200, 2400))
    private fun store(display: StoreDisplay) = Storefront("会员", "加量包", "每 30 天发一次点数，本期没用完的到期清零；先用会员点数，再用加量包。", "永不过期，会员点数用完后再扣。",
        "", "", mapOf(1 to "月卡"), true, "", "", display, null, "有兑换码？去兑换", "分钟数按实际使用估算：说话越零碎、整理越频繁，用得越快；只算有人说话的时间。实际以点数明细为准。")
    private val service = java.lang.reflect.Proxy.newProxyInstance(OfficialService::class.java.classLoader, arrayOf(OfficialService::class.java)) { _, _, _ -> null } as OfficialService

    @Test @Config(qualifiers = "w393dp-h1400dp-xhdpi") fun paid() = shoot("paid", StoreDisplay(), ThemeMode.Light)
    @Test @Config(qualifiers = "w393dp-h1400dp-xhdpi") fun beta() = shoot("beta", StoreDisplay(false, false, false, false), ThemeMode.Light)
    @Test @Config(qualifiers = "w320dp-h1400dp-xhdpi") fun smallDark() = shoot("small-dark", StoreDisplay(), ThemeMode.Dark)

    private fun shoot(name: String, display: StoreDisplay, theme: ThemeMode) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val cat = Catalog(products, setOf(PaymentKind.Wechat), mapOf(OfficialFeature.Digest to 2), null, emptyList(), 0, store(display))
        compose.setContent {
            ResoundTheme(theme) {
                androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().background(app.resound.ui.theme.Rs.colors.background).padding(16.dp).verticalScroll(rememberScrollState())) {
                    app.resound.ui.official.TopUpCard(cat, setOf(PaymentKind.Wechat), setOf(PaymentKind.Wechat), null, service, false, { _, _ -> }, {})
                }
            }
        }
        compose.waitForIdle()
        val bitmap = compose.runOnUiThread {
            val view = compose.activity.window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) }
        }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
