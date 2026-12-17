package app.resound.importer

import app.resound.data.CaptureDatabase
import app.resound.data.MemoryItemEntity
import app.resound.data.MemoryDao
import app.resound.data.TranscriptLineEntity
import app.resound.data.writeSql
import app.resound.data.writeTransaction
import app.resound.digest.DigestPrompt
import app.resound.skills.SKILL_ZONE
import app.resound.topic.TopicSources
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** 给持有 AppGraph.importKinds 的调用方使用，不改原有启动、重试接口。 */
fun ImportKinds.eventIds(recordId: Long): Flow<List<Long>> =
    (this as AndroidImportKinds).observeEventIds(recordId)

suspend fun ImportKinds.changeStart(recordId: Long, startAt: Long): Result<Unit> =
    (this as AndroidImportKinds).moveStart(recordId, startAt)

internal fun MemoryItemEntity.canRecalculateDate() = !deleted && origin == "digest" &&
    status == "Pending" && statusChangedAt == null && doneAt == null && editedAt == null &&
    !noMerge && !strongReminder && mergedInto == null && (dueAt != null || !dueText.isNullOrBlank())

/** 调用方已等转写、认人、普通整理空闲。网络重算只在事务内登记，不边改时间边发请求。 */
internal suspend fun CaptureDatabase.moveImport(id: Long, startAt: Long) = writeTransaction {
    val record = requireNotNull(imports().get(id)) { "导入记录不存在" }
    check(!record.deviceRecording) { "设备同步的录音属于日常录音" }
    check(record.ingestComplete) { "请等文件导入完成再修改时间" }
    val delta = Math.subtractExact(startAt, record.startAt)
    if (delta == 0L) {
        if (record.startEstimated) imports().update(record.copy(startEstimated = false,
            revision = record.revision + 1, status = if (record.status == "Summarizing") "Transcribing" else record.status))
        return@writeTransaction
    }
    val endAt = Math.addExact(record.endAt, delta)
    val source = TopicSources.encode(listOf(id))
    val events = imports().eventsOfImport(id)
    val dated = events.chunked(400).flatMap { topics().eventItems(it) }
        .filter { it.canRecalculateDate() }.mapNotNull { it.eventId }.toSet()

    suspend fun shiftCard(card: Long?) {
        val current = card?.let { skills().activeCard(it) } ?: return
        val at = Math.addExact(current.at, delta)
        val date = Instant.ofEpochMilli(at).atZone(SKILL_ZONE(at)).toLocalDate().toEpochDay()
        writeSql("UPDATE skill_cards SET at=at+?,endAt=endAt+?,date=? WHERE id=?", arrayOf(delta, delta, date, card))
    }

    // 单来源专题与录音一起移动。混合专题共用一组时段，不能把手机原话一起挪走或放出来。
    val related = topics().usingSource(id)
    val topicEvents = related.mapNotNull { it.row.eventId }.toSet()
    val session = record.cardId?.let { skills().activeCard(it)?.importEvent(id) }
    if (session != null) {
        for (item in topics().eventItems(listOf(session)).filter { it.canRecalculateDate() }) {
            val moved = item.moveDeadline(record.startAt, startAt)
            if (moved != item) memory().writeItem(moved.copy(reminderVersion = item.reminderVersion + 1))
        }
    }
    val recheck = (dated - topicEvents).filterNot { it == session }.toSet()
    for (group in related) {
        val row = group.row
        check(row.sources == source) { "这段录音已与其他来源合成专题，请先拆开专题再改时间" }
        writeSql("UPDATE topic_spans SET startAt=startAt+?,endAt=endAt+? WHERE topicId=?", arrayOf(delta, delta, row.id))
        writeSql("UPDATE topic_marks SET at=at+? WHERE topicId=?", arrayOf(delta, row.id))
        shiftCard(row.cardId)
        topics().update(row.copy(revision = row.revision + 1,
            status = if (row.eventId in dated || row.status == "Summarizing") "Ended" else row.status))
    }
    // 旧版可能把两种来源放进同一事件，不能平移整件事而改变其他原话的时间。
    for (chunk in events.chunked(400)) {
        imports().shiftEvents(chunk, delta)
        if (recheck.isNotEmpty()) {
            // 保留事件及用户条目，普通整理拿到新回复后只核对日期，不重复生成事件。
            imports().recheckDates(chunk.filter { it in recheck })
        }
    }
    writeSql("""UPDATE transcript_lines SET startAt=startAt+?,endAt=endAt+?
        WHERE segmentId IN (SELECT id FROM segments WHERE importRecordId=?)""", arrayOf(delta, delta, id))
    writeSql("UPDATE segments SET startAt=startAt+?,endAt=endAt+? WHERE importRecordId=?", arrayOf(delta, delta, id))
    writeSql("UPDATE folder_recordings SET startAt=? WHERE importRecordId=?", arrayOf(startAt, id))
    shiftCard(record.cardId)
    imports().update(record.copy(startAt = startAt, endAt = endAt, startEstimated = false,
        revision = record.revision + 1, status = if (record.status == "Summarizing") "Transcribing" else record.status))
}

