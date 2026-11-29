package app.resound.push

import android.app.Application
import app.resound.data.MemoryEventEntity
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.Collections

/**
 * 显式启用才调用真实 ima；只发送自编样例，密钥不进入产物。
 * 账号里会留下一篇标题为「涛声联调测试（可删除）」的笔记（ima 接口删不了，要手动删）；再跑时按标题找回它接着追加，不会再新建。
 * 凭证沿用 ~/.config/resound/ima-client-id 和 ima-api-key，不输出。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class ImaPushLiveTest {
    @Test fun realImaCreatesOrAppendsTheSampleNote() = runBlocking {
        assumeTrue(System.getenv("TAOSHENG_LIVE_IMA") == "1")
        val home = File(System.getProperty("user.home"), ".config/resound")
        val ima = mapOf("clientId" to File(home, "ima-client-id").readText().trim(), "apiKey" to File(home, "ima-api-key").readText().trim())
        val calls = Collections.synchronizedList(mutableListOf<String>())
        // 只记接口名，不记请求头和正文。
        val transport = PushTransport(OkHttpClient.Builder().addInterceptor { chain ->
            calls += chain.request().url.encodedPath.substringAfterLast('/'); chain.proceed(chain.request())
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
        val first = message(2, null)
        transport.send(PushKind.Ima, PushFormat.Markdown, ima, first).getOrThrow()
        val id = first.memory!!.getString("imaNoteId")
        assertFalse("应写回笔记编号", id.isBlank())
        transport.send(PushKind.Ima, PushFormat.Markdown, ima, message(3, id)).getOrThrow()
        // 凭证不对：照常报错，错误信息里不带密钥
        val wrong = transport.send(PushKind.Ima, PushFormat.Markdown, mapOf("clientId" to "0".repeat(32), "apiKey" to "invalid"), message(null, null)).exceptionOrNull()
        assertNotNull(wrong)
        assertFalse(wrong!!.message.orEmpty().contains(ima.getValue("apiKey"))); assertFalse(wrong.message.orEmpty().contains(ima.getValue("clientId")))
        // 最后按标题找回（走最近修改的列表）：新建后马上就得找得到，重装后才接得上同一篇
        val found = message(null, null)
        transport.send(PushKind.Ima, PushFormat.Markdown, ima, found).getOrThrow()
        assertEquals("按标题应找回同一篇", id, found.memory!!.getString("imaNoteId"))
        println("ima 联调：" + calls.joinToString(" → ") + "；笔记编号 " + id)
    }
}
