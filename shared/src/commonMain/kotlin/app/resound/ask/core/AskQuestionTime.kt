package app.resound.ask.core

import app.resound.net.Obj
import kotlinx.datetime.*

/** 以本地日历解析，工具边界再按设备时区转换成时间戳。 */
internal object AskQuestionTime {
    private val day = """[0-9]{4}-[0-9]{2}-[0-9]{2}|(?:[0-9]{4}年)?[0-9]{1,2}月[0-9]{1,2}[日号]|[0-9]{1,2}/[0-9]{1,2}|大前天|前天|昨天|今天|(?:上周|本周|这周|周)[一二三四五六日天]|上周|本周|这周|这个月|本月|上个月|上月|(?:最近|近)(?:[一二三四五六七八九十]|[0-9]{1,2})(?:天|周)"""
    private val part = "早上|上午|中午|下午|傍晚|晚上|凌晨|半夜"
    private fun expression(parts: String) = Regex("""(?<![0-9])(?:(昨晚)|($day)(?:[ \t]*($parts))?|($parts))(?![0-9])""")
    private val expression = expression(part)
    private val planExpression = expression("$part|深夜")
    private val chineseDate = Regex("""(?:(\d{4})年)?(\d{1,2})月(\d{1,2})[日号]""")
    private val shortDate = Regex("""(\d{1,2})/(\d{1,2})""")
    private val recent = Regex("""(?:最近|近)([一二三四五六七八九十]|[0-9]{1,2})(天|周)""")
    private val weekdays = "一二三四五六日"

    data class Window(val from: LocalDateTime, val until: LocalDateTime) {
        val lastDate: LocalDate get() = if (until.hour == 0) until.date.minus(1, DateTimeUnit.DAY) else until.date
        val days: Int get() = from.date.daysUntil(lastDate) + 1

        private fun LocalDateTime.minute() = "$date ${hour.toString().padStart(2, '0')}:00"

        // 工具的 to 包含最后一分钟，内部区间采用左闭右开。
        fun filters(): Obj = Obj().put("from", from.minute()).put("to", when {
            until.hour == 0 -> "${until.date.minus(1, DateTimeUnit.DAY)} 23:59"
            else -> "${until.date} ${(until.hour - 1).toString().padStart(2, '0')}:59"
        })
    }

    data class Parsed(val windows: List<Window>, val withoutTime: String) {
        val days: Int get() = windows.sumOf { it.days } -
            windows.zipWithNext().count { (left, right) -> left.lastDate == right.from.date }
    }

    fun parse(question: String, today: LocalDate, planned: Boolean = false): Parsed {
        val windows = mutableListOf<Window>()
        val remaining = StringBuilder()
        var cursor = 0
        var previous: Window? = null
        for (match in (if (planned) planExpression else expression).findAll(question)) {
            val (lastNight, dateText, attachedPart, standalonePart) = match.destructured
            val dates = dates(if (lastNight.isEmpty()) dateText else "昨天", today) ?: continue
            val hours = when ((attachedPart + standalonePart).ifEmpty { lastNight }) {
                "早上" -> 6 to 9
                "上午" -> 0 to 12
                "中午" -> 11 to 14
                "下午" -> 12 to 18
                "傍晚" -> 17 to 19
                "晚上", "昨晚" -> 18 to 24
                "深夜" -> 23 to 24
                "凌晨" -> 0 to 6
                "半夜" -> 0 to 3
                else -> 0 to 24
            }
            val current = Window(dates.first.atTime(hours.first, 0),
                if (hours.second == 24) dates.second.atTime(0, 0)
                else dates.second.minus(1, DateTimeUnit.DAY).atTime(hours.second, 0))
            val between = question.substring(cursor, match.range.first)
            val before = previous
            if (before != null && between.trim() in setOf("到", "至", "-", "～", "~") && before.from <= current.from) {
                windows[windows.lastIndex] = Window(before.from, maxOf(before.until, current.until))
            } else {
                remaining.append(between)
                windows.add(current)
            }
            previous = windows.last()
            remaining.append(' ')
            cursor = match.range.last + 1
        }
        remaining.append(question.substring(cursor))
        val merged = mutableListOf<Window>()
        for (window in windows.sortedBy { it.from }) {
            val last = merged.lastOrNull()
            if (last != null && window.from <= last.until) {
                merged[merged.lastIndex] = Window(last.from, maxOf(last.until, window.until))
            } else merged.add(window)
        }
        return Parsed(merged, remaining.toString())
    }

    private fun dates(text: String, today: LocalDate): Pair<LocalDate, LocalDate>? {
        fun shift(days: Int) = today.plus(days, DateTimeUnit.DAY)
        fun single(date: LocalDate) = date to date.plus(1, DateTimeUnit.DAY)
        val monday = shift(1 - today.dayOfWeek.isoDayNumber)
        if (text in setOf("上周", "本周", "这周")) {
            val start = if (text == "上周") monday.minus(7, DateTimeUnit.DAY) else monday
            return start to start.plus(7, DateTimeUnit.DAY)
        }
        if (text.startsWith('周') || listOf("上周", "本周", "这周").any(text::startsWith)) {
            val weekday = weekdays.indexOf(text.last().let { if (it == '天') '日' else it })
            return single(monday.plus(weekday - if (text.startsWith("上周")) 7 else 0, DateTimeUnit.DAY))
        }
        if (text.endsWith('月')) {
            val first = LocalDate(today.year, today.month, 1)
            val start = if (text.startsWith('上')) first.minus(1, DateTimeUnit.MONTH) else first
            return start to start.plus(1, DateTimeUnit.MONTH)
        }
        recent.matchEntire(text)?.destructured?.let { (count, unit) ->
            val number = count.toIntOrNull() ?: ("一二三四五六七八九十".indexOf(count) + 1)
            if (number <= 0) return null
            val days = number * if (unit == "周") 7 else 1
            return shift(1 - days) to shift(1)
        }
        val date = when (text) {
            "大前天" -> shift(-3)
            "前天" -> shift(-2)
            "昨天" -> shift(-1)
            "", "今天" -> today
            else -> parseDate(text, today.year) ?: return null
        }
        return single(date)
    }

    private fun parseDate(text: String, year: Int): LocalDate? = try {
        val cn = chineseDate.matchEntire(text)
        val short = shortDate.matchEntire(text)
        when {
            cn != null -> {
                val (y, m, d) = cn.destructured
                LocalDate(y.toIntOrNull() ?: year, m.toInt(), d.toInt())
            }
            short != null -> {
                val (m, d) = short.destructured
                LocalDate(year, m.toInt(), d.toInt())
            }
            else -> LocalDate.parse(text)
        }
    } catch (_: IllegalArgumentException) {
        null
    }
}
