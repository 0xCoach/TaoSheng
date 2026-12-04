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
    val fixed = rows.sumOf { it.toString().length.toLong() + 1 }
    val share = (available - fixed).coerceAtLeast(0) / rows.size
    val cap = (900 / rows.size).coerceAtLeast(1)
    for ((i, row) in rows.withIndex()) {
        val quote = quotes[i] ?: continue
        if (quote.isBlank()) continue
        // 序列化前缀的长度单调。保留最多 24 字的既有下限，其余用二分查找。
        var high = minOf(quote.length, cap)
        val capped = quote.take(high)
        if (Obj().put("quote", capped).toString().length <= share) {
            row.put("quote", capped)
            continue
        }
        var low = minOf(high, 24)
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (Obj().put("quote", quote.take(mid)).toString().length <= share) low = mid else high = mid - 1
        }
        row.put("quote", quote.take(low))
    }
}

/** 清单覆盖整个时间范围，篇幅预算包含转义与分隔符。 */
private fun Obj.listTime(refTime: (Int) -> Long?): Long? {
    val value = opt("time") ?: opt("start") ?: opt("night") ?: optJSONArray("dates")?.optString(0) ?: opt("lastSeen")
        ?: return if (has("ref")) refTime(optInt("ref")) else null
    if (value !is String) return null
    return value.takeIf(String::isNotBlank)?.let { AskTime.timestamp(it,false,TimeZone.UTC) }
}

internal fun fitSourceList(block: Obj, budget: Int, refTime: (Int) -> String? = { null }) {
    val list = block.getJSONArray("list")
    if (list.length() == 0) return
    if (budget <= 0) {
        block.put("list", Arr()).put("listComplete", false)
        return
    }
    val sizes = LongArray(list.length()) { list.get(it).toString().length.toLong() + 1 }
    val total = 1 + sizes.sum()
    if (total <= budget) return
    val available = budget - if (block.optBoolean("listComplete")) 1 else 0
    block.put("listComplete", false)
    val indices = sizes.indices.filter { sizes[it] + 1 <= available }
    val timesByRef = mutableMapOf<Int, Long?>()
    fun lookupTime(ref: Int): Long? {
        if (ref !in timesByRef) {
            timesByRef[ref] = refTime(ref)?.takeIf(String::isNotBlank)?.let { AskTime.timestamp(it, false, TimeZone.UTC) }
        }
        return timesByRef[ref]
    }
    val times = indices.map { list.getJSONObject(it).listTime(::lookupTime) }
    val slots = indices.indices.toList()
    val weight = indices.sumOf { sizes[it] }
    var count = if (weight == 0L) 0 else ((available - 1L) * indices.size / weight)
        .coerceIn(1, indices.size.toLong()).toInt()
    while (count > 0) {
        val selected = slots.evenlySpaced(count) { times[it] }.map(indices::get)
        val length = 1 + selected.sumOf { sizes[it] }
        if (length <= available) {
            block.put("list", Arr(selected.map(list::get)))
            return
        }
        // 参差的标题长度会改变取样总长；每次至少减少四分之一，最多 O(log n) 次扫描。
        count = minOf((count * 3L / 4).toInt(), (count.toLong() * available / length).toInt())
    }
    block.put("list", Arr())
}

/** 每个目标时刻选最近的可用记录，保证不重复。时间相同或缺失时按序号均分。 */
fun <T> List<T>.evenlySpaced(limit: Int, time: (T) -> Long?): List<T> {
    require(limit >= 0)
    if (size <= limit) return this
    if (limit == 0) return emptyList()
    if (this !is RandomAccess) return toMutableList().evenlySpaced(limit, time)
    val start = time(first())
    val end = time(last())
    if (start == null || end == null || start == end) return List(limit) { i ->
        get(if (limit == 1) lastIndex / 2 else (i.toLong() * lastIndex / (limit - 1)).toInt())
    }
    // 使用相对距离；Double 可容纳整个 Long 时间域乘以样本序号。
    val span = end.toDouble() - start.toDouble()
    fun offset(index: Int) = time(get(index))?.toDouble()?.minus(start.toDouble()) ?: span * index / lastIndex
    var chosen = -1
    return List(limit) { i ->
        val target = if (limit == 1) span / 2 else span * i / (limit - 1)
        val last = lastIndex - (limit - 1 - i)
        chosen = when {
            limit > 1 && i == 0 -> 0
            limit > 1 && i == limit - 1 -> lastIndex
            else -> {
                var index = chosen + 1
                var distance = kotlin.math.abs(offset(index) - target)
                while (index < last) {
                    val next = kotlin.math.abs(offset(index + 1) - target)
                    if (next > distance) break
                    index++
                    distance = next
                }
                index
            }
        }
        get(chosen)
    }
}
