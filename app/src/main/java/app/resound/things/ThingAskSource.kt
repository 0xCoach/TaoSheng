package app.resound.things

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.ask.sources.*
import app.resound.net.Arr
import app.resound.net.Obj

internal fun SourceDatabase.things(): AskSourceProvider {
    val history = rows("things","寻物","物品放在哪、借给谁、是否归还，以及是否已确认","thing_records","at",
    """SELECT r.id,r.at,COALESCE(t.name,r.name),r.action,r.status,r.place,r.who,r.sourceText,t.aliasesJson,l.id,l.text,r.sameAsId,l.startAt
        FROM thing_records r INDEXED BY index_thing_records_at LEFT JOIN things t ON t.id=r.thingId LEFT JOIN transcript_lines l ON l.id=r.sourceLineId
        AND (l.eventId IS NULL OR EXISTS(SELECT 1 FROM memory_events e WHERE e.id=l.eventId AND e.deleted=0))
        WHERE r.at>=?1 AND r.at<?2 AND r.status IN ('Accepted','Pending') AND COALESCE(t.deleted,0)=0 ORDER BY r.at DESC""", CollectionMode.OnDemand,
    setOf("things"), kinds = setOf("thing_record"), filters = listOf(
        AskFilter("query",AskFilterType.Text,"物品名称或别名","物品"),AskFilter.Place)) { c, _ ->
    val label = c.text(2)
    val status = if (c.text(4) == "Pending") "未确认" else "已确认"
    val action = when (val raw = c.text(3)) {
        "Placed" -> "放在"
        "Lent" -> "借给"
        "Returned" -> "已归还"
        "TakenAway" -> "已带走"
        else -> raw
    }
    val aliases = runCatching { Arr(c.text(8)) }.getOrElse { Arr() }
    val aliasNames = (0 until aliases.length()).map(aliases::optString)
    val quote = listOf(label,status,action,c.text(5),c.text(6),aliasNames.joinToString(" "),c.text(10)).filter(String::isNotBlank).joinToString(" ").take(900)
    val fields = Obj().put("status",status).put("action",action).put("place",c.text(5))
        .put("aliases",aliases).put("sameAsUncertain",!c.isNull(11)).put("sourceLineId", if (c.isNull(9)) null else c.getLong(9))
    Observation(AskSource("thing_record",c.getLong(0),c.getLong(1),label,quote),fields = fields)
    }
    return object : AskSourceProvider by history {
        override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj): AskPage {
            require(filters.keys().all { it == "place" || it == "query" })
            val item = filters.opt("query") as? String
            val place = filters.opt("place") as? String
            return history.matching(range, keywords, limit) { row ->
                (place == null || row.fields.optString("place").contains(place,true)) &&
                    (item == null || row.record.title.contains(item,true) || row.fields.getJSONArray("aliases").let { aliases ->
                        (0 until aliases.length()).any { aliases.optString(it).contains(item,true) }
                    })
            }
        }
    }
}
