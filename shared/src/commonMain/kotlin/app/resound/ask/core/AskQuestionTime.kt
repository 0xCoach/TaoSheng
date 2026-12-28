package app.resound.ask.core

import app.resound.net.Obj
import kotlinx.datetime.*

/** 以本地日历解析，工具边界再按设备时区转换成时间戳。 */
internal object AskQuestionTime {
    // 星期数字也可能是一整个词的首字。先保留完整词，再解析剩余的周范围。
    private const val weekday = "(?:上周|本周|这周|周)(?!一(?:共|直|起|下(?!午)|般|定|些|切|致|向|律|度|连)|天(?:气|数)|日(?:程|志|报|均|常)|[一二三四五六](?:次|个|件|份|种|项|条|小时|分钟))[一二三四五六日天]"
    private val day = """[0-9]{4}-[0-9]{2}-[0-9]{2}|(?:[0-9]{4}年)?[0-9]{1,2}月[0-9]{1,2}[日号]|[0-9]{1,2}/[0-9]{1,2}|大前天|前天|昨天|今天|$weekday|上周|本周|这周|这个月|本月|上个月|上月|(?:最近|近)(?:[一二三四五六七八九十]|[0-9]{1,2})(?:天|周)"""
    // 本地日历，范围内每个小时包含其全部分钟。昨晚使用昨天的“晚上”。
    private val hours = mapOf("凌晨" to 0..5, "半夜" to 0..2, "早上" to 6..8, "上午" to 6..11,
        "中午" to 11..13, "下午" to 12..17, "傍晚" to 17..18, "晚上" to 18..23,
        "夜里" to 18..23, "深夜" to 23..23)
    private val part = hours.keys.joinToString("|")
    private val nightPeriods = setOf("深夜", "晚上", "夜里")
    private const val number = "[0-9零〇一二两三四五六七八九十]{1,3}"
    private val clock = """(?:$number(?:点|时)(?:半|${number}分?)?|[0-9]{1,2}[:：][0-9]{2})(?:多|左右|前后)?"""
    private val expression = Regex("""(?<![0-9])(?:(昨晚|$day)[ \t]*($part)?[ \t]*($clock)?|($part)[ \t]*($clock)?|($clock))""")
    private val clockFields = Regex("""($number)(?:点|时|[:：])(?:(半)|($number)分?)?(多|左右|前后)?""")
    private val minuteEnd = Regex("""[ \t]*(?:到|至|[-～~])[ \t]*($number)分""")
    private val connectors = setOf("到", "至", "-", "～", "~")
    private val chineseDate = Regex("""(?:(\d{4})年)?(\d{1,2})月(\d{1,2})[日号]""")
    private val shortDate = Regex("""(\d{1,2})/(\d{1,2})""")
    private val recent = Regex("""(?:最近|近)([一二三四五六七八九十]|[0-9]{1,2})(天|周)""")
    private val weekdays = "一二三四五六日"

    // 工具接受首尾都包含的分钟，内部也沿用同一口径。
    data class Window(val from: LocalDateTime, val to: LocalDateTime, val wholeNight: Boolean = false, val rolling: Boolean = false) {
        val days: Int get() = from.date.daysUntil(to.date) + 1
        private fun LocalDateTime.stamp() =
            "$date ${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"
        fun evening(date: LocalDate) = if (rolling && wholeNight) date.minus(1, DateTimeUnit.DAY) else date
        fun sourceRange(source: String): AskRange = if (source == "sleep" && wholeNight)
            AskRange(evening(from.date).toString(),evening(to.date).toString()) else AskRange(from.stamp(),to.stamp())

        fun matches(range: AskRange) = sourceRange("") == range ||
            wholeNight && range == AskRange(from.date.toString(), to.date.toString())
        fun filters(): Obj = Obj().put("from", from.stamp()).put("to", to.stamp())
    }

    data class Parsed(val windows: List<Window>, val withoutTime: String) {
        val days: Int get() = windows.sumOf { it.days } -
            windows.zipWithNext().count { (left, right) -> left.to.date == right.from.date }
    }

    private fun numeral(text: String): Int? {
        text.toIntOrNull()?.let { return it }
        val digits = text.replace('两', '二').replace('〇', '零')
        fun digitsOf(s: String) = s.map { "零一二三四五六七八九".indexOf(it) }
            .takeIf { it.isNotEmpty() && it.all { digit -> digit >= 0 } }?.joinToString("")?.toIntOrNull()
        if ('十' !in digits) return digitsOf(digits)
        val (tens, ones) = digits.split('十').takeIf { it.size == 2 } ?: return null
        val ten = if (tens.isEmpty()) 1 else digitsOf(tens) ?: return null
        return ten * 10 + (if (ones.isEmpty()) 0 else digitsOf(ones) ?: return null)
    }

