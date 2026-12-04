package app.resound.push

import java.time.LocalDate
import java.time.ZoneId

/** 传输测试用同一份内存数据提供日期索引、按日读取和到期提醒。 */
internal fun SubscriptionRuntime.withFixtureSource(read: suspend (LocalDate?, Boolean) -> PushSnapshot) {
    publicationDates = { from, today, subscription ->
        val raw = read(from, subscription.lines != LinesMode.Off)
        val selected = raw.select(subscription, from, today, ZoneId.systemDefault())
        MemoryFolder(today).dates(selected, subscription) + selected.reviews.map { LocalDate.parse(it.startDate) }
    }
    archiveSource = { date, lines, _, _ -> read(date, lines) }
    reminderSource = { read(null, false) }
}

internal suspend fun MemoryFolder.generate(data: PushSnapshot, subscription: PushSubscription): Map<String, String> = buildMap {
    putAll(catalog(data, subscription).files)
    val validated = data.validated()
    for (date in dates(validated, subscription)) putAll(render(date, validated, subscription,
        validated.documentEvents(subscription).filter { app.resound.platform.HistoricalZones.history().documentDate(it.startAt) == date }))
}
