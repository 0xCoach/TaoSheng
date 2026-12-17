package app.resound.night

import app.resound.capture.QuietRule

/** 一条开着的停录盖住了一段开着的睡眠时段 */
data class QuietOverlap(
    val rule: QuietRule,
    /** 已按作息算好起止的睡眠时段 */
    val window: SleepWindow,
)

/** 卡 331：停录和夜间睡眠撞上时，两个设置页用同一套判断。 */
object QuietOverlaps {
    fun find(settings: NightSettings, rules: List<QuietRule>, auto: SleepWindow = SleepWindows.fallback): List<QuietOverlap> {
        if (!settings.enabled) return emptyList()
        val windows = SleepWindows.resolved(settings.windows, auto).filter { it.enabled }
        return rules.filter { it.enabled && it.days.isNotEmpty() }.flatMap { rule ->
            windows.filter { overlaps(rule, usual(it)) }.map { QuietOverlap(rule, it) }
        }
    }

    /** 这次改动新撞上的；原来就撞着的不再问 */
    fun added(before: List<QuietOverlap>, after: List<QuietOverlap>): List<QuietOverlap> {
        val known = before.map { it.rule.id to it.window.id }.toSet()
        return after.filter { it.rule.id to it.window.id !in known }
    }

    private fun overlaps(rule: QuietRule, window: SleepWindow) =
        window.contains(rule.startMinute) || NightRules.inWindow(window.startMinute, rule.startMinute, rule.endMinute)

    /** 自动时段前后留了 2 小时和 4 小时余量，只碰到余量不算撞上（见 [SleepWindows.automatic]） */
    private fun usual(window: SleepWindow) = if (!window.auto) window else window.copy(
        startMinute = (window.startMinute + SleepWindows.AUTO_BEFORE) % 1440,
        endMinute = (window.endMinute + 1440 - SleepWindows.AUTO_AFTER) % 1440,
    )
}
