package app.resound.ask

import android.app.Application
import androidx.room.Room
import app.resound.data.CaptureDatabase
import app.resound.digest.LlmStreamReply
import app.resound.digest.toLlmException
import app.resound.official.OfficialError
import app.resound.ui.official.outOfCredits
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 卡 369：点数用完没答成的问题，补上点数后原地重问，不留两遍 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AskRetry369Test {
    @Test fun retryReplacesOnlyTheLastFailedQuestion() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var empty = false
        val repo = RoomAskRepository(db.ask(), scope, { true }, engine = {
            if (empty) throw OfficialError.InsufficientCredits.toLlmException()
            AskEngine(AskStream { _, _, _, _ -> LlmStreamReply("答案", emptyList()) }, JSONArray(), { _, _, _ -> JSONObject() }, { _, _ -> })
        }, system = { "" }, recommended = AskSuggestions(context.getSharedPreferences("retry369", 0), { false }, { "" }, { emptyList() }), now = System::currentTimeMillis)
        suspend fun done(size: Int) = withTimeout(5000) { repo.messages.first { it.size == size && !it.last().streaming } }
        try {
            repo.ask("第一问"); val first = done(2); assertFalse(outOfCredits(first.last().error))
            empty = true
            repo.ask("第二问"); val failed = done(4)
            assertTrue(outOfCredits(failed.last().error))
            empty = false
            repo.retry(first.last().id) // 答过的不动
            repo.retry(failed.last().id)
            val again = withTimeout(5000) { repo.messages.first { it.size == 4 && !it.last().streaming && !outOfCredits(it.last().error) } }
            assertEquals(listOf("第一问", "第二问"), again.filter { it.role == AskRole.User }.map { it.text })
            assertEquals("库里也只有一份", 4, db.ask().messages(repo.currentConversation.value!!).size)
        } finally { scope.cancel(); scope.coroutineContext[Job]!!.join(); db.close() }
    }
}
