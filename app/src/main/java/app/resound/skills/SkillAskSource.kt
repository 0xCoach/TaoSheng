package app.resound.skills

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.ask.sources.*

internal fun SourceDatabase.skillCards() = rows("skills", "技能卡片", "提供按技能名称与时间保存的卡片内容",
    "skill_cards", "at", """SELECT id,at,skillName,title,summary,COALESCE(editedValuesJson,valuesJson)
        FROM skill_cards WHERE ${overlap("skill_cards", "at", "endAt")} AND deletedAt IS NULL ORDER BY at DESC,id DESC""", kinds = setOf("skill")) { c, _ ->
    Observation(AskSource("skill", c.getLong(0), c.getLong(1), c.text(2),
        listOf(c.text(3), c.text(4), c.text(5)).joinToString(" ").take(900)))
}
