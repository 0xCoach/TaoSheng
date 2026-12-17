package app.resound.importer

import app.resound.data.*
import app.resound.digest.withPeopleEdits
import app.resound.skills.SkillCardRow
import app.resound.topic.TopicOutput
import app.resound.topic.saveSession

/** 绑定同一件事的两种展示。原话仍是归属依据，卡片只在重转为空时帮助找到原事件。 */
internal fun SkillCardRow.importEvent(id: Long): Long? =
    entity.takeIf { it.startsWith("import:$id:event:") }?.substringAfterLast(':')?.toLongOrNull()

private fun MemoryEventEntity.preserveEdits(previous: List<MemoryEventEntity>): MemoryEventEntity {
    val edited = previous.filter { it.editedAt != null }
    val names = withPeopleEdits(previous)
    val starred = previous.firstOrNull { it.starred }
    val original = previous.firstOrNull()
    val result = names.copy(id = original?.id ?: 0L, createdAt = original?.createdAt ?: createdAt,
        starred = starred != null, starredAt = starred?.starredAt)
    if (edited.isEmpty()) return result
    // 从多件旧事件合并时，各自修改过的标题和概要都保留，恢复原稿仍能回到新生成的结果。
    val titles = edited.filter { it.title != it.originalTitle }.map { it.title }.distinct()
    val summaries = edited.filter { it.summary != it.originalSummary }.map { it.summary }.distinct()
    val points = edited.filter { it.pointsJson != it.originalPointsJson }
    return result.copy(editedAt = edited.maxOf { it.editedAt!! }, originalTitle = title, originalSummary = summary,
        originalPointsJson = pointsJson, title = if (titles.isEmpty()) title else titles.joinToString(" · "),
        summary = if (summaries.isEmpty()) summary else summaries.joinToString("\n"),
        pointsJson = if (points.isEmpty()) pointsJson else org.json.JSONArray(points.flatMap {
            val values = org.json.JSONArray(it.pointsJson)
            List(values.length()) { i -> values.getString(i) }
        }.distinct()).toString())
}

private val tasks = setOf("待办", "约定", "备忘")
private fun MemoryItemEntity.protected() = deleted || status != "Pending" || statusChangedAt != null ||
    doneAt != null || editedAt != null || noMerge || strongReminder || origin != "digest" || mergedInto != null

/** 以一条候选对应一条旧记录。不能因为同一句里有一个被修改的待办，就丢掉该句的其他行动。 */
private fun newItems(rows: List<MemoryItemEntity>, previous: List<MemoryItemEntity>): List<MemoryItemEntity> {
    val candidates = rows.distinctBy { listOf(it.category, it.who, it.content.trim(), it.dueText, it.dueAt) }.toMutableList()
    val unmatched = previous.filterNot { old ->
        val match = candidates.firstOrNull { fresh ->
            (old.category == fresh.category || old.category in tasks && fresh.category in tasks) &&
                ImportTodoMerge.same(old.content, fresh.content) &&
                (old.lineId != null && old.lineId == fresh.lineId || old.who == fresh.who && old.dueAt == fresh.dueAt)
        }
        match != null && candidates.remove(match)
    }
    for (old in unmatched.filter { it.editedAt != null && it.lineId != null }) {
        candidates.firstOrNull { it.lineId == old.lineId && it.category == old.category }?.let(candidates::remove)
    }
    return candidates
}

/** 调用方已在同一写事务内重新核对版本、原话和专题归属。 */
internal suspend fun CaptureDatabase.replaceImport(
    row: ImportRecordRow, lines: List<TranscriptLineEntity>, generated: TopicOutput?, now: () -> Long = System::currentTimeMillis,
) {
    val imports = imports()
    val oldCard = row.cardId?.let { skills().activeCard(it) }
    val owned = imports.eventsOfImport(row.id).toSet()
    // 旧版混合事件还属于别的来源，不能整件删除或移动它的用户修改。只收回本文件的原话和有明确依据的条目。
    val bySource = lines.mapNotNull { it.eventId }.distinct()
    val ids = bySource.filter { it in owned }
    val mixed = bySource.filterNot { it in owned }
    val previous = (ids + listOfNotNull(oldCard?.importEvent(row.id)?.takeIf { topics().eventLineCount(it) == 0 }))
        .distinct().mapNotNull { memory().event(it) }
    val oldIds = previous.map { it.id }
    val lineIds = lines.map { it.id }
    val fromMixed = if (mixed.isEmpty() || generated == null) emptyList() else {
        val ours = lineIds.toSet()
        mixed.chunked(400).flatMap { topics().eventItems(it) }.filter { it.lineId in ours }
    }
    val all = oldIds.chunked(400).flatMap { topics().eventItems(it) } + imports.detachedItems(row.id) + fromMixed
    val retain = all.filter { it.protected() || generated != null && it.category in tasks }
    if (generated == null && previous.any { it.editedAt != null || it.peopleEditsJson != null }) {
        // 空结果不能抹掉手改标题、人名或正文。没有新事件，保留用户已经写下的内容。
        lineIds.chunked(400).forEach { memory().markDigested(it, now()) }
        imports.update(row.copy(status = "Done", summaryRequested = false))
        return
    }
    if (generated == null) {
        retain.chunked(400).forEach { topics().attachItems(it.map { r -> r.id }, null) }
        oldIds.chunked(400).forEach { topics().releaseEvents(it); topics().deleteEvents(it) }
        lineIds.chunked(400).forEach { memory().markDigested(it, now()) }
        row.cardId?.let { imports.deleteCard(it) }
        imports.update(row.copy(status = "Done", cardId = null, summaryRequested = false))
    } else {
        val event = generated.event.preserveEdits(previous)
        val card = requireNotNull(generated.card).copy(title = event.title, summary = event.summary,
            editedValuesJson = oldCard?.editedValuesJson)
        val (id, cardId) = saveSession(generated.copy(event = event, card = card), lineIds, now,
            bindCard = { result, eventId -> result.copy(entity = "import:${row.id}:event:$eventId") }) { eventId, rows ->
            retain.chunked(400).forEach { topics().attachItems(it.map { r -> r.id }, eventId) }
            (all - retain.toSet()).chunked(400).forEach { topics().deleteItems(it.map { r -> r.id }) }
            memory().insertItems(newItems(rows.map { it.withImportDate(row) }, retain))
        }
        (oldIds - id).chunked(400).forEach { topics().deleteEvents(it) }
        row.cardId?.let { imports.deleteCard(it) }
        imports.update(row.copy(status = "Done", cardId = cardId, summaryRequested = false))
    }
    memory().repairMergedItems()
}
