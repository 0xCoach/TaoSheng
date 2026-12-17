package app.resound.push

import android.app.Application
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.UUID

/** 卡 322：连接和等回复分开计时，Notion 写到一半断了能接着写 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class PushTimeout322Test {
    private val message = PushMessage("标题", "正文", null, null, 1_700_000_000_000L)
    private fun prefs() = RuntimeEnvironment.getApplication().getSharedPreferences(UUID.randomUUID().toString(), 0)

    @Test fun waitsLongerForReplyThanForConnection() {
        assertEquals(PushLimits(10_000, 30_000), PushLimits.of(PushKind.WeCom))
        for (kind in listOf(PushKind.Notion, PushKind.Ima, PushKind.MarkdownFolder, PushKind.Webhook, PushKind.Telegram))
            assertEquals(PushLimits(10_000, 60_000), PushLimits.of(kind))
    }

    @Test fun slowReplyIsAcceptedAndMissingReplyIsNotReportedAsConnectionFailure() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val values = mapOf("url" to "http://100.64.1.2/hook")
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().url("http://127.0.0.1:${server.port}/hook").build())
            }.build()
            val transport = PushTransport(client, limits = { PushLimits(300, 1_500) })
            server.enqueue(MockResponse().setHeadersDelay(700, java.util.concurrent.TimeUnit.MILLISECONDS))
            transport.send(PushKind.Webhook, PushFormat.Json, values, message).getOrThrow()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val error = transport.send(PushKind.Webhook, PushFormat.Json, values, message).exceptionOrNull() as PushFailure
            assertEquals(PushErrors.REPLY_TIMEOUT, error.message); assertEquals(PushReach.Uncertain, error.reach)
        }
    }

    /** 端口接通但证书握手一直没有回应（网络被拦时常见）：按连不上处理，不等满回复时限 */
    @Test fun stalledHandshakeFailsWithinConnectLimit() = runBlocking {
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            val transport = PushTransport(limits = { PushLimits(400, 20_000) })
            val started = System.nanoTime()
            val error = transport.send(PushKind.Webhook, PushFormat.Json, mapOf("url" to "https://127.0.0.1:${server.localPort}/hook"), message)
                .exceptionOrNull() as PushFailure
            assertEquals(PushErrors.CONNECT_TIMEOUT, error.message); assertEquals(PushReach.Unreached, error.reach)
            assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000)
        }
    }

    /** 只实现用到的几个接口的假 Notion */
    private class Notion : AutoCloseable {
        val pages = linkedMapOf<String, Int>()
        val calls = Collections.synchronizedList(mutableListOf<String>())
        /** 第几次追加：写进去了但不回复 */
        var silentAppend = -1
        private var appends = 0
        val server = MockWebServer().apply { dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val parts = request.requestUrl!!.pathSegments.drop(1)
                val body = request.body.readUtf8().takeIf(String::isNotEmpty)?.let(::JSONObject)
                fun ok(json: JSONObject) = MockResponse().setBody(json.toString())
                calls += "${request.method} ${parts.last()}"
                return when {
                    parts.last() == "query" -> ok(JSONObject().put("results", JSONArray(pages.keys.map { JSONObject().put("id", it) })).put("has_more", false))
                    parts[0] == "databases" -> ok(JSONObject("""{"properties":{"名称":{"type":"title"}}}"""))
                    request.method == "POST" -> "p${calls.size}".let { id -> pages[id] = body!!.getJSONArray("children").length(); ok(JSONObject().put("id", id)) }
                    parts[0] == "pages" -> { pages.remove(parts[1]); ok(JSONObject()) }
                    request.method == "GET" -> {
                        val from = request.requestUrl!!.queryParameter("start_cursor")?.toInt() ?: 0
                        val end = minOf(from + 100, pages.getValue(parts[1]))
                        ok(JSONObject().put("results", JSONArray((from until end).map { JSONObject() })).put("has_more", end < pages.getValue(parts[1])).put("next_cursor", "$end"))
                    }
                    else -> {
                        pages[parts[1]] = pages.getValue(parts[1]) + body!!.getJSONArray("children").length()
                        if (++appends == silentAppend) MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) else ok(JSONObject())
                    }
                }
            }
        }; start() }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            chain.proceed(chain.request().newBuilder().url("http://127.0.0.1:${server.port}${url.encodedPath}${url.encodedQuery?.let { "?$it" }.orEmpty()}").build())
        }.build()
        override fun close() = server.shutdown()
    }

    @Test fun notionContinuesTheHalfWrittenPageAndRestartsWhenContentChanged() = runBlocking {
        Notion().use { f ->
            f.pages["old"] = 5
            val store = prefs()
            val transport = { PushTransport(f.client, localPrefs = store, limits = { PushLimits(2_000, 700) }) }
            val channel = PushChannel(7, PushKind.Notion, "测试", true, setOf(PushTopic.DailyMemory), PushFormat.Markdown, "")
            val values = mapOf("token" to "fake", "databaseId" to "1".repeat(32))
            fun day(count: Int) = message.copy(topic = PushTopic.DailyMemory, memory = JSONObject().put("type", "daily_memory")
                .put("date", "2026-10-24").put("markdown", (1..count).joinToString("\n") { "段落$it" }))

            f.silentAppend = 1
            assertEquals(PushErrors.REPLY_TIMEOUT, transport().send(channel, values, day(300)).exceptionOrNull()!!.message)
            assertTrue("没写完前不动旧页面", "old" in f.pages)
            val half = f.pages.keys.last(); assertEquals(180, f.pages[half])
            f.calls.clear()
            // App 重启后重试：没收到回复的那批已经在页面里，只补剩下的两批
            transport().send(channel, values, day(300)).getOrThrow()
            assertEquals(mapOf(half to 300), f.pages.toMap())
            assertEquals(2, f.calls.count { it == "PATCH children" }); assertEquals(0, f.calls.count { it == "POST pages" })

            f.silentAppend = 4
            assertTrue(transport().send(channel, values, day(200)).isFailure)
            transport().send(channel, values, day(120)).getOrThrow()
            assertEquals("内容变了就重建，只留新的一篇", listOf(120), f.pages.values.toList())
        }
    }
}
