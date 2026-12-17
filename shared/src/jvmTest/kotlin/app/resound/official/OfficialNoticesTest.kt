package app.resound.official

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class OfficialNoticesTest {
    private fun wallet(paid: Long = 0, trialClaimed: Boolean = true, recovery: Boolean = false) =
        Wallet(5_000, paid, null, 1, null, trialClaimed, recovery)

    @Test fun parsesOldAndAdminFormats() {
        val catalog = parseCatalog(Json.parseToJsonElement("""{"products":[],"payments":[],"minutesPerCredit":{},"trialCredits":0,
            "notices":[{"id":"a","text":"旧公告","effectiveAt":null},
              {"id":"b","text":"正文","effectiveAt":10,"title":"标题","body":"正文","level":"important","startsAt":10,"endsAt":20,"audience":"paid"}]}""").jsonObject)
        assertEquals(Notice("a", "旧公告", null), catalog.notices[0])
        assertEquals(Notice("b", "正文", 10, title = "标题", important = true, endsAt = 20, audience = "paid"), catalog.notices[1])
    }

    @Test fun filtersByTimeAudienceAndDismissal() {
        val all = listOf(
            Notice("now", "", 0), Notice("later", "", 100), Notice("over", "", 0, endsAt = 50),
            Notice("paid", "", 0, audience = "paid"), Notice("trial", "", 0, audience = "trial"), Notice("closed", "", 0),
        )
        fun ids(w: Wallet?) = visibleNotices(all, 60, w, setOf("closed")).map { it.id }
        assertEquals(listOf("now"), ids(null))
        assertEquals(listOf("now", "trial"), ids(wallet()))
        assertEquals(listOf("now", "paid"), ids(wallet(paid = 1000)))
        assertEquals(listOf("now", "paid"), ids(wallet(recovery = true)))
    }

    @Test fun historyKeepsClosedAndUpcomingNewestFirst() {
        val all = listOf(Notice("undated", "", null), Notice("old", "", 10), Notice("over", "", 0, endsAt = 50),
            Notice("upcoming", "", 100), Notice("new", "", 40), Notice("paid", "", 45, audience = "paid"))
        assertEquals(listOf("upcoming", "new", "old", "undated"), noticeHistory(all, 60, null).map { it.id })
    }
}
