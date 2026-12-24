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
import app.resound.official.*
import app.resound.ui.theme.*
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

/** 卡 375：只有体验点时打开官方转写要说明。SCREEN_SHOTS=目录 时另存图片 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h852dp-xhdpi")
class TrialAsr375Test {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val wallet = MutableStateFlow<Wallet?>(Wallet(500_000, 0, null, 1, null, true, false))
    private val base = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(OfficialService::class.java)) { self, m, args ->
        when (m.name) {
            "equals" -> self === args[0]
            "hashCode" -> 1
            "getWallet" -> wallet
            "getCatalog" -> MutableStateFlow(null)
            "getLastWallet", "refreshWallet", "claimTrialIfEligible" -> wallet.value
            "trialCannotTranscribe" -> wallet.value!!.let { it.trialMillicredits > 0 && it.paidTotalMillicredits <= 0 }
            "getRemoved" -> MutableStateFlow(false)
            "getIdentityIssue" -> MutableStateFlow(null)
            else -> COROUTINE_SUSPENDED
        }
    } as OfficialService
    private val service = object : OfficialService by base {
        override suspend fun processors() = if (offline) throw OfficialException(OfficialError.Network) else Processors("p2", emptyList(), "none")
    }
    private val on = MutableStateFlow(false)
    private var seen = false
    private var offline = false
    private val agreed = MutableStateFlow<String?>(null)
    private val settings = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(OfficialSettings::class.java)) { _, m, args ->
        when (m.name) {
            "getCloudAsrIntroSeen" -> seen
            "getCloudAsrEnabled" -> on
            "getConsentedProcessorsRevision" -> agreed
            "consentProcessors" -> { agreed.value = args[0] as String; Unit }
            "setCloudAsrEnabled" -> { on.value = args[0] as Boolean; Unit }
            "markCloudAsrIntroSeen" -> { seen = true; Unit }
            else -> MutableStateFlow(null)
        }
    } as OfficialSettings

    @Before fun install() { AppGraph.official = service; AppGraph.officialSettings = settings }
    @After fun clear() { AppGraph.creditAlerts = null; AppGraph.official = null; AppGraph.officialSettings = null }

    private fun blockedSheet(name: String) {
        var dismissed = false
        page { CloudAsrEnableSheet({}, { dismissed = true }) }
        compose.waitForIdle()
        compose.onNodeWithText("体验点暂不支持官方在线转写").assertExists()
        compose.onNodeWithText("去充值").assertExists()
        compose.onNodeWithText("开启").assertDoesNotExist()
        org.robolectric.shadows.ShadowDialog.getLatestDialog()?.window?.decorView?.let { save(name, it) }
        compose.onNodeWithText("先不用").performClick()
        compose.runOnIdle { assertTrue(dismissed); assertFalse("没有打开", on.value) }
    }
    @Test fun firstTime() = blockedSheet("1-打开时")
    /** 以前看过说明的人，再切回官方也要拦下 */
    @Test fun seenBefore() { seen = true; blockedSheet("1-再次打开") }

    @Test fun paidOpensDirectly() {
        seen = true
        wallet.value = wallet.value!!.copy(paidMillicredits = 1_000_000)
        page { CloudAsrEnableSheet({}, {}) }
        compose.runOnIdle { assertTrue(on.value) }
        compose.onNodeWithText("体验点暂不支持官方在线转写").assertDoesNotExist()
    }

    /** 已经开着的：设置里写明实际是本机转写，充值到账后自动消失 */
    @Test fun alreadyOn() {
        on.value = true
        page { CloudAsrDetails {}; TrialAsrChoiceNote(); TranscribeHint(true, rememberTrialBlocked(service)) {} }
        compose.waitForIdle()
        compose.onNodeWithText("现在实际用的是本机转写。充值", substring = true).assertExists()
        compose.onNodeWithText("选它实际会用本机转写", substring = true).assertExists()
        compose.onNodeWithText("体验点暂不支持云端转写，现在实际用的是本机转写").assertExists()
        compose.onNodeWithText("每天最多扣").assertDoesNotExist()
        save("2-已经开着")
        wallet.value = wallet.value!!.copy(paidMillicredits = 1_000_000, revision = 2)
        compose.waitForIdle()
        compose.onNodeWithText("体验点暂不支持", substring = true).assertDoesNotExist()
        compose.onNodeWithText("每天最多扣").assertExists()
        compose.onNodeWithText("现在用的是云端转写").assertExists()
    }

    /** 首页提醒一次：关掉后不再出，充值后也不出 */
    @Test fun homeOnce() {
        on.value = true
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("asr375", 0)
        val gate = CreditGate(wallet, {}, object : CreditGateStore { override fun load(): String? = null; override fun save(value: String) {} }, System::currentTimeMillis)
        fun alerts() = CreditAlerts(service, gate, CreditBacklog(prefs, gate, { 0 }, { 1.0 }), prefs, { _, _ -> Triple(0, 0, 0) }, { emptyList() })
        AppGraph.creditAlerts = alerts()
        page { CreditsNotice(0.dp) }
        compose.waitForIdle()
        compose.onNodeWithText("录音现在用的是本机转写").assertExists()
        save("3-首页")
        compose.onNodeWithText("知道了").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("录音现在用的是本机转写").assertDoesNotExist()
        assertTrue("重开 App 也不再出", alerts().asrNoticeClosed.value)
    }

    private var started = 0
    @Composable private fun Start() {
        val gate = rememberOfficialAsrGate()
        app.resound.ui.verify.ActionButton("开始", app.resound.ui.verify.ActionKind.Primary) { gate.run(true) { started++ } }
    }
    /** 导入、重做选了官方：没同意过名单的先确认，同意了才开始 */
    @Test fun gateAsksConsentFirst() {
        wallet.value = wallet.value!!.copy(paidMillicredits = 1_000_000)
        page { Start() }
        compose.onNodeWithText("开始").performClick()
        compose.waitForIdle()
        assertEquals(0, started)
        compose.onNodeWithText("同意并继续").performClick()
        compose.waitForIdle()
        assertEquals(1, started); assertEquals("p2", agreed.value)
        compose.onNodeWithText("开始").performClick()
        compose.waitForIdle()
        assertEquals("同意过就直接开始", 2, started)
    }
    @Test fun gateOfflineDoesNotSilentlyStart() {
        wallet.value = wallet.value!!.copy(paidMillicredits = 1_000_000); offline = true
        page { Start() }
        compose.onNodeWithText("开始").performClick()
        compose.waitForIdle()
        assertEquals(0, started)
        agreed.value = "p1"
        compose.onNodeWithText("开始").performClick()
        compose.waitForIdle()
        assertEquals("以前同意过的照常开始", 1, started)
    }

    private fun page(content: @Composable ColumnScope.() -> Unit) = compose.setContent {
        ResoundTheme(ThemeMode.Light) { Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp), content = content) }
    }
    private fun save(name: String, from: android.view.View? = null) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val bitmap = compose.runOnUiThread { (from ?: compose.activity.window.decorView).let { view ->
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) } } }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
