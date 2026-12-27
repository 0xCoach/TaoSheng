package app.resound.link

import android.os.SystemClock
import app.resound.AppGraph
import app.resound.ResoundApp
import app.resound.capture.CaptureService
import app.resound.official.OfficialError
import app.resound.official.OfficialException
import app.resound.official.Wallet
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

internal const val MINUTE = 60000L
internal fun connectionAvailable(memberEnd: Long, balance: Long, trialEnd: Long, now: Long) =
    memberEnd > now || (balance > 0 && trialEnd > now)

private fun Wallet.canConnect() = connectionAvailable(membership?.expiresAt ?: 0, trialMillicredits,
    trialExpiresAt, System.currentTimeMillis())

internal fun opening(now: Long, id: String?) = LinkOpening(now + 30 * MINUTE, now + 120 * MINUTE, id)
internal fun LinkOpening.renewAfterUse(now: Long) = copy(until = minOf(latest, maxOf(until, now + 30 * MINUTE)))
internal val AgentLinkState.selection get() = ShareSelection(shares, range)
internal fun AgentLinkState.permits(id: String, now: Long, selection: ShareSelection): Boolean {
    val gate = opening ?: return false
    return now < gate.until && (gate.linkId == null || gate.linkId == id) && links.any { it.id == id } &&
        this.selection == selection
}