    // 明确钟点精确到一分钟，“多”覆盖该小时，“前后/左右”包含中心前后各五分钟。
    private fun minutes(period: String, clockText: String): IntRange? {
        val span = hours[period] ?: 0..23
        if (clockText.isEmpty()) return span.first * 60..span.last * 60 + 59
        val (h, half, m, qualifier) = clockFields.matchEntire(clockText)?.destructured ?: return null
        var hour = numeral(h)?.takeIf { it in 0..23 } ?: return null
        if (hour == 12 && period in nightPeriods) hour = 24
        else if (hour == 12 && period in setOf("凌晨", "半夜")) hour = 0
        else if (hour in 1..11 && (span.first >= 12 || (period == "中午" && hour in 1..2))) hour += 12
        val minute = when {
            half.isNotEmpty() -> 30
            m.isEmpty() -> 0
            else -> numeral(m)?.takeIf { it in 0..59 } ?: return null
        }
        val center = hour * 60 + minute
        return when (qualifier) {
            "多" -> center..hour * 60 + 59
            "前后", "左右" -> center - 5..center + 5
            else -> center..center
        }
    }

    private fun inheritedPeriod(period: String, clockText: String, startHour: Int): String {
        if (period !in nightPeriods) return period
        val hour = clockFields.matchEntire(clockText)?.groupValues?.get(1)?.let(::numeral) ?: return period
        // 只有换算后仍能接在当晚起点之后，才沿用晚间时段。十二点由 minutes 处理。
        return if (hour in 1..11 && (startHour < 12 || hour + 12 < startHour)) "" else period
    }

    private fun LocalDate.atMinute(offset: Int): LocalDateTime {
        val minute = offset.mod(1440)
        return plus((offset - minute) / 1440, DateTimeUnit.DAY).atTime(minute / 60, minute % 60)
    }

    private val withinPeriod = Regex("""($day)(?:里|内|中)?[，,、\s]*(?:哪天|哪一天|每天|每日|的)($part)""")

    fun parse(text: String, today: LocalDate): Parsed {
        val question = withinPeriod.replace(text) { it.groupValues[1] + it.groupValues[2] }
        val windows = mutableListOf<Window>()
        val remaining = StringBuilder()
        var cursor = 0
        var previousPeriod = ""
        var previousClock: LocalDateTime? = null
        while (true) {
            val match = expression.find(question, cursor) ?: break
            val (date, attached, timed, standalone, standaloneTime, bareTime) = match.destructured
            val between = question.substring(cursor, match.range.first)
            val previous = windows.lastOrNull()
            val connected = previous != null && between.trim() in connectors
            val anchor = previousClock.takeIf { connected && date.isEmpty() }
            val period = when {
                date == "昨晚" -> "晚上"
                attached.isNotEmpty() -> attached
                standalone.isNotEmpty() -> standalone
                anchor != null -> inheritedPeriod(previousPeriod, bareTime, anchor.hour)
                else -> ""
            }
            val base = anchor?.date ?: today
            val dates = dates(if (date == "昨晚") "昨天" else date, base)
            val clockText = timed + standaloneTime + bareTime
            var span = minutes(period, clockText)
            cursor = match.range.last + 1
            if (dates == null || span == null) {
                remaining.append(between).append(match.value)
                continue
            }
            if (clockText.isNotEmpty()) {
                val end = minuteEnd.matchAt(question, cursor)
                val minute = end?.groupValues?.get(1)?.let(::numeral)
                if (end != null && minute != null && minute in span.first.mod(60)..59) {
                    span = span.first..span.first - span.first.mod(60) + minute
                    cursor = end.range.last + 1
                }
            }
            // 起止日期按钟点中心推断，避免“左右”的五分钟余量把日期多推一天。
            if (anchor != null && anchor.hour >= 12 && (span.first + span.last) / 2 in 0 until 12 * 60) {
                span = (span.first + 1440)..(span.last + 1440)
            }
            val first = dates.first.atMinute(span.first)
            val lastDay = dates.second.minus(1, DateTimeUnit.DAY)
            previousClock = lastDay.atMinute((span.first + span.last) / 2)
            val last = lastDay.atMinute(span.last)
            val wholeNight = clockText.isEmpty() && period in setOf("","晚上","夜里")
            val rolling = recent.matches(date)
            if (connected && first >= requireNotNull(previous).from) {
                windows[windows.lastIndex] = Window(previous.from, maxOf(previous.to, last), previous.wholeNight && wholeNight, previous.rolling && rolling)
            } else {
                remaining.append(between)
                if (period.isEmpty() && clockText.isEmpty()) windows += Window(first, last, wholeNight, rolling)
                else {
                    var day = dates.first
                    while (day <= lastDay) {
                        windows += Window(day.atMinute(span.first), day.atMinute(span.last),wholeNight,rolling)
                        day = day.plus(1, DateTimeUnit.DAY)
                    }
                }
            }
            previousPeriod = period
            remaining.append(' ')
        }
        remaining.append(question.substring(cursor))
        val merged = mutableListOf<Window>()
        for (window in windows.sortedBy { it.from }) {
            val last = merged.lastOrNull()
            if (last != null && window.from <= last.to) {
                merged[merged.lastIndex] = Window(last.from, maxOf(last.to, window.to),last.wholeNight && window.wholeNight,last.rolling && window.rolling)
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
