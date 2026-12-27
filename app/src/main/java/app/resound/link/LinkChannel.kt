package app.resound.link

import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/** SSE 只分发事件，打包与上传不会阻塞心跳、撤销或到期处理。 */
internal class LinkChannel(
    private val owner: AndroidAgentLink, parent: CoroutineScope, private val relay: LinkRelay,
    private val packs: LinkPacks, private val ticket: suspend (Boolean) -> LinkTicket,
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))
    private val active = ConcurrentHashMap<String, Job>()
    private val indexes = ConcurrentHashMap<String, LinkIndex>()
    private val preparing = ConcurrentHashMap<String, Deferred<LinkIndex>>()
    private var stream: Job? = null
    private var warmup: Job? = null
    private var renewal: Job? = null

    fun start(warm: String?, initial: LinkTicket) {
        // 空闲的长连接也需续期。只同步新票，避免重新开放窗口打断传输。
        scope.launch {
            var synced = initial
            while (isActive) {
                delay(30000)
                try {
                    val next = ticket(false)
                    if (next.token != synced.token) {
                        relay.links(next)
                        synced = next
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* 网络失败时在授权截止前重试，截止由 tick 关闭 */ }
            }
        }
        scope.launch {
            while (isActive) {
                owner.tick(this@LinkChannel)
                delay(1000)
            }
        }
        warm(warm)
        listen(true)
    }

    /** 趁还没连上先打包，连上就能传。范围改了要按新的范围重来 */
    fun warm(link: String?) {
        warmup?.cancel()
        warmup = if (link == null) null else scope.launch {
            val keys = owner.key(this@LinkChannel, link) ?: return@launch
            runCatching { packs.prepare(link, keys, owner.state.value.selection, true) }
        }
    }

    fun stop() { scope.cancel() }
    fun restart() { stream?.cancel(); listen(false) }
    fun invalidate() {
        warmup?.cancel()
        active.values.forEach { it.cancel() }
        preparing.values.forEach { it.cancel() }
        preparing.clear()
        indexes.clear()
    }

    private fun listen(initial: Boolean) {
        stream = scope.launch {
            var first = initial
            var backoff = 1000L
            while (isActive) {
                try {
                    val t = ticket(!first)
                    if (!first) owner.announce(this@LinkChannel, t)
                    relay.stream(t, {
                        backoff = 1000L
                        owner.tick(this@LinkChannel, false)
                        // 先订阅再查列表，补齐注册后到 SSE 建立之间的配对。
                        val pending = owner.state.value.pending?.id
                        if (pending != null) launch {
                            runCatching {
                                relay.links(t).find { it.optString("id") == pending && it.optLong("pairedAt") > 0 }
                                    ?.let { owner.paired(pending, it.optString("name"), it.getLong("pairedAt")) }
                            }
                        }
                    }) { type, data -> if (isActive) event(type, data) }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (e is RelayFailure && e.status == 401) runCatching { ticket(true) }
                    active.values.forEach { it.cancel() }
                }
                first = false
                owner.tick(this@LinkChannel, true)
                delay(backoff + Random.nextLong(backoff / 2))
                backoff = minOf(60000L, backoff * 2)
            }
        }
    }

    private fun event(type: String, data: JSONObject) {
        val link = data.optString("link")
        if (type == "paired") {
            owner.paired(link, data.optString("name"))
            return
        }
        val job = data.optString("job")
        if (!job.matches(Regex("[A-Za-z0-9_-]{1,128}"))) return
        when (type) {
            "cancel" -> active.remove(job)?.cancel()
            "job" -> {
                val task = scope.launch(start = CoroutineStart.LAZY) {
                    try { serve(job, link, data) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { runCatching { fail(job, "preparing", failureReason(e)) } }
                }
                if (active.putIfAbsent(job, task) == null) {
                    task.invokeOnCompletion { active.remove(job, task) }
                    task.start()
                } else task.cancel()
            }
        }
    }

    // 转发端覆盖开放窗口时会撤销旧任务。连续下载只在空闲时合并续期。
    @Synchronized private fun renewWhenIdle() {
        renewal?.cancel()
        renewal = scope.launch {
            delay(1500)
            while (active.isNotEmpty()) delay(500)
            try { owner.announce(this@LinkChannel, ticket(false)) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (owner.gate(this@LinkChannel) != null) owner.reconnect() }
        }
    }

    private suspend fun fail(job: String, code: String, reason: String? = null) =
        relay.post(ticket(false), "/jobs/$job/fail", JSONObject().put("code", code).putOpt("reason", reason))

    private suspend fun serve(job: String, link: String, data: JSONObject) {
        val shares = owner.state.value.selection
        val keys = owner.key(this, link)
        owner.touch()
        fun valid() = owner.key(this, link) === keys && owner.state.value.permits(link, System.currentTimeMillis(), shares)
        if (keys == null || !valid()) return fail(job, "gone")
        val updates = data.optString("kind") == "updates"
        if (!updates && data.optString("kind") != "pack") return fail(job, "gone")
        val index = indexes[link]?.takeUnless { updates } ?: run {
            // 大批历史首次准备可能超过单次等待窗口，后续重试接着等同一批。
            val pending = preparing.computeIfAbsent(link) {
                scope.async { packs.prepare(link, keys, shares, false) }
            }
            try {
                withTimeoutOrNull(14000) { pending.await() } ?: return fail(job, "preparing", "slow")
            } finally {
                if (pending.isCompleted) preparing.remove(link, pending)
            }
        }
        if (!valid() || index.shares != shares) return fail(job, "gone")
        indexes[link] = index
        val pack = if (updates) null else index.packs.find { it.id == data.optString("pack") } ?: return fail(job, "gone")
        val file = if (pack == null) packs.updates(link, keys, index)
            else packs.materialize(link, keys, index, pack) ?: return fail(job, "gone")
        val offset = data.optLong("offset")
        if (!valid() || offset !in 0 until file.length() || updates && offset != 0L) return fail(job, "gone")
        val t = ticket(false)
        var reported = -1f
        relay.upload(t, job, file, offset) { sent, size ->
            if (!valid()) throw LinkChanged()
            val fraction = sent.toFloat() / size
            if (pack != null && fraction - reported >= 0.01f) {
                owner.progress(this, link, index, pack.id, fraction)
                reported = fraction
            }
        }
        if (owner.progress(this, link, index, pack?.id, success = true)) {
            renewWhenIdle()
        }
    }
}
