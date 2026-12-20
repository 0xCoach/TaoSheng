package app.resound.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.unit.dp
import app.resound.official.*
import app.resound.ui.official.RemovedCard
import app.resound.ui.official.ToolboxCard
import app.resound.ui.official.ToolboxSheet
import app.resound.ui.official.TopUpCard
import app.resound.ui.theme.ResoundTheme
import app.resound.ui.theme.Rs
import app.resound.ui.theme.ThemeMode
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 卡 338：涛声工具箱绑定与购买界面出图，人工核对。手动跑：SCREEN_SHOTS=目录 ./gradlew testDebugUnitTest --tests '*ToolboxShots*' */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35])
class ToolboxShots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private fun qr(): MiniProgramCode {
        val bmp = Bitmap.createBitmap(280, 280, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp); canvas.drawColor(android.graphics.Color.WHITE)
        val paint = android.graphics.Paint().apply { color = android.graphics.Color.rgb(30, 30, 30) }
        canvas.drawCircle(140f, 140f, 120f, paint)
        paint.color = android.graphics.Color.WHITE; canvas.drawCircle(140f, 140f, 60f, paint)
        val out = java.io.ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        return MiniProgramCode("image/png", out.toByteArray())
    }

    private fun service(binding: BindingState, owner: String?): OfficialService {
        val flow = MutableStateFlow(binding)
        return java.lang.reflect.Proxy.newProxyInstance(OfficialService::class.java.classLoader, arrayOf(OfficialService::class.java)) { _, m, args ->
            when (m.name) {
                "getBinding" -> flow
                "getRemoved" -> MutableStateFlow(false)
                "bindStatus" -> BindStatus(BindingStatus.Bound, null, owner, 1, null)
                "storeCode" -> qr()
                "pollBinding", "resumeBinding", "refreshWallet", "bindStart" -> kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
                else -> null
            }
        } as OfficialService
    }

    private fun product(id: String, tier: String, name: String, rank: Int, fen: Long, credits: Int, featured: Boolean = false) =
        Product(id, fen, 0, 0, null, ProductKind.Plan, MemberTier(tier), 1, credits, "$name 月卡", featured, name, rank, "月卡", 30,
            "全部用于转写约 %,d 分钟".format(credits * 2))
    private val cat = Catalog(listOf(product("p", "plus", "Plus", 1, 1990, 1500), product("s", "standard", "Pro", 2, 2990, 2500, true),
        product("x", "pro", "Max", 3, 3990, 4000), Product("b", 1990, 1200, 0, null, name = "加量包 · 中", usageLine = "全部用于转写约 2,400 分钟")),
        setOf(PaymentKind.Redeem), emptyMap(), null, emptyList(), 0,
        Storefront("会员", "加量包", "每 30 天发一次点数。", "永不过期。", "", "", mapOf(1 to "月卡"), true, "", "",
            StoreDisplay(false, false, false, false), null, "有兑换码？去兑换", ""))

    @Test @Config(qualifiers = "w393dp-h1700dp-xhdpi") fun page() = shootPage("1-官方服务页", ThemeMode.Light)
    @Test @Config(qualifiers = "w393dp-h1700dp-xhdpi") fun pageDark() = shootPage("2-官方服务页-暗色", ThemeMode.Dark)
    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun waiting() =
        shootSheet("3-绑定等待", BindingState.Waiting("x", "4827", System.currentTimeMillis() + 540_000, qr()), false, ThemeMode.Light)
    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun waitingDark() =
        shootSheet("4-绑定等待-暗色", BindingState.Waiting("x", "4827", System.currentTimeMillis() + 540_000, qr()), false, ThemeMode.Dark)
    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun bound() =
        shootSheet("5-绑定成功", BindingState.Bound("o6x***Kq", 100), true, ThemeMode.Light)
    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun buy() = shootSheet("6-去购买", BindingState.Idle, true, ThemeMode.Light, owner = "o6x***Kq")

    private fun shootPage(name: String, theme: ThemeMode) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val s = service(BindingState.Idle, null)
        compose.setContent {
            ResoundTheme(theme) {
                Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    RemovedCard({}, {})
                    TopUpCard(cat, emptySet(), emptySet(), null, s, false, { _, _ -> }, {}, onToolbox = {})
                    ToolboxCard(null) {}
                    ToolboxCard("o6x***Kq") {}
                }
            }
        }
        compose.waitForIdle()
        save(dir, name, compose.runOnUiThread {
            val view = compose.activity.window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) }
        })
    }

    private fun shootSheet(name: String, state: BindingState, buy: Boolean, theme: ThemeMode, owner: String? = null) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val s = service(state, owner)
        compose.mainClock.autoAdvance = false
        compose.setContent { ResoundTheme(theme) { Box(Modifier.fillMaxSize().background(Rs.colors.background)) { ToolboxSheet(s, buy) {} } } }
        repeat(10) {
            compose.mainClock.advanceTimeBy(300)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(30)
        }
        // 面板在单独的窗口里：取最后一个窗口的根视图直接画出来
        val bitmap = compose.runOnUiThread {
            val global = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
            val views = Class.forName("android.view.WindowManagerGlobal").getDeclaredField("mViews").apply { isAccessible = true }
                .get(global) as List<*>
            val view = views.last() as android.view.View
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) }
        }
        save(dir, name, bitmap)
    }

    private fun save(dir: File, name: String, bitmap: Bitmap) =
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
}
