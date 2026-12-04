package app.resound.voiceprint

import app.resound.ask.core.*
import app.resound.ask.AskSource
import app.resound.ask.sources.*
import app.resound.net.Obj

internal fun SourceDatabase.people(): AskSourceProvider {
    val records = rows("people", "人物", "已登记的人物清单、各人的发言句数和最近出现时间；按姓名可查发言时段和关联事件",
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
        filters = listOf(AskFilter("name",AskFilterType.Text,"按人物姓名查找","人名")), matches = { row, filters ->
            val name = filters.opt("name") as? String
            name == null || row.record.title.equals(name,true)
        }, listRows = { RecordList { row ->
            Obj(row.fields.toString()).put("time",time(row.record.at))
        } }) { c, _ ->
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
    // 先按时间索引圈出发言，再与本期登记合并。只有已登记的人进入名册。
    val rosterSql = """WITH speech AS (
        SELECT p.id AS personId,l.startAt AS at FROM transcript_lines l
        JOIN voiceprint_people p ON (p.id=l.speakerPersonId OR
            (l.speakerPersonId IS NULL AND p.name=l.speakerName))
        WHERE ${overlap("transcript_lines","l.startAt","l.endAt")} AND l.voiceInputJson IS NULL
        AND (l.eventId IS NULL OR EXISTS(SELECT 1 FROM memory_events e WHERE e.id=l.eventId AND e.deleted=0))
    ), appearances AS (
        SELECT id AS personId,createdAt AS observed,NULL AS spoken FROM voiceprint_people WHERE createdAt>=?1 AND createdAt<?2
        UNION ALL SELECT personId,at,at FROM speech
    )
    SELECT p.id,p.name,count(a.spoken),max(a.spoken),max(a.observed)
        FROM appearances a JOIN voiceprint_people p ON p.id=a.personId
        GROUP BY p.id ORDER BY max(a.observed) DESC,p.id DESC"""
    suspend fun roster(range: AskRange): List<AskRecord> {
        val result = mutableListOf<AskRecord>()
        scan(rosterSql,arrayOf(range.start(zone),range.end(zone))) { c ->
            val name = c.text(1)
            val count = c.getLong(2)
            val last = if (c.isNull(3)) null else time(c.getLong(3))
            val fields = Obj().put("name",name).put("sentenceCount",count).put("lastSeen",last)
            val quote = "$name，发言 ${count} 句" + (last?.let { "，最近出现 $it" } ?: "")
            result += AskRecord(AskSource("known_person",c.getLong(0),c.getLong(4),name,quote),fields)
            true
        }
        return result
    }
    return object : AskSourceProvider by records {
        override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj): AskPage {
            if (filters.has("name")) return records.query(range,keywords,limit,filters)
            val people = roster(range)
            val matches = if (keywords.isEmpty()) people else people.filter { person ->
                keywords.any { person.source.title.contains(it,true) || person.source.quote.contains(it,true) }
            }
            val listing = matches.map { AskListEntry(it.fields,it.source) }
            return AskPage(matches.take(limit),matches.size > limit,Obj().put("matchedCount",matches.size),listing)
        }
        override suspend fun stats(range: AskRange, filters: Obj): AskPage {
            if (filters.has("name")) return records.stats(range,filters)
            val people = roster(range)
            val first = people.firstOrNull() ?: return AskPage(emptyList())
            val count = people.sumOf { it.fields.getLong("sentenceCount") }
            val quote = "已登记人物 ${people.size} 人，范围内共发言 ${count} 句。"
            return AskPage(listOf(AskRecord(first.source.copy(quote = quote),
                Obj().put("count",people.size).put("sentenceCount",count))))
        }
        override suspend fun daySummary(day: kotlinx.datetime.LocalDate) =
            stats(AskRange(day.toString(),day.toString())).records.firstOrNull()
    }
}
