package app.resound.ask.core

import app.resound.ask.AskSource
import app.resound.net.Obj

/** 五字段出处合约中，kind 携带可重查的查询。正文只存本轮实际展示的清单。 */
internal const val LIST_QUERY_PREFIX = "list:"

internal fun listCitation(query: Obj, name: String, at: Long) =
    AskSource(LIST_QUERY_PREFIX + query, 0, at, "${name}清单", "")

internal fun AskSource.withListBody(block: Obj): AskSource {
    val details = block.rows("results").filter { it.has("ref") }.associateBy { it.getInt("ref") }
    val entries = block.rows("list")
    val body = buildString {
        append(if (block.getBoolean("listComplete")) "完整清单" else "部分清单")
        append("（${entries.size} 条）")
        for ((index, entry) in entries.withIndex()) {
            val row = details[entry.optInt("ref")] ?: entry
            val label = listOf("cardTitle","title","name","place","reason","skillName")
                .firstNotNullOfOrNull { (row.opt(it) as? String)?.takeIf(String::isNotBlank) }
                ?: title.removeSuffix("清单")
            val dates = row.optJSONArray("dates")
            val times = if (dates != null) (0 until dates.length()).map(dates::getString) else
                listOf("night","time","start","end","lastSeen").mapNotNull { row.opt(it) as? String }.distinct()
            append("\n${index + 1}. $label")
            append(" · ").append(times.takeIf { it.isNotEmpty() }?.joinToString(" / ") ?: "时间未记录")
            if (row.has("firstPercent") && row.has("lastPercent"))
                append(" · 电量 ${row.getInt("firstPercent")}% 至 ${row.getInt("lastPercent")}%")
            row.opt("eventTitle")?.let { append(" · ").append(it) }
            row.opt("sentenceCount")?.let { append(" · 发言 ${it} 句") }
            row.opt("count")?.let { append(" · ${it} 次") }
            row.opt("starred_time")?.let { append(" · 标记于 ").append(it) }
        }
    }
    return copy(quote = body)
}
