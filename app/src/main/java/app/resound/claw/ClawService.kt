package app.resound.claw

import android.os.SystemClock
import app.resound.official.Wallet
import app.resound.link.connectionAvailable
import app.resound.ResoundApp
import app.resound.data.CaptureDatabase
import app.resound.digest.SecretStore
import app.resound.official.OfficialError
import app.resound.official.OfficialException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject

internal enum class Phase { Idle, Checking, Scan, Code, Online, Working, Retry, Paused, Blocked, Error }

internal class ClawState(
    val phase: Phase = Phase.Idle,
    val bound: Boolean = false,
    val hint: String = "",
    val qr: String = "",
    val code: String = "",
    val until: Long = 0,
)

internal class Binding(val login: WeixinLogin, val account: String, var since: Long) {
    var cursor = ""
    private val processed = linkedSetOf<String>()

    fun accept(id: String): Boolean {
        if (!processed.add(id)) return false
        if (processed.size > 128) processed.remove(processed.first())
        return true
    }

    fun encode(): String = JSONObject().put("host", login.host).put("token", login.token)
        .put("owner", login.owner).put("account", account).put("since", since)
        .put("cursor", cursor).put("ids", JSONArray(processed.toList())).toString()

    companion object {
        fun decode(raw: String): Binding = JSONObject(raw).run {
            val login = WeixinLogin(getString("host"), getString("token"), getString("owner"))
            val b = Binding(login, getString("account"), getLong("since"))
            b.cursor = getString("cursor")
            val ids = getJSONArray("ids")
            repeat(ids.length()) { b.accept(ids.getString(it)) }
            b
        }
    }
}

private class NoAccess(val hint: String) : Exception()

