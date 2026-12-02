package app.resound.ask.core

import app.resound.ask.AskSource
import app.resound.net.Arr
import app.resound.net.Obj
import app.resound.screentime.GapCode
import kotlinx.datetime.TimeZone

internal typealias AskSearch = suspend (String, String, MutableList<AskSource>) -> String

/** 工具名也是安卓查询入口的路由键；地点保留为 events、lines 的参数。 */
enum class AskDataSource(val tool: String) {
    events("search_events"), lines("search_lines"), items("list_items"), semantic("semantic_search"),
    screen("apps_during");

    internal suspend fun execute(search: AskSearch, args: Obj, sources: MutableList<AskSource>) =
        Obj(search(tool, args.toString(), sources))

    internal suspend fun appendEvidence(
        search: AskSearch, query: EvidenceQuery, sources: MutableList<AskSource>, rows: Arr, compact: Boolean, budget: Int,
    ) {
        if (this == screen) {
            val screenRows = screenEvidence(search, query.question, query.screenRange, query.zone, query.matchesApp, sources)
            for (i in 0 until screenRows.length()) rows.put(screenRows.getJSONObject(i))
            return
        }
        val args = arguments(query.filters, query.question, query.words)
        if (compact) {
            val found = mutableListOf<AskSource>()
            excerpts(execute(search, args, found), found, sources, rows)
        } else {
            // 完整预查保留原工具的所有字段（包括原话关联资料），超出预算时撤回未发送的 ref。
            val before = sources.size
            val result = execute(search, args, sources)
            for (row in result.rows("results")) {
                sources.getOrNull(row.optInt("ref") - 1)?.let { row.put("type", it.kind) }
            }
            if (result.toString().length <= budget) rows.put(result)
            else while (sources.size > before) sources.removeAt(sources.lastIndex)
        }
    }

    private fun arguments(filters: String, question: String, words: List<String>) = Obj(filters).apply {
        when (this@AskDataSource) {
            semantic -> put("query", question.take(1000))
            screen -> Unit
            else -> put("keywords", Arr(words))
        }
    }

    internal fun status(result: Obj): SourceStatus {
        // 只有声明了采集进度的来源才有覆盖截止时间；不能把搜索命中的最近一条当成采集进度。
        val coverage = result.opt("coverageUntil") as? String
        if (this != screen) return SourceStatus(coverageUntil = coverage)
        val reason = when {
            result.optString("notice") == AskScreenToolsCore.PRIVACY_NOTICE -> ClosedReason.privacy_off
            result.has("notice") -> ClosedReason.disabled
            result.rows("gaps").any { it.optString("code") == GapCode.USAGE_ACCESS_MISSING } ->
                ClosedReason.no_permission
            else -> null
        }
        return SourceStatus(reason, coverage)
    }

    private fun excerpts(result: Obj, found: List<AskSource>, sources: MutableList<AskSource>, rows: Arr) {
        var added = 0
        for (row in result.rows("results")) {
            val source = found.getOrNull(row.optInt("ref") - 1) ?: continue
            if (source.quote.isBlank() || sources.any { it.kind == source.kind && it.id == source.id }) continue
            val excerpt = evidenceRow(source, sources.size + 1, row.optString("time"))
            for (field in listOf("summary", "status", "dueText", "starred")) {
                if (!row.isNull(field)) excerpt.put(field, row.optString(field).take(160))
            }
            rows.put(excerpt)
            sources.add(source)
            if (++added == 2) break
        }
    }

    companion object {
        internal val initial = listOf(screen) + entries.filter { it != screen }
        internal val supplement = listOf(screen, lines, events)
        internal val screenHints = listOf("屏幕", "手机", "App", "应用", "用了多久", "玩了多久", "刷", "播放", "听了什么")
        internal val timeHints = listOf("几点", "什么时候", "先后", "哪个时段", "什么时间")
    }
}

internal data class EvidenceQuery(
    val question: String, val filters: String, val words: List<String>, val screenRange: Obj,
    val zone: TimeZone, val matchesApp: suspend (String, Long, Long) -> Boolean,
)

internal enum class ClosedReason { disabled, privacy_off, no_permission }
internal data class SourceStatus(val reason: ClosedReason? = null, val coverageUntil: String? = null) {
    val enabled get() = reason == null
}

internal fun Obj.rows(key: String): List<Obj> {
    val array = optJSONArray(key) ?: return emptyList()
    return List(array.length(), array::getJSONObject)
}

internal fun evidenceRow(source: AskSource, ref: Int, time: String) = Obj().put("ref", ref)
    .put("type", source.kind).put("time", time).put("title", source.title.take(120)).put("quote", source.quote.take(450))
