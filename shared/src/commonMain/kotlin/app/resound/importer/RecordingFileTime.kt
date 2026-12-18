@file:OptIn(kotlin.time.ExperimentalTime::class)
package app.resound.importer

import kotlinx.datetime.*
import kotlin.time.Duration.Companion.days

/** 只认完整年月日和时分。保留匹配范围，通话解析可整段去掉，避免把偏移量认成时刻或姓名。 */
object RecordingFileTime {
    private val extension = Regex("""\.(?:[A-Za-z][A-Za-z0-9]{1,5}|3[gG][pP]{1,2})$""")
    internal fun stem(file: String) = file.replace(extension, "")

    private val pattern = Regex(
        """(?<![0-9])((?:19|20)[0-9]{2})(?:([0-9]{2})([0-9]{2})|[-_.年]([0-9]{1,2})[-_.月]([0-9]{1,2})日?)""" +
            """[ T_.-]*(?:([0-9]{2})([0-9]{2})([0-9]{2})?|([0-9]{1,2})[:.时点-]([0-9]{2})(?:[:.分-]([0-9]{2})秒?)?)""" +
            """(?:\.([0-9]{1,3}))?(Z|[+-][0-9]{2}:?[0-9]{2})?(?![0-9]|[.:+-][0-9])"""
    )

    internal fun matches(name: String) = pattern.findAll(name)

    fun start(name: String, zone: TimeZone): Long? =
        matches(stem(name)).singleOrNull()?.let { millis(it, zone) }

    internal fun millis(match: MatchResult, zone: TimeZone): Long? = runCatching {
        val g = match.groupValues
        val date = if (g[2].isEmpty()) 4 else 2
        val time = if (g[6].isEmpty()) 9 else 6
        val seconds = g[time + 2].toIntOrNull()
        val fraction = g[12]
        if (seconds == null && fraction.isNotEmpty()) return null
        val local = LocalDateTime(g[1].toInt(), g[date].toInt(), g[date + 1].toInt(),
            g[time].toInt(), g[time + 1].toInt(), seconds ?: 0, fraction.padEnd(3, '0').toInt() * 1_000_000)
        val offset = g[13]
        val instant = if (offset.isNotEmpty()) {
            val iso = if (offset.length == 5) offset.take(3) + ":" + offset.takeLast(2) else offset
            local.toInstant(UtcOffset.parse(iso))
        } else {
            // 夏令时跳过或重复的本地时刻都没有唯一答案，不让默认转换替用户选择。
            val first = local.toInstant(zone)
            if (first.toLocalDateTime(zone) != local) return null
            val later = local.toInstant(zone.offsetAt(first + 1.days))
            if (later != first && later.toLocalDateTime(zone) == local) return null
            first
        }
        instant.toEpochMilliseconds().takeUnless { it == 0L }
    }.getOrNull()
}
