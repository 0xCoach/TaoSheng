package app.resound.push

import app.resound.platform.NowMillis
import app.resound.platform.ZoneProvider

/** 键值持久化由适配层原子提交；null 表示删除。时刻为 Unix 毫秒。 */
object SubscriptionPlan {
    val timedContents = listOf(PushContent.Records, PushContent.Lines)
    val summaries = setOf(PushContent.DailyReview, PushContent.WeeklyReview, PushContent.SkillCards)
    fun contentKey(content: PushContent) = "content-${content.name}-at"
    fun lastKey(content: PushContent) = "content-${content.name}-last"
    val deadlines = listOf("scheduleAt", "fullAt", "changeAt", "summaryAt", "batchAt", "reminderAt") + timedContents.map(::contentKey)
    val history = listOf("lastRecordsAt", "lastSummaryAt") + timedContents.map(::lastKey)
    fun deadline(values: Map<String, Long>) = deadlines.mapNotNull { values[it]?.takeIf { at -> at > 0 } }.minOrNull()
    fun hasRecords(s: PushSubscription) = s.records.isNotEmpty() || s.lines != LinesMode.Off
    fun configure(s: PushSubscription, fresh: Boolean, values: Map<String, Long>, now: NowMillis, zone: ZoneProvider): Map<String, Long?> = buildMap {
        if (!s.legacyTiming) {
            val at = now.now()
            val zoneId = zone.zoneId()
            for (content in timedContents) {
                val key = contentKey(content)
                val t = SubscriptionRules.timing(s, content)
                if (fresh || key !in values) put(key, when (t) {
                    is PushTiming.OnChange -> if (fresh) onChangeAt(t, values[lastKey(content)], at) else null
                    null, PushTiming.Manual -> null
                    is PushTiming.Yesterday -> values["scheduleAt"]?.takeUnless { fresh }?.let {
                        SubscriptionRules.atOnLocalDay(it, t.at, zoneId)
                    } ?: next(t, at, zoneId)
                    is PushTiming.Today -> next(t, at, zoneId)
                })
            }
            put("scheduleAt", null); put("changeAt", null)
            if (fresh) {
                put("summaryAt", null)
                put("reminderAt", at.takeIf { s.reminders })
            }
            val full = s.fullCheckAt
            if (!s.incremental || full == null || !hasLiveSchedule(s)) put("fullAt", null)
            else if (fresh || "fullAt" !in values) put("fullAt", next(PushTiming.Today(listOf(full)), at, zoneId))
            return@buildMap
        }
        val trigger = s.trigger
        val fullCheckAt = s.fullCheckAt
        if (fresh || "scheduleAt" !in values) {
            put("scheduleAt", null)
            if (hasRecords(s) && trigger is RecordTrigger.Schedule) put("scheduleAt", SubscriptionRules.nextSchedule(trigger, now.now(), zone.zoneId()))
        }
        if (fresh || "fullAt" !in values) {
            put("fullAt", null)
            if (hasRecords(s) && s.incremental && fullCheckAt != null && trigger != RecordTrigger.Manual)
                put("fullAt", SubscriptionRules.nextSchedule(RecordTrigger.Schedule(listOf(fullCheckAt)), now.now(), zone.zoneId()))
        }
        if (fresh) {
            put("changeAt", null); put("summaryAt", null); put("reminderAt", if (s.reminders) now.now() else null)
            if (hasRecords(s)) SubscriptionRules.changeAt(trigger, values["lastRecordsAt"]?.takeIf { it > 0 }, now.now())?.let { put("changeAt", it) }
        }
    }
    /** 卡 210：文档类通道（同步文件夹、Notion）的摘要也按间隔合并，不再每出一张卡就连一次云端；
     * “有新内容就推”用它的间隔，其他方式至少隔 15 分钟 */
    fun summaryGap(s: PushSubscription): Long {
        val gap = if (s.legacyTiming) (s.trigger as? RecordTrigger.OnChange)?.minGapMinutes
        else timedContents.mapNotNull { (SubscriptionRules.timing(s, it) as? PushTiming.OnChange)?.minGapMinutes }.minOrNull()
        return (gap ?: 15) * 60_000L
    }
    fun changed(s: PushSubscription, summary: Boolean, values: Map<String, Long>, running: () -> Boolean, now: NowMillis,
        contents: Set<PushContent> = timedContents.toSet()): Map<String, Long?> = buildMap {
        if (summary) {
            if (!(if (s.legacyTiming) s.summaries else SubscriptionRules.hasSummaries(s))) return@buildMap
            val last = history.maxOf { values[it] ?: 0L }
            val at = maxOf(now.now(), last + summaryGap(s))
            // 已经排着的不往后推；正在跑时排到这次之后
            if (running() || "summaryAt" !in values) put("summaryAt", if (running()) maxOf(now.now() + 1, at) else at)
        }
        else if (!s.legacyTiming) for (content in timedContents.filter { it in contents }) {
            val key = contentKey(content)
            val t = SubscriptionRules.timing(s, content) as? PushTiming.OnChange ?: continue
            val at = onChangeAt(t, values[lastKey(content)], now.now())
            if (running() || key !in values) put(key, if (running()) maxOf(now.now() + 1, at) else at)
        }
        else if (hasRecords(s)) SubscriptionRules.changeAt(s.trigger, values["lastRecordsAt"]?.takeIf { it > 0 }, now.now())?.let { at ->
            if (running() || "changeAt" !in values) put("changeAt", if (running()) maxOf(now.now() + 1, at) else at)
        }
    }
    fun completed(s: PushSubscription, values: Map<String, Long>, due: Map<String, Long>, started: Long,
        more: Boolean, summaryOnly: Boolean, reminderOnly: Boolean, now: NowMillis, zone: ZoneProvider): Map<String, Long?> = buildMap {
        if (!reminderOnly) {
            val covered = if (summaryOnly) listOf("summaryAt", "batchAt") else listOf("changeAt", "summaryAt", "batchAt")
            for (key in covered) if ((values[key] ?: 0) == (due[key] ?: 0)) put(key, null)
        }
        if (more) put("batchAt", now.now() + 30_000)
        val trigger = s.trigger
        if (summaryOnly) put("lastSummaryAt", started)
        if (!summaryOnly && !reminderOnly) {
            put("lastRecordsAt", started)
            val changeAt = if (containsKey("changeAt")) get("changeAt") else values["changeAt"]
            if (changeAt != null && trigger is RecordTrigger.OnChange) put("changeAt", maxOf(changeAt, started + trigger.minGapMinutes * 60_000L))
        }
        if (due["scheduleAt"]?.let { it > 0 && it <= started } == true && trigger is RecordTrigger.Schedule)
            put("scheduleAt", SubscriptionRules.nextSchedule(trigger, now.now(), zone.zoneId()))
        s.fullCheckAt?.let { full -> if (due["fullAt"]?.let { it > 0 && it <= started } == true)
            put("fullAt", SubscriptionRules.nextSchedule(RecordTrigger.Schedule(listOf(full)), now.now(), zone.zoneId())) }
    }

    fun hasLiveSchedule(s: PushSubscription) = timedContents.any {
        val t = SubscriptionRules.timing(s, it)
        t is PushTiming.OnChange || t is PushTiming.Today
    }

    fun next(t: PushTiming, after: Long, zone: String): Long? = when (t) {
        is PushTiming.Today -> SubscriptionRules.nextSchedule(RecordTrigger.Schedule(t.times, t.weekdays), after, zone)
        is PushTiming.Yesterday -> SubscriptionRules.nextSchedule(RecordTrigger.Schedule(listOf(t.at)), after, zone)
        else -> null
    }

    fun onChangeAt(t: PushTiming.OnChange, last: Long?, now: Long): Long =
        maxOf(now, (last ?: 0L) + t.minGapMinutes * 60_000L)
}
