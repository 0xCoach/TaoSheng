package app.resound.ui.link

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.resound.link.*
import app.resound.ui.theme.*
import app.resound.ui.verify.RsCard
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

/** 智能体连接截图，人工看。只在需要时跑：SCREEN_SHOTS=目录 ./gradlew testDebugUnitTest --tests '*AgentLinkShots*' */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h1050dp-xhdpi")
class AgentLinkShots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val now = System.currentTimeMillis()
    private val member = AgentLinkState(true, LinkAccess.Member, shares = LinkShare.entries.associateWith { LinkShareState(it.default, available = it != LinkShare.Sleep) })
    private val weeks = (0 until 14).map { i ->
        val from = LocalDate.of(2026, 12, 21).minusWeeks(i.toLong()); val thursday = from.plusDays(3)
        val first = thursday.withDayOfMonth(1).with(TemporalAdjusters.nextOrSame(java.time.DayOfWeek.THURSDAY))
        WeekSync(thursday.monthValue, ((thursday.dayOfMonth - first.dayOfMonth) / 7) + 1, from, from.plusDays(6),
            if (i < 5) WeekStage.Done else if (i == 5) WeekStage.Sending else WeekStage.Waiting, 0.55f)
    }
    private val muse = AgentLink("a", "Muse", now - 86_400_000L * 12, now - 3_600_000, now - 180_000)
    private val codex = AgentLink("b", "Codex", now - 86_400_000L * 100, now - 86_400_000L * 95, now - 86_400_000L * 95)
    private val opening = LinkOpening(now + 27 * 60_000 + 30_000, now + 7_200_000, null)

    @Test fun first() = shoot("1-first", member)
    @Test fun second() = shoot("1b-second", member, advance = 5_000)
    @Test @Config(qualifiers = "w320dp-h1200dp-xhdpi") fun firstBigFont() = shoot("1c-small-bigfont", member, scale = 1.4f, advance = 5_000)
    @Test fun waiting() = shoot("2-waiting", member.copy(pending = PendingLink("p", "x", now + 29 * 60_000)))
    @Test fun syncing() = shoot("3-syncing", member.copy(links = listOf(muse.copy(sync = LinkSync(weeks, 14)), codex), opening = opening.copy(linkId = "a")))
    @Test @Config(qualifiers = "w320dp-h1200dp-xhdpi") fun weeksSmallBigFont() =
        shoot("3d-weeks-small-bigfont", member.copy(links = listOf(muse.copy(syncedUntil = null, sync = LinkSync(weeks, 0))), opening = opening.copy(linkId = "a")), scale = 1.4f)
    @Test fun acrossYears() = shoot("3c-years", member.copy(links = listOf(muse.copy(syncedUntil = null, sync = LinkSync(weeks.map { w -> app.resound.link.weekOf(w.from.plusWeeks(5)).copy(stage = w.stage, progress = w.progress) }, 0))), opening = opening.copy(linkId = "a")))
    @Test fun ranges() = capture("10-range", ThemeMode.Light, 1f) {
        val sizes = LinkSpan.entries.dropLast(1).associate { LinkRange(it) to LinkSize(700_000L * (it.weeks ?: 60), 3_000_000L * (it.weeks ?: 60)) }
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            app.resound.ui.link.RangeOptions(LinkRange(), sizes, false, AgentLinkText.rangeNote(member.copy(links = listOf(muse)))) {}
            app.resound.ui.link.RangeOptions(LinkRange(LinkSpan.Since, LocalDate.of(2026, 11, 4)), sizes, true, AgentLinkText.rangeNote(member.copy(links = listOf(muse.copy(syncedUntil = null))))) {}
        }
    }
    @Test fun longRange() {
        val many = (0L until 60).map { i -> app.resound.link.weekOf(LocalDate.of(2026, 12, 21).minusWeeks(i)).copy(stage = if (i < 30) WeekStage.Done else if (i == 30L) WeekStage.Sending else WeekStage.Waiting, progress = 0.4f) }
        assert(app.resound.ui.link.shownWeeks(many).any { it.stage == WeekStage.Sending })
        shoot("3e-long", member.copy(range = LinkRange(LinkSpan.All), links = listOf(muse.copy(syncedUntil = null, sync = LinkSync(many, 0))), opening = opening.copy(linkId = "a")))
    }
    private val halfway = muse.copy(syncedUntil = null, sync = LinkSync(weeks, 0))
    @Test fun tenWeeks() = shoot("3i-ten", member.copy(links = listOf(muse.copy(syncedUntil = null, sync = LinkSync(weeks.take(10), 0))), opening = opening.copy(linkId = "a")))
    @Test fun held() = shoot("3f-held", member.copy(links = listOf(halfway.held())))
    @Test fun heldShorter() = shoot("3g-held-month", member.copy(range = LinkRange(LinkSpan.Month), links = listOf(halfway.held(LocalDate.of(2026, 11, 23)))))
    @Test fun resumed() = shoot("3h-resumed", member.copy(range = LinkRange(LinkSpan.Month), links = listOf(halfway.held(LocalDate.of(2026, 11, 9))), opening = opening.copy(linkId = "a")))
    @Test fun paused() = shoot("3b-paused", member.copy(links = listOf(codex.copy(syncedUntil = null, sync = LinkSync(weeks, 14, paused = true))), opening = opening.copy(linkId = "b")))
    @Test fun closed() = shoot("4-closed", member.copy(links = listOf(muse, codex)))
    @Test fun nonMember() = shoot("5-nonmember", member.copy(access = LinkAccess.NonMember))
    @Test fun expired() = shoot("6-expired", member.copy(access = LinkAccess.Expired, links = listOf(muse)))
    @Test fun dark() = shoot("7-dark", member.copy(links = listOf(muse.copy(sync = LinkSync(weeks, 14)), codex), opening = opening), ThemeMode.Dark)
    @Test @Config(qualifiers = "w320dp-h1200dp-xhdpi") fun smallBigFont() =
        shoot("8-small-bigfont", member.copy(links = listOf(muse.copy(sync = LinkSync(weeks, 14)), codex), opening = opening), scale = 1.4f)
    @Test fun cards() = capture("9-cards", ThemeMode.Light, 1f) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            listOf(member, member.copy(links = listOf(muse)), member.copy(links = listOf(muse), opening = opening), member.copy(links = listOf(muse), request = LinkRequest("a", "Claude Code", now)),
                member.copy(access = LinkAccess.NonMember)).forEach { AgentLinkCard(it, now) {} }
            RsCard { Text("Muse 想更新你的记忆", style = RsType.title, color = Rs.colors.text); Spacer(Modifier.height(14.dp)); RequestButtons(false, null, {}, {}) }
        }
    }

    private fun shoot(name: String, state: AgentLinkState, theme: ThemeMode = ThemeMode.Light, scale: Float = 1f, advance: Long = 2_500) =
        capture(name, theme, scale, advance) { AgentLinkContent(state, false, null, 0.dp, AgentLinkActions(), now, LinkSize(2_800_000, 3_900_000)) }

    private fun capture(name: String, theme: ThemeMode, scale: Float, advance: Long = 2_500, content: @androidx.compose.runtime.Composable () -> Unit) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        // 有循环动画的画面不会静止，手动走时间
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                ResoundTheme(theme) { Box(Modifier.fillMaxSize().background(Rs.colors.background)) { content() } }
            }
        }
        compose.mainClock.advanceTimeBy(advance)
        val bitmap = compose.runOnUiThread {
            val view = compose.activity.window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) }
        }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
