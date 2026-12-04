package app.resound.data

import app.resound.digest.core.TodoDedupe
import app.resound.digest.correctWho
import app.resound.digest.nameChanges
import app.resound.digest.withPeopleEdits
import app.resound.diagnostics.FailureNotes

suspend fun MemoryDao.editEvent(id: Long, title: String, summary: String, points: String, at: Long) = transaction {
        val row = event(id) ?: return@transaction
        normalizeEventPoints(id, validPoints(row.pointsJson), row.originalPointsJson?.let(::validPoints))
        editEventRaw(id, title, summary, validPoints(points), at)
    }

suspend fun MemoryDao.restoreEvent(id: Long) = transaction {
        val row = event(id) ?: return@transaction
        normalizeEventPoints(id, validPoints(row.pointsJson), row.originalPointsJson?.let(::validPoints))
        restoreEventRaw(id)
    }

internal fun MemoryItemEntity.hasOtherTodoOwner(): Boolean {
    val owner = who?.trim().orEmpty()
    return category == "待办" && kind != "别人答应我" && owner.isNotEmpty() && owner != "我" && owner != "本人"
}

suspend fun MemoryDao.saveDigest(
        events: List<Pair<MemoryEventEntity, List<Long>>>,
        items: (eventIds: List<Long>) -> List<MemoryItemEntity>,
        allLineIds: List<Long>,
        at: Long,
        doneHints: List<Pair<Long, Long>> = emptyList(),
        hintCandidates: Set<Long> = emptySet(),
    ) = transaction {
        // 云端请求期间原话可能被隐私操作删除；整批旧结果作废，不复活事件和条目。
        if (refreshLines(allLineIds).size != allLineIds.distinct().size || topicLineCount(allLineIds) > 0) return@transaction
        // 必须在事务内重读：云端请求期间用户可能删除或编辑。
        val protected = protectedItems()
        val sourceEvents = refreshLines(allLineIds).associate { it.id to it.eventId }
        val oldEvents = sourceEvents.values.filterNotNull().toSet()
        val corrections = mutableMapOf<Long, Map<String, String>>()
        val ids = events.map { (event, lineIds) ->
            val previous = lineIds.mapNotNull { sourceEvents[it] }.distinct().mapNotNull { event(it) }
            val updated = event.withPeopleEdits(previous)
            insertEvent(updated).also { id ->
                if (updated.peopleEditsJson != null) corrections[id] = updated.nameChanges()
                if (lineIds.isNotEmpty()) assignLines(lineIds, id)
            }
        }
        val rows = items(ids).map { it.correctWho(corrections[it.eventId]) }.filterNot { it.hasOtherTodoOwner() }.filterNot { row -> protected.any { old ->
            (old.category == row.category || old.category in setOf("待办", "约定", "备忘") && row.category in setOf("待办", "约定", "备忘")) && (
                (row.lineId != null && row.lineId == old.lineId) ||
                old.content.trim() == row.content.trim() ||
                // 同一旧事件内换行或换措辞时保守保护；缺失行号则按本批旧事件保护。
                (old.eventId != null && sourceEvents[row.lineId] == old.eventId) || (row.lineId == null && old.eventId in oldEvents)
            )
        } }
        insertDistinctDigestItems(rows, oldEvents, at)
        doneHints.filter { it.first in hintCandidates && it.second in allLineIds }.forEach { (id, line) ->
            val row = itemIncludingDeleted(id) ?: return@forEach
            val source = refreshLines(listOf(line)).singleOrNull() ?: return@forEach
            val dismissed = org.json.JSONArray(row.dismissedDoneLinesJson)
            if ((0 until dismissed.length()).none { dismissed.optLong(it) == line } && source.startAt > row.createdAt)
                writeDoneHint(id, line, source.startAt)
        }
        markDigested(allLineIds, at)
    }

private val knowledgeCategories = setOf("灵感", "关键信息", "决定", "知识")

/** 记录类和备忘彼此去重：同一内容常被同时写成备忘、关键信息和知识。 */
private val recordGroup = knowledgeCategories + "备忘"

