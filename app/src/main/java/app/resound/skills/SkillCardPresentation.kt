package app.resound.skills

import app.resound.envsound.EnvSoundPresentation

import org.json.JSONArray
import org.json.JSONObject

internal fun SkillCardRow.storedCard() = SkillCard(id, skillId, skillName, icon,
    kotlinx.datetime.LocalDate.fromEpochDays(date.toInt()), at, endAt, title, summary,
    SkillJson.fields(JSONArray(fieldsJson)), SkillJson.values(JSONObject(editedValuesJson ?: valuesJson)),
    JSONArray(evidenceJson).elements().map { (it as Number).toLong() }, generatedAt, manual)

suspend fun SkillCardRow.card() = EnvSoundPresentation.decorate(storedCard())

fun SkillCardRow.entities() = JSONArray(aliasesJson).elements().map { it.toString() }.toSet() + entity

internal fun SkillCardRow.originalFields() = copy(editedValuesJson = null).storedCard()

internal suspend fun SkillDao.editCardFields(id: Long, changes: Map<String, FieldValue>) = transaction {
    val row = requireNotNull(activeCard(id)) { "卡片已删除" }
    val card = row.storedCard()
    val fields = card.fields.associateBy { it.key }
    require(fields.keys.containsAll(changes.keys)) { "卡片字段已变化，请重新打开" }
    val updated = card.values + changes.mapValues { (key, value) ->
        when (fields.getValue(key).type) {
            FieldType.Text, FieldType.Paragraph -> FieldValue(text = value.text?.trim()?.takeIf { it.isNotEmpty() })
            FieldType.Bullets, FieldType.Tags -> value.items.indices.filter { value.items[it].isNotBlank() }.let { kept ->
                FieldValue(items = kept.map { value.items[it].trim() }, sections = if (value.sections.size == value.items.size) kept.map { value.sections[it] } else emptyList(),
                    refs = if (value.refs.size == value.items.size) kept.map { value.refs[it] } else emptyList())
            }
            FieldType.Quotes -> FieldValue(quotes = value.quotes.mapNotNull { quote ->
                quote.text.trim().takeIf(String::isNotEmpty)?.let { quote.copy(text = it) }
            })
            FieldType.Number -> {
                require(value.number?.isFinite() != false) { "请输入有效数字" }
                FieldValue(number = value.number, unit = value.unit?.trim()?.takeIf(String::isNotEmpty))
            }
            FieldType.Checklist -> {
                val kept = value.items.indices.filter { value.items[it].isNotBlank() }
                FieldValue(items = kept.map { value.items[it].trim() }, checked = kept.map { value.checked.getOrNull(it) == true },
                    refs = if (value.refs.size == value.items.size) kept.map { value.refs[it] } else emptyList())
            }
            FieldType.Rating -> {
                require(value.rating == null || value.rating in 1..5) { "评分应为 1～5" }
                FieldValue(rating = value.rating)
            }
        }
    }
    if (updated != card.values) saveEditedValues(id, SkillJson.values(updated).toString())
}
