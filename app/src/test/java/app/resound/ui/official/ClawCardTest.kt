package app.resound.ui.official

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.claw.ClawService
import app.resound.digest.SecretStore
import app.resound.ui.theme.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h852dp-xhdpi")
class ClawCardTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun connectRequiresExplicitConsent() {
        val service = ClawService(CoroutineScope(Dispatchers.Default),
            SecretStore(compose.activity, "test-claw", "mock"), { error("不应调用网络") })
        compose.setContent {
            ResoundTheme(ThemeMode.Light) {
                Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp)) {
                    ClawEntry(true, service)
                }
            }
        }
        compose.onNodeWithText("微信连接").assertIsDisplayed()
        compose.onNodeWithText("去连接").performClick()
        compose.onNodeWithText("微信 ClawBot", substring = true).assertIsDisplayed()
        compose.onNodeWithText("同意并获取二维码").assertIsDisplayed()
        compose.onNodeWithText("仅响应配对微信", substring = true).assertExists()
        System.getenv("SCREEN_SHOTS")?.let { dir ->
            val image = compose.runOnUiThread {
                val view = requireNotNull(org.robolectric.shadows.ShadowDialog.getLatestDialog().window).decorView
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    .also { view.draw(android.graphics.Canvas(it)) }
            }
            File(dir, "claw.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