/** 所有控制操作串行执行，停止旧任务后才允许清除或替换绑定。 */
internal class ClawService(
    private val scope: CoroutineScope,
    private val vault: SecretStore,
    private val access: suspend () -> String,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    transport: () -> ClawTransport = { WeixinClient() },
) {
    constructor(app: ResoundApp, access: suspend () -> String) :
        this(app.scope, SecretStore(app, "claw-secure", "resound-claw-v1"), access)
    private val mutable = MutableStateFlow(ClawState())
    val state = mutable.asStateFlow()
    private val client by lazy(transport)
    private enum class Control { Restore, Pair, Cancel, Pause, Resume, Remove }
    private val commands = Channel<Control>(Channel.UNLIMITED)
    private lateinit var requests: () -> ClawRequests
    @Volatile private var leaseEnd = 0L
    private var account = ""

    fun attach(db: CaptureDatabase, classify: suspend (String, String) -> String, ask: suspend (String) -> String) {
        start(app.resound.AppGraph.official?.wallet) {
            ClawRequests(classify, { verify(); ask(it) }, { from, to -> memoryFile(from, to, db::clawDay) })
        }
    }

    internal fun start(wallet: StateFlow<Wallet?>?, create: () -> ClawRequests) {
        requests = create
        commands.trySend(Control.Restore)
        scope.launch {
            var active: Job? = null
            for (action in commands) {
                try {
                    if (action == Control.Cancel && mutable.value.bound) continue
                    if (action == Control.Pair && (vault.has("binding") || active?.isActive == true)) continue
                    active?.cancelAndJoin()
                    when (action) {
                        Control.Remove -> clear()
                        Control.Cancel -> mutable.value = ClawState(bound = vault.has("binding"))
                        Control.Pause -> {
                            vault.write("paused", "yes")
                            mutable.value = ClawState(Phase.Paused, true)
                        }
                        else -> {
                            if (action == Control.Restore && !vault.has("binding")) continue
                            if (action == Control.Restore && vault.has("paused")) {
                                mutable.value = ClawState(Phase.Paused, true)
                                continue
                            }
                            if (action == Control.Resume) vault.remove("paused")
                            active = launch { runSession(action == Control.Pair, action == Control.Resume) }
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { fail("本机保存失败，请重试。") }
            }
        }
        scope.launch {
            wallet?.filterNotNull()?.map { w ->
                "clawBot" in w.features && connectionAvailable(
                    w.membership?.expiresAt ?: 0, w.trialMillicredits, w.trialExpiresAt, System.currentTimeMillis())
            }?.distinctUntilChanged()?.collect { available ->
                if (available && state.value.bound && state.value.phase == Phase.Blocked) resume()
                else if (!available) leaseEnd = 0
            }
        }
    }

    fun pair() { commands.trySend(Control.Pair) }
    fun cancel() { commands.trySend(Control.Cancel) }
    fun pause() { commands.trySend(Control.Pause) }
    fun resume() { commands.trySend(Control.Resume) }
    fun remove() { commands.trySend(Control.Remove) }

    private fun clear() {
        vault.remove("binding")
        vault.remove("paused")
        mutable.value = ClawState()
    }

    private fun fail(reason: String) {
        mutable.value = ClawState(Phase.Error, vault.has("binding"), reason)
    }

    private suspend fun verify(force: Boolean = true) {
        currentCoroutineContext().ensureActive()
        val now = elapsed()
        if (!force && leaseEnd > now) return
        val result = try { JSONObject(access()) } catch (e: OfficialException) {
            if (e.error == OfficialError.NotFound || e.error == OfficialError.DeviceRemoved)
                throw NoAccess("当前账号或设备暂不能使用，请检查官方服务。")
            throw e
        }
        val id = result.getString("account")
        require(id.isNotBlank())
        if (account.isNotEmpty() && id != account) throw NoAccess("账号已变更，请断开后重新配对。")
        account = id
        leaseEnd = now + result.getLong("validForMs").coerceIn(0L, 120000L)
        if (!result.getBoolean("allowed") || leaseEnd <= elapsed())
            throw NoAccess("需要有效会员或仍有余额且未到期的体验点。恢复资格后可以重新连接。")
        currentCoroutineContext().ensureActive()
    }

    private suspend fun pairDevice(): Binding {
        verify()
        val expires = System.currentTimeMillis() + 180000
        val login = withTimeout(180000) {
            client.login { mutable.value = ClawState(Phase.Scan, qr = it, until = expires) }
        }
        verify()
        val start = System.currentTimeMillis()
        val code = randomCode()
        mutable.value = ClawState(Phase.Code, code = code, until = start + 300000)
        val b = Binding(login, account, start - 5000)
        var attempts = 0
        withTimeout(300000) {
            while (isActive) {
                verify(false)
                val batch = client.poll(login, b.cursor, b.since)
                b.cursor = batch.cursor
                for (m in batch.messages) {
                    if (!b.accept(m.id)) continue
                    if (m.text == code) {
                        verify()
                        return@withTimeout m.context
                    }
                    if (++attempts >= 5) throw LoginExpired()
                }
                delay(500)
            }
            throw CancellationException()
        }.let { context ->
            currentCoroutineContext().ensureActive()
            vault.write("binding", b.encode())
            mutable.value = ClawState(Phase.Online, true)
            client.send(login, context, Reply.Text("配对成功。\n$help")) { verify() }
        }
        return b
    }

    private suspend fun runSession(pair: Boolean, resume: Boolean) {
        try {
            mutable.value = ClawState(Phase.Checking, !pair)
            account = ""
            leaseEnd = 0
            val binding = if (pair) pairDevice() else Binding.decode(vault.read("binding"))
            account = binding.account
            if (resume) {
                binding.since = System.currentTimeMillis()
                vault.write("binding", binding.encode())
            }
            val router = requests()
            var backoff = 2000L
            while (currentCoroutineContext().isActive) {
                try {
                    verify(false)
                    mutable.value = ClawState(Phase.Online, true)
                    val batch = client.poll(binding.login, binding.cursor, binding.since)
                    var first = true
                    for (message in batch.messages) {
                        verify()
                        if (!binding.accept(message.id)) continue
                        // 同批消息在确认提示发出前就已到达，不能确认本批发起的操作。
                        if (!first) router.cancelPending()
                        first = false
                        // 调用模型之前记下已处理 ID，避免重放产生重复消费。失败时不自动重发文件。
                        vault.write("binding", binding.encode())
                        mutable.value = ClawState(Phase.Working, true)
                        val reply = try {
                            withTimeout(180000) { router.handle(message.text, message.time) }
                        } catch (_: TimeoutCancellationException) { Reply.Text("查询超时，请缩小日期范围再试。") }
                        catch (e: NoAccess) { throw e }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { Reply.Text("这次未能完成，请打开涛声检查网络和问问设置。") }
                        if (reply == Reply.Disconnect) {
                            clear()
                            return
                        }
                        try {
                            client.send(binding.login, message.context, reply) { verify() }
                        } catch (e: Exception) {
                            router.cancelPending()
                            throw e
                        }
                    }
                    if (batch.cursor != binding.cursor) {
                        binding.cursor = batch.cursor
                        vault.write("binding", binding.encode())
                    }
                    backoff = 2000
                    delay(500)
                } catch (e: Exception) {
                    if (e is CancellationException || e is NoAccess || e is LoginExpired) throw e
                    mutable.value = ClawState(Phase.Retry, true, "暂时无法收发，正在重连。未送达的请求请重新发送。")
                    delay(backoff)
                    backoff = minOf(60000, backoff * 2)
                }
            }
        } catch (e: NoAccess) {
            mutable.value = ClawState(Phase.Blocked, vault.has("binding"), e.hint)
        }
        catch (_: TimeoutCancellationException) { fail("配对超时，请重新扫码。") }
        catch (e: CancellationException) { throw e }
        catch (_: LoginExpired) {
            runCatching { clear() }
            fail("微信授权已失效，请重新扫码。")
        }
        catch (_: UnsupportedOperationException) { fail("微信要求其他验证，请在微信中检查授权。") }
        catch (_: Exception) { fail("连接未完成，请检查网络后重试。") }
    }
}
