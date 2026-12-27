package app.resound.claw

import android.app.Application
import app.resound.digest.SecretStore
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class ClawSessionTest {
    private class Fake : ClawTransport {
        val inbox = Channel<Batch>(Channel.UNLIMITED)
        val sent = Channel<String>(Channel.UNLIMITED)
        override suspend fun login(show: (String) -> Unit) = WeixinLogin("test.weixin.qq.com","mock","test")
        override suspend fun poll(login: WeixinLogin, cursor: String, since: Long) = inbox.receive()
        override suspend fun send(login: WeixinLogin, context: String, reply: Reply, verify: suspend () -> Unit) {
            verify()
            sent.send((reply as Reply.Text).value)
        }
        fun message(id: String, text: String) {
            inbox.trySend(Batch(id, listOf(Incoming(id,text,id,System.currentTimeMillis()))))
        }
    }

    @Test fun bindingRequiresCodeAndRevocationStopsInFlightReply() = runBlocking {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("mock",0)
        val store = SecretStore(prefs) { SecretKeySpec(ByteArray(32), "AES") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val fake = Fake()
        var access = true
        val service = ClawService(scope, store, {
            """{"allowed":$access,"account":"mock","validForMs":120000}"""
        }, {0L}, {fake})
        try {
            service.start(null) {
                ClawRequests({ _,_ -> """{"action":"ask"}""" }, { access = false; "受保护的回答" }, { _,_ -> error("没有请求文件") })
            }
            withTimeout(10000) {
                service.pair()
                val code = service.state.first { it.phase == Phase.Code }.code
                assertFalse(store.has("binding"))
                assertTrue(fake.sent.tryReceive().isFailure)
                fake.message("1",code)
                val welcome = fake.sent.receive()
                assertEquals("配对成功。\n$help", welcome)
                assertTrue(welcome.length <= 1200)
                fake.message("1",code)
                fake.message("2","查一下昨天的会议")
                service.state.first { it.phase == Phase.Blocked }
                assertTrue(fake.sent.tryReceive().isFailure)
                assertTrue(store.has("binding"))
                access = true
                service.resume()
                service.state.first { it.phase == Phase.Online }
                service.pause()
                service.state.first { it.phase == Phase.Paused }
                service.remove()
                service.state.first { it.phase == Phase.Idle }
                assertFalse(store.has("binding"))
            }
        } finally { scope.cancel() }
    }
}
