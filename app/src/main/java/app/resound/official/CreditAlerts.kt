package app.resound.official

import android.content.SharedPreferences
import app.resound.digest.LineTiming
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

/** 体验期间记下了什么，全在本机统计。[monthly]：按这段时间的用法，30 天大约用多少点；天数太短时为 null */
data class TrialReport(val days: Int, val speechMinutes: Int, val events: Int, val todos: Int, val monthly: Int?) {
    val span: String get() = if (days < MIN_DAYS) "这几天" else "这 $days 天"
    companion object { const val MIN_DAYS = 3 }
}

data class LowCredits(val left: Int, val days: Int?)

/** 首页和官方服务页共用的“点数用完”状态 */
class CreditAlerts(
    private val service: OfficialService,
    val gate: CreditGate,
    val backlog: CreditBacklog,
    private val prefs: SharedPreferences,
    /** 某段日子里的说话毫秒数、事件数、待办数 */
    private val counts: suspend (LocalDate, LocalDate) -> Triple<Long, Int, Int>,
    private val waiting: suspend () -> List<LineTiming>,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutableReport = MutableStateFlow(readReport())
    val report = mutableReport.asStateFlow()
    private val mutableLow = MutableStateFlow<LowCredits?>(null)
    val low = mutableLow.asStateFlow()
    /** 已经关掉的那次用尽（[CreditStop.since]） */
    private val mutableClosed = MutableStateFlow(prefs.getLong("closedStop", 0))
    val closed = mutableClosed.asStateFlow()

    fun close(stop: CreditStop) { prefs.edit().putLong("closedStop", stop.since).apply(); mutableClosed.value = stop.since }

    /** 首页“体验点暂不支持官方转写”关掉后不再出 */
    private val mutableAsrClosed = MutableStateFlow(prefs.getBoolean("asrNoticeClosed", false))
    val asrNoticeClosed = mutableAsrClosed.asStateFlow()
    fun closeAsrNotice() { prefs.edit().putBoolean("asrNoticeClosed", true).apply(); mutableAsrClosed.value = true }

    /** 只领过体验、没充过值。有恢复码的一般充过值；体验期间自己生成的除外（见 [noteTrialCode]） */
    fun trialOnly(w: Wallet?) = w != null && w.trialExpiresAt > 0 && w.membership == null && w.paidMillicredits == 0L &&
        (!w.hasRecoveryCode || prefs.getBoolean("trialCode", false))

    /** 还有体验点、没充过值时就有了恢复码：记下来，用完后仍按体验用户说明 */
    private fun noteTrialCode(w: Wallet?) {
        if (w == null || !w.hasRecoveryCode) return
        val paid = w.paidMillicredits > 0 || w.membership != null
        if (paid && !prefs.getBoolean("everPaid", false)) prefs.edit().putBoolean("everPaid", true).remove("trialCode").apply()
        else if (!paid && w.trialMillicredits > 0 && !prefs.getBoolean("everPaid", false) && !prefs.getBoolean("trialCode", false))
            prefs.edit().putBoolean("trialCode", true).apply()
    }

    /**
     * 用户亲手点了整理：停着时先查一次余额（最多等几秒），认出到账；查不到也照常发，由服务端判断。
     * [date] 是在某一天里点的：那天不再跳过，也不再问。返回 false 表示先问了要不要补，不用马上开始。
     */
    suspend fun startByHand(official: Boolean, date: LocalDate? = null): Boolean {
        withTimeoutOrNull(HAND_WAIT_MS) { gate.recheck(force = true) }
        if (date != null) { backlog.allow(date); return true }
        return !backlog.mayReopen() || !backlog.reopen(waiting(), official)
    }

    /** 首页回到前台、余额变化时调用：看点数到账没有、该不该提醒快用完、体验报告算好没有。返回 true 表示刚到账，该接着整理了 */
    suspend fun refresh(official: Boolean): Boolean {
        gate.recheck(force = true)
        if (official && backlog.needsAssessment()) backlog.parked(waiting(), true)
        val stop = gate.state.value.digestStop
        val wallet = service.wallet.value ?: service.lastWallet
        noteTrialCode(wallet)
        if (stop != null) { mutableLow.value = null; if (trialOnly(wallet)) loadReport(stop) }
        else mutableLow.value = if (official) lowCredits(wallet) else null
        val toppedUp = gate.state.value.toppedUpAt
        if (stop != null || toppedUp <= prefs.getLong("resumedTopUp", 0)) return false
        prefs.edit().putLong("resumedTopUp", toppedUp).apply()
        return official
    }

    private suspend fun usage(): List<Pair<LocalDate, Long>>? = try {
        service.dailyUsage(USAGE_DAYS).map { LocalDate.parse(it.date) to it.byFeature.values.sum() }.filter { it.second > 0 }.sortedBy { it.first }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    private suspend fun loadReport(stop: CreditStop) {
        if (prefs.getLong("reportStop", 0) == stop.since) return
        // 按实际用过点数的日子算起止：更新到这一版之前就用完的，也能算对
        val used = usage() ?: return
        val first = used.firstOrNull()?.first ?: return
        val last = used.last().first
        val days = ChronoUnit.DAYS.between(first, last).toInt() + 1
        val (speech, events, todos) = counts(first, last)
        val monthly = if (days < TrialReport.MIN_DAYS) null else (used.sumOf { it.second } / 1000.0 / days * 30 / 10).roundToInt() * 10
        val made = TrialReport(days, (speech / 60_000).toInt(), events, todos, monthly)
        prefs.edit().putLong("reportStop", stop.since).putBoolean("trialSpent", spentAll(used.sumOf { it.second }))
            .putString("report", JSONObject().put("days", days).put("speech", made.speechMinutes).put("events", events).put("todos", todos)
                .put("monthly", monthly ?: 0).toString()).apply()
        mutableReport.value = made
    }

    private fun readReport() = runCatching { prefs.getString("report", null)?.let { JSONObject(it) }?.let {
        TrialReport(it.getInt("days"), it.getInt("speech"), it.getInt("events"), it.getInt("todos"), it.getInt("monthly").takeIf { n -> n > 0 })
    } }.getOrNull()

    private fun trialCredits() = (service.catalog.value ?: service.lastCatalog)?.trialCredits ?: 0
    private fun spentAll(milli: Long) = trialCredits().let { it > 0 && milli >= it * 900L }

    /** 体验点是到期清掉的，不是用完的：首页不提醒 */
    fun expiredUnused(w: Wallet?, stop: CreditStop) = trialOnly(w) && w!!.trialExpiresAt <= stop.since && !prefs.getBoolean("trialSpent", false)

    private suspend fun lowCredits(w: Wallet?): LowCredits? {
        val whole = trialCredits()
        if (w == null || whole <= 0 || !trialOnly(w) || w.trialExpiresAt <= now()) return null
        if (w.trialMillicredits !in CreditGate.EMPTY..whole * 200L) return null
        if (prefs.getLong("lowClosed", 0) == w.trialExpiresAt) return null
        val shownAt = if (prefs.getLong("lowTrial", 0) == w.trialExpiresAt) prefs.getLong("lowShownAt", 0) else now().also {
            prefs.edit().putLong("lowTrial", w.trialExpiresAt).putLong("lowShownAt", it).apply()
        }
        if (now() - shownAt !in 0 until LOW_SHOWN_MS) return null
        val left = (w.trialMillicredits / 1000).toInt()
        mutableLow.value?.takeIf { it.left == left }?.let { return it }
        val used = usage().orEmpty()
        val span = used.firstOrNull()?.let { ChronoUnit.DAYS.between(it.first, used.last().first) + 1 }
        val days = span?.takeIf { it >= 2 }?.let { (w.trialMillicredits / (used.sumOf { d -> d.second }.toDouble() / it)).toInt() }
        return LowCredits(left, days?.takeIf { it in 1..30 })
    }

    fun closeLow() {
        val w = service.wallet.value ?: service.lastWallet ?: return
        prefs.edit().putLong("lowClosed", w.trialExpiresAt).apply()
        mutableLow.value = null
    }

    private companion object {
        const val USAGE_DAYS = 31
        const val HAND_WAIT_MS = 4_000L
        /** 一直没点也不长挂着 */
        const val LOW_SHOWN_MS = 24 * 3600_000L
    }
}

/** 记录够多才值得拿出来说 */
internal fun TrialReport.worthShowing() = speechMinutes >= 30 && events >= 5

/** 够用的最低一档；都不够时给最高一档。返回档位和大约能用几天（够 30 天时为 null） */
internal fun suitablePlan(monthly: Int, plans: List<Product>): Pair<Product, Int?>? {
    val sorted = plans.filter { it.creditsPerPeriod > 0 }.sortedBy { it.creditsPerPeriod }
    sorted.firstOrNull { it.creditsPerPeriod >= monthly }?.let { return it to null }
    return sorted.lastOrNull()?.let { it to (it.creditsPerPeriod * 30.0 / monthly).toInt() }
}
