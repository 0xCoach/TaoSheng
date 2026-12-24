package app.resound.official

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class CreditGate369Test {
    private val wallet = MutableStateFlow<Wallet?>(wallet(0))
    private var now = 1_000_000L
    private var saved: String? = null
    private var refreshed = 0
    private var remote: Wallet? = null
    private val store = object : CreditGateStore { override fun load() = saved; override fun save(value: String) { saved = value } }
    private fun gate() = CreditGate(wallet, { refreshed++; remote?.let { wallet.value = it } }, store) { now }
    private fun wallet(trial: Long, paid: Long = 0) = Wallet(trial, paid, null, 1, null, true, false)
    private suspend fun CreditGate.open(purpose: String, auto: Boolean = true) =
        try { admit(purpose, auto); true } catch (e: OfficialException) { assertEquals(OfficialError.InsufficientCredits, e.error); false }

    @Test fun stopsAutoButNeverTheUser() = runTest {
        val g = gate()
        assertTrue(g.open("digest"))
        g.rejected("digest")
        repeat(80) { now += 60_000; assertFalse(g.open("digest")) }
        assertFalse(g.open("skill")) // 见底后别的自动任务也不用再撞一次
        assertTrue(g.open("digest", auto = false))
        assertEquals("80 分钟里最多查两次余额", 2, refreshed)
        assertFalse("重启后仍停着", gate().open("digest"))
    }

    @Test fun resumesWhenToppedUpHereOrElsewhere() = runTest {
        val g = gate(); g.rejected("digest")
        wallet.value = wallet(0, 250_000)
        assertTrue(g.open("digest")); assertNull(g.state.value.digestStop); assertEquals(now, g.state.value.toppedUpAt)
        wallet.value = wallet(0); now += 10; g.rejected("digest")
        remote = wallet(0, 250_000)
        assertTrue("在别处买的，自动查到就恢复", g.open("digest")); assertEquals(now, g.state.value.toppedUpAt)
    }

    @Test fun smallRefundIsNotATopUp() = runTest {
        val g = gate(); g.rejected("digest"); wallet.value = wallet(3_000)
        assertFalse(g.open("digest")); assertEquals(0L, g.state.value.toppedUpAt)
    }

    /** 还剩不少、只是这一次太大：别的用途不受影响，过几小时自己再试；同一次停止只算一回 */
    @Test fun leftoverRetriesLaterWithTheSameStop() = runTest {
        wallet.value = wallet(0, 60_000)
        val g = gate(); g.rejected("topic"); val since = g.state.value.stops.getValue("topic").since
        assertTrue(g.open("digest")); assertFalse(g.open("topic")); assertNull(g.state.value.digestStop)
        now += CreditGate.RETRY_MS; assertTrue(g.open("topic"))
        g.rejected("topic"); assertEquals(since, g.state.value.stops.getValue("topic").since)
        g.passed("topic"); assertTrue(g.state.value.stops.isEmpty()); assertEquals("自己成功不算补过点数", 0L, g.state.value.toppedUpAt)
    }

    /** 被拒时本机余额还是旧的：先查准，之后只充一点也认得出 */
    @Test fun staleBalanceDoesNotHideASmallTopUp() = runTest {
        wallet.value = wallet(0, 200_000); remote = wallet(0)
        val g = gate(); g.refused("digest"); assertEquals(0L, g.state.value.digestStop!!.left)
        wallet.value = wallet(0, 100_000)
        assertTrue(g.open("digest")); assertEquals(now, g.state.value.toppedUpAt)
    }

    /** 余额没查到，但用户亲手点的成功了：别的自动任务也跟着恢复 */
    @Test fun aSuccessfulManualRequestFreesEverythingStoppedForBeingEmpty() = runTest {
        val g = gate(); g.rejected("digest"); g.rejected("ask")
        assertTrue(g.open("digest", auto = false)); g.passed("digest")
        assertTrue(g.state.value.stops.isEmpty()); assertTrue(g.open("skill"))
    }

    @Test fun brokenRecordStartsClean() { saved = "{"; assertEquals(CreditGateState(), gate().state.value) }
}
