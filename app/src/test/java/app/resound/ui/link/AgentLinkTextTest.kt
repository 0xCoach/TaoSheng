package app.resound.ui.link

import app.resound.link.*
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class AgentLinkTextTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = ZonedDateTime.of(2026, 12, 22, 14, 0, 0, 0, zone).toInstant().toEpochMilli()
    private val link = AgentLink("a", "Muse", now, now, now)
    private fun text(s: AgentLinkState) = AgentLinkText.status(s.copy(loaded = true), now)?.text

    @Test fun statusShowsTheMostUsefulThing() {
        val member = AgentLinkState(access = LinkAccess.Member, links = listOf(link))
        assertEquals("已连接 1 个", text(member))
        assertEquals("正在开放 · 28 分钟", text(member.copy(opening = LinkOpening(now + 27 * 60_000 + 1, now, null))))
        assertEquals("Muse 想更新", text(member.copy(request = LinkRequest("a", "Muse", now))))
        assertEquals("等待连接", text(member.copy(pending = PendingLink("b", "", now + 60_000), opening = LinkOpening(now + 60_000, now, "b"))))
        assertEquals("已暂停", text(member.copy(access = LinkAccess.Expired)))
        assertEquals("会员", text(AgentLinkState(access = LinkAccess.NonMember)))
        // 没查到会员状态时不能说成非会员
        assertEquals(null, text(AgentLinkState(access = LinkAccess.Unknown)))
    }

    @Test fun walletDecidesUntilTheOfficialAnswer() {
        val wallet = app.resound.official.Wallet(0, 500_000, null, 1, null, true, true)
        fun access(w: app.resound.official.Wallet?, s: AgentLinkState = AgentLinkState()) = s.withWallet(w, now).access
        assertEquals(LinkAccess.Unknown, access(null))
        assertEquals(LinkAccess.NonMember, access(wallet))
        assertEquals(LinkAccess.NonMember, access(wallet.copy(trialExpiresAt = now + 1)))
        assertEquals(LinkAccess.Member, access(wallet.copy(trialMillicredits = 1, trialExpiresAt = now + 1)))
        assertEquals(LinkAccess.NonMember, access(wallet.copy(trialExpiresAt = now)))
        // 官方已经答过，就以官方为准
        assertEquals(LinkAccess.Expired, access(wallet.copy(trialExpiresAt = now + 1), AgentLinkState(access = LinkAccess.Expired)))
    }

    @Test fun countdownExplainsWhyItGoesBackUp() {
        val o = LinkOpening(now + 30 * 60_000, now + 120 * 60_000, "a")
        assertEquals("每次读取会续到 30 分钟，不用时自动关闭", AgentLinkText.opened(o))
        assertEquals("已到单次最长 2 小时，到点自动关闭", AgentLinkText.opened(o.copy(until = o.latest)))
        assertEquals("网络断开了，恢复后会接着传", AgentLinkText.opened(o.copy(reconnecting = true)))
    }

    @Test fun rangeIsStatedBeforeAnythingIsSent() {
        val size = LinkSize(2_800_000, 3_900_000)
        val s = AgentLinkState()
        assertEquals("将同步最近 3 个月的记录，约 3 MB", AgentLinkText.willSync(s, size))
        assertEquals("将同步全部记录", AgentLinkText.willSync(s.copy(range = LinkRange(LinkSpan.All)), null))
        // 原话打开时要算进去
        assertEquals("将同步最近 1 个月的记录，约 6 MB", AgentLinkText.willSync(s.copy(range = LinkRange(LinkSpan.Month),
            shares = mapOf(LinkShare.Transcript to LinkShareState(true))), size))
        val unfinished = link.copy(syncedUntil = null)
        assert("继续同步" in AgentLinkText.rangeNote(s.copy(links = listOf(unfinished))))
        assert("更新涛声的记录" in AgentLinkText.rangeNote(s.copy(links = listOf(link))))
    }

    @Test fun pausingKeepsTheProgress() {
        fun w(from: String, stage: WeekStage) = weekOf(LocalDate.parse(from)).copy(stage = stage, progress = 0.4f)
        val sync = LinkSync(listOf(w("2026-12-21", WeekStage.Done), w("2026-12-14", WeekStage.Sending), w("2026-12-07", WeekStage.Waiting)), 3)
        val held = link.copy(syncedUntil = null, sync = sync).held().sync!!
        assertEquals(listOf(WeekStage.Done, WeekStage.Waiting, WeekStage.Waiting), held.weeks.map { it.stage })
        assert(held.paused)
        // 改小范围：更早的从格子里去掉，不完整的那一周还留着
        val shorter = sync.held(LocalDate.parse("2026-12-16"))
        assertEquals(2, shorter.weeks.size); assertEquals(2, shorter.transcriptsLeft)
        // 平时的更新停下就停下，不留进度
        assertEquals(null, link.copy(sync = sync).held().sync)
    }

    @Test fun lastReadIsEasyToRead() {
        assertEquals("3 分钟前", AgentLinkText.ago(now - 3 * 60_000, now, zone))
        assertEquals("昨天", AgentLinkText.ago(now - 20 * 3_600_000L, now, zone))
        assertEquals("3 个月前", AgentLinkText.ago(now - 95 * 86_400_000L, now, zone))
        assertEquals("昨天 18:00", AgentLinkText.moment(now - 20 * 3_600_000L, now, zone))
    }

    @Test fun weekCellShowsItsDates() {
        fun days(day: String) = AgentLinkText.days(app.resound.link.weekOf(LocalDate.parse(day)))
        assertEquals("12/14–20", days("2026-12-16"))
        assertEquals("11/30–12/6", days("2026-12-01"))
        assertEquals("12/28–1/3", days("2027-01-01"))
        assertEquals(2026, app.resound.link.weekOf(LocalDate.parse("2027-01-01")).year)
    }

    @Test fun scopeTellsWhereItReallyStarts() {
        val sync = LinkSync(listOf("2026-12-21", "2026-10-19").map { weekOf(LocalDate.parse(it)) })
        assertEquals("最近 3 个月 · 2026年10月19日起", AgentLinkText.scope(LinkRange(), sync))
        assertEquals("最近 3 个月", AgentLinkText.scope(LinkRange(), LinkSync(emptyList())))
        val day = LinkRange(LinkSpan.Since, LocalDate.parse("2026-11-04"))
        assertEquals("2026年11月4日起", AgentLinkText.scope(day, sync))
    }

    @Test fun syncTitleFollowsTheOrder() {
        fun w(i: Int, stage: WeekStage) = LocalDate.of(2026, 12, 7).plusWeeks(i - 2L).let { WeekSync(12, i, it, it.plusDays(6), stage) }
        assertEquals("正在同步 12/7–13", AgentLinkText.syncTitle(LinkSync(listOf(w(3, WeekStage.Done), w(2, WeekStage.Sending)))))
        assertEquals("已暂停", AgentLinkText.syncTitle(LinkSync(listOf(w(3, WeekStage.Done), w(2, WeekStage.Sending)), paused = true)))
        assertEquals("正在补充原话，还剩 5 周", AgentLinkText.syncTitle(LinkSync(listOf(w(3, WeekStage.Done)), 5)))
    }
}
