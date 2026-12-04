package app.resound.voiceprint

import app.resound.ask.AskSource
import app.resound.ask.sources.*
import app.resound.data.readSql
import app.resound.net.Obj

internal fun SourceDatabase.people() = rows("people", "人物", "提供已登记的名字、各人的发言句数、最近发言时段及关联事件",
    "transcript_lines", "startAt", """
        SELECT p.id,p.createdAt,p.createdAt,p.name,NULL,NULL,0 FROM voiceprint_people p
        WHERE p.createdAt>=?1 AND p.createdAt<?2
        UNION ALL
        SELECT l.id,l.startAt,l.endAt,coalesce(p.name,nullif(trim(l.speakerName),'')),e.id,substr(e.title,1,100),1
        FROM transcript_lines l LEFT JOIN voiceprint_people p ON p.id=l.speakerPersonId
        LEFT JOIN memory_events e ON e.id=l.eventId
        WHERE ${overlap("transcript_lines","l.startAt","l.endAt")} AND l.voiceInputJson IS NULL
        AND (p.id IS NOT NULL OR nullif(trim(l.speakerName),'') IS NOT NULL)
        AND (l.eventId IS NULL OR e.deleted=0) ORDER BY 2 DESC,7 DESC,1 DESC""",
    setOf("voiceprint_people","memory_events"), setOf("known_person","person_speech"), coverage = {
        val lastSpeech = db.readSql("""SELECT l.startAt FROM transcript_lines l LEFT JOIN memory_events e ON e.id=l.eventId
            WHERE l.voiceInputJson IS NULL AND (nullif(trim(l.speakerName),'') IS NOT NULL OR EXISTS
            (SELECT 1 FROM voiceprint_people p WHERE p.id=l.speakerPersonId)) AND (l.eventId IS NULL OR e.deleted=0)
            ORDER BY l.startAt DESC LIMIT 1""") { c -> if (c.step()) time(c.getLong(0)).take(10) else null }
        listOfNotNull(lastSpeech, maximum("voiceprint_people","createdAt")).maxOrNull()
    }) { c, _ ->
    val at = c.getLong(1)
    val name = c.text(3).take(80)
    val speech = c.getInt(6) == 1
    val group = if (speech) "发言·$name" else "登记·$name"
    val fields = Obj().put("name",name)
    val quote = if (speech) {
        fields.put("start",time(at)).put("end",time(c.getLong(2)))
        if (!c.isNull(4)) fields.put("eventId",c.getLong(4)).put("eventTitle",c.text(5))
        "$name 在 ${time(at)} 至 ${time(c.getLong(2))} 发言" + if (c.isNull(4)) "" else "，关联事件：${c.text(5)}"
    } else "登记人物：$name"
    Observation(AskSource(if (speech) "person_speech" else "known_person", c.getLong(0), at, name, quote),
        group, counts = mapOf("sentenceCount" to if (speech) 1L else 0L), fields = fields)
}
