package app.resound.official

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OfficialMembershipTest {
    private fun json(s: String) = Json.parseToJsonElement(s).jsonObject

    @Test fun walletWithoutMembershipStaysAsBefore() {
        val w = parseWallet(json("""{"trialMillicredits":200000,"paidMillicredits":0,"subscriptionMillicredits":null,"revision":3}"""))
        assertNull(w.membership)
        assertEquals(200_000, w.totalMillicredits)
    }

    @Test fun parsesMembershipQueueAndReminders() {
        val w = parseWallet(json("""{"trialMillicredits":0,"paidMillicredits":500000,"revision":9,
            "subscriptionMillicredits":1200000,"subscriptionActive":true,"subscriptionTier":"plus",
            "subscriptionPeriodStartedAt":100,"subscriptionPeriodResetsAt":200,"subscriptionPeriodUsed":300000,
            "subscriptionPeriodTotal":1500000,"subscriptionExpiresAt":900,
            "subscriptionQueue":[{"tier":"pro","startsAt":300,"endsAt":900},{"tier":"gold","startsAt":1,"endsAt":2}],
            "reminders":["periodLow","unknown"]}"""))
        val m = w.membership!!
        assertEquals(MemberTier.Plus, m.tier)
        assertEquals(1_200_000, m.periodLeftMillicredits)
        assertEquals(listOf(QueuedMembership(MemberTier.Pro, 300, 900)), m.queue)
        assertEquals(setOf(MemberReminder.PeriodLow), m.reminders)
        assertEquals(1_700_000, w.totalMillicredits)
    }

    @Test fun entitlementsSnapshotWithInactiveSubscription() {
        val w = parseWallet(json("""{"allowanceUnit":"millicredit","trialTokensRemaining":0,"paidTokensRemaining":10,"revision":1,
            "subscriptionActive":false,"subscriptionTokensRemaining":0}"""))
        assertNull(w.membership); assertNull(w.subscriptionMillicredits)
    }

    @Test fun catalogPlansAndOldPacks() {
        val c = parseCatalog(json("""{"payments":["redeem"],"minutesPerCredit":{"digest":4,"asr":2},"trialCredits":200,"notices":[],
            "products":[{"id":"cn.pack.s","priceFen":990,"credits":500,"bonusCredits":0},
              {"id":"cn.plus.m","priceFen":1990,"kind":"plan","tier":"plus","periods":1,"creditsPerPeriod":1500}]}"""))
        assertEquals(ProductKind.Pack, c.products[0].kind)
        val plan = c.products[1]
        assertEquals(ProductKind.Plan, plan.kind); assertEquals(MemberTier.Plus, plan.tier)
        assertEquals(1, plan.periods); assertEquals(1500, plan.creditsPerPeriod); assertEquals(0, plan.credits)
    }

    @Test fun ledgerExpireAndSource() {
        val rows = parseLedger(json("""{"entries":[{"sequence":"5","createdAt":10,"kind":"expire","trialDelta":0,"paidDelta":0,
            "subscriptionDelta":-200000,"source":"subscription"},{"sequence":"6","createdAt":11,"kind":"weird","trialDelta":1,"paidDelta":0}]}"""))
        assertEquals(LedgerKind.Expire, rows[0].kind); assertEquals(-200_000, rows[0].deltaMillicredits)
        assertEquals(CreditSource.Subscription, rows[0].source)
        assertEquals(LedgerKind.Adjust, rows[1].kind)
    }
}
