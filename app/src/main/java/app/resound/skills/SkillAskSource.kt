package app.resound.skills

import app.resound.net.Obj
import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.ask.sources.*
import app.resound.skills.core.SkillCardPush
import org.json.JSONArray
import org.json.JSONObject

internal fun SourceDatabase.skillCards(): AskSourceProvider {
    val window = "FROM skill_cards WHERE ${overlap("skill_cards", "at", "endAt")} AND deletedAt IS NULL"
    val records = rows("skills", "技能卡片", "各技能按时间生成的卡片内容、完整清单和按技能统计的张数",
        "skill_cards", "at", """SELECT id,at,skillName,title,summary,COALESCE(editedValuesJson,valuesJson),fieldsJson,endAt
            $window""", CollectionMode.OnDemand, kinds = setOf("skill"), orderByTime = "at DESC,id DESC") { c, _ ->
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
            fields = Obj().put("start",time(c.getLong(1))).put("end",if (c.isNull(7)) null else time(c.getLong(7))))
    }
    return object : AskSourceProvider by records {
        private suspend fun list(range: AskRange): List<Obj> {
            val cards = mutableListOf<Obj>()
            scan("SELECT skillName,at,title $window ORDER BY at DESC,id DESC",
                arrayOf(range.start(zone),range.end(zone))) { c ->
                cards += Obj().put("skillName",c.text(0)).put("time",time(c.getLong(1))).put("title",c.text(2))
                true
            }
            return cards
        }
        override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj) =
            records.query(range,keywords,limit,filters).copy(listing = list(range))

        override suspend fun stats(range: AskRange, filters: Obj): AskPage {
            val cards = list(range)
            val counts = Obj()
            for (card in cards) {
                val name = card.getString("skillName")
                counts.put(name,counts.optInt(name) + 1)
            }
            val page = records.stats(range,filters)
            page.records.firstOrNull()?.fields?.put("bySkill",counts)
            return page.copy(listing = cards)
        }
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