/** 改时后仍引用原事件。沿用日常整理的凭据和解析，写回时再核对用户有没有改过。 */
internal suspend fun MemoryDao.refreshImportDates(
    lines: List<TranscriptLineEntity>,
    items: List<DigestPrompt.ParsedItem>,
    at: Long,
) {
    val ids = lines.map { it.id }
    if (topicLineCount(ids) > 0 || refreshLines(ids) != lines) return
    val eventIds = lines.mapNotNull { it.eventId }.distinct()
    val current = itemsForEvents(eventIds).filter { it.canRecalculateDate() }
    for (old in current) {
        if (old.lineId != null && old.lineId !in ids) continue
        val matches = items.filter { it.category == old.category && it.lineId == old.lineId }
        val fresh = matches.singleOrNull { it.content.trim() == old.content.trim() }
            ?: matches.singleOrNull()?.takeIf { old.lineId != null &&
                current.count { it.lineId == old.lineId && it.category == old.category } == 1 }
            ?: continue
        if (fresh.dueAt == null && fresh.dueText.isNullOrBlank()) continue
        if (fresh.dueAt != old.dueAt || fresh.dueText != old.dueText)
            writeItem(old.copy(dueAt = fresh.dueAt, dueText = fresh.dueText, reminderVersion = old.reminderVersion + 1))
    }
    markDigested(ids, at)
}

// 纪要保留期限原说法。条目另存换算结果，改录音日期只移动相对期限，不覆盖绝对日期和用户编辑。
private val relativeDay = Regex("昨天|前天|今天|今日|今晚|明早|明晚|明天|明日|后天|后日|[上下本这]个?[周星期月]|周[一二三四五六日天末]|星期[一二三四五六日天]|[0-9一二三四五六七八九十两]+天[后内前]")
private fun dateAt(at: Long) = Instant.ofEpochMilli(at).atZone(SKILL_ZONE(at)).toLocalDate()

private fun String.simpleDay(day: LocalDate): LocalDate? = when (trim()) {
    "今天", "今日" -> day
    "明天", "明日" -> day.plusDays(1)
    "后天", "后日" -> day.plusDays(2)
    else -> null
}

internal fun MemoryItemEntity.withImportDate(record: ImportRecordRow): MemoryItemEntity {
    val raw = dueText ?: return this
    val relative = relativeDay.containsMatchIn(raw)
    val at = dueAt ?: DigestPrompt.parseDue(raw) ?: raw.simpleDay(dateAt(record.startAt))
        ?.atStartOfDay(SKILL_ZONE(record.startAt))?.toInstant()?.toEpochMilli()
    return copy(dueAt = at, dueText = at?.let { deadlineText(it) } ?: raw, sourceText = raw.takeIf { relative },
        attributionUncertain = attributionUncertain || relative && record.startEstimated)
}

private fun deadlineText(at: Long): String {
    val time = Instant.ofEpochMilli(at).atZone(SKILL_ZONE(at))
    return if (time.toLocalTime() == java.time.LocalTime.MIDNIGHT) time.toLocalDate().toString()
        else time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
}

private fun MemoryItemEntity.moveDeadline(before: Long, after: Long): MemoryItemEntity {
    val raw = sourceText ?: return this
    val due = dueAt ?: return this
    val old = dateAt(before)
    val new = dateAt(after)
    val deadline = Instant.ofEpochMilli(due).atZone(SKILL_ZONE(before))
    val shift = when {
        '周' in raw || "星期" in raw -> ChronoUnit.DAYS.between(old.minusDays(old.dayOfWeek.value - 1L), new.minusDays(new.dayOfWeek.value - 1L))
        else -> ChronoUnit.DAYS.between(old, new)
    }
    val moved = if ('月' in raw) deadline.plusMonths(ChronoUnit.MONTHS.between(old.withDayOfMonth(1), new.withDayOfMonth(1)))
        else deadline.plusDays(shift)
    val at = moved.withZoneSameLocal(SKILL_ZONE(after)).toInstant().toEpochMilli()
    return copy(dueAt = at, dueText = deadlineText(at))
}
