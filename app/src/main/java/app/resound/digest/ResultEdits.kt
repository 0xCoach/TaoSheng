package app.resound.digest

import app.resound.data.MemoryDao
import app.resound.data.MemoryEventEntity
import app.resound.data.MemoryItemEntity
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

internal fun String.personNames(): List<String> = JSONArray(this).let { array ->
    List(array.length()) { array.getString(it) }
}

internal fun MemoryEventEntity.nameChanges(): Map<String, String> {
    val changes = JSONObject(peopleEditsJson ?: "{}")
    return changes.keys().asSequence().associateWith { changes.getString(it) }
}

/** 随事件的原话继承改名，模型再次写出旧名或漏掉人名时都保留修正。 */
internal fun MemoryEventEntity.withPeopleEdits(sources: List<MemoryEventEntity>): MemoryEventEntity {
    val changes = sources.flatMap { it.nameChanges().entries }.associate { it.toPair() }
    if (changes.isEmpty()) return this
    val names = (peopleJson.personNames().map { changes[it] ?: it } + changes.values).distinct()
    return copy(peopleJson = JSONArray(names).toString(), peopleEditsJson = JSONObject(changes).toString())
}

internal fun MemoryItemEntity.correctWho(changes: Map<String, String>?): MemoryItemEntity {
    val corrected = changes?.get(who) ?: return this
    return copy(who = corrected)
}

internal class ResultEdits(private val dao: MemoryDao, private val zone: () -> ZoneId, private val now: () -> Long) {
    suspend fun updateContent(id: Long, content: String) {
        if (content.isNotBlank()) dao.updateContent(id, content.trim(), now())
    }

    suspend fun dismiss(id: Long, revision: Long) = dao.dismissTranscriptEdit(id, revision)

    suspend fun rename(anchor: Long, old: String, replacement: String, day: Boolean) = dao.transaction {
        val name = replacement.trim()
        val event = dao.event(anchor) ?: return@transaction
        if (name.isEmpty() || old == name) return@transaction
        val tz = zone()
        val date = Instant.ofEpochMilli(event.startAt).atZone(tz).toLocalDate()
        val events = if (day) dao.dayEvents(date.atStartOfDay(tz).toInstant().toEpochMilli(),
            date.plusDays(1).atStartOfDay(tz).toInstant().toEpochMilli()) else listOf(event)
        for (row in events) {
            val people = runCatching { row.peopleJson.personNames() }.getOrNull() ?: continue
            if (old !in people) continue
            val changes = row.nameChanges().mapValues { (_, value) -> if (value == old) name else value } + (old to name)
            dao.updatePeople(row.id, JSONArray(people.map { if (it == old) name else it }.distinct()).toString(), JSONObject(changes).toString())
            dao.renameWho(row.id, old, name, now())
        }
    }

    data class Merge(val before: List<MemoryItemEntity>, val after: List<MemoryItemEntity>)

    suspend fun merge(ids: Set<Long>, text: String): Merge? = dao.transaction {
        if (ids.size < 2 || text.isBlank()) return@transaction null
        val rows = ids.map { dao.itemIncludingDeleted(it) ?: return@transaction null }
        if (rows.any { it.deleted || it.mergedInto != null || it.category !in setOf("待办", "约定", "备忘") ||
                (it.eventId != null && dao.event(it.eventId!!) == null) }) return@transaction null
        val first = rows.minWith(compareBy({ it.createdAt }, { it.id }))
        val before = rows + dao.mergeChildren((ids - first.id).toList())
        val at = now()
        val after = before.map { row ->
            if (row.id == first.id) row.copy(content = text.trim(), editedAt = at,
                attributionUncertain = before.all { it.attributionUncertain })
            else row.copy(mergedInto = first.id, editedAt = at)
        }
        after.forEach { dao.writeItem(it) }
        Merge(before, after)
    }

    suspend fun undo(merge: Merge): Boolean = dao.transaction {
        if (merge.after.any { dao.itemIncludingDeleted(it.id) != it }) return@transaction false
        merge.before.forEach { dao.writeItem(it) }
        true
    }
}
