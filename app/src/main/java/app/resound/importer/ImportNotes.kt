package app.resound.importer

import app.resound.data.CaptureDatabase
import app.resound.data.readSql
import app.resound.diagnostics.FailureNotes
import app.resound.skills.SkillJson
import org.json.JSONObject

/** 推送和问问都读卡片的当前稿。事件已有标题、摘要和重点，行动另有条目。 */
internal fun ImportNotes.body(): String = try {
    val values = SkillJson.values(JSONObject(contents))
    buildList {
        values["decisions"]?.items?.takeIf { it.isNotEmpty() }?.let { decisions ->
            add("【决定】")
            decisions.forEach { add("· $it") }
        }
        values["chapters"]?.takeIf { it.items.isNotEmpty() }?.let { chapter ->
            add("【章节笔记】")
            var previous = ""
            chapter.items.forEachIndexed { index, text ->
                val section = chapter.sections.getOrNull(index).orEmpty()
                if (section.isNotBlank() && section != previous) add("▍$section")
                previous = section
                add("· $text")
            }
        }
    }.joinToString("\n")
} catch (e: Exception) {
    FailureNotes.record("importer/ImportNotes", e)
    ""
}

internal suspend fun ImportNoteReader.notesFor(ids: List<Long>): Map<Long, String> =
    ids.distinct().chunked(400).flatMap { importNotes(it) }.associate { it.eventId to it.body() }.filterValues { it.isNotBlank() }

internal fun String.withNotes(notes: String?): String = if (notes.isNullOrBlank()) this else "$this\n\n$notes"

/** 先在仍绑定的导入卡中筛选，再按实际可见的决定和章节复核，避免命中 JSON 字段名或隐藏的旧稿。 */
internal suspend fun CaptureDatabase.noteMatches(words: List<String>): List<Long> {
    if (words.isEmpty()) return emptyList()
    val matches = words.joinToString(" OR ") { "instr(lower(COALESCE(c.editedValuesJson,c.valuesJson)),lower(?))>0" }
    return readSql("""SELECT c.entity, COALESCE(c.editedValuesJson,c.valuesJson)
        FROM import_records r CROSS JOIN skill_cards c ON c.id=r.cardId
        WHERE r.cardId IS NOT NULL AND c.deletedAt IS NULL AND c.entity GLOB '$BOUND_IMPORT'
        AND ($matches)""", words.toTypedArray()) { cursor ->
        buildList {
            while (cursor.step()) {
                val id = cursor.getText(0).substringAfterLast(':').toLongOrNull() ?: continue
                val body = ImportNotes(id, cursor.getText(1)).body()
                if (words.any { body.contains(it, ignoreCase = true) }) add(id)
            }
        }
    }
}
