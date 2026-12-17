package app.resound.ask.core

import app.resound.digest.ItemStatus
import app.resound.digest.core.DigestPrompt
import app.resound.ask.*
import app.resound.context.PlaceAt
import app.resound.net.Arr as JSONArray
import app.resound.net.Obj as JSONObject
import kotlinx.datetime.TimeZone

/** 数据库、FTS 分词和本地向量推理由平台实现。JSON 行字段沿用旧 SQL 投影。 */
interface AskToolStore {
    suspend fun read(query: AskToolsCore.Query): List<String>
    suspend fun visitTitles(query: AskToolsCore.Query, accept: (time: Long, title: String, marked: Long?, id: Long) -> Unit)
    fun terms(words: List<String>): List<String>
    suspend fun noteMatches(words: List<String>): List<Long> = emptyList()
    suspend fun semantic(names: List<String>, args: String, text: String, stays: List<PlaceAt>?): Map<String, List<Pair<Long, Double>>>
    fun merge(keyword: List<Long>, semantic: List<Long>): List<Long>
    suspend fun findThings(args: String, sources: MutableList<AskSource>): String
}
class AskToolsCore(private val store: AskToolStore, spec: String, private val zone: TimeZone) {
    private val spec = JSONObject(spec)
    fun query(name: String, input: String, ids: List<Long>? = null, stays: List<PlaceAt>? = null): Query = query(name, JSONObject(input), ids, stays)
    suspend fun execute(name: String, args: String, sources: MutableList<AskSource>, stays: List<PlaceAt>? = null): String = execute(name, JSONObject(args), sources, stays).toString()
    private suspend fun read(query: Query) = store.read(query).map(::JSONObject)
    data class Query(val sql: String, val args: List<Any>, val kind: String)
    internal enum class Projection { Details, Sample, Count, Titles }
    internal fun query(name: String, input: JSONObject, ids: List<Long>? = null, stays: List<PlaceAt>? = null,
        forCatalog: Boolean = false, projection: Projection = Projection.Details, extraMatches: List<Long> = emptyList(), noteIds: List<Long> = emptyList()): Query {
        require(name in setOf("search_lines", "search_events", "list_items", "get_day"))
        val s = spec.getJSONObject(name)
        val allowed = when (name) {
            "search_lines" -> setOf("keywords", "from", "to", "speaker")
            "search_events" -> setOf("keywords", "from", "to", "starred_only", "speaker", "cursor", "time_basis")
            "list_items" -> setOf("keywords", "category", "status", "from", "to")
            else -> setOf("date")
        }
        require(input.keys().asSequence().all { it in allowed })
        if (name == "search_lines") require(input.has("keywords"))
        val a = if (name == "get_day") {
            val date = input.getString("date"); require(date.length == 10)
            JSONObject().put("from", date).put("to", date)
        } else input
        val where = mutableListOf(s.getString("where")); val args = mutableListOf<Any>()
        if (a.has("starred_only")) require(a.opt("starred_only") is Boolean)
        val starredOnly = a.optBoolean("starred_only", false)
        if (starredOnly) where += "e.starred = 1"
        val markingTime = a.optString("time_basis","event") == "marked"
        require(a.optString("time_basis","event") in setOf("event","marked"))
        if (markingTime) where += "e.starred = 1"
        val eventCursor = forCatalog && a.optString("time_basis") == "event"
        val cursorTime = if (eventCursor) "e.startAt" else "e.starredAt"
        if (a.has("cursor")) {
            require(starredOnly && (a.optJSONArray("keywords")?.length() ?: 0) == 0)
            val parts = a.getString("cursor").split('/')
            require(parts.size == 2)
            if (parts[0].isEmpty()) where += "($cursorTime IS NULL AND e.id < ?)"
            else {
                where += "($cursorTime IS NULL OR $cursorTime < ? OR ($cursorTime = ? AND e.id < ?))"
                val markedAt = parts[0].toLong()
                args.addAll(listOf(markedAt,markedAt))
            }
            args += parts[1].toLong()
        }
        if (name == "list_items") where += "i.deleted = 0 AND i.mergedInto IS NULL"
        if (name == "list_items" && (a.has("from") || a.has("to"))) {
            // 手动事项按创建时间，事件事项跟随父事件的区间。两路都先走各自的时间索引。
            val filters = listOf("from", "to").filter { a.has(it) && !a.isNull(it) }
            val times = filters.map { AskTime.timestamp(a.getString(it), it == "to", zone) }
            val standalone = filters.joinToString("") { if (it == "from") " AND x.createdAt>=?" else " AND x.createdAt<?" }
            val linked = filters.joinToString("") { if (it == "from")
                " AND p.startAt>=?-COALESCE((SELECT duration FROM history_bounds WHERE source='memory_events'),1e25) AND (p.endAt>? OR p.startAt>=?)"
                else " AND p.startAt<?" }
            where += """i.id IN (SELECT x.id FROM memory_items x INDEXED BY index_memory_items_createdAt WHERE x.eventId IS NULL $standalone
                UNION ALL SELECT x.id FROM memory_events p CROSS JOIN memory_items x ON x.eventId=p.id WHERE p.deleted=0 $linked)"""
            args.addAll(times)
            filters.zip(times).forEach { (field, at) -> repeat(if (field == "from") 3 else 1) { args += at } }
        }
        for ((field, op) in listOf("from" to ">=", "to" to "<")) if (name != "list_items" && a.has(field) && !a.isNull(field)) {
            val at = timestamp(a.getString(field), field == "to", zone)
            val interval = when (name) { "search_lines" -> "transcript_lines" to "l"; "search_events" -> "memory_events" to "e"; else -> null }
            if (markingTime) {
                where += "e.starredAt$op?"
                args += at
            } else if (field == "from" && interval != null) {
                val (table, alias) = interval
                where += "$alias.startAt >= ? - COALESCE((SELECT duration FROM history_bounds WHERE source='$table'),1e25) AND ($alias.endAt > ? OR $alias.startAt >= ?)"
                args.addAll(listOf(at, at, at))
            } else {
                where += s.getString("time") + op + "?"
                args += at
            }
        }
        if (a.has("from") && !a.isNull("from") && a.has("to") && !a.isNull("to"))
            require(timestamp(a.getString("from"), false, zone) < timestamp(a.getString("to"), true, zone))
        val keywords = if (a.has("keywords")) a.getJSONArray("keywords") else JSONArray()
        require(keywords.length() <= 8)
        val words = (0 until keywords.length()).map { keywords.getString(it).trim().also { word ->
            require(word.isNotBlank() && word.length <= 80)
        } }
        val fts = when (name) { "search_lines" -> "lines_fts"; "list_items" -> "items_fts"; else -> "events_fts" }
        val prefix = when (name) { "search_lines" -> "l"; "list_items" -> "i"; else -> "e" }
        if (stays != null) {
            require(name in setOf("search_lines", "search_events"))
            val valid = stays.filter { it.start < it.end }
            if (valid.isEmpty()) where += "0" else {
                // 只有本地 Long 时间戳进入 VALUES，模型字符串仍全部绑定；避免长时间范围的绑定数/OR 深度上限。
                val spans = valid.joinToString { "(${it.start},${it.end})" }
                where += "EXISTS (SELECT 1 FROM (VALUES $spans) WHERE $prefix.startAt < column2 AND $prefix.endAt > column1)"
            }
        }
        if (words.isNotEmpty()) {
            val single = if (name == "search_lines" && a.has("from") && a.has("to"))
                words.filter { it.length == 1 && it[0] in '㐀'..'鿿' } else emptyList()
            val terms = store.terms(words - single.toSet())
            val alternatives = terms.map { "$prefix.id IN (SELECT rowid FROM $fts WHERE $fts MATCH ?)" } +
                single.map { "instr(l.text, ?) > 0" } +
                listOfNotNull(noteIds.takeIf { it.isNotEmpty() }?.let { "$prefix.id IN (${it.joinToString()})" }) +
                listOfNotNull(extraMatches.takeIf { it.isNotEmpty() }?.let { "$prefix.id IN (${it.joinToString { "?" }})" })
            where += if (alternatives.isEmpty()) "0" else alternatives.joinToString(" OR ", "(", ")")
            args.addAll(terms)
            args.addAll(single)
            args.addAll(extraMatches)
        }
        if (ids != null) {
            if (ids.isEmpty()) where += "0" else {
                where += "$prefix.id IN (${ids.joinToString { "?" }})"; args.addAll(ids)
            }
        }
        for (field in listOf("speaker", "category", "status")) if (a.has(field) && !a.isNull(field)) {
            val value = a.getString(field); require(value.length in 1..80)
            if (field == "category") require(value in DigestPrompt.CATEGORIES)
            if (field == "status") require(value in ItemStatus.entries.map { it.name })
            if (field == "speaker" && forCatalog) {
                val line = if (name == "search_events") "sl" else "l"
                val match = "($line.speakerName=? OR $line.speakerTag=? OR $line.speakerPersonId=(SELECT id FROM voiceprint_people WHERE name=?))"
                where += if (name == "search_events") "EXISTS (SELECT 1 FROM transcript_lines sl WHERE sl.eventId=e.id AND $match)" else match
                args.addAll(listOf(value,value,value))
                continue
            }
            if (field == "speaker" && name == "search_events") {
                where += "EXISTS (SELECT 1 FROM transcript_lines sl WHERE sl.eventId=e.id AND (sl.speakerName=? OR sl.speakerTag=?))"
                args.addAll(listOf(value,value))
                continue
            }
            val columns = s.optJSONArray(field)?.let { c -> (0 until c.length()).map { c.getString(it) } }
                ?: listOf(s.getString(field))
            where += columns.joinToString(" OR ", "(", ")") { "$it=?" }; columns.forEach { args += value }
        }
        val order = if ((starredOnly || forCatalog && markingTime) && words.isEmpty() && !eventCursor) "e.starredAt" else s.getString("time")
        val table = s.getString("table").let {
            if (forCatalog || a.has("from") || a.has("to")) it.removeSuffix(" NOT INDEXED") else it
        }
        val endField = if (forCatalog && name in setOf("search_lines","search_events","get_day"))
            ", $prefix.endAt AS endMillis" else ""
        if (forCatalog && !a.has("from") && !a.has("to") && name in setOf("search_events","search_lines")) {
            where += "$prefix.startAt >= -9223372036854775808"
        }
        val selection = when (projection) {
            Projection.Count -> "COUNT(*) AS matchedCount"
            Projection.Titles -> s.getString("time") + " AS at, " + when (name) {
                "search_events" -> "e.title,e.starredAt"
                "list_items" -> "substr(i.content,1,120),NULL"
                else -> "substr(l.text,1,120),NULL"
            } + ", $prefix.id"
            Projection.Sample -> "$prefix.id, ${s.getString("time")} AS at, " + when (name) {
                "search_events" -> "e.title"
                "list_items" -> "i.category"
                else -> "COALESCE(l.speakerName,l.speakerTag,'某人')"
            } + " AS title, '' AS quote"
            Projection.Details -> s.getString("select") + endField + if (name == "search_lines") ", l.voiceInputJson" else ""
        }
        val tail = when (projection) {
            Projection.Details -> " ORDER BY $order DESC, $prefix.id DESC LIMIT 41"
            Projection.Titles -> " ORDER BY at DESC, $prefix.id DESC"
            Projection.Sample -> " ORDER BY $order DESC, $prefix.id DESC LIMIT 1"
            else -> ""
        }
        return Query("SELECT $selection FROM $table WHERE ${where.joinToString(" AND ")}$tail", args, s.getString("kind"))
    }

