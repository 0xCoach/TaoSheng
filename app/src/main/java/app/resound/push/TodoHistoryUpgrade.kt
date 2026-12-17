package app.resound.push

import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

/** 旧日回执随首次读取逐日升级。固定旧规则的截止日，避免晚读取的日期继续滚动。 */
internal const val TODO_HISTORY = "todoHistory"

internal fun PushSyncState.todoHistoryDate(today: LocalDate): LocalDate =
    publicationDate(json.opt("todoHistoryDate")) ?: today.also { json.put("todoHistoryDate", it.toString()) }

/** 仅用于重现旧版的选取范围，标星事件的关联项当时就一直保留。 */
internal fun PushSnapshot.beforeTodoHistory(s: PushSubscription, reference: LocalDate, zone: ZoneId): PushSnapshot {
    val first = reference.minusDays(29)
    val starred = if (RecordKind.Starred in s.records) events.filter { it.starred }.mapTo(hashSetOf()) { it.id } else emptySet()
    val previous = items.filterNot { item ->
        item.category in setOf("待办", "约定", "备忘") && item.status == "Done" && item.eventId !in starred &&
            item.doneAt?.let { day(it, zone) >= first } != true
    }
    return if (previous.size == items.size) this else copy(items = previous)
}

/** 只补旧格式无法表示的行。已有条目仍用上次发送的值，不能吞掉同批的真实修改。 */
internal fun JSONObject.upgradeMessageTodos(data: PushSnapshot, s: PushSubscription, reference: LocalDate,
    zone: ZoneId, current: Map<String, JSONObject>): JSONObject {
    val previous = data.beforeTodoHistory(s, reference, zone)
    val upgraded = copyJson().put(TODO_HISTORY, true)
    val records = upgraded.optJSONObject("records") ?: JSONObject().also { upgraded.put("records", it) }
    val retained = previous.items.mapTo(hashSetOf()) { it.id }
    for (item in data.items) {
        val key = "item:${item.id}"
        if (item.id !in retained && !records.has(key)) current[key]?.let { records.put(key, it) }
    }
    return upgraded
}

/** 旧版分类行还没有完成日字段。还原旧格式时去掉该字段，日正文仍须逐字相同。 */
internal fun JSONObject.inOldDocumentFormat() = copyJson().apply {
    remove(TODO_HISTORY)
    optJSONArray("categories")?.objects()?.forEach { it.remove("done") }
}
