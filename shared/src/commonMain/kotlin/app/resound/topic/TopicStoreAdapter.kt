package app.resound.topic
import androidx.room.useReaderConnection
import androidx.room.deferredTransaction
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn

import app.resound.data.CaptureDatabase
// 与本包的 Room 类型同名，core 模型保留全限定名，避免改变已有类型解析。
import app.resound.topic.core.TopicStore
import app.resound.digest.snapshot
import app.resound.data.writeTransaction
import kotlinx.coroutines.flow.map
fun TopicRow.snapshot() = app.resound.topic.core.TopicRow(id = id, kind = kind, name = name, status = status, createdAt = createdAt, plannedStartAt = plannedStartAt,
    plannedEndAt = plannedEndAt, repeatRule = repeatRule, eventId = eventId, cardId = cardId, error = error, revision = revision, quietOverride = quietOverride,
    retainedItemIds = retainedItemIds, starred = starred, quietNotifiedAfter = quietNotifiedAfter, endingNotifiedAt = endingNotifiedAt, sources = sources)
fun app.resound.topic.core.TopicRow.android() = TopicRow(id = id, kind = kind, name = name, status = status, createdAt = createdAt, plannedStartAt = plannedStartAt, plannedEndAt = plannedEndAt,
    repeatRule = repeatRule, eventId = eventId, cardId = cardId, error = error, revision = revision, quietOverride = quietOverride, retainedItemIds = retainedItemIds,
    starred = starred, quietNotifiedAfter = quietNotifiedAfter, endingNotifiedAt = endingNotifiedAt, sources = sources)
