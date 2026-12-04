package app.resound.push

import org.json.JSONObject
import java.time.LocalDate

internal enum class DayDocumentCheck { Ready, Hold, Release }

/** 待补日期用于调度；累计次数按日期索引，即使中间恢复过，同一天最多暂缓三轮。 */
internal class DayDocumentDeferrals(private val state: PushSyncState, private val trace: PushTrace) {
    private val outstanding = state.json.optJSONObject("deferredDays") ?: JSONObject().also { state.json.put("deferredDays", it) }
    private val held = mutableSetOf<LocalDate>()

    init {
        (state.json.remove("repairDay") as? String)?.let { old ->
            state.deferralCounts(LocalDate.parse(old)).put(old, 1)
            outstanding.put(old, true)
            state.save()
        }
    }

    val pending = outstanding.keys().asSequence().map(LocalDate::parse).toSet()
    val pendingDocuments = pending.filterTo(mutableSetOf()) { outstanding.optBoolean(it.toString()) }
    val hasPending get() = outstanding.length() > 0

    fun mismatch(date: LocalDate, document: Boolean): DayDocumentCheck {
        val key = date.toString()
        if (date in held) {
            if (document && !outstanding.optBoolean(key)) { outstanding.put(key, true); state.save() }
            return DayDocumentCheck.Hold
        }
        val counts = state.deferralCounts(date)
        val previous = counts.optInt(key)
        if (previous >= LIMIT) {
            trace.notices += releaseNotice(key)
            return DayDocumentCheck.Release
        }
        held += date
        counts.put(key, previous + 1)
        outstanding.put(key, document || outstanding.optBoolean(key))
        state.save()
        trace.notices += "$date 的记忆文档缺少事件，已暂缓发送（${previous + 1}/$LIMIT）"
        return DayDocumentCheck.Hold
    }

    fun complete(dates: Set<LocalDate>) {
        for (date in dates - held) outstanding.remove(date.toString())
        if (dates.isNotEmpty()) state.save()
    }

    companion object {
        private const val LIMIT = 3
        fun releaseNotice(date: String) = "$date 的记忆文档缺少事件，已达到暂缓上限，本次放行"
    }
}
