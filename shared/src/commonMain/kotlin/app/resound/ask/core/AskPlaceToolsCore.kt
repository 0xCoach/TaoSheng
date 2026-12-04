package app.resound.ask.core
import app.resound.ask.*
import app.resound.context.PlaceAt
import app.resound.net.Arr as JSONArray
import app.resound.net.Obj as JSONObject
import kotlinx.datetime.TimeZone

/** 地点解析在挂起层完成；SQL、截断和 ref 分配继续共用原工具。 */
class AskPlaceToolsCore(
    private val tools: AskToolsCore,
    private val enabled: () -> Boolean,
    private val staysAt: suspend (String, Long, Long) -> List<PlaceAt>,
    private val placesDuring: suspend (Long, Long) -> List<PlaceAt>,
    private val zone: TimeZone,
) {
    suspend fun execute(name: String, args: String, sources: MutableList<AskSource>, forCatalog: Boolean = false): String =
        executeJson(name, JSONObject(args), sources, forCatalog).toString()
    private suspend fun executeJson(name: String, args: JSONObject, sources: MutableList<AskSource>, forCatalog: Boolean): JSONObject {
        val stats = forCatalog && args.remove("mode") == "stats"
        // find_things 原有的 place 表示物品位置，不是足迹地点。
        if (name !in setOf("search_events", "search_lines") || !args.has("place") || args.isNull("place")) {
            val original = JSONObject(args.toString())
            if (name in setOf("search_events", "search_lines")) original.remove("place")
            return tools.execute(name, original, sources, null, forCatalog, stats)
        }
        val place = (args.opt("place") as? String)?.trim()
        require(place != null && place.length in 1..80)
        val filters = JSONObject(args.toString()).apply { remove("place") }
        tools.query(name, filters) // 足迹关闭/未找到时也不能吞掉日期、关键词等参数错误。
        if (!enabled() && forCatalog) return JSONObject().put("results", JSONArray()).put("reason", MissingReason.disabled.name)
            .put("notice", FOOTPRINTS_DISABLED_NOTICE)
        if (!enabled()) return tools.execute(name, filters, sources, null, forCatalog, stats)
            .put("notice", FOOTPRINTS_DISABLED_NOTICE)
            .put("unavailable", MissingEvidence("place", MissingReason.disabled).row())
        val from = filters.opt("from").takeIf { it is String }?.let { AskTime.timestamp(it as String, false, zone) } ?: Long.MIN_VALUE
        val to = filters.opt("to").takeIf { it is String }?.let { AskTime.timestamp(it as String, true, zone) } ?: Long.MAX_VALUE
        fun clipped(stays: List<PlaceAt>) = stays.mapNotNull {
            val start = maxOf(from, it.start)
            val end = minOf(to, it.end)
            if (start < end) it.copy(start = start, end = end) else null
        }
        val direct = clipped(staysAt(place, from, to)).filter {
            it.name.equals(place, true) || (place == "家" && it.home)
        }
        if (direct.isNotEmpty()) return tools.execute(name, filters, sources, direct, forCatalog, stats)

        val available = clipped(placesDuring(from, to))
        val names = available.map { it.name }.distinct()
        val matches = if (place == "家") emptyList() else names.filter { candidate ->
            var pos = 0
            place.all { ch ->
                val index = candidate.indexOf(ch, pos, ignoreCase = true)
                if (index >= 0) pos = index + 1
                index >= 0
            }
        }
        if (matches.size == 1) {
            val actual = matches.single()
            return tools.execute(name, filters, sources, available.filter { it.name == actual }, forCatalog, stats)
                .put("matchedPlace",actual)
        }
        val candidates = matches.ifEmpty { names }.take(10)
        return JSONObject().put("results", JSONArray()).put("truncated", false)
            .put("notice", "没找到：足迹里没有叫 $place 的地方（所查时间范围内）。" +
                if (candidates.isEmpty()) "这段时间没有可用的停留地点。" else "候选地点：${candidates.joinToString("、")}。")
            .put("places", JSONArray(candidates))
            .put("unavailable", MissingEvidence("place", MissingReason.not_found).row())
    }
}

