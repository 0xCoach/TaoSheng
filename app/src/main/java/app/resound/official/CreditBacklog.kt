package app.resound.official

import android.content.SharedPreferences
import app.resound.digest.LineTiming
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.ceil

/** 停着期间攒下、要不要补还没定的原话。只认当时已有的句子（[maxId]），之后同步或导入进来的旧录音照常整理 */
data class BacklogQuestion(val maxId: Long, val before: Long, val days: Int, val minutes: Int, val cost: Int, val balance: Int)

/**
 * 点数到账后，之前攒下的要不要补。攒得少直接补；攒得多先问，免得刚到账就用掉一大截。
 * 没回答时只整理今天的；选了“从今天开始”，那些原话仍在，之后可以到那一天里单独整理。
 */
class CreditBacklog(
    private val prefs: SharedPreferences,
    private val gate: CreditGate,
    /** 当前余额（毫点） */
    private val balance: () -> Long?,
    /** 1 点大约能整理几分钟说话；不知道时为 null */
    private val minutesPerCredit: suspend () -> Double?,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    private val mutable = MutableStateFlow(read())
    /** 等用户回答的问题；没有为 null */
    val question = mutable.asStateFlow()
    private val lock = Mutex()

    private data class Skipped(val maxId: Long, val before: Long)
    private fun read() = runCatching { prefs.getString("question", null)?.let { JSONObject(it) }?.let {
        BacklogQuestion(it.getLong("maxId"), it.getLong("before"), it.getInt("days"), it.getInt("minutes"), it.getInt("cost"), it.getInt("balance"))
    } }.getOrNull()
    private fun write(q: BacklogQuestion?) {
        mutable.value = q
        prefs.edit().putString("question", q?.let { JSONObject().put("maxId", it.maxId).put("before", it.before).put("days", it.days)
            .put("minutes", it.minutes).put("cost", it.cost).put("balance", it.balance).toString() }).apply()
    }
    private fun skipped() = if (prefs.contains("skippedId")) Skipped(prefs.getLong("skippedId", 0), prefs.getLong("skippedBefore", 0)) else null
    private fun allowed(): Set<String> = prefs.getStringSet("allowedDays", null).orEmpty()
    private fun day(at: Long): LocalDate = Instant.ofEpochMilli(at).atZone(zone()).toLocalDate()
    private fun covers(maxId: Long, before: Long, line: LineTiming) = line.id <= maxId && line.startAt < before

    /** 前台刷新时只在确实需要重新判断时才读积压，最终仍在锁内核实。 */
    internal fun needsAssessment() = gate.state.value.toppedUpAt > prefs.getLong("handled", 0)
    internal fun mayReopen() = skipped() != null && mutable.value == null

    /** 这一轮先不整理的句子。[official]：这一轮会不会用官方点数；用自己的模型时，还没回答的不拦 */
    suspend fun parked(lines: List<LineTiming>, official: Boolean): Set<Long> = lock.withLock {
        val declined = skipped()
        val days = allowed()
        fun declined(line: LineTiming) = declined != null && covers(declined.maxId, declined.before, line) && day(line.startAt).toString() !in days
        val toppedUp = gate.state.value.toppedUpAt
        if (official && toppedUp > prefs.getLong("handled", 0)) {
            ask(lines.filterNot(::declined))
            prefs.edit().putLong("handled", toppedUp).apply()
        }
        val open = mutable.value?.takeIf { official }
        if (declined == null && open == null) return@withLock emptySet()
        lines.asSequence().filter { declined(it) || (open != null && covers(open.maxId, open.before, it)) }.mapTo(HashSet()) { it.id }
    }

    private suspend fun ask(lines: List<LineTiming>) {
        val today = Instant.ofEpochMilli(now()).atZone(zone()).toLocalDate().atStartOfDay(zone()).toInstant().toEpochMilli()
        write(estimate(lines.filter { it.startAt < today }, today)?.takeIf { it.cost >= MIN_COST && it.cost > it.balance * SHARE })
    }

    private suspend fun estimate(old: List<LineTiming>, before: Long): BacklogQuestion? {
        val rate = if (old.isEmpty()) null else minutesPerCredit()?.takeIf { it > 0 }
        val minutes = old.sumOf { (it.endAt - it.startAt).coerceAtLeast(0) } / 60_000.0
        return rate?.let { BacklogQuestion(old.maxOf { l -> l.id }, before, old.map { l -> day(l.startAt) }.distinct().size, minutes.toInt(),
            ceil(minutes / it).toInt(), ((balance() ?: 0) / 1000).toInt()) }
    }

    /**
     * 选过“从今天开始”，后来又在首页点整理，而剩下的只有当时没补的：再问一次，不让这一下没有反应。
     * 返回 true 表示问了，先别开始；用自己的模型或估不出点数时直接放行。
     */
    suspend fun reopen(lines: List<LineTiming>, official: Boolean): Boolean = lock.withLock {
        val s = skipped() ?: return@withLock false
        if (mutable.value != null || lines.isEmpty() || lines.any { !covers(s.maxId, s.before, it) }) return@withLock false
        val again = if (official) estimate(lines, s.before) else null
        prefs.edit().remove("skippedId").remove("skippedBefore").remove("allowedDays").apply()
        write(again)
        again != null
    }

    suspend fun answer(all: Boolean) = lock.withLock {
        val q = mutable.value ?: return@withLock
        if (!all) prefs.edit().putLong("skippedId", q.maxId).putLong("skippedBefore", q.before).remove("allowedDays").apply()
        write(null)
    }

    /** 到某一天里点了整理：这天不再跳过 */
    suspend fun allow(date: LocalDate) = lock.withLock {
        if (skipped() != null) prefs.edit().putStringSet("allowedDays", allowed() + date.toString()).apply()
    }

    private companion object {
        const val MIN_COST = 20
        const val SHARE = 0.1
    }
}
