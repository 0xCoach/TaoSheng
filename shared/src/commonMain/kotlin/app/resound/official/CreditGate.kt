package app.resound.official

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** 某个用途因点数不够被拒。[since] 第一次被拒，[at] 最近一次；[left] 被拒时还剩多少毫点 */
data class CreditStop(val purpose: String, val since: Long, val at: Long, val left: Long)

/** [toppedUpAt]：上一次因为点数增加而恢复整理的时刻，没有过为 0 */
data class CreditGateState(val stops: Map<String, CreditStop> = emptyMap(), val toppedUpAt: Long = 0) {
    /** 整理因点数停下，或者点数已经见底 */
    val digestStop: CreditStop? get() = stops[OfficialFeature.Digest.wire] ?: stops.values.filter { it.left < CreditGate.EMPTY }.minByOrNull { it.since }
    val askStopped: Boolean get() = OfficialFeature.Ask.wire in stops || stops.values.any { it.left < CreditGate.EMPTY }
}

interface CreditGateStore { fun load(): String?; fun save(value: String) }

/**
 * 点数用完后的闸门。用尽以服务端拒绝为准，不自己猜余额。
 * 被拒后，自动任务不再发请求；用户亲手点的照常发，由服务端再判断。
 * 点数增加、或者有一次请求成功，就自动恢复。停着时最多每小时查一次余额，在别处买的也能发现。
 */
class CreditGate(
    private val wallet: StateFlow<Wallet?>,
    private val refreshWallet: suspend () -> Unit,
    private val store: CreditGateStore,
    private val now: () -> Long,
) {
    private val mutable = MutableStateFlow(runCatching { store.load()?.let(::decode) }.getOrNull() ?: CreditGateState())
    val state: StateFlow<CreditGateState> = mutable.asStateFlow()
    private val checking = Mutex()
    private var checkedAt = 0L

    private fun change(block: (CreditGateState) -> CreditGateState) {
        val before = mutable.value
        val after = mutable.updateAndGet(block)
        if (after != before) runCatching { store.save(encode(after)) }
    }

    /** 余额比被拒时多了，说明补过点数 */
    fun settle() {
        val total = wallet.value?.totalMillicredits ?: return
        change { s ->
            val left = s.stops.filterValues { total - it.left < GROWN }
            when {
                left.size == s.stops.size -> s
                s.digestStop != null && s.copy(stops = left).digestStop == null -> CreditGateState(left, now())
                else -> s.copy(stops = left)
            }
        }
    }

    private fun blocked(purpose: String): Boolean {
        val s = mutable.value
        if (s.stops.values.any { it.left < EMPTY }) return true
        // 还剩一些却不够这一次：隔几小时让它再试，免得内容变短后仍一直停着
        return s.stops[purpose]?.let { it.left < SCARCE || now() - it.at in 0 until RETRY_MS } == true
    }

    /** 停着时查一次余额。[force] 用于用户就在跟前（回到首页、点了整理） */
    suspend fun recheck(force: Boolean = false) {
        settle()
        if (mutable.value.stops.isEmpty()) return
        checking.withLock {
            val gap = now() - checkedAt
            if (checkedAt != 0L && gap in 0 until (if (force) FORCED_GAP_MS else CHECK_GAP_MS)) return@withLock
            checkedAt = now()
            try { refreshWallet() } catch (e: CancellationException) { throw e } catch (_: Exception) { /* 查不到就保持原样，下次再查 */ }
        }
        settle()
    }

    /** 自动请求发出前调用；停着就直接按点数不够处理，不联网 */
    internal suspend fun admit(purpose: String, auto: Boolean) {
        settle()
        if (!auto || !blocked(purpose)) return
        recheck()
        if (blocked(purpose)) throw OfficialException(OfficialError.InsufficientCredits)
    }

    /** 被服务端拒绝时调用：手里的余额可能是旧的，先查准再记，之后充得少也认得出 */
    internal suspend fun refused(purpose: String) {
        try { refreshWallet() } catch (e: CancellationException) { throw e } catch (_: Exception) { /* 查不到就按手里的记 */ }
        rejected(purpose)
    }

    fun rejected(purpose: String) {
        val left = wallet.value?.totalMillicredits ?: 0
        val at = now()
        change { s -> s.copy(stops = s.stops + (purpose to CreditStop(purpose, s.stops[purpose]?.since ?: at, at, left))) }
    }

    /** 有一次成功，说明并没有见底：因见底停下的一并放开，不等余额查到 */
    internal fun passed(purpose: String) {
        if (mutable.value.stops.isEmpty()) return
        settle()
        change { s -> s.stops.filterValues { it.purpose != purpose && it.left >= EMPTY }.let { if (it.size == s.stops.size) s else s.copy(stops = it) } }
    }

    companion object {
        /** 不到 1 点：什么都做不了 */
        const val EMPTY = 1_000L
        const val SCARCE = 20_000L
        /** 结算退回的零头不算补过点数 */
        const val GROWN = 10_000L
        const val RETRY_MS = 6 * 3600_000L
        const val CHECK_GAP_MS = 3600_000L
        const val FORCED_GAP_MS = 10_000L

        fun encode(s: CreditGateState): String = buildJsonObject {
            put("toppedUpAt", s.toppedUpAt)
            put("stops", buildJsonArray { s.stops.values.forEach { add(buildJsonObject {
                put("purpose", it.purpose); put("since", it.since); put("at", it.at); put("left", it.left)
            }) } })
        }.toString()

        fun decode(text: String): CreditGateState = Json.parseToJsonElement(text).jsonObject.let { o ->
            fun JsonObject.long(key: String) = getValue(key).jsonPrimitive.long
            CreditGateState(o.getValue("stops").jsonArray.map { it.jsonObject }.map {
                CreditStop(it.getValue("purpose").jsonPrimitive.content, it.long("since"), it.long("at"), it.long("left"))
            }.associateBy { it.purpose }, o.long("toppedUpAt"))
        }
    }
}
