package app.resound.push

import app.resound.data.CaptureDatabase
import app.resound.data.readSql
import java.time.LocalDate

/** 首次订阅和重建只枚举有记录的日期。每步在时间索引上跳到下一 UTC 日，不加载整表正文。 */
internal suspend fun CaptureDatabase.publicationDates(from: LocalDate?, through: LocalDate, s: PushSubscription): Set<LocalDate> {
    val dates = sortedSetOf<LocalDate>()
    val day = 86_400_000L
    val start = from?.minusDays(1)?.toEpochDay()?.times(day) ?: Long.MIN_VALUE
    val end = through.plusDays(2).toEpochDay() * day
    suspend fun timestamps(table: String, column: String) {
        val sql = """WITH RECURSIVE days(t) AS (
            SELECT MIN($column) FROM $table WHERE $column >= ? AND $column < ?
            UNION ALL SELECT (SELECT MIN($column) FROM $table
                WHERE $column >= t - ((t % $day + $day) % $day) + $day AND $column < ?)
                FROM days WHERE t IS NOT NULL)
            SELECT t FROM days WHERE t IS NOT NULL"""
        readSql(sql, arrayOf(start, end, end)) { rows ->
            while (rows.step()) {
                val utc = LocalDate.ofEpochDay(Math.floorDiv(rows.getLong(0), day))
                // 当日两端可能处于不同的手机时区；读取相邻日后按事件发生时的时区归日。
                for (d in listOf(utc.minusDays(1), utc, utc.plusDays(1))) dates.add(d)
            }
        }
    }
    if (s.records.isNotEmpty()) {
        timestamps("memory_events", "startAt")
        for (field in listOf("createdAt", "doneAt", "dueAt")) timestamps("memory_items", field)
    }
    if (s.lines != LinesMode.Off) timestamps("transcript_lines", "startAt")
    if (if (s.legacyTiming) s.summaries else s.skillCards) {
        readSql("SELECT DISTINCT date FROM skill_cards WHERE date BETWEEN ? AND ?", arrayOf(from?.toEpochDay() ?: Long.MIN_VALUE, through.toEpochDay())) { rows ->
            while (rows.step()) dates += LocalDate.ofEpochDay(rows.getLong(0))
        }
    }
    if (if (s.legacyTiming) s.summaries else s.dailyReview || s.weeklyReview) {
        val type = when {
            s.legacyTiming || s.dailyReview && s.weeklyReview -> ""
            s.dailyReview -> " AND type='daily'"
            else -> " AND type!='daily'"
        }
        readSql("SELECT DISTINCT startDate FROM reviews WHERE endDate >= ? AND startDate <= ?$type", arrayOf(from?.toString().orEmpty(), through.toString())) { rows ->
            while (rows.step()) runCatching { LocalDate.parse(rows.getText(0)) }.getOrNull()?.let(dates::add)
        }
    }
    return dates.filterTo(sortedSetOf()) { it <= through && (from == null || it >= from) }
}
