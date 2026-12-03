package app.resound.digest.core

import kotlinx.serialization.Serializable

/**
 * 整理体检：每批整理只看结果的结构，不看内容，任何服务商、任何模型都一样算。
 * 用来发现“换了模型或提示词以后哪里坏了”，不需要再逐个模型做评测。
 */
@Serializable
data class DigestHealthTotals(
    val batches: Int = 0,
    /** 本批原话句数 */
    val lines: Int = 0,
    /** 模型没归进任何事件、由程序补齐的句数 */
    val uncovered: Int = 0,
    /** 合并后落库的事件数 */
    val events: Int = 0,
    /** 落库事件里不到 2 分钟的 */
    val fragments: Int = 0,
    /** 模型没给标题的事件 */
    val untitled: Int = 0,
    /** 模型自造、不在固定选项里的场景 */
    val invented: Int = 0,
    /** 模型回复格式不对、需要重试或放弃的次数 */
    val formatFailures: Int = 0,
    val todos: Int = 0,
    /** 落库事件覆盖的时长（毫秒），用于折算每小时待办 */
    val spanMillis: Long = 0,
) {
    operator fun plus(o: DigestHealthTotals) = DigestHealthTotals(
        batches + o.batches, lines + o.lines, uncovered + o.uncovered, events + o.events, fragments + o.fragments,
        untitled + o.untitled, invented + o.invented, formatFailures + o.formatFailures, todos + o.todos, spanMillis + o.spanMillis,
    )

    val uncoveredRate get() = if (lines == 0) 0.0 else uncovered.toDouble() / lines
    val fragmentRate get() = if (events == 0) 0.0 else fragments.toDouble() / events
    val todosPerHour get() = if (spanMillis <= 0) 0.0 else todos * 3_600_000.0 / spanMillis
}

object DigestHealth {
    private const val FRAGMENT_MS = 2 * 60_000L

    /** [content] 是模型原始回复，[final] 是合并后要落库的事件起止时间。回复解析不了时只记一次格式失败。 */
    fun measure(content: String, lineCount: Int, final: List<Pair<Long, Long>>, todos: Int): DigestHealthTotals {
        val events = runCatching { digestObject(content).optJSONArray("events") }.getOrNull()
            ?: return DigestHealthTotals(batches = 1, lines = lineCount, formatFailures = 1)
        val ranges = mutableListOf<IntRange>()
        var untitled = 0
        var invented = 0
        for (i in 0 until events.length()) {
            val e = events.optJSONObject(i) ?: continue
            val from = e.optInt("from", -1).coerceAtLeast(1)
            val to = e.optInt("to", -1).coerceAtMost(lineCount)
            if (from > lineCount || to < from) continue
            ranges += from..to
            if (e.optStringOrNull("title").isNullOrBlank()) untitled++
            val scene = e.optStringOrNull("scene")?.trim().orEmpty()
            if (scene.isNotEmpty() && scene !in DigestPrompt.SCENES) invented++
        }
        val covered = BooleanArray(lineCount)
        for (r in ranges) for (k in r) covered[k - 1] = true
        return DigestHealthTotals(
            batches = 1, lines = lineCount, uncovered = covered.count { !it }, events = final.size,
            fragments = final.count { (start, end) -> end - start < FRAGMENT_MS }, untitled = untitled, invented = invented,
            todos = todos, spanMillis = final.sumOf { (start, end) -> (end - start).coerceAtLeast(0) },
        )
    }

    /** 一次格式失败（回复解析不了、或一段对话却没给事件），不计批次，免得拉低漏行率 */
    fun formatFailure() = DigestHealthTotals(formatFailures = 1)
}
