package app.resound.ask.core

import app.resound.net.Arr
import app.resound.net.Obj
import kotlinx.datetime.TimeZone

private val namedGroups = setOf("groups", "eventCounts", "byReasonMs", "bySkill")
private val linkedIds = setOf("conversationId","eventId","lineId","sourceLineId")

/** 只转换资料副本。数据库主键、毫秒和完整出处仍由 AskSource 保存。 */
internal fun materialFields(fields: Obj, zone: TimeZone, editable: Boolean = false): Obj {
    fun clean(value: Any): Any? = when (value) {
        Obj.NULL -> null
        is String -> value.takeIf { it.isNotBlank() }
        is Obj -> materialFields(value, zone).takeIf { it.length() > 0 }
        is Arr -> Arr((0 until value.length()).mapNotNull { clean(value.get(it)) }).takeIf { it.length() > 0 }
        else -> value
    }
    val result = Obj()
    for (key in fields.keys()) {
        if (key in namedGroups && fields.optJSONObject(key) != null) {
            val groups = fields.getJSONObject(key)
            val values = Obj()
            for (name in groups.keys()) clean(groups.get(name))?.let { values.put(name,it) }
            if (values.length() > 0) result.put(key,values)
            continue
        }
        if (fields.isNull(key) || (key == "id" && !editable) || key in linkedIds) continue
        val value = fields.get(key)
        when (key) {
            "at" -> if (fields.isNull("time") || fields.optString("time").isBlank()) result.put("time", AskTime.format(fields.getLong(key), zone))
            "starred_at" -> result.put("starred_time", AskTime.format(fields.getLong(key), zone))
            "missingNights", "registeredSpeakers" -> result.put(key,value)
            "points", "people" -> {
                val array = if (value is String) runCatching { Arr(value) }.getOrNull() else value
                result.put(key, array?.let(::clean))
            }
            "startMillis", "endMillis" -> result.put(if (key == "startMillis") "start" else "end", AskTime.format(fields.getLong(key), zone))
            "from", "arrival", "onset" -> result.put("start", clean(value))
            "to", "until", "departure", "wake" -> result.put("end", clean(value))
            else -> clean(value)?.let { result.put(key, it) }
        }
    }
    if (fields.has("endMillis") && result.has("time") && !result.has("start")) result.put("start",result.getString("time"))
    return result
}

/** 单条最多 900 字；多条先均分 900 字，再按序列化后的剩余空间等分。
 * 逐条计算转义开销，保证长摘录不会挤掉后面本可放下的明细。 */
internal fun fitQuotes(rows: List<Obj>, available: Int) {
    if (rows.isEmpty()) return
    val quotes = rows.map { it.remove("quote") as? String }
    val fixed = rows.sumOf { it.toString().length + 1 }
    val share = (available - fixed).coerceAtLeast(0) / rows.size
    for ((row, quote) in rows.zip(quotes)) {
        if (quote.isNullOrBlank()) continue
        var excerpt = quote.take((900 / rows.size).coerceAtLeast(1))
        while (excerpt.isNotEmpty()) {
            val size = Obj().put("quote", excerpt).toString().length
            if (size <= share) break
            excerpt = excerpt.take(minOf(excerpt.length - 1, (excerpt.length.toLong() * share / size).toInt()))
        }
        // 固定字段本身超预算时，让调用方分页，已展示的行仍保留可读摘录。
        val floor = minOf(24, (900 / rows.size).coerceAtLeast(1), quote.length)
        row.put("quote", if (excerpt.length < floor) quote.take(floor) else excerpt)
    }
}

/** 清单覆盖整个时间范围，篇幅预算包含转义与分隔符。 */
private fun Obj.listTime(): Long? {
    val value = (opt("time") ?: opt("start") ?: opt("night") ?: optJSONArray("dates")?.optString(0) ?: opt("lastSeen")) as? String ?: return null
    return AskTime.timestamp(value,false,TimeZone.UTC)
}

internal fun fitSourceList(block: Obj, budget: Int) {
    val list = block.getJSONArray("list")
    if (list.toString().length <= budget) return
    val sizes = List(list.length()) { list.get(it).toString().length + 1 }
    var count = minOf(sizes.size, (budget.coerceAtLeast(0) / (sizes.minOrNull() ?: 1)))
    val indices = sizes.indices.toList()
    val times = indices.map { list.getJSONObject(it).listTime() }
    while (count > 0) {
        val selection = indices.evenlySpaced(count) { times[it] }
        val length = 1 + selection.sumOf { sizes[it] }
        if (length <= budget) {
            block.put("list",Arr(selection.map(list::get))).put("listComplete",false)
            return
        }
        count = minOf(count - 1,(count.toLong() * budget / length).toInt())
    }
    block.put("list",Arr()).put("listComplete",false)
}

/** 每个目标时刻选最近的可用记录，保证不重复。时间相同或缺失时按序号均分。 */
fun <T> List<T>.evenlySpaced(limit: Int, time: (T) -> Long?): List<T> {
    require(limit >= 0)
    if (size <= limit) return this
    if (limit == 0) return emptyList()
    val start = time(first())
    val end = time(last())
    if (start == null || end == null || start == end) return List(limit) { i ->
        get(if (limit == 1) lastIndex / 2 else (i.toLong() * lastIndex / (limit - 1)).toInt())
    }
    val direction = if (start < end) 1 else -1
    val span = (end - start) * direction
    fun offset(index: Int) = time(get(index))?.let { (it - start) * direction } ?: span * index / lastIndex
    var chosen = -1
    return List(limit) { i ->
        val target = if (limit == 1) span / 2 else span * i / (limit - 1)
        val last = lastIndex - (limit - 1 - i)
        // 时间单调，跨过与目标等距的旧候选，给后一目标保留至少一条记录。
        chosen++
        while (chosen < last && kotlin.math.abs(offset(chosen + 1) - target) <= kotlin.math.abs(offset(chosen) - target)) chosen++
        if (limit > 1 && i == 0) chosen = 0
        if (limit > 1 && i == limit - 1) chosen = lastIndex
        get(chosen)
    }
}
