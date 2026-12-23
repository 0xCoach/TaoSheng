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

    @Test fun trialExpiryIsReadAndKeptWhenAbsent() {
        val w = parseWallet(json("""{"trialMillicredits":0,"paidMillicredits":0,"revision":3,"trialExpiresAt":900}"""))
        assertEquals(900, w.trialExpiresAt)
        val next = parseWallet(json("""{"trialMillicredits":0,"paidMillicredits":0,"revision":4}"""), w)
        assertEquals(900, next.trialExpiresAt)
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
        // 服务端新加的档位（这里是 gold）照样认，不用发版
        assertEquals(listOf(QueuedMembership(MemberTier.Pro, 300, 900), QueuedMembership(MemberTier("gold"), 1, 2)), m.queue)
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

    @Test fun productUsageLineFromServer() {
        val c = parseCatalog(json("""{"payments":["redeem"],"minutesPerCredit":{"digest":4,"asr":2},"trialCredits":200,"notices":[],
            "products":[{"id":"cn.pack.xs","priceFen":490,"credits":150,"bonusCredits":0,"usageLine":"本机约 600 分钟 · 云端约 120 分钟","usageRow":"整理约 600 分钟 · 或转写约 180 分钟"},
              {"id":"cn.pack.s","priceFen":990,"credits":350,"bonusCredits":0}]}"""))
        assertEquals("本机约 600 分钟 · 云端约 120 分钟", c.products[0].usageLine)
        assertNull(c.products[1].usageLine)
        assertEquals("整理约 600 分钟 · 或转写约 180 分钟", c.products[0].usageRow)
        assertNull(c.products[1].usageRow)
    }

    @Test fun ledgerExpireAndSource() {
        val rows = parseLedger(json("""{"entries":[{"sequence":"5","createdAt":10,"kind":"expire","trialDelta":0,"paidDelta":0,
            "subscriptionDelta":-200000,"source":"subscription"},{"sequence":"6","createdAt":11,"kind":"weird","trialDelta":1,"paidDelta":0}]}"""))
        assertEquals(LedgerKind.Expire, rows[0].kind); assertEquals(-200_000, rows[0].deltaMillicredits)
        assertEquals(CreditSource.Subscription, rows[0].source)
        assertEquals(LedgerKind.Adjust, rows[1].kind)
    }
}

/** 服务端 M10 实际返回（Plus 开 10 天后升 Pro，再过 31 天）的目录与钱包 */
class OfficialMembershipServerFixtureTest {
    private fun res(name: String) = Json.parseToJsonElement(javaClass.getResource("/official/$name")!!.readText()).jsonObject

    @Test fun parsesServerCatalog() {
        val c = parseCatalog(res("m10-catalog.json"))
        assertEquals(listOf("cn.pack.s", "cn.pack.m", "cn.pack.l"), c.products.filter { it.kind == ProductKind.Pack }.map { it.id })
        val plans = c.products.filter { it.kind == ProductKind.Plan }
        assertEquals(listOf(MemberTier.Plus, MemberTier.Plus, MemberTier.Pro, MemberTier.Pro), plans.map { it.tier })
        assertEquals(listOf(1, 3, 1, 3), plans.map { it.periods })
        assertEquals(4000, plans.last().creditsPerPeriod)
        assertEquals(setOf(PaymentKind.Redeem), c.payments)
    }

    @Test fun parsesServerWalletAndLedger() {
        val o = res("m10-wallet.json")
        val w = parseWallet(o)
        val m = w.membership!!
        assertEquals(MemberTier.Pro, m.tier)
        assertEquals(1_200_000, m.periodTotalMillicredits)
        assertEquals(1_200_000, m.periodLeftMillicredits)
        assertEquals(500_000, w.paidMillicredits)
        assertEquals(1_700_000, w.totalMillicredits)
        val ledger = parseLedger(o)
        assertEquals(LedgerKind.Adjust, ledger[0].kind); assertEquals(1_200_000, ledger[0].deltaMillicredits)
        assertEquals(LedgerKind.Expire, ledger[1].kind); assertEquals(-4_000_000, ledger[1].deltaMillicredits)
        assertEquals(CreditSource.Subscription, ledger[1].source)
        assertEquals(CreditSource.Pack, ledger.last().source)
    }
}

class OfficialOrderWireTest {
    @Test fun parsesServerOrder() {
        val o = parseOrder(Json.parseToJsonElement("""{"orderId":"o1","channel":"wechat","productId":"cn.plus.month","priceFen":1990,
            "state":"pending","payParams":{"prepayid":"x"}}""").jsonObject)
        assertEquals(Order("o1", "cn.plus.month", PaymentKind.Wechat, 1990, OrderState.Pending, mapOf("prepayid" to "x")), o)
    }
}

/** 服务端 M11 实际返回：购买页文案、商品名称与角标全部下发 */
class OfficialStorefrontFixtureTest {
    private fun res(name: String) = Json.parseToJsonElement(javaClass.getResource("/official/$name")!!.readText()).jsonObject

    @Test fun parsesStorefrontAndNames() {
        val c = parseCatalog(res("m11-catalog.json"))
        val s = c.storefront!!
        assertEquals("会员", s.planTitle)
        assertEquals(mapOf(1 to "月卡", 3 to "季卡"), s.periodLabels)
        assertEquals(true, s.monthlyEquivalent)
        assert(s.periodLowText.contains("{date}"))
        val proQ = c.products.first { it.id == "cn.pro.quarter" }
        assertEquals("Pro 季卡", proQ.name); assertEquals("最划算", proQ.badge); assertEquals(2, proQ.tierRank); assertEquals(30, proQ.periodDays)
        assertEquals(true, c.products.first { it.id == "cn.plus.quarter" }.featured)
        assertEquals("加量包 · 应急", c.products.first { it.id == "cn.pack.xs" }.name)
        assertEquals("Memberships", parseCatalog(res("m11-catalog-en.json")).storefront!!.planTitle)
    }

    @Test fun walletTierName() {
        val m = parseWallet(res("m11-wallet.json")).membership!!
        assertEquals("Pro", m.tierName); assertEquals("Pro", m.queue.single().tierName)
    }

    @Test fun oldServerHasNoStorefront() {
        assertNull(parseCatalog(res("m10-catalog.json")).storefront)
    }
}