private fun dedupeGroup(category: String) = when (category) {
    "待办", "约定" -> "待办"
    in recordGroup -> "记录"
    else -> null
}

/** 调用方在写整理结果的事务中去重；同一条内容出现多次时沿用第一条的展示位置。 */
internal suspend fun MemoryDao.insertDistinctDigestItems(rows: List<MemoryItemEntity>, oldEvents: Set<Long>, at: Long) {
    if (rows.isEmpty()) return
    val groups = rows.mapNotNull { dedupeGroup(it.category) }.toSet()
    val existing = groups.flatMap { if (it == "待办") unfinishedForDigest() else recordGroup.flatMap { c -> unfinishedOfCategory(c) } } +
        ignoredForDigest(at - 60L * 86_400_000)
    val kept = distinctDigestItems(rows, existing.filter { it.eventId !in oldEvents }, ::confirmAttribution)
    if (kept.isNotEmpty()) insertItems(kept)
}

internal suspend fun distinctDigestItems(
    rows: List<MemoryItemEntity>,
    existing: List<MemoryItemEntity> = emptyList(),
    confirmExisting: suspend (Long) -> Unit = {},
): List<MemoryItemEntity> {
    val indices = mutableMapOf<String, TodoDedupe.Index<MemoryItemEntity>>()
    fun index(row: MemoryItemEntity) = dedupeGroup(row.category)?.let { group ->
        indices.getOrPut(group) { TodoDedupe.Index() }
    }
    for (row in existing) index(row)?.add(TodoDedupe.Todo(row.content, row.dueAt), row)
    val confirmed = mutableSetOf<MemoryItemEntity>()
    // 备忘与记录类重复时保留记录类：先比记录类，备忘最后比。输出仍按原顺序。
    val keptIndices = rows.indices.sortedBy { rows[it].category == "备忘" }.filter { i ->
        val row = rows[i]
        val match = index(row)?.findOrAdd(TodoDedupe.Todo(row.content, row.dueAt), row)
        if (match != null && match.attributionUncertain && !row.attributionUncertain) confirmed += match
        match == null
    }.toSet()
    val kept = rows.filterIndexed { i, _ -> i in keptIndices }
    for (row in existing) if (row in confirmed) confirmExisting(row.id)
    return kept.map { if (it in confirmed) it.copy(attributionUncertain = false) else it }
}

suspend fun MemoryDao.dismissDoneHint(id: Long) = transaction {
        val row = itemIncludingDeleted(id) ?: return@transaction
        val line = row.doneHintLineId ?: return@transaction
        val dismissed = org.json.JSONArray(row.dismissedDoneLinesJson).put(line)
        clearDoneHint(id, dismissed.toString())
    }

suspend fun MemoryDao.updateItem(id: Long, content: String, dueAt: Long?, hasTime: Boolean, who: String?, at: Long = System.currentTimeMillis()) {
        require(content.isNotBlank())
        val date = dueAt?.let { java.time.Instant.ofEpochMilli(it).atZone(java.time.ZoneId.systemDefault()) }
        val normalized = if (hasTime) dueAt else date?.toLocalDate()?.atStartOfDay(date.zone)?.toInstant()?.toEpochMilli()
        val text = date?.format(java.time.format.DateTimeFormatter.ofPattern(if (hasTime) "yyyy-MM-dd HH:mm" else "yyyy-MM-dd"))
        updateItemRow(id, content.trim(), normalized, text, who?.trim()?.takeIf { it.isNotEmpty() }, at)
    }

private fun validPoints(text: String): String = try { org.json.JSONArray(text).toString() } catch (caught: org.json.JSONException) {
    FailureNotes.record("data/AndroidMemoryActions.kt:66", caught)
    "[]" }

suspend fun MemoryDao.setItemsStatus(ids: List<Long>, status: String) = setItemsStatus(ids, status, System.currentTimeMillis())

suspend fun MemoryDao.setItemStatus(id: Long, status: String) = setItemStatus(id, status, System.currentTimeMillis())

suspend fun MemoryDao.setStarred(id: Long, starred: Boolean) = setStarred(id, starred, System.currentTimeMillis())
