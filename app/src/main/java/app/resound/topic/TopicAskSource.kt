package app.resound.topic

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.ask.sources.*

internal fun SourceDatabase.topics(): RecordSource {
    val info = AskSourceInfo("topics", "专题", "提供专题名称、进行时段和最近进展",
        setOf("topics","topic_spans","topic_marks"), "startAt", "index_topic_spans_startAt", setOf("topic","topic_span","topic_mark"))
    return RecordSource(info, zone, { null }, { listOfNotNull(maximum("topics","createdAt"), maximum("topic_spans","startAt")).maxOrNull() }) { range, accept ->
        val end = "COALESCE(s.endAt,t.plannedEndAt,(SELECT MIN(initial.startAt)+14400000 FROM topic_spans initial WHERE initial.topicId=t.id))"
        val progress = "COALESCE((SELECT summary FROM memory_events WHERE id=t.eventId AND deleted=0),(SELECT summary FROM skill_cards WHERE id=t.cardId AND deletedAt IS NULL),'')"
        scan("""SELECT 'topic_span',s.id,s.startAt,$end,t.name,t.status,$progress FROM topic_spans s JOIN topics t ON t.id=s.topicId
            WHERE s.id IN (SELECT id FROM topic_spans WHERE startAt>=?1-COALESCE((SELECT duration FROM history_bounds WHERE source='topic_spans'),1e25) AND startAt<?2
                UNION ALL SELECT duration FROM history_bounds WHERE source GLOB 'topic_open:*')
            AND s.startAt<?2 AND $end>?1 AND t.status!='Cancelled'
            UNION ALL SELECT 'topic',t.id,t.createdAt,t.createdAt,t.name,t.status,$progress FROM topics t
            WHERE createdAt>=?1 AND createdAt<?2 AND status!='Cancelled' AND NOT EXISTS(SELECT 1 FROM topic_spans WHERE topicId=t.id)
            UNION ALL SELECT 'topic_mark',m.id,m.at,m.at,t.name,t.status,'专题标记' FROM topic_marks m JOIN topics t ON t.id=m.topicId
            WHERE m.at>=?1 AND m.at<?2 AND t.status!='Cancelled' ORDER BY 3 DESC""",
            arrayOf(range.start(zone), range.end(zone))) { c ->
            val title = c.text(4).ifBlank { "专题" }
            accept(Observation(AskSource(c.text(0), c.getLong(1), c.getLong(2), title,
                "$title ${time(c.getLong(2))} 至 ${time(c.getLong(3))}，${c.text(5)} ${c.text(6)}".take(900))))
        }
    }
}
