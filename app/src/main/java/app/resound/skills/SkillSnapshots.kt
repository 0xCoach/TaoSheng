package app.resound.skills

import app.resound.diagnostics.FailureNotes

import app.resound.data.TranscriptLineEntity
import app.resound.data.MemoryDao
// core 的 SkillInput、SkillMergeResult 与本包类型同名，保留全限定名。
import app.resound.skills.core.*
import app.resound.digest.snapshot
internal open class RoomSkillInputStore(private val dao: SkillDao) : SkillInputStore {
 override suspend fun events(start: Long, end: Long, since: Long, until: Long) = dao.events(start,end,since,until).map { it.snapshot() }
 override suspend fun lines(start: Long, end: Long) = dao.lines(start,end).map { it.skillSnapshot() }
 override suspend fun eventLines(events: List<Long>) = dao.eventLines(events).map { it.skillSnapshot() }
 override suspend fun items(events: List<Long>) = dao.items(events).map { it.snapshot() }
 override suspend fun standaloneItems(start: Long,end: Long) = dao.standaloneItems(start,end).map { it.snapshot() }
 override suspend fun starredEvents(start: Long,end: Long,until: Long) = dao.starredEvents(start,end,until).map { it.snapshot() }
 override suspend fun reviews(start: String,end: String) = dao.reviews(start,end).map { SkillReviewData(it.startDate,it.brief,it.sectionsJson) }
 override suspend fun dayRows(id: String,date: Long) = dao.dayRows(id,date).map { it.snapshot() }
}
internal fun SkillInput.snapshot() = app.resound.skills.core.SkillInput(data, lines.mapValues { it.value.skillSnapshot() })

internal class RoomSkillRunStore(
 private val dao: SkillDao,
 private val memory: MemoryDao,
 private val deferPhone: (String) -> Boolean,
) : RoomSkillInputStore(dao), SkillRunStore {
 override suspend fun runsOf(id: String) = dao.runsOf(id).map { it.snapshot() }
 override suspend fun newEventStarts(since: Long,until: Long) = dao.newEventStarts(since,until)
 override suspend fun mergeWithReason(row: SkillCardData,max: Int,manual: Boolean): app.resound.skills.core.SkillMergeResult = dao.transaction {
  val incoming = row.android().copy(phoneNotificationPending = !manual && deferPhone(row.skillId))
  when(val result = dao.mergeWithReason(incoming,max,manual)) {
   SkillMergeResult.Deleted -> app.resound.skills.core.SkillMergeResult.Deleted
   is SkillMergeResult.Full -> app.resound.skills.core.SkillMergeResult.Full(result.count)
   is SkillMergeResult.Saved -> {
    if (row.skillId == CLASSROOM_SKILL_ID) memory.addClassroomHomework(row)
    app.resound.skills.core.SkillMergeResult.Saved(result.row.snapshot(),result.isNew)
   }
  }
 }
 override suspend fun run(row: SkillRunData) { dao.run(row.android()) }
 override suspend fun trimRuns(before: Long) = dao.trimRuns(before)
}

/** 沿用旧模型输入的宽容 JSON 边界；共用层只接收规范 JSON，坏元数据仍保留为不可解析。 */
internal fun TranscriptLineEntity.skillSnapshot() = snapshot().let { line ->
 line.copy(voiceInputJson = line.voiceInputJson?.let { raw -> runCatching { org.json.JSONObject(raw).toString() }.onFailure {
     FailureNotes.record("skills/SkillSnapshots.kt:34", it)
 }.getOrDefault(raw) })
}
