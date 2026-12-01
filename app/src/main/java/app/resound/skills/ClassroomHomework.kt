package app.resound.skills

import app.resound.data.MemoryDao
import app.resound.data.MemoryItemEntity
import app.resound.digest.core.DigestPrompt
import app.resound.digest.core.TodoDedupe
import app.resound.skills.core.SKILL_ZONE
import app.resound.skills.core.SkillCardData
import kotlinx.datetime.LocalDate

internal const val CLASSROOM_SKILL_ID = "class_notes"
private const val CLASSROOM_TODO_ORIGIN = "skill:class_notes"

/** 随课堂卡同一事务写入；试跑只解析卡片。 */
internal suspend fun MemoryDao.addClassroomHomework(card: SkillCardData) {
    val zone = SKILL_ZONE(LocalDate.fromEpochDays(card.date.toInt()))
    val assignments = card.card().values["homework"]?.items.orEmpty().mapNotNull { entry ->
        val parts = entry.split('｜', limit = 2)
        val content = parts.first().trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val due = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        MemoryItemEntity(eventId = null, category = "待办", kind = "我要做", content = content,
            dueText = due, dueAt = due?.let { DigestPrompt.parseDue(it, zone) }, who = null, lineId = null,
            status = "Pending", createdAt = card.generatedAt, origin = CLASSROOM_TODO_ORIGIN, sourceText = entry)
    }.distinctBy { it.content to it.dueAt }
    if (assignments.isEmpty()) return
    val cutoff = card.generatedAt - 60L * 86_400_000
    val existing = unfinishedForDigest() + ignoredForDigest(cutoff) + itemsOfOriginSince(CLASSROOM_TODO_ORIGIN, cutoff)
    val unique = assignments.filterNot { candidate ->
        existing.any { it.sourceText == candidate.sourceText && it.origin == CLASSROOM_TODO_ORIGIN ||
            it.content == candidate.content && (it.dueAt == null || candidate.dueAt == null || it.dueAt == candidate.dueAt) }
    }
    val kept = TodoDedupe.keep(unique.map { TodoDedupe.Todo(it.content, it.dueAt) }, unique.map { true },
        existing.map { TodoDedupe.Todo(it.content, it.dueAt) })
    if (kept.isNotEmpty()) insertItems(kept.map { unique[it] })
}
