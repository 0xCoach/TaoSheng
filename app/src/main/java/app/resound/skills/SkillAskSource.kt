package app.resound.skills

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.ask.sources.*
import app.resound.skills.core.SkillCardPush
import org.json.JSONArray
import org.json.JSONObject

internal fun SourceDatabase.skillCards(): AskSourceProvider {
    val records = rows("skills", "技能卡片", "各技能按时间生成的卡片内容",
        "skill_cards", "at", """SELECT id,at,skillName,title,summary,COALESCE(editedValuesJson,valuesJson),fieldsJson,endAt
            FROM skill_cards WHERE ${overlap("skill_cards", "at", "endAt")} AND deletedAt IS NULL""", CollectionMode.OnDemand, kinds = setOf("skill"), orderByTime = "at DESC,id DESC") { c, _ ->
        val fields = SkillJson.fields(JSONArray(c.text(6).ifBlank { "[]" }))
        val values = SkillJson.values(JSONObject(c.text(5).ifBlank { "{}" }))
        val brief = listOf(c.text(3), c.text(4)).filter(String::isNotBlank).joinToString("：")
        val body = buildList {
            if (brief.isNotEmpty()) add(brief)
            for (field in fields) {
                val value = values[field.key] ?: continue
                val lines = SkillCardPush.lines(field, value, ::time, Double::toString)
                if (lines.isNotEmpty()) add("${field.label}：" + lines.joinToString("\n"))
            }
        }.joinToString("\n")
        Observation(AskSource("skill", c.getLong(0), c.getLong(1), c.text(2), body.take(900)), brief = brief.ifBlank { body },
            fields = app.resound.net.Obj().put("start",time(c.getLong(1))).put("end",if (c.isNull(7)) null else time(c.getLong(7))))
    }
    return object : AskSourceProvider by records {
        override suspend fun planningDescription(): String {
            val names = mutableListOf<String>()
            scan("""SELECT skillName FROM skill_cards WHERE deletedAt IS NULL AND trim(skillName)<>''
                GROUP BY skillName ORDER BY max(at) DESC,skillName LIMIT 8""", emptyArray()) {
                names += it.text(0)
                true
            }
            return info.planningDescription + if (names.isEmpty()) "" else names.joinToString("、","。最近有卡片的技能：")
        }
        override suspend fun daySummary(day: kotlinx.datetime.LocalDate) = records.firstBrief(day)
    }
}
