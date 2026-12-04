package app.resound.voiceprint

import app.resound.ask.core.*
import app.resound.ask.AskSource
import app.resound.ask.sources.*
import app.resound.net.Obj

internal fun SourceDatabase.people(): AskSourceProvider {
    val records = rows("people", "人物", "提供已登记的名字、各人的发言句数、最近发言时段及关联事件",
        "transcript_lines", "startAt", """
            SELECT p.id,p.createdAt,p.createdAt,p.name,NULL,NULL,0,0,p.createdAt,NULL,NULL,p.createdAt FROM voiceprint_people p
            WHERE p.createdAt>=?1 AND p.createdAt<?2
            UNION ALL
            SELECT g.*,anchor.startAt FROM (
                SELECT max(l.id) AS lineId,min(l.startAt),max(l.endAt),coalesce(p.name,nullif(trim(l.speakerName),'')) AS speaker,
                    e.id,substr(e.title,1,100),1,count(*),max(l.startAt),e.startAt,e.endAt
                FROM transcript_lines l LEFT JOIN voiceprint_people p ON p.id=l.speakerPersonId
                LEFT JOIN memory_events e ON e.id=l.eventId
                WHERE ${overlap("transcript_lines","l.startAt","l.endAt")} AND l.voiceInputJson IS NULL
                AND (p.id IS NOT NULL OR nullif(trim(l.speakerName),'') IS NOT NULL)
                AND (l.eventId IS NULL OR e.deleted=0)
                GROUP BY speaker,e.id,CASE WHEN e.id IS NULL THEN l.segmentId END
            ) g JOIN transcript_lines anchor ON anchor.id=g.lineId ORDER BY 9 DESC,7 DESC,1 DESC""", CollectionMode.OnDemand,
        setOf("voiceprint_people","memory_events"), setOf("known_person","person_speech"),
        filters = listOf(AskFilter("name",AskFilterType.Text,"按人物姓名查找","人名"))) { c, _ ->
        val at = c.getLong(1)
        val name = c.text(3).take(80)
        val speech = c.getInt(6) == 1
        val sentences = c.getLong(7)
        val group = if (speech) "发言·$name" else "登记·$name"
        val fields = Obj().put("name",name)
        val quote = if (speech) {
            fields.put("sentenceCount",sentences).put("start",time(at)).put("end",time(c.getLong(2)))
            if (!c.isNull(4)) fields.put("eventId",c.getLong(4)).put("eventTitle",c.text(5))
                .put("eventStart",time(c.getLong(9))).put("eventEnd",time(c.getLong(10)))
            "$name 在 ${time(at)} 至 ${time(c.getLong(2))} 发言 $sentences 句" + if (c.isNull(4)) "" else "，关联事件：${c.text(5)}"
        } else "登记人物：$name"
        Observation(AskSource(if (speech) "person_speech" else "known_person", c.getLong(0), c.getLong(11), name, quote),
            group, groupCount = if (speech) sentences else 1L, counts = mapOf("sentenceCount" to sentences), fields = fields)
    }
    return object : AskSourceProvider by records {
        override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj): AskPage {
            val name = filters.opt("name") as? String
            return records.matching(range,keywords,limit) { name == null || it.record.title.equals(name,true) }
        }
    }
}