internal class AndroidAgentLink(
    private val app: ResoundApp, private val fetch: suspend () -> String, path: File, cache: File, cleanup: Job,
) : AgentLinkService {
    private val scope = app.scope
    private val official = checkNotNull(AppGraph.official)
    private val vault = LinkVault(path)
    private val background = LinkBackground(app, ::reconnect)
    private val relay = LinkRelay()
    private val packs by lazy { LinkPacks(app.database, cache, File(app.noBackupFilesDir, "link-index")) }
    private val mutable = MutableStateFlow(AgentLinkState())
    override val state = mutable.asStateFlow()
    private val current get() = state.value
    private val actions = Mutex()
    private val disk = Mutex()
    private val control = Mutex()
    private val issuance = Mutex()
    private val keys = mutableMapOf<String, LinkKeys>()
    private val removed = mutableSetOf<String>()
    private val dismissed = mutableMapOf<String, Long>()
    private val completed = mutableMapOf<String, Set<String>>()
    @Volatile private var session: LinkChannel? = null
    @Volatile private var cachedTicket: LinkTicket? = null
    private var lastForeground: Long? = null
    private var revision = 0L
    private var requestTimer: Job? = null
    internal val inFront = MutableStateFlow(false)
    @Volatile private var activity = 0L
    private val ready = scope.async {
        cleanup.join()
        val local = try { vault.read() } catch (_: Exception) { LocalLinks() }
        synchronized(this@AndroidAgentLink) {
            keys.putAll(local.keys)
            removed.addAll(local.removed)
            dismissed.putAll(local.dismissed)
            completed.putAll(local.completed)
            mutable.value = current.copy(loaded = true, links = local.links, shares = availability(local.off), range = local.range)
        }
        if (local.removed.isNotEmpty()) LinkRemovalWork.schedule(app)
        local.opening?.let(::restore)
    }
    init {
        app.registerActivityLifecycleCallbacks(LinkForegroundChecks(this))
        scope.launch {
            ready.await()
            official.wallet.filterNotNull().map { it.canConnect() }.distinctUntilChanged().collect { available ->
                // 余额变化只触发复核，预占中的点数是否可用以服务端为准。
                if (session != null || cachedTicket != null || current.links.isNotEmpty()) refresh()
                else mutable.update {
                    when {
                        !available && it.access == LinkAccess.Unknown -> it.copy(access = LinkAccess.NonMember)
                        available && it.access != LinkAccess.Member -> it.copy(access = LinkAccess.Unknown)
                        else -> it
                    }
                }
            }
        }
    }

    /** 有效期内应用被系统结束又起来：不用再问，接着开放 */
    private fun restore(gate: LinkOpening) = scope.launch {
        // 录音服务或界面起来以后才允许在后台保持开放
        withTimeoutOrNull(30000) { while (!CaptureService.alive && !inFront.value) delay(500) }
        runCatching {
            action {
                val generation = synchronized(this@AndroidAgentLink) { if (session != null) return@action else revision }
                if (official.wallet.value == null) official.refreshWallet()
                begin(ticket(force = true), gate, null, generation)
            }
        }
    }

    /** 通道关着时看看有没有智能体在等，只在打开涛声时查一次 */
    private suspend fun checkRequests() {
        val idle = synchronized(this) {
            current.loaded && current.links.isNotEmpty() && current.opening == null && current.pending == null &&
                current.access in setOf(LinkAccess.Member, LinkAccess.Unknown)
        }
        if (!idle) return
        runCatching {
            action {
                if (official.wallet.value == null) official.refreshWallet()
                val t = ticket()
                val pendingAtStart = current.pending?.id
                merge(relay.links(t), pendingAtStart)
            }
        }
    }

    internal fun touch() { activity = SystemClock.elapsedRealtime() }

    private fun availability(off: Set<LinkShare>) = LinkShare.entries.associateWith { share ->
        LinkShareState(share !in off, when (share) {
            LinkShare.Sleep -> AppGraph.isNightReady && AppGraph.night.settings.value.enabled
            LinkShare.Places -> AppGraph.locationIfReady?.settings?.enabled?.value == true
            LinkShare.ScreenTime -> AppGraph.screenTimeSettingsIfReady?.enabled?.value == true
            LinkShare.Transcript -> true
        })
    }

    private fun off() = current.shares.filterValues { !it.on }.keys

    private suspend fun save() = disk.withLock {
        val local = synchronized(this) {
            LocalLinks(keys.toMap(), current.links, removed.toSet(), off(), dismissed.toMap(), completed.toMap(),
                current.opening?.takeIf { gate -> current.links.any { gate.linkId == null || gate.linkId == it.id } }, current.range)
        }
        try { vault.write(local) } catch (_: IOException) { throw LinkException(LinkError.StorageFull) }
    }

    private fun persist() { scope.launch { runCatching { save() } } }

    private fun enabled() = "agentLink" in official.wallet.value?.features.orEmpty()

    private suspend fun ticket(force: Boolean = false): LinkTicket = issuance.withLock {
        if (!enabled()) {
            cachedTicket = null
            throw LinkException(LinkError.Unavailable)
        }
        val now = System.currentTimeMillis()
        if (!force) cachedTicket?.takeIf { it.expires > now + MINUTE }?.let { return@withLock it }
        val next = LinkTicket(JSONObject(fetch()))
        mutable.update { it.copy(access = next.access, maxLinks = next.max) }
        cachedTicket = next.takeIf { it.access == LinkAccess.Member }
        if (next.access != LinkAccess.Member) throw LinkException(LinkError.NotMember)
        next
    }

    private suspend fun <T> action(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        ready.await()
        actions.withLock {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: LinkException) { throw e }
            catch (e: OfficialException) {
                throw LinkException(if (e.error == OfficialError.Network) unreachable() else LinkError.Unavailable)
            }
            catch (e: RelayFailure) {
                throw LinkException(if (e.status == 409 || e.status == 429) LinkError.TooMany else LinkError.Unavailable)
            }
            catch (_: IOException) { throw LinkException(unreachable()) }
            catch (_: Exception) { throw LinkException(LinkError.Unavailable) }
        }
    }

    /** 手机真的没网才说没网，其他时候是到官方服务的线路不通 */
    private fun unreachable() = if (background.online()) LinkError.Unreachable else LinkError.Offline

    fun foreground() {
        scope.launch {
            ready.await()
            val recent = synchronized(this@AndroidAgentLink) {
                if (keys.isEmpty()) return@launch
                val now = SystemClock.elapsedRealtime()
                (lastForeground?.let { now - it < MINUTE } == true).also { if (!it) lastForeground = now }
            }
            // 一分钟内反复切回来：会员状态不用重查，但可能正是智能体让他打开的，请求要查
            if (recent) return@launch checkRequests()
            runCatching {
                if (official.wallet.value == null) official.refreshWallet()
                refresh()
            }
        }
    }

    override suspend fun refresh() {
        try {
            action {
                updateAvailability()
                val t = ticket(force = true)
                val pendingAtStart = current.pending?.id
                merge(relay.links(t), pendingAtStart)
                save()
            }
        } catch (e: LinkException) {
            if (e.error != LinkError.NotMember) mutable.update {
                it.copy(access = if (official.wallet.value?.canConnect() == false) LinkAccess.NonMember else LinkAccess.Unknown)
            }
            if (e.error == LinkError.NotMember || !enabled()) shut()
        }
    }

    @Synchronized private fun merge(rows: List<JSONObject>, pendingAtStart: String?) {
        val now = System.currentTimeMillis()
        // 进程退出后没有可继续展示的配对码。已成功配对的从列表补回，未配对的立即作废。
        val pairedIds = rows.filter { it.optLong("pairedAt") > 0 }.map { it.optString("id") }.toSet()
        val stale = keys.keys.filter { it != pendingAtStart && it !in pairedIds }
        for (id in stale) {
            keys.remove(id)
            completed.remove(id)
            dismissed.remove(id)
            if (rows.any { it.optString("id") == id }) removed.add(id)
            scope.launch { packs.clear(id) }
        }
        if (stale.isNotEmpty()) {
            mutable.value = current.copy(links = current.links.filterNot { it.id in stale })
            if (current.opening?.linkId in stale || current.links.isEmpty() && current.pending == null) shut()
            if (removed.isNotEmpty()) queueRemoval()
        }
        // 没连成又没来得及清理的提示词（如等待时应用被系统结束）
        val known = rows.mapTo(mutableSetOf()) { it.optString("id") }
        keys.keys.removeAll { id -> id !in known && id != current.pending?.id && current.links.none { it.id == id } }
        val list = rows.filter { it.optLong("pairedAt") > 0 && it.optString("id") in keys }
        for (row in list) paired(row.getString("id"), row.optString("name"), row.getLong("pairedAt"))
        val links = current.links.map { link ->
            val read = list.find { it.optString("id") == link.id }?.optLong("lastReadAt") ?: 0L
            link.copy(lastReadAt = maxOf(read, link.lastReadAt ?: 0L).takeIf { it > 0 })
        }
        val want = list.mapNotNull { row ->
            val id = row.getString("id")
            val at = row.optLong("wantAt")
            if (now - at !in 0 until 10 * MINUTE || now < (dismissed[id] ?: 0L) ||
                current.opening?.let { it.linkId == null || it.linkId == id } == true) null
            else LinkRequest(id, links.first { it.id == id }.name, at)
        }.maxByOrNull { it.at }
        mutable.value = current.copy(links = links, request = want)
        requestTimer?.cancel()
        if (want != null) requestTimer = scope.launch {
            delay(want.at + 10 * MINUTE - now)
            mutable.update { if (it.request == want) it.copy(request = null) else it }
        }
    }

    @Synchronized internal fun paired(id: String, name: String, at: Long = System.currentTimeMillis()) {
        if (id !in keys || current.links.any { it.id == id }) return
        val link = AgentLink(id, name.filterNot(Char::isISOControl).trim().take(24).ifEmpty { "智能体" }, at, null, null)
        mutable.value = current.copy(links = current.links + link, pending = current.pending?.takeUnless { it.id == id })
        persist()
    }

    override suspend fun prepare(): PendingLink = action {
        val generation = synchronized(this) { revision }
        val t = ticket(force = true)
        if (current.links.size >= t.max) throw LinkException(LinkError.TooMany)
        packs.checkSpace()
        val id = newLinkId()
        val code = randomBytes(16).toHexString()
        val hash = MessageDigest.getInstance("SHA-256").digest(code.toByteArray()).toHexString()
        val pair = LinkKeys(randomBytes(32), randomBytes(32))
        val now = System.currentTimeMillis()
        val limit = current.opening?.latest?.takeIf { it > now }
        val gate = opening(now, id).let { if (limit == null) it else it.copy(until = minOf(it.until, limit), latest = limit) }
        val pending = PendingLink(id, AgentLinkPrompt.build("${t.public}/$id", code,
            pair.encryption.toHexString(), pair.authentication.toHexString()), gate.until)
        try {
            try { relay.register(t, id, hash) }
        // 同一会员的其他手机也占名额，本机数不出来
        catch (e: RelayFailure) { throw if (e.status == 429) LinkException(LinkError.TooMany) else e }
            synchronized(this) {
                if (revision != generation) throw LinkException(LinkError.Unavailable)
                stopLocal()
                keys[id] = pair
                mutable.value = current.copy(pending = pending)
            }
            save()
            begin(t, gate, id, generation)
            pending
        } catch (e: Exception) {
            withContext(NonCancellable) {
                val local = synchronized(this@AndroidAgentLink) { id in keys }
                if (local) disconnect(id)
                else if (e !is RelayFailure) {
                    synchronized(this@AndroidAgentLink) { removed.add(id) }
                    queueRemoval()
                }
            }
            throw e
        }
    }

    override suspend fun open(linkId: String?) = action {
        val generation = synchronized(this) { revision }
        val t = ticket(force = true)
        val gate = synchronized(this) {
            if (generation != revision || current.links.none { linkId == null || linkId == it.id })
                throw LinkException(LinkError.Unavailable)
            packs.checkSpace()
            val now = System.currentTimeMillis()
            val previous = current.opening?.takeIf { it.until > now }
            stopLocal()
            previous?.copy(linkId = linkId, reconnecting = false) ?: opening(now, linkId)
        }
        begin(t, gate, null, generation)
    }

    private suspend fun begin(t: LinkTicket, gate: LinkOpening, warm: String?, generation: Long) {
        val channel = synchronized(this) {
            if (revision != generation || warm != null && current.pending?.id != warm) throw LinkException(LinkError.Unavailable)
            mutable.value = current.copy(opening = gate, request = current.request?.takeUnless { gate.linkId == null || it.linkId == gate.linkId },
                shares = availability(off()))
            LinkChannel(this, scope, relay, packs, ::ticket).also { session = it }
        }
        try {
            synchronized(this) {
                if (session !== channel) throw LinkException(LinkError.Unavailable)
                background.show(gate)
            }
            announce(channel, t)
            synchronized(this) {
                if (session !== channel) throw LinkException(LinkError.Unavailable)
                touch()
                channel.start(warm, t)
            }
            persist()
        } catch (e: Exception) {
            synchronized(this) { if (session === channel) shut() }
            throw e
        }
    }

    internal suspend fun announce(channel: LinkChannel, t: LinkTicket) = control.withLock {
        val gate = gate(channel) ?: throw LinkException(LinkError.Unavailable)
        relay.post(t, "/open", JSONObject().put("until", gate.until)
            .put("links", gate.linkId?.let { JSONArray(listOf(it)) } ?: "all"))
    }

    @Synchronized internal fun gate(channel: LinkChannel) = current.opening?.takeIf { session === channel }
    @Synchronized internal fun key(channel: LinkChannel, id: String): LinkKeys? =
        keys[id]?.takeIf { session === channel && enabled() }

    @Synchronized internal fun tick(channel: LinkChannel, reconnecting: Boolean? = null) {
        val gate = gate(channel) ?: return
        val now = System.currentTimeMillis()
        if (gate.until <= now || (cachedTicket?.expires ?: 0) <= now || !enabled() || current.access in setOf(LinkAccess.NonMember, LinkAccess.Expired)) { shut(); return }
        updateAvailability()
        val next = gate.copy(reconnecting = reconnecting ?: gate.reconnecting)
        // 对方不再来取：如实说停了，不要一直显示“正在同步”
        val quiet = SystemClock.elapsedRealtime() - activity > 40000
        mutable.value = current.copy(opening = next, links = if (!quiet) current.links else current.links.map { link ->
            if (link.sync == null || link.sync.paused) link else link.copy(sync = link.sync.copy(paused = true))
        })
        runCatching { background.show(next) }.onFailure { shut() }
    }

    @Synchronized private fun updateAvailability() {
        val shares = availability(off())
        if (shares != current.shares) invalidate(shares)
    }

    @Synchronized internal fun progress(channel: LinkChannel, id: String, index: LinkIndex, pack: String? = null,
                                       fraction: Float = 0f, success: Boolean = false): Boolean {
        val gate = gate(channel) ?: return false
        val now = System.currentTimeMillis()
        if (!current.permits(id, now, index.shares)) return false
        touch()
        val done = completed[id].orEmpty().intersect(index.packs.map { it.id }.toSet()).let {
            if (success && pack != null) it + pack else it
        }
        val complete = done.size == index.specs.size
        val links = current.links.map {
            if (it.id != id) it else it.copy(
                sync = if (complete) null else index.sync(done, pack.takeUnless { success }, fraction),
                lastReadAt = if (success) now else it.lastReadAt,
                syncedUntil = if (complete && success) index.covered else it.syncedUntil)
        }
        val next = if (success) gate.renewAfterUse(now) else gate
        mutable.value = current.copy(links = links, opening = next)
        if (success) { completed[id] = done; persist() }
        return next.until != gate.until
    }

    @Synchronized internal fun handoff() {
        current.opening?.let { runCatching { background.show(it, true) }.onFailure { shut() } }
    }

    @Synchronized internal fun reconnect() { session?.let { relay.renew(); it.restart() } }

    @Synchronized override fun cancelPending() {
        revision++
        if (current.pending != null) shut()
    }

    private fun stopLocal() {
        val old = session
        session = null
        old?.stop()
        val pending = current.pending?.id
        if (pending != null) {
            keys.remove(pending)
            removed.add(pending)
            queueRemoval()
        }
        mutable.value = current.copy(opening = null, pending = null, links = current.links.map { it.held() })
        if (old != null) {
            persist()
            runCatching { background.hide() }
            scope.launch { packs.clear(pending) }
        }
    }

    @Synchronized override fun close() {
        // 智能体可能还在重试，刚结束就又弹一次很烦
        val until = System.currentTimeMillis() + 2 * MINUTE
        current.opening?.let { gate ->
            for (link in current.links) if (gate.linkId == null || gate.linkId == link.id) dismissed[link.id] = maxOf(until, dismissed[link.id] ?: 0L)
        }
        shut()
    }

    @Synchronized private fun shut() {
        revision++
        val active = session != null
        stopLocal()
        if (active) scope.launch {
            runCatching { control.withLock { if (session == null) relay.post(ticket(), "/close") } }
        }
    }

    @Synchronized override fun dismissRequest(linkId: String) {
        dismissed[linkId] = System.currentTimeMillis() + 30 * MINUTE
        mutable.value = current.copy(request = current.request?.takeUnless { it.linkId == linkId })
        persist()
    }

    private fun queueRemoval() {
        scope.launch { runCatching { save() }; LinkRemovalWork.schedule(app) }
    }

    override suspend fun disconnect(linkId: String) {
        ready.await()
        synchronized(this) {
            if (keys.remove(linkId) == null) return
            revision++
            removed.add(linkId)
            completed.remove(linkId)
            dismissed.remove(linkId)
            mutable.value = current.copy(links = current.links.filterNot { it.id == linkId },
                request = current.request?.takeUnless { it.linkId == linkId })
            if (current.opening?.linkId == linkId || current.links.isEmpty() && current.pending == null) shut()
            else session?.invalidate()
        }
        withContext(NonCancellable + Dispatchers.IO) {
            save()
            LinkRemovalWork.schedule(app)
            packs.clear(linkId)
        }
    }

    internal suspend fun flushRemoved(): Boolean {
        ready.await()
        return try {
            val ids = synchronized(this) { removed.toList() }
            if (ids.isEmpty()) return true
            if (official.wallet.value == null) official.refreshWallet()
            val t = ticket()
            for (id in ids) {
                relay.remove(t, id)
                synchronized(this) { removed.remove(id) }
                save()
            }
            true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }

    private fun invalidate(shares: Map<LinkShare, LinkShareState>) {
        mutable.value = current.copy(shares = shares, links = current.links.map { it.copy(sync = null) })
        session?.invalidate()
        scope.launch { packs.clear() }
    }

    @Synchronized override fun setRange(range: LinkRange) {
        if (!current.loaded) { scope.launch { ready.await(); setRange(range) }; return }
        if (current.range == range) return
        // 每周的内容没变，编号和已经打好的包都还能用，不清缓存
        val start = if (range.span == LinkSpan.All) null else range.start(java.time.LocalDate.now(), null)
        mutable.value = current.copy(range = range, links = current.links.map { it.held(start) })
        session?.run { invalidate(); warm(current.pending?.id) }
        persist()
    }

    override suspend fun measure(ranges: List<LinkRange>): List<LinkSize> = packs.measure(ranges)

    @Synchronized override fun setShare(share: LinkShare, on: Boolean) {
        if (!current.loaded) { scope.launch { ready.await(); setShare(share, on) }; return }
        val old = current.shares.getValue(share)
        if (old.on == on) return
        invalidate(current.shares + (share to old.copy(on = on)))
        persist()
    }
}
