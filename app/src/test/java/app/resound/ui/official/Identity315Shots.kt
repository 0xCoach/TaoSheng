package app.resound.ui.official

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.official.OfficialError
import app.resound.official.Wallet
import app.resound.ui.theme.ResoundTheme
import app.resound.ui.theme.Rs
import app.resound.ui.theme.ThemeMode
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 卡 315、316 凭证失效与恢复码卡片截图（人工看效果）。SCREEN_SHOTS=目录 时才画 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h1750dp-xhdpi")
class Identity315Shots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private fun wallet(trial: Long, paid: Long, code: Boolean = false) = Wallet(trial, paid, null, 1, null, trial > 0, code)

    private fun shot(name: String, dark: Boolean) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        compose.setContent {
            ResoundTheme(if (dark) ThemeMode.Dark else ThemeMode.Light) {
                Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    IdentityCard(OfficialError.IdentityLost, false, {}, {}, {})
                    IdentityCard(OfficialError.IdentityLost, true, {}, {}, {})
                    IdentityCard(OfficialError.IdentityUnavailable, false, {}, {}, {})
                    FoundRecoveryCard({}, {})
                    RegenerateConfirm({}, {})
                    app.resound.ui.today.FoundRecoveryHomeCard({}, {})
                    RecoveryCard(wallet(0, 0), false, {}, {}, {})
                    RecoveryCard(wallet(300_000, 0), false, {}, {}, {})
                    RecoveryCard(wallet(0, 500_000, true), false, {}, {}, {})
                    RecoveryCard(wallet(0, 500_000, true), true, {}, {}, {})
                }
            }
        }
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(android.graphics.Canvas(bitmap)) }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun light() = shot("identity-light", false)
    @Test fun dark() = shot("identity-dark", true)
}
