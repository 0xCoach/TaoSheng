package app.resound.ui.official

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.unit.dp
import app.resound.official.*
import app.resound.ui.theme.ThemeMode
import app.resound.ui.theme.ResoundTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/** 官方服务页：网络还没回来时先显示上次余额，也不提前说服务不可用 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h1800dp-xhdpi")
class CreditsPage350Test {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val saved = Wallet(0, 500_000, null, 1, null, true, true, supportId = "TS-AAAA-BBBB")

    private fun service(failure: OfficialError? = null, issue: OfficialError? = null): OfficialService {
        val base = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(OfficialService::class.java)) { _, m, _ ->
            when (m.name) {
                "getWallet", "getCatalog" -> MutableStateFlow(null)
                "getLastWallet" -> saved
                "getAvailable", "getRemoved" -> MutableStateFlow(false)
                "getIdentityIssue" -> MutableStateFlow(issue)
                "getSavedRecovery" -> MutableStateFlow(SavedRecovery())
                "getBinding" -> MutableStateFlow(BindingState.Idle)
                "getRegistered" -> false
                "getLastCatalog" -> null
                else -> COROUTINE_SUSPENDED
            }
        } as OfficialService
        return if (failure == null) base else object : OfficialService by base {
            override val lastWallet = saved
            override val registered = false
            override suspend fun refreshCatalog(): Catalog = throw OfficialException(failure)
        }
    }
    private val settings = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(OfficialSettings::class.java)) { _, m, _ ->
        when (m.name) {
            "getAllowCreditFallback", "getCloudAsrEnabled" -> MutableStateFlow(false)
            else -> MutableStateFlow(null)
        }
    } as OfficialSettings

    private fun show(service: OfficialService) {
        compose.setContent { ResoundTheme(ThemeMode.Light) { CreditsPage(service, settings, emptyMap(), setOf(PaymentKind.Redeem), 0.dp) {} } }
        compose.waitForIdle()
    }
    private fun count(text: String, n: Int) = compose.onAllNodesWithText(text, substring = true).assertCountEquals(n)

    @Test fun showsLastBalanceWhileWaiting() { show(service()); count("500", 2); count("官方服务暂时不可用", 0) }
    @Test fun saysUnavailableOnlyAfterItFails() { show(service(OfficialError.Network)); count("500", 2); count("官方服务暂时不可用", 1) }
    @Test fun hidesOldBalanceWhenIdentityIsLost() { show(service(issue = OfficialError.IdentityLost)); count("500", 0) }
}
