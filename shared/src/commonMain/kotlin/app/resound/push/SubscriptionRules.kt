@file:OptIn(kotlin.time.ExperimentalTime::class)

package app.resound.push

import kotlinx.datetime.*
import kotlin.time.Instant

internal val sleepDocumentKinds = setOf(PushKind.LocalFolder, PushKind.MarkdownFolder, PushKind.Notion, PushKind.Ima, PushKind.Webhook)
internal val summaryOnlyKinds = setOf(PushKind.PushPlus, PushKind.WeCom, PushKind.ServerChan, PushKind.Feishu, PushKind.DingTalk)

object SubscriptionRules {
    fun currentTiming(timing: PushTiming): PushTiming =
        if (timing is PushTiming.Yesterday) PushTiming.Today(listOf(timing.at)) else timing

    fun timing(trigger: RecordTrigger): PushTiming = when (trigger) {
        is RecordTrigger.OnChange -> PushTiming.OnChange(trigger.minGapMinutes)
        is RecordTrigger.Schedule -> PushTiming.Today(trigger.times, trigger.weekdays)
        RecordTrigger.Manual -> PushTiming.Manual
    }

    fun legacyTrigger(timing: PushTiming): RecordTrigger = when (timing) {
        is PushTiming.OnChange -> RecordTrigger.OnChange(timing.minGapMinutes)
        is PushTiming.Today -> RecordTrigger.Schedule(timing.times, timing.weekdays)
        is PushTiming.Yesterday -> RecordTrigger.Schedule(listOf(timing.at))
        PushTiming.Manual -> RecordTrigger.Manual
    }

    fun hasSummaries(s: PushSubscription) = s.dailyReview || s.weeklyReview || s.skillCards

    fun timing(s: PushSubscription, content: PushContent): PushTiming? = when (content) {
        PushContent.Records -> s.recordsTiming.takeIf { s.records.isNotEmpty() }
        PushContent.Lines -> s.linesTiming.takeIf { s.lines != LinesMode.Off }
        PushContent.Topics -> currentTiming(s.topicsTiming).takeIf { s.topics }
        PushContent.Things -> currentTiming(s.thingsTiming).takeIf { s.things }
        else -> null
    }

    fun contents(s: PushSubscription): Set<PushContent> = buildSet {
        if (s.records.isNotEmpty()) add(PushContent.Records)
        if (s.lines != LinesMode.Off) add(PushContent.Lines)
        if (s.dailyReview) add(PushContent.DailyReview)
        if (s.weeklyReview) add(PushContent.WeeklyReview)
        if (s.skillCards) add(PushContent.SkillCards)
        if (s.reminders) add(PushContent.Reminders)
        if (s.footprint) add(PushContent.Footprint)
        if (s.screenTime) add(PushContent.ScreenTime)
        if (s.sleep) add(PushContent.Sleep)
        if (s.topics) add(PushContent.Topics)
        if (s.things) add(PushContent.Things)
    }

