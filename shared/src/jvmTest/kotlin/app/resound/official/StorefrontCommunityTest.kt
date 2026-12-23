package app.resound.official

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

/** M12：购买页显示开关与内测社群入口由服务端下发 */
class StorefrontCommunityTest {
    private fun store(extra: String) = parseStorefront(Json.parseToJsonElement("""
        {"planTitle":"会员","packTitle":"加量包","planNote":"","packNote":"","refundNote":"","upgradeNote":"",
         "periodLabels":{"1":"月卡"},"monthlyEquivalent":true,
         "reminders":{"periodLowRatio":0.2,"expiringSoonDays":3,"periodLowText":"a","expiringSoonText":"b"}$extra}
    """).jsonObject)

    @Test fun oldServerShowsEverythingAndNoCommunity() {
        val s = store("")
        assertEquals(StoreDisplay(), s.display)
        assertTrue(s.display.showPrices && s.display.showPurchase)
        assertNull(s.community)
        assertNull(s.redeemLabel)
    }

    @Test fun betaConfigHidesPricesAndCarriesCommunity() {
        val s = store(""","display":{"showPrices":false,"showBadges":false,"showPeriods":false,"showPurchase":false},
            "community":{"enabled":true,"collapsed":true,"hideForMembers":true,"rowTitle":"官方服务内测中 · 如何加入",
              "body":"关注公众号“阿涛实验室”，回复“涛声内测”进内测群","accountName":"阿涛实验室","keyword":"涛声内测",
              "scanHint":"先保存二维码","imageUrl":"/v1/assets/0123456789abcdef0123456789abcdef"},
            "redeemLabel":"有兑换码？去兑换"""")
        assertEquals(StoreDisplay(false, false, false, false), s.display)
        val c = s.community!!
        assertTrue(c.collapsed && c.hideForMembers)
        assertEquals("阿涛实验室", c.accountName)
        assertEquals("涛声内测", c.keyword)
        assertEquals("/v1/assets/0123456789abcdef0123456789abcdef", c.imagePath)
        assertEquals("有兑换码？去兑换", s.redeemLabel)
    }

    @Test fun disabledCommunityOrForeignImagePathIsIgnored() {
        assertNull(store(""","community":{"enabled":false,"rowTitle":"x"}""").community)
        val c = store(""","community":{"enabled":true,"imageUrl":"https://evil.example/qr.png"}""").community!!
        assertNull(c.imagePath)
    }

    @Test fun usageNoteIsOptional() {
        assertNull(store("").usageNote)
        assertEquals("分钟数按实际使用估算", store(""","usageNote":"分钟数按实际使用估算"""").usageNote)
        assertNull(store(""","usageNote":"  """").usageNote)
    }

    @Test fun rulesAndBalanceLineAreOptional() {
        val old = store("")
        assertEquals(emptyList<String>(), old.rules); assertNull(old.balanceLine); assertNull(old.digestMinutesPerCredit)
        val s = store(""","rules":["第一条"," ","第二条"],"digestMinutesPerCredit":2.5,"balanceLine":"约够 {minutes} 分钟"""")
        assertEquals(listOf("第一条", "第二条"), s.rules)
        assertEquals(2.5, s.digestMinutesPerCredit!!, 0.0)
        assertEquals("约够 {minutes} 分钟", s.balanceLine)
        // 写漏占位符、下发 null 都退回 App 自带的
        val bad = store(""","rules":null,"digestMinutesPerCredit":null,"balanceLine":"约够很久"""")
        assertEquals(emptyList<String>(), bad.rules); assertNull(bad.balanceLine); assertNull(bad.digestMinutesPerCredit)
    }

    @Test fun purchaseTargetComesFromServer() {
        fun of(json: String) = store(""","purchase":$json""").purchase
        assertEquals(StorePurchase.MiniProgram, store("").purchase)
        assertEquals(StorePurchase.MiniProgram, of("""{"target":"miniProgram"}"""))
        assertEquals(StorePurchase.None, of("""{"target":"none"}"""))
        assertEquals(StorePurchase.None, of("""{"target":"later"}"""))
        assertEquals(StorePurchase.Web("https://shop.example/a?b=1", "付款后回来兑换"),
            of("""{"target":"web","url":"https://shop.example/a?b=1","note":"付款后回来兑换"}"""))
        assertEquals(StorePurchase.Web("https://shop.example", null), of("""{"target":"web","url":"https://shop.example"}"""))
        for (bad in listOf("http://shop.example", "weixin://x", "javascript:alert(1)", "https://", "https://a b", ""))
            assertEquals(bad, StorePurchase.None, of("""{"target":"web","url":"$bad"}"""))
    }

    @Test fun estimateNeedsEnoughUsage() {
        fun parse(s: String) = parseEstimate(Json.parseToJsonElement(s).jsonObject)
        assertNull(parse("""{"minutesPerCredit":null,"line":"约够 {minutes} 分钟"}"""))
        assertEquals(UsageEstimate(3.5, null), parse("""{"minutesPerCredit":3.5,"line":null}"""))
    }
}