    private fun withoutKeywords(args: JSONObject) = JSONObject(args.toString()).apply { remove("keywords") }

    private suspend fun semantic(names: List<String>, args: JSONObject, text: String, stays: List<PlaceAt>? = null) =
        store.semantic(names, args.toString(), text, stays)

    internal suspend fun execute(name: String, args: JSONObject, sources: MutableList<AskSource>): JSONObject =
        execute(name, args, sources, null)

    internal suspend fun execute(name: String, args: JSONObject, sources: MutableList<AskSource>, stays: List<PlaceAt>?, forCatalog: Boolean = false, stats: Boolean = false): JSONObject {
        if (name == "find_things") return JSONObject(store.findThings(args.toString(), sources))
        val rows: List<JSONObject>
        var truncated = false
        val metadata = JSONObject()
        val allHistory = !args.has("from") && !args.has("to")
        if (name == "semantic_search") {
            require(args.keys().asSequence().all { it in setOf("query", "from", "to") })
            val text = args.getString("query").trim(); require(text.length in 1..1000)
            val filters = JSONObject(args.toString()).apply { remove("query") }
            // 提前校验日期，即使模型没有就绪也不能吞掉错误参数。
            query("search_events", filters)
            val hits = semantic(listOf("search_events", "list_items"), filters, text)
            val ranked = hits.flatMap { (tool, ids) -> ids.map { Triple(tool, it.first, it.second) } }
                .sortedByDescending { it.third }
            val top = if (forCatalog) ranked else ranked.take(10)
            val found = top.groupBy { it.first }.flatMap { (tool, values) ->
                read(query(tool, filters, values.map { it.second }, forCatalog = forCatalog)).map { (tool to it.getLong("id")) to it }
            }.toMap()
            val matched = top.mapNotNull { found[it.first to it.second] }
            rows = if (forCatalog && allHistory) matched.sortedByDescending { it.getLong("at") } else matched
            if (forCatalog) metadata.put("matchedCount", matched.size)
            truncated = !forCatalog && ranked.size > 10
        } else {
            val words = args.optJSONArray("keywords")
            val hybrid = name in setOf("search_events", "list_items") && words != null && words.length() > 0
            val semanticIds = if (hybrid) {
                val text = (0 until words!!.length()).joinToString(" ") { words.getString(it) }
                semantic(listOf(name), args, text, stays)[name].orEmpty().map { it.first }.distinct()
            } else emptyList()
            val chronological = forCatalog && allHistory
            // 纪要里的关键词只增加事件候选，仍走同一组时间、人物、删除和翻页条件。
            val notes = if (hybrid && name == "search_events") {
                require(words!!.length() <= 8)
                store.noteMatches(List(words.length()) { words.getString(it).trim().also { word -> require(word.length in 1..80) } })
            } else emptyList()
            val query = query(name, args, stays = stays, forCatalog = forCatalog,
                projection = if (stats) Projection.Sample else Projection.Details,
                extraMatches = if (chronological) semanticIds else emptyList(), noteIds = notes)
            val keyword = read(query)
            if (hybrid && !chronological) {
                val first = keyword.take(20)
                val ids = store.merge(first.map { it.getLong("id") }, semanticIds)
                val found = (first + read(query(name, withoutKeywords(args), semanticIds, stays, forCatalog))).associateBy { it.getLong("id") }
                rows = ids.mapNotNull { found[it] }
                truncated = (keyword.map { it.getLong("id") } + semanticIds).distinct().size > rows.size
            } else {
                rows = keyword.take(40)
                truncated = keyword.size > 40
            }
            if (forCatalog) {
                val conditions = JSONObject(args.toString()).apply { remove("cursor") }
                val total = if (!stats && !truncated && !args.has("cursor")) rows.size.toLong() else
                    read(query(name, conditions, stays = stays, forCatalog = true,
                        projection = Projection.Count, extraMatches = semanticIds, noteIds = notes)).single().getLong("matchedCount")
                metadata.put("matchedCount", total)
                val starredList = name == "search_events" && args.optBoolean("starred_only") && (words?.length() ?: 0) == 0
                if (stats || starredList) {
                    val titles = JSONArray()
                    val days = JSONObject()
                    val marked = args.optString("time_basis") == "marked"
                    val grouped = stats && name == "search_events" && (args.optBoolean("starred_only") || marked)
                    val listing = query(name, args, stays = stays, forCatalog = true, projection = Projection.Titles, noteIds = notes)
                    store.visitTitles(listing) { at, title, markedAt, id ->
                        val time = AskTime.format(at,zone)
                        titles.put(JSONObject().put("title",title).put("time",time)
                            .put("id", id)
                            .put("starred_time",markedAt?.let { AskTime.format(it,zone) }))
                        if (grouped) {
                            val day = if (marked) markedAt?.let { AskTime.format(it,zone).take(10) } ?: "unknown" else time.take(10)
                            days.put(day,days.optLong(day) + 1)
                        }
                    }
                    metadata.put("list",titles)
                    if (grouped) metadata.put("byDay",days)
                }
            }
        }
        val results = JSONArray()
        var resultLength = if (forCatalog) 0 else JSONObject().put("results", results).put("truncated", false).toString().length
        for (row in rows) {
            // 即使旧正文里有大量转义字符，单条重点也应能放入空页，供调用方继续翻页。
            if (!forCatalog && name == "search_events" && args.optBoolean("starred_only") && row.toString().length > 5000) {
                for (field in listOf("title","quote","summary","points","people")) {
                    (row.opt(field) as? String)?.let { row.put(field,it.take(140)) }
                }
            }
            val source = AskSource(row.getString("kind"), row.getLong("id"), row.getLong("at"), row.getString("title"), row.getString("quote"))
            val existing = sources.indexOf(source)
            row.put("ref", if (existing >= 0) existing + 1 else sources.size + 1)
                .put("time", AskTime.format(source.at, zone))
            if (!forCatalog) {
                resultLength += row.toString().length + if (results.length() == 0) 0 else 1
                if (resultLength > 6000) {
                    truncated = true
                    break
                }
            }
            results.put(row)
            if (existing < 0) sources += source
        }
        return metadata.put("results", results).put("truncated", truncated)
    }

    companion object {
        fun timestamp(value: String, end: Boolean, zone: TimeZone) = AskTime.timestamp(value, end, zone)
    }
}
