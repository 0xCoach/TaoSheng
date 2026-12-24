package app.resound.feedback

import android.app.Application
import app.resound.official.OfficialResponse
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** 卡 368：没提过反馈也能收到涛声团队的留言；没开通官方服务的不联网 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class TeamMessage368Test {
    @get:Rule val temp = TemporaryFolder()
    private val now = System.currentTimeMillis()
    private fun ticket(at: Long, from: String = "team") = OfficialResponse(200, """{"serverTime":$now,"tickets":[{"id":"FB-9TEAM234","status":"open",
        "createdAt":$at,"updatedAt":$at,"messages":[{"id":"1","at":$at,"from":"$from","text":"你好","hasDiagnostics":false,"screenshots":0},{"id":"2","at":$at,"from":"team","text":"兑换码","hasDiagnostics":false,"screenshots":0}]}]}""")

    @Test fun userWithoutTicketsGetsTeamMessage() = runBlocking {
        val notices = mutableListOf<FeedbackTicket>(); val scheduled = mutableListOf<Boolean>(); var calls = 0
        val repository = FeedbackRepository(File(temp.root, "f.json"), { scheduled += it }, { notices += it }, { true }) { path, _ ->
            calls++; assertTrue(path.startsWith("/v1/feedback?since=")); ticket(now) }
        repository.start()
        assertEquals(listOf(true), scheduled)
        repository.refresh(foreground = true)
        repository.refresh(foreground = true)
        assertEquals("刚查过就不再查", 1, calls)
        assertTrue(notices.single().fromTeam)
        assertTrue(repository.state.value.unread)
        repository.read("FB-9TEAM234")
        assertFalse(repository.state.value.unread)
    }

    @Test fun neverContactsServerBeforeOfficialServiceIsUsed() = runBlocking {
        val scheduled = mutableListOf<Boolean>()
        val repository = FeedbackRepository(File(temp.root, "f.json"), { scheduled += it }, {}, { false }) { _, _ -> error("不该联网") }
        repository.start(); repository.refresh(foreground = true); repository.refresh()
        assertFalse(scheduled.any { it })
    }

    @Test fun oldRepliesAreNotNewAfterReinstall() = runBlocking {
        val notices = mutableListOf<FeedbackTicket>()
        val repository = FeedbackRepository(File(temp.root, "f.json"), {}, { notices += it }, { true }) { _, _ -> ticket(now - 30 * 86_400_000L, "me") }
        repository.refresh()
        assertEquals(1, repository.state.value.tickets.size)
        assertFalse(repository.state.value.tickets.single().fromTeam)
        assertFalse(repository.state.value.unread)
        assertTrue(notices.isEmpty())
    }
}