    fun migrate(topics: Set<PushTopic>, lines: Boolean) = PushSubscription(
        summaries = PushTopic.DailyReview in topics || PushTopic.SkillCard in topics,
        reminders = PushTopic.TodoReminder in topics,
        records = if (PushTopic.DailyMemory in topics) RecordKind.entries.toSet() else emptySet(),
        lines = if (PushTopic.DailyMemory in topics && lines) LinesMode.All else LinesMode.Off,
        trigger = if (PushTopic.DailyMemory in topics) RecordTrigger.Schedule(listOf(1320)) else RecordTrigger.OnChange(),
        incremental = false, fullCheckAt = null,
    )
    fun topics(s: PushSubscription): Set<PushTopic> = buildSet {
        if (s.dailyReview) add(PushTopic.DailyReview)
        if (s.weeklyReview) add(PushTopic.WeeklyReview)
        if (s.skillCards) add(PushTopic.SkillCard)
        if (s.reminders) add(PushTopic.TodoReminder)
        if (s.records.isNotEmpty() || s.lines != LinesMode.Off) add(PushTopic.DailyMemory)
        if (s.footprint) add(PushTopic.Footprint)
        if (s.screenTime) add(PushTopic.ScreenTime)
    }
    fun tighten(s: PushSubscription, c: PushCapabilities): PushSubscription {
        val rangeDays = s.rangeDays
        val backfillDays = s.backfillDays
        require(rangeDays == null || rangeDays > 0) { "范围天数须大于 0" }
        require(backfillDays == null || backfillDays >= 0) { "补齐天数不能为负数" }
        require(s.fullCheckAt == null || s.fullCheckAt in 0..1439) { "时刻须为 0～1439 分钟" }
        require(s.footprintAt in 0..1439) { "足迹推送时刻须为 0～1439 分钟" }
        require(s.screenTimeAt in 0..1439) { "屏幕时间推送时刻须为 0～1439 分钟" }
        when (val t = s.trigger) {
            is RecordTrigger.OnChange -> require(t.minGapMinutes >= 5) { "最短间隔至少 5 分钟" }
            is RecordTrigger.Schedule -> require(t.times.isNotEmpty() && t.times.all { it in 0..1439 } && t.weekdays.all { it in 1..7 }) { "请填写有效的时刻和星期" }
            RecordTrigger.Manual -> Unit
        }
        require(s.sleepAt == null || s.sleepAt in 0..1439) { "睡眠推送时刻须为 0～1439 分钟" }
        for (t in listOf(s.recordsTiming, s.linesTiming, s.topicsTiming, s.thingsTiming)) when (t) {
            is PushTiming.OnChange -> require(t.minGapMinutes >= 5) { "最短间隔至少 5 分钟" }
            is PushTiming.Today -> require(t.times.isNotEmpty() && t.times.all { it in 0..1439 } && t.weekdays.all { it in 1..7 }) { "请填写有效的时刻和星期" }
            is PushTiming.Yesterday -> require(t.at in 0..1439) { "时刻须为 0～1439 分钟" }
            PushTiming.Manual -> Unit
        }
        return s.copy(audio = if (c.audio) s.audio else AudioPush.Off, records = if (c.records) s.records else emptySet(), lines = if (c.records) s.lines else LinesMode.Off,
            topics = c.records && s.topics, topicsTiming = currentTiming(s.topicsTiming),
            things = c.records && s.things, thingsTiming = currentTiming(s.thingsTiming),
            incremental = c.incremental && s.incremental, fullCheckAt = s.fullCheckAt.takeIf { c.incremental && s.incremental })
    }
    fun tighten(s: PushSubscription, kind: PushKind, c: PushCapabilities): PushSubscription {
        val result = tighten(s, c)
        if (s.legacyTiming) return result
        return when (kind) {
            PushKind.MarkdownFolder, PushKind.LocalFolder, PushKind.Notion ->
                result.copy(incremental = true, fullCheckAt = s.fullCheckAt ?: 22 * 60)
            PushKind.Ima -> result.copy(incremental = true, fullCheckAt = null)
            PushKind.Email, PushKind.Telegram -> result.copy(incremental = s.messageUpdate == MessageUpdate.OnlyChanges, fullCheckAt = null)
            else -> result
        }
    }
    /** “有新内容就推”可选的最短间隔（分钟）。云端通道至少 15 分钟，免得被限流；
     * 手机里的文件夹只写本机、不连云端，多给 5 分钟，方便电脑端尽快读到原话。都不低于 [tighten] 的 5 分钟下限。 */
    fun gapChoices(kind: PushKind): List<Int> =
        if (kind == PushKind.LocalFolder) listOf(5, 15, 30, 60, 120, 240) else listOf(15, 30, 60, 120, 240)
    fun changeAt(t: RecordTrigger, last: Long?, now: Long): Long? = (t as? RecordTrigger.OnChange)?.let {
        maxOf(now, (last ?: 0L) + it.minGapMinutes * 60_000L)
    }
    fun atOnLocalDay(dayAnchor: Long, minutes: Int, zoneId: String): Long {
        val zone = TimeZone.of(zoneId)
        val date = Instant.fromEpochMilliseconds(dayAnchor).toLocalDateTime(zone).date
        return LocalDateTime(date, LocalTime(minutes / 60, minutes % 60)).toInstant(zone).toEpochMilliseconds()
    }
    /** after 毫秒，zoneId 为 IANA 时区；按当地墙上时刻排程。 */
    fun nextSchedule(t: RecordTrigger.Schedule, after: Long, zoneId: String): Long {
        val zone = TimeZone.of(zoneId)
        val date = Instant.fromEpochMilliseconds(after).toLocalDateTime(zone).date
        return (0..7).flatMap { offset ->
            val target = date.plus(offset, DateTimeUnit.DAY)
            if (t.weekdays.isNotEmpty() && target.dayOfWeek.isoDayNumber !in t.weekdays) emptyList()
            else t.times.map { LocalDateTime(target, LocalTime(it / 60, it % 60)).toInstant(zone).toEpochMilliseconds() }
        }.filter { it > after }.min()
    }
}
