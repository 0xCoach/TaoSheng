package app.resound.official

import android.content.Context
import app.resound.data.TranscriptLineEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class CreditBacklog369Test {
    private val zone: ZoneId = ZoneOffset.ofHours(8)
    private val today = LocalDate.of(2026, 12, 30)
    private fun at(day: LocalDate, hour: Int) = day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
    private var now = at(today, 12)
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("backlog-test", Context.MODE_PRIVATE)
    private val wallet = MutableStateFlow<Wallet?>(wallet(0))
    private fun wallet(paid: Long) = Wallet(0, paid, null, 1, null, true, false, trialExpiresAt = 5)
    private val gate = CreditGate(wallet, {}, object : CreditGateStore { override fun load(): String? = null; override fun save(value: String) {} }) { now }
    private fun backlog() = CreditBacklog(prefs, gate, { wallet.value?.totalMillicredits }, { 1.5 }, { now }, { zone })
    private fun line(id: Long, day: LocalDate, minutes: Int = 60) = TranscriptLineEntity(id, id, at(day, 9), at(day, 9) + minutes * 60_000L, "原话", null)
    private val lines = (1L..6L).map { line(it, today.minusDays(7 - it)) } + line(7, today)
    private fun topUp(paid: Long) { gate.rejected("digest"); now += 1000; wallet.value = wallet(paid); gate.settle() }

    @Test fun asksOnceWhenTheBacklogIsLarge() = runBlocking {
        val b = backlog()
        assertEquals(emptySet<Long>(), b.parked(lines, true))
        topUp(1_000_000)
        assertEquals("没回答时只整理今天的", (1L..6L).toSet(), b.parked(lines, true))
        assertEquals(BacklogQuestion(6, at(today, 0), 6, 360, 240, 1000), b.question.value)
        assertEquals("重启后还记得问", b.question.value, backlog().question.value)
        assertEquals("换成自己的模型就不拦", emptySet<Long>(), b.parked(lines, false))
        b.answer(all = true)
        assertEquals(emptySet<Long>(), b.parked(lines, true)); assertNull(b.question.value)
    }

    @Test fun fromTodaySkipsOldLinesButNotLateArrivals() = runBlocking {
        val b = backlog(); topUp(1_000_000); b.parked(lines, true); b.answer(all = false)
        assertEquals((1L..6L).toSet(), b.parked(lines, true))
        assertEquals("之后才同步进来的旧录音照常整理", emptySet<Long>(), b.parked(listOf(line(99, today.minusDays(3))), true))
        b.allow(today.minusDays(2))
        assertEquals("到那一天里点了整理", setOf(1L, 2L, 3L, 4L, 6L), b.parked(lines, true))
        // 再用完、再充值：拒绝过的不重复问
        wallet.value = wallet(0); topUp(1_000_000); b.parked(lines, true); assertNull(b.question.value)
    }

    /** 选了“从今天开始”，之后在首页点整理：新的先整理，只剩当时没补的就再问一次 */
    @Test fun tappingDigestLaterOffersTheSkippedOnesAgain() = runBlocking {
        val b = backlog(); topUp(1_000_000); b.parked(lines, true); b.answer(all = false)
        val old = lines.dropLast(1)
        assertFalse("还有今天的，先整理今天的", b.reopen(lines, true)); assertNull(b.question.value)
        assertTrue(b.reopen(old, true)); assertEquals(240, b.question.value!!.cost)
        assertEquals("没回答前不动", (1L..6L).toSet(), b.parked(old, true))
        b.answer(all = false); assertEquals((1L..6L).toSet(), b.parked(old, true))
        assertTrue(b.reopen(old, true)); b.answer(all = true); assertEquals(emptySet<Long>(), b.parked(old, true))
    }

    @Test fun ownModelNeedsNoQuestionForTheSkippedOnes() = runBlocking {
        val b = backlog(); topUp(1_000_000); b.parked(lines, true); b.answer(all = false)
        assertFalse(b.reopen(lines.dropLast(1), false)); assertNull(b.question.value)
        assertEquals(emptySet<Long>(), b.parked(lines, false))
    }

    @Test fun tappingInsideOneDayDigestsThatDayWithoutAsking() = runBlocking {
        val a = alerts(emptyList()); topUp(1_000_000); a.backlog.parked(lines, true); a.backlog.answer(all = false)
        assertTrue(a.startByHand(true, today.minusDays(2)))
        assertNull(a.backlog.question.value); assertEquals(setOf(1L, 2L, 3L, 4L, 6L), a.backlog.parked(lines, true))
    }

    /** 到账后回到首页：接着整理一次，只触发一次 */
    @Test fun topUpStartsDigestOnce() = runBlocking {
        val a = alerts(emptyList()); assertFalse(a.refresh(true))
        gate.rejected("digest"); assertFalse(a.refresh(true))
        now += 1000; wallet.value = wallet(1_000_000)
        assertTrue(a.refresh(true)); assertFalse(a.refresh(true))
    }

    @Test fun smallBacklogIsFilledQuietly() = runBlocking {
        val b = backlog(); topUp(4_000_000)
        assertEquals(emptySet<Long>(), b.parked(lines, true)); assertNull(b.question.value)
    }

    @Test fun suitablePlanIsTheSmallestThatLasts() {
        val plans = listOf(4000, 1500, 2500).map { Product("$it", 0, 0, 0, null, ProductKind.Plan, MemberTier("$it"), 1, it) }
        assertEquals(2500, suitablePlan(1670, plans)!!.first.creditsPerPeriod); assertNull(suitablePlan(1670, plans)!!.second)
        assertEquals(4000, suitablePlan(8000, plans)!!.first.creditsPerPeriod); assertEquals(15, suitablePlan(8000, plans)!!.second)
        assertNull(suitablePlan(100, emptyList()))
    }

    private fun alerts(used: List<Pair<String, Long>>, whole: Int = 500) = CreditAlerts(Proxy.newProxyInstance(javaClass.classLoader, arrayOf(OfficialService::class.java)) { _, m, _ ->
        when (m.name) {
            "getWallet" -> wallet
            "getCatalog" -> MutableStateFlow(Catalog(emptyList(), emptySet(), emptyMap(), null, emptyList(), whole, null))
            "dailyUsage" -> used.map { DailyUsage(it.first, mapOf(OfficialFeature.Digest to it.second)) }
            else -> null
        }
    } as OfficialService, gate, backlog(), prefs, { from, to -> assertEquals(9L, java.time.temporal.ChronoUnit.DAYS.between(from, to) + 1); Triple(26 * 3600_000L, 143, 37) }, { lines }, { now })

    @Test fun reportCountsTheDaysCreditsWereActuallyUsed() = runBlocking {
        val a = alerts(listOf("2026-12-28" to 0L, "2026-12-20" to 200_000L, "2026-12-12" to 300_000L))
        wallet.value = Wallet(0, 0, null, 1, null, true, false, trialExpiresAt = now - 1); gate.rejected("digest")
        val stop = gate.state.value.digestStop!!
        assertTrue("没算出来之前先当作到期", a.expiredUnused(wallet.value, stop))
        a.refresh(true)
        assertEquals(TrialReport(9, 26 * 60, 143, 37, 1670), a.report.value)
        assertFalse("到期前就用完了，照常提醒", a.expiredUnused(wallet.value, stop))
    }

    /** 体验期间自己生成过恢复码的，用完后仍算体验用户；充过值的不算 */
    @Test fun recoveryCodeMadeDuringTheTrialIsNotAPurchase() = runBlocking {
        val a = alerts(emptyList())
        val trial = Wallet(300_000, 0, null, 1, null, true, true, trialExpiresAt = now + 1)
        val spent = trial.copy(trialMillicredits = 0)
        assertFalse(a.trialOnly(spent))
        wallet.value = trial; a.refresh(true); assertTrue(a.trialOnly(spent))
        wallet.value = trial.copy(paidMillicredits = 5_000); a.refresh(true); assertFalse(a.trialOnly(spent))
        wallet.value = trial; a.refresh(true); assertFalse(a.trialOnly(spent))
    }

    @Test fun lowBannerOnlyInTheLastFifthOfATrial() = runBlocking {
        val a = alerts(listOf("2026-12-22" to 200_000L, "2026-12-30" to 205_000L))
        wallet.value = Wallet(150_000, 0, null, 1, null, true, false, trialExpiresAt = now + 9_000_000); a.refresh(true); assertNull(a.low.value)
        wallet.value = wallet.value!!.copy(trialMillicredits = 95_000); a.refresh(true); assertEquals(LowCredits(95, 2), a.low.value)
        a.refresh(false); assertNull("用自己的模型时不打扰", a.low.value)
        a.refresh(true); a.closeLow(); a.refresh(true); assertNull(a.low.value)
    }
}
