package app.resound.ui.official

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.AppGraph
import app.resound.ask.AskMessage
import app.resound.ask.AskRole
import app.resound.digest.*
import app.resound.official.*
import app.resound.ui.ask.AnswerCard
import app.resound.ui.ask.UserBubble
import app.resound.ui.preview.*
import app.resound.ui.theme.*
import app.resound.ui.today.OverviewCard
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.*
import java.io.File
import java.lang.reflect.Proxy
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/** 卡 369：点数快用完、用完、到账后的界面。SCREEN_SHOTS=目录 时另存图片 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h852dp-xhdpi")
class Credits369Shots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val now = System.currentTimeMillis()
    private val report = TrialReport(9, 26 * 60, 143, 37, 1670)
    private fun plan(name: String, credits: Int, local: String, cloud: String) = Product("p$credits", 0, 0, 0, null, ProductKind.Plan, MemberTier(name.lowercase()), 1, credits, "$name 月卡",
        tierName = name, tierRank = credits, periodDays = 30, usageLine = "本机转写加整理约 $local 分钟，或云端转写加整理约 $cloud 分钟", usageRow = "本机转写+整理 约 $local 分钟 · 云端转写+整理 约 $cloud 分钟")
    private fun pack(name: String, credits: Int) = Product("k$credits", 0, credits, 0, null, name = "加量包 · $name", usageRow = "本机转写+整理 约 ${credits * 3 / 2} 分钟")
    private val catalog = Catalog(listOf(plan("Plus", 1500, "2,200", "1,000"), plan("Pro", 2500, "3,600", "1,600"), plan("Max", 4000, "6,000", "2,600"), pack("小", 250), pack("中", 1200)),
        setOf(PaymentKind.Redeem), mapOf(OfficialFeature.Digest to 1), null, emptyList(), 500,
        Storefront("会员", "加量包", "每 30 天发放一次点数，当期没用完的会清零，不结转到下一期。", "长期有效，不清零。只买加量包不含智能体连接，需要开通会员。", "", "", emptyMap(), false, "", "",
            display = StoreDisplay(false, false, false, false), purchase = StorePurchase.Web("https://shop.example", null)))
    private val wallet = MutableStateFlow<Wallet?>(Wallet(0, 0, null, 1, null, true, false, supportId = "TS-AAAA-BBBB", trialExpiresAt = now + 86_400_000L))
    private val service = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(OfficialService::class.java)) { self, m, args ->
        when (m.name) {
            "equals" -> self === args[0]
            "hashCode" -> 1
            "getWallet" -> wallet
            "getCatalog" -> MutableStateFlow(catalog)
            "getLastWallet" -> wallet.value
            "getLastCatalog" -> catalog
            "getAvailable" -> MutableStateFlow(true)
            "getRemoved" -> MutableStateFlow(false)
            "getIdentityIssue" -> MutableStateFlow(null)
            "getSavedRecovery" -> MutableStateFlow(SavedRecovery())
            "getBinding" -> MutableStateFlow(BindingState.Idle)
            "getRegistered" -> false
            else -> COROUTINE_SUSPENDED
        }
    } as OfficialService
    private val settings = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(OfficialSettings::class.java)) { _, m, _ ->
        when (m.name) { "getAllowCreditFallback", "getCloudAsrEnabled" -> MutableStateFlow(false); else -> MutableStateFlow(null) }
    } as OfficialSettings
    private val active = MutableStateFlow(OfficialLlmProvider.ID)
    private val gate = CreditGate(wallet, {}, object : CreditGateStore {
        override fun load() = CreditGate.encode(CreditGateState(mapOf("digest" to CreditStop("digest", now - 1000, now - 1000, 0))))
        override fun save(value: String) {}
    }, System::currentTimeMillis)
    private var runs = 0
    private val memory = object : MemoryRepository by FakeMemoryRepository() {
        override val state = MutableStateFlow(DigestState(42, false, null, OUT_OF_CREDITS, 0))
        override fun runNow() { runs++ }
    }

    @Before fun install() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("credits369", 0)
        prefs.edit().putLong("reportStop", now - 1000).putString("report", """{"days":9,"speech":1560,"events":143,"todos":37,"monthly":1670}""").commit()
        AppGraph.official = service
        AppGraph.creditAlerts = CreditAlerts(service, gate, CreditBacklog(prefs, gate, { 0 }, { 1.5 }), prefs, { _, _ -> Triple(0, 0, 0) }, { emptyList() })
        AppGraph.llmProviders = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(LlmProviders::class.java)) { _, m, _ ->
            if (m.name == "getActiveId") active else MutableStateFlow(emptyList<Any>())
        } as LlmProviders
        AppGraph.memory = memory
    }
    @After fun clear() {
        AppGraph.official = null; AppGraph.creditAlerts = null
        listOf("llmProviders", "memory").forEach { AppGraph::class.java.getDeclaredField(it).apply { isAccessible = true }.set(AppGraph, null) }
    }

    @Composable private fun Home() {
        val transcripts = FakeTranscriptRepository()
        val queue = MutableStateFlow(transcripts.queue.value.copy(pending = 0, failed = 0))
        CreditsNotice(0.dp)
        OverviewCard(FakeCaptureController(), memory, object : app.resound.transcribe.TranscriptRepository by transcripts { override val queue = queue },
            true, 11_520_000, 11, 0, null, {}, {})
    }

    private fun home(name: String, theme: ThemeMode) {
        compose.mainClock.autoAdvance = false
        page(theme) { Home() }
        compose.mainClock.advanceTimeBy(800)
        compose.onNodeWithText("体验点用完了").assertExists()
        compose.onNodeWithText("这 9 天记下了 26 小时的话、143 件事", substring = true).assertExists()
        compose.onAllNodesWithText("继续使用").assertCountEquals(1)
        // 停着也能自己点，真的会去试
        compose.onNodeWithText("重试整理").performClick()
        compose.mainClock.advanceTimeBy(800)
        compose.waitUntil(5000) { runs == 1 }
        save(name)
        compose.onNodeWithText("✕").performClick()
        compose.mainClock.advanceTimeBy(800)
        compose.onNodeWithText("体验点用完了").assertDoesNotExist()
        compose.onNodeWithText("点数用完，整理已停").assertExists()
        compose.onAllNodesWithText("继续使用").assertCountEquals(1)
        save("$name-关掉后")
        // 换成自己的模型：不再说点数的事
        active.value = "mine"
        compose.mainClock.advanceTimeBy(800)
        compose.onNodeWithText("点数用完，整理已停").assertDoesNotExist()
    }
    @Test fun homeLight() = home("1-首页", ThemeMode.Light)
    @Test fun homeDark() = home("1-首页-暗色", ThemeMode.Dark)
    @Test @Config(qualifiers = "w320dp-h700dp-xhdpi", fontScale = 1.3f) fun homeSmall() = home("1-首页-小屏大字", ThemeMode.Light)

    @Test fun cards() {
        page {
            LowCreditsBanner(LowCredits(96, 2)) {}
            LowCreditsBanner(LowCredits(96, null)) {}
            UsedUpCard(trial = false, report = null, backup = false, {}, {}, {})
            UsedUpCard(trial = true, report = report, backup = true, {}, {}, {})
            UsedUpCard(trial = true, report = TrialReport(2, 10, 1, 0, null), backup = false, {}, {}, {})
        }
        compose.onAllNodesWithText("记下了", substring = true).assertCountEquals(1)
        save("2-各种情况")
    }

    @Test fun ask() {
        fun answer(id: Long) = AskMessage(id, AskRole.Assistant, "", emptyList(), 0, false, error = OUT_OF_CREDITS)
        var asked = 0
        page {
            UserBubble("上周和小林说的场地定在哪里？")
            AnswerCard(answer(1), {}, {}, onRetry = { asked++ })
            AnswerCard(answer(2), {}, {})
        }
        compose.onNodeWithText("重新提问").assertDoesNotExist()
        compose.onNodeWithText("已有兑换码").assertExists()
        compose.onNodeWithText("已经到账？重新提问").performClick()
        compose.runOnIdle { assertEquals("没认出到账也能自己再问", 1, asked) }
        save("3-问问")
        wallet.value = wallet.value!!.copy(paidMillicredits = 1_000_000, revision = 2); compose.runOnIdle { gate.settle() }
        compose.onNodeWithText("重新提问").performClick()
        compose.runOnIdle { assertEquals(2, asked) }
        save("3-问问-到账后")
    }

    private fun credits(name: String, theme: ThemeMode) {
        compose.setContent { ResoundTheme(theme) { Box(Modifier.fillMaxSize().background(Rs.colors.background)) {
            CreditsPage(service, settings, emptyMap(), setOf(PaymentKind.Redeem), 0.dp) {} } } }
        compose.waitForIdle()
        compose.onNodeWithText("这 9 天，涛声帮你记下了").assertExists()
        compose.onNodeWithText("按你这 9 天的用法，30 天大约用 1,670 点，Pro 够用。").assertExists()
        compose.onNodeWithText("适合你").assertExists()
        compose.onNodeWithText("用自己的模型").assertExists()
        compose.onNodeWithText("小包").assertDoesNotExist()
        save(name)
        compose.onNodeWithText("加量包").performClick()
        compose.onNodeWithText("小包").assertExists()
    }
    @Test @Config(qualifiers = "w393dp-h1500dp-xhdpi") fun page() = credits("4-官方服务", ThemeMode.Light)
    /** 到期没用完：首页不出卡片，只在官方服务页说一句 */
    @Test @Config(qualifiers = "w393dp-h1500dp-xhdpi") fun expired() {
        wallet.value = wallet.value!!.copy(trialExpiresAt = now - 86_400_000L)
        compose.mainClock.autoAdvance = false
        compose.setContent { ResoundTheme(ThemeMode.Light) { Column {
            CreditsNotice(0.dp)
            CreditsPage(service, settings, emptyMap(), setOf(PaymentKind.Redeem), 0.dp) {}
        } } }
        compose.mainClock.advanceTimeBy(800)
        compose.onNodeWithText("体验点用完了").assertDoesNotExist()
        compose.onNodeWithText("体验点已到期").assertExists()
    }
    @Test @Config(qualifiers = "w393dp-h1500dp-xhdpi") fun pageDark() = credits("4-官方服务-暗色", ThemeMode.Dark)

    @Test fun backlog() {
        var all: Boolean? = null
        page { BacklogSheet(BacklogQuestion(1, 1, 6, 840, 560, 2500)) { all = it } }
        compose.waitForIdle()
        compose.onNodeWithText("全部补上（约 560 点）").assertExists()
        org.robolectric.shadows.ShadowDialog.getLatestDialog()?.window?.decorView?.let { save("5-补不补", it) }
        compose.onNodeWithText("从今天开始").performClick()
        compose.runOnIdle { assertEquals(false, all) }
    }

    private fun page(theme: ThemeMode = ThemeMode.Light, content: @Composable ColumnScope.() -> Unit) = compose.setContent {
        ResoundTheme(theme) { Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp), content = content) }
    }
    private fun save(name: String, from: android.view.View? = null) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val bitmap = compose.runOnUiThread { (from ?: compose.activity.window.decorView).let { view ->
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) } } }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
