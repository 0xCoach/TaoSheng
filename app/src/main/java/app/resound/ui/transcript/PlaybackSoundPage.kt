package app.resound.ui.transcript

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.resound.ui.settings.SettingsPage
import app.resound.ui.settings.settingsAnchor
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.springClick

/** 设置 › 外放声音（卡 292）：从“语音转写”页独立出来，录到手机外放时用户在“记录”组里一眼能找到 */
@Composable
fun PlaybackSoundPage(bottomPadding: Dp) {
    val c = Rs.colors
    Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding + 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        RsCard(Modifier.animateContentSize().settingsAnchor("playback", "playback-apps", "playback-title", "playback-title-digest"), padding = PaddingValues(horizontal = 20.dp, vertical = 18.dp)) {
            PlaybackSkipCard()
            PlaybackTitleCard()
        }
        Text(buildAnnotatedString {
                append("这里只管这台手机自己放出来的声音，判断准确。电视、电脑、别人手机放的声音，在")
                withStyle(SpanStyle(color = c.accent)) { append("「环境声音」") }
                append("里设置")
            },
            style = RsType.caption, color = c.textTertiary,
            modifier = Modifier.padding(horizontal = 4.dp).springClick { app.resound.ui.ShellNav.openSettings(SettingsPage.EnvSound) })
    }
}