fun TopicSpanRow.snapshot() = app.resound.topic.core.TopicSpanRow(id = id, topicId = topicId, startAt = startAt, endAt = endAt)
fun app.resound.topic.core.TopicSpanRow.android() = TopicSpanRow(id = id, topicId = topicId, startAt = startAt, endAt = endAt)
fun TopicMarkRow.snapshot() = app.resound.topic.core.TopicMarkRow(id = id, topicId = topicId, at = at)
fun app.resound.topic.core.TopicMarkRow.android() = TopicMarkRow(id = id, topicId = topicId, at = at)
fun TopicGroup.snapshot() = app.resound.topic.core.TopicGroup(row.snapshot(),spans.map { it.snapshot() },marks.map { it.snapshot() })
class RoomTopicStore(private val db: CaptureDatabase, private val markRange: () -> app.resound.marks.MarkRange = { app.resound.marks.MarkRange() }) : TopicStore {
 private val dao = db.topics()
 override fun observeById(id: Long) = dao.observeById(id).map { it?.snapshot() }
 override fun observePlanned() = dao.observePlanned().map { rows -> rows.map { it.snapshot() } }
 override fun observeDayCandidates(start: Long, end: Long) = dao.observeDayCandidates(start,end).map { rows -> rows.map { it.snapshot() } }
 override fun observeCurrent() = dao.observeCurrent().map { it?.snapshot() }
 override fun observeAll() = db.invalidationTracker.createFlow("topics","topic_spans","topic_marks").map {
     db.useReaderConnection { connection -> connection.deferredTransaction {
         buildList {
             var page=dao.firstHistoryPage()
             while(page.isNotEmpty()) {
                 currentCoroutineContext().ensureActive()
                 addAll(page.map { it.snapshot() })
                 if(page.size<256) break
                 val last=page.last().row
                 page=dao.nextHistoryPage(last.createdAt,last.id)
             }
         }
     } }
 }.flowOn(Dispatchers.Default)
 private val maintenance=TopicMaintenance(db)
 override suspend fun byStates(states:List<String>)=dao.byStates(states).map { it.snapshot() }
 override suspend fun hasOwnedEvents(ids:List<Long>)=maintenance.hasOwnedEvents(ids)
 override suspend fun conflictWindow(start:Long,end:Long,repeats:Boolean)=maintenance.conflictIds(start,end,repeats)
     .chunked(400).flatMap { dao.byIds(it) }.map { it.snapshot() }
 override suspend fun all() = dao.all().map { it.snapshot() }
 override suspend fun get(id: Long) = dao.get(id)?.snapshot()
 override suspend fun insert(row: app.resound.topic.core.TopicRow) = dao.insert(row.android())
 override suspend fun update(row: app.resound.topic.core.TopicRow) = dao.update(row.android())
 override suspend fun span(row: app.resound.topic.core.TopicSpanRow) = dao.span(row.android())
 override suspend fun mark(row: app.resound.topic.core.TopicMarkRow): Long = db.writeTransaction {
     val id = dao.mark(row.android())
     db.marks().insert(app.resound.marks.MarkRules.create(row.at, markRange(), null, "Topic", row.at).copy(topicMarkId = id))
     id
 }
 override suspend fun unmark(topicId: Long, markId: Long) = db.writeTransaction {
     if (dao.get(topicId)?.marks?.any { it.id == markId } == true) {
         db.marks().deleteTopicMark(markId)
         dao.unmark(topicId, markId)
     }
 }
 override suspend fun closeSpan(id: Long, at: Long) = dao.closeSpan(id, at)
 override suspend fun deleteSpans(id: Long) = dao.deleteSpans(id)
 override suspend fun deleteTopic(id: Long) = db.writeTransaction {
     dao.get(id)?.marks?.forEach { db.marks().deleteTopicMark(it.id) }
     dao.deleteTopic(id)
 }
 override suspend fun digestedUntil(start: Long, end: Long) = dao.digestedUntil(start, end)
 override suspend fun segmentIds(id: Long, now: Long) = dao.segments(id,now).map { it.id }
 override suspend fun eventSources(ids: List<Long>) = TopicSources.encode(ids.chunked(400).flatMap { dao.eventSources(it) }.map { it.originId ?: 0 })
 override suspend fun ordinaryEvents(start: Long, end: Long, sources: String) = dao.ordinaryEvents(start, end, sources).map { it.snapshot() }
 override suspend fun eventItems(ids: List<Long>) = dao.eventItems(ids).map { it.snapshot() }
 override suspend fun attachItems(ids: List<Long>, eventId: Long?) = dao.attachItems(ids, eventId)
 override suspend fun releaseEvents(ids: List<Long>) = dao.releaseEvents(ids)
 override suspend fun importOwnership(sources: String, released: Boolean) {
     for (id in sources.split(',').mapNotNull { it.toLongOrNull() }.filter { it != 0L }) {
         val imports = db.imports()
         val row = imports.get(id) ?: continue
         if (row.deviceRecording) continue
         row.cardId?.let { imports.deleteCard(it) }
         // 选中旧导入的一部分时，其余已整理事件保持原状。
         val resume = released || row.summaryRequested && imports.availableLines(id).isNotEmpty()
         imports.update(row.copy(cardId = null, revision = row.revision + 1, error = null,
             summaryRequested = resume, status = if (resume) "Transcribing" else "Done"))
     }
 }
 override suspend fun releaseRange(start: Long, end: Long, sources: String) {
     dao.releaseRange(start, end, sources)
     importOwnership(sources, released = true)
 }
 override suspend fun deleteEvents(ids: List<Long>) = dao.deleteEvents(ids)
 override suspend fun deleteCard(id: Long) = dao.deleteCard(id)
 override suspend fun lastRecording(start: Long, end: Long) = dao.lastRecording(start, end)
 override suspend fun prioritize(ids: List<Long>) = dao.prioritize(ids)
 override suspend fun event(id: Long) = db.memory().event(id)?.snapshot()
 override suspend fun repairMergedItems() = db.memory().repairMergedItems()
 override suspend fun <T> transaction(block: suspend () -> T): T = db.writeTransaction { block() }
}
