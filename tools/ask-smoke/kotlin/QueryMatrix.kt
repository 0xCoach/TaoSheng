package app.resound.smoke

import app.resound.ask.core.*
import app.resound.net.Arr
import app.resound.net.NetStreamReply
import app.resound.net.Obj
import java.time.LocalDate

/** 固定计划只提供查询参数，实际执行统一查询、续页、资料裁剪和引用分配。 */
internal suspend fun queryMatrix(
    catalog: AskSourceCatalog, reader: AskPrefetchCore, today: LocalDate, first: LocalDate,
    phase: (String) -> Unit = {}, record: (String, Double) -> Unit = { _, _ -> },
) {
    val slow = mutableListOf<String>()
    suspend fun timed(label: String, query: suspend () -> Unit) {
        phase(label)
        val start = System.nanoTime()
        query()
        val ms = (System.nanoTime() - start) / 1e6
        record(label, ms)
        if (ms > 5000) slow += "$label ${ms.toInt()} ms"
    }
    for (question in listOf("最近怎么样", "这周忙了些什么", "今天", "最近两周", "标记的重点")) {
        timed("预查/$question") { reader.read(question, null) }
    }
    timed("旧预查/重点标题续页") {
        // 以实际目录页提供旧预查协议的数据，使 appendStarredTitles 也在同一个库上续读。
        val legacy = AskPrefetchCore({ name, raw, refs ->
            if (name != AskDataSource.events.tool) Obj().put("results", Arr()).toString() else {
                val args = Obj().put("source", "events").put("starred_only", true).put("limit", 1)
                    .put("cursor", Obj(raw).opt("cursor"))
                val page = catalog.execute(args, refs)
                val rows = page.getJSONArray("results")
                val records = (0 until rows.length()).map(rows::getJSONObject).filter { it.has("ref") }
                for (row in records) {
                    val marked = (row.opt("starred_time") as? String)?.let { AskTime.timestamp(it, false, catalog.zone) }
                    row.put("at", refs[row.getInt("ref") - 1].at).put("starred_at", marked ?: Obj.NULL)
                }
                Obj().put("results", Arr(records)).put("matchedCount", page.optLong("total"))
                    .put("nextCursor", page.opt("nextCursor")).toString()
            }
        }) { kotlinx.datetime.LocalDate.parse(today.toString()) }
        legacy.read("重点", null)
    }
    val ranges = mapOf("不限" to AskRange(null, null), "今天" to AskRange(today.toString(), today.toString()),
        "一天" to AskRange(today.minusDays(1).toString(), today.minusDays(1).toString()),
        "最近一周" to AskRange(today.minusDays(6).toString(), today.toString()),
        "两周" to AskRange(today.minusDays(13).toString(), today.toString()),
        "本月" to AskRange(today.withDayOfMonth(1).toString(), today.toString()),
        "全部历史" to AskRange(first.toString(), today.toString()))
    val keywords = listOf(emptyList(), listOf("会议"), listOf("会议", "记录"))
    val definitions = catalog.definitions()
    for (provider in catalog.providers) {
        val id = provider.info.id
        val filters = mutableListOf("无筛选" to Obj())
        for (filter in provider.info.filters) {
            val values = when {
                filter.type == AskFilterType.Flag -> listOf(true, false)
                filter.choices.isNotEmpty() -> filter.choices
                else -> listOf("合成")
            }
            for (value in values) filters += "${filter.name}=$value" to Obj().put(filter.name, value)
        }
        for ((window, range) in ranges) for ((filter, args) in filters)
            for (words in keywords) for (mode in listOf("details", "stats")) {
                val query = range.fields().put("source", id).put("mode", mode).put("keywords", Arr(words)).put("filters", args)
                val plan = Obj().put("needsLookup", true).put("followUp", false).put("queries", Arr(listOf(query)))
                timed("$id/$mode/$window/${words.size}词/$filter") {
                    var calls = 0
                    var executed = false
                    val engine = AskEngineCore(AskModel { _, _, _, _ ->
                        AskReply(NetStreamReply(if (calls++ == 0) plan.toString() else "已查阅[^1]", emptyList(), null))
                    }, definitions, { name, raw, refs -> catalog.executeTool(name, Obj(raw), refs).toString() },
                        { _, _ -> }, prefetch = reader::read, reader = reader, observeQuestion = { trace ->
                            val round = trace.getJSONArray("rounds").getJSONObject(0)
                            val actual = round.getJSONArray("queries").getJSONObject(0).getJSONObject("query")
                            executed = actual.getString("source") == id && actual.getJSONObject("filters").toString() == args.toString() &&
                                actual.getString("mode") == (if (words.isEmpty()) mode else "details")
                        })
                    engine.answer("", emptyList(), "检索", {})
                    check(executed) { "固定计划未执行：$query" }
                }
            }
    }
    check(slow.isEmpty()) { "超过五秒：" + slow.joinToString() }
}
