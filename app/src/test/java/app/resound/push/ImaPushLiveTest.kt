package app.resound.push

import android.app.Application
import app.resound.data.MemoryEventEntity
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 显式启用才调用真实 ima；只发送自编样例，密钥不进入产物。
 * 使用 TAOSHENG_IMA_NOTEBOOK 指定测试账号里已存在的笔记本。
 * 账号里会留下一篇标题为「涛声联调测试（可删除）」的笔记，下次补验前请在 ima 中手动删除。
 * 凭证沿用 ~/.config/resound/ima-client-id 和 ima-api-key，不输出。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class ImaPushLiveTest {
    @Test fun realImaCreatesAndFindsTheSampleNoteInTheNotebook() = runBlocking {
        assumeTrue(System.getenv("TAOSHENG_LIVE_IMA") == "1")
        val notebook = System.getenv("TAOSHENG_IMA_NOTEBOOK")?.trim()
        require(!notebook.isNullOrEmpty()) { "请用 TAOSHENG_IMA_NOTEBOOK 指定测试账号中已有的笔记本" }
        val home = File(System.getProperty("user.home"), ".config/resound")
        val ima = mapOf("clientId" to File(home, "ima-client-id").readText().trim(),
            "apiKey" to File(home, "ima-api-key").readText().trim(), "folder" to notebook)
        data class Call(val path: String, val folderId: String?, val httpCode: Int)
        val calls = Collections.synchronizedList(mutableListOf<Call>())
        val verifying = AtomicBoolean(false)
        // 仅核对接口名和笔记本编号，不记录请求头、正文或响应。
        val transport = PushTransport(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath.substringAfterLast('/')
            val folderId = if (path in setOf("import_doc", "list_note", "list_note_by_folder_id")) {
                val body = Buffer()
                request.body!!.writeTo(body)
                JSONObject(body.readUtf8()).optString("folder_id").takeIf(String::isNotBlank)
            } else null
            if (path == "import_doc" && verifying.get()) throw IOException("复查阶段找不到刚新建的笔记")
            chain.proceed(request).also { calls += Call(path, folderId, it.code) }
        }.build())
        val zone = ZoneId.of("Asia/Shanghai")
        val date = LocalDate.of(2026, 11, 29)
        val at = date.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        val title = "涛声联调测试（可删除）"
        fun sample(id: Long, text: String) = MemoryEventEntity(id, at, at + 60_000, "联调", text, "自编样例，不是真实记录", "[\"样例要点\"]", "[\"我\"]",
            null, null, null, false, false, at, "test")
        // 和正式推送一样的正文：按天文档去掉文件头，标题换成固定的。
        val daily = MemoryFolder.dailyPath(date)
        suspend fun body(id: Long, text: String): String {
            val files = MemoryFolder(date, zone).generate(PushSnapshot(events = listOf(sample(id, text))), PushSubscription.ForAgents)
            return imaBody(files.getValue(daily), files[MemoryFolder.transcriptPath(date)])
        }
        suspend fun message(appendBy: Long?, noteId: String?) = PushMessage(title, "联调", PushTopic.DailyMemory, null, at,
            memory = JSONObject().put("type", "daily_memory").put("date", "$date").put("markdown", "# $title\n\n${body(1, "联调样例事件")}").apply {
                appendBy?.let { put("imaAppend", "\n\n---\n\n**追加于 联调**\n\n${body(it, "追加样例 $it")}") }
                noteId?.let { put("imaNoteId", it) }
            })
        // 如果旧样例还在，这一步只找回它，随后断言会提示手动清理。
        val first = message(null, null)
        transport.send(PushKind.Ima, PushFormat.Markdown, ima, first).getOrThrow()
        val imported = calls.singleOrNull { it.path == "import_doc" }
        assertNotNull("应实际新建笔记，请确认账号中已清理同名联调样例", imported)
        assertFalse("新建请求应指定笔记本编号", imported?.folderId.isNullOrBlank())
        val id = first.memory!!.getString("imaNoteId")
        assertFalse("应写回笔记编号", id.isBlank())

        verifying.set(true)
        calls.clear()
        val found = message(null, null)
        val recovered = transport.send(PushKind.Ima, PushFormat.Markdown, ima, found)
        assertTrue("应找回刚新建的笔记", recovered.isSuccess)
        val listing = calls.lastOrNull {
            it.path in setOf("list_note_by_folder_id", "list_note") && it.httpCode in 200..299 && it.folderId == imported!!.folderId
        }
        assertNotNull("应通过限于目标笔记本的列表找回", listing)
        assertFalse("找回时不可依赖全局列表、全局搜索或再次新建", calls.any {
            it.path == "import_doc" || it.path == "search_note" ||
                (it.path in setOf("list_note", "list_note_by_folder_id") && it.folderId != imported!!.folderId)
        })
        assertTrue("应按编号找回刚导入的同一篇", id == found.memory!!.getString("imaNoteId"))
        transport.send(PushKind.Ima, PushFormat.Markdown, ima, message(2, id)).getOrThrow()
        println("ima 联调已确认新建、按笔记本找回和追加。笔记本「$notebook」，查询接口 ${listing!!.path}")
    }
}
