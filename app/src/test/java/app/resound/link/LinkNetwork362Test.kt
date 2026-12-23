package app.resound.link

import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** 线路不好时的几种情况，全用本机真实连接模拟 */
class LinkNetwork362Test {
    @get:Rule val dir = TemporaryFolder()
    private val v4 = InetAddress.getByName("127.0.0.1")
    private val v6 = InetAddress.getByName("::1")
    private val server = MockWebServer()
    private val gates = mutableListOf<Gate>()
    private val ticket = LinkTicket(JSONObject().put("access", "member").put("ticket", "synthetic")
        .put("relay", "https://example.invalid/relay").put("public", "https://example.invalid/c"))

    @After fun close() { gates.forEach { it.close() }; server.shutdown() }

    /** 手机与服务之间的线路：[allow] 决定第几条新连接能通，不通的一建立就断 */
    private inner class Gate(private val allow: (Int) -> Boolean) {
        private val door = ServerSocket(0, 50, v4)
        val port get() = door.localPort
        val count = AtomicInteger()
        private val open = CopyOnWriteArrayList<Socket>()
        init {
            gates += this
            thread(isDaemon = true) {
                while (true) {
                    val phone = try { door.accept() } catch (_: IOException) { break }
                    if (!allow(count.getAndIncrement())) { phone.setSoLinger(true, 0); phone.close(); continue }
                    val target = Socket(v4, server.port)
                    open += phone; open += target
                    pump(phone, target); pump(target, phone)
                }
            }
        }
        private fun pump(from: Socket, to: Socket) = thread(isDaemon = true) {
            runCatching { from.getInputStream().copyTo(to.getOutputStream()) }
            runCatching { to.close() }
        }
        fun close() { door.close(); open.forEach { runCatching { it.close() } } }
    }

    private fun relay(port: Int, addresses: List<InetAddress> = listOf(v4)) = LinkRelay(OkHttpClient.Builder()
        .dns(object : Dns { override fun lookup(hostname: String) = addresses })
        .addInterceptor { chain ->
            val r = chain.request()
            chain.proceed(r.newBuilder().url(r.url.newBuilder().scheme("http").port(port).build()).build())
        }.build())

    private fun serve(handle: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = handle(request) }
        server.start(v4, 0)
    }

    private val received = ByteArrayOutputStream()
    @Synchronized private fun take(r: RecordedRequest): MockResponse {
        val from = r.getHeader("X-Link-Offset")!!.toInt()
        if (from == received.size()) received.write(r.body.readByteArray())
        return MockResponse().setBody("""{"received":${received.size()}}""")
    }

    @Test fun uploadUsesTheLivingConnectionWhenNewOnesAreCut() = runBlocking {
        serve { if (it.path!!.contains("/jobs/")) take(it) else MockResponse().setBody("{}") }
        val gate = Gate { it == 0 }
        val relay = relay(gate.port)
        relay.post(ticket, "/open")
        val data = ByteArray(400000) { (it * 13).toByte() }
        relay.upload(ticket, "abc", dir.newFile().apply { writeBytes(data) }, 0) { _, _ -> }
        assertArrayEquals(data, received.toByteArray())
        assertEquals("找到能用的通路后一直用它，不再每段都先撞一次", 2, gate.count.get())
    }

    @Test fun uploadFallsBackToANewConnectionToo() = runBlocking {
        serve { if (it.path!!.contains("/jobs/")) take(it) else MockResponse().setBody("{}") }
        val gate = Gate { it != 0 }
        val data = ByteArray(200000) { (it * 7).toByte() }
        relay(gate.port).upload(ticket, "abc", dir.newFile().apply { writeBytes(data) }, 0) { _, _ -> }
        assertArrayEquals(data, received.toByteArray())
    }

    @Test fun deadAddressMovesOnToTheOtherFamily() = runBlocking {
        serve { if (it.path!!.contains("/jobs/")) take(it) else MockResponse().setBody("{}") }
        val relay = relay(server.port, listOf(v6, v4))
        relay.post(ticket, "/open")
        relay.upload(ticket, "abc", dir.newFile().apply { writeBytes(ByteArray(1000)) }, 0) { _, _ -> }
        assertEquals(1000, received.size())
        assertEquals(2, server.requestCount)
    }

    @Test fun addressFamiliesAlternate() {
        val a = InetAddress.getByName("::2"); val b = InetAddress.getByName("127.0.0.2")
        assertEquals(listOf(v6, v4, a, b), interleaved(listOf(v6, a, v4, b)))
        assertEquals(listOf(v4, v6, b), interleaved(listOf(v4, b, v6)))
        assertEquals(listOf(v4), interleaved(listOf(v4)))
    }

    /** 请求送到了、回复丢了：换路只补一次，不会在底层悄悄多发 */
    @Test fun lostReplyIsAskedOnceMore() = runBlocking {
        val calls = AtomicInteger()
        serve { if (calls.getAndIncrement() == 0) MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) else MockResponse().setBody("{}") }
        relay(server.port).post(ticket, "/open")
        assertEquals(2, calls.get())
    }

    @Test fun registeringIsNotRepeatedWhenOnlyTheReplyWasLost() = runBlocking {
        val posts = AtomicInteger()
        serve {
            if (it.method == "POST") { posts.incrementAndGet(); MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
            else MockResponse().setBody(JSONObject().put("links", JSONArray().put(JSONObject().put("id", "one"))).toString())
        }
        relay(server.port).register(ticket, "one", "hash")
        assertEquals(1, posts.get())
    }

    @Test fun registeringIsRepeatedWhenItNeverArrived() = runBlocking {
        val posts = AtomicInteger()
        serve {
            if (it.method == "POST") { posts.incrementAndGet(); MockResponse().setBody("{}") } else MockResponse().setBody("""{"links":[]}""")
        }
        relay(Gate { it != 0 }.port).register(ticket, "one", "hash")
        assertEquals(1, posts.get())
    }

    @Test fun refusalIsNotRetried() = runBlocking {
        serve { MockResponse().setResponseCode(401) }
        val result = runCatching { relay(server.port).post(ticket, "/open") }
        assertEquals(401, (result.exceptionOrNull() as RelayFailure).status)
        assertEquals(1, server.requestCount)
    }

    @Test fun networkChangeLeavesOldConnectionsBehind() = runBlocking {
        serve { MockResponse().setBody("{}") }
        val gate = Gate { true }
        val relay = relay(gate.port)
        relay.post(ticket, "/open"); relay.post(ticket, "/open")
        assertEquals(1, gate.count.get())
        relay.renew()
        relay.post(ticket, "/open")
        assertEquals(2, gate.count.get())
    }

    @Test fun reasonsAreFixedWords() {
        assertEquals("timeout", failureReason(java.net.SocketTimeoutException("secret")))
        assertEquals("dns", failureReason(java.net.UnknownHostException("secret")))
        assertEquals("connect", failureReason(java.net.ConnectException()))
        assertEquals("tls", failureReason(javax.net.ssl.SSLHandshakeException("secret")))
        assertEquals("reset", failureReason(java.net.SocketException("secret")))
        assertEquals("http429", failureReason(RelayFailure(429)))
        assertEquals("changed", failureReason(LinkChanged()))
        assertEquals("pack", failureReason(IllegalStateException("secret")))
    }
}
