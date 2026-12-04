package app.resound.marks

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.ask.sources.*

internal fun SourceDatabase.marks() = rows("marks", "手动标记", "用户手动标记的时间点、备注和关联原话", "marks", "at",
    """SELECT m.id,m.at,m.label,(SELECT group_concat(text,' ') FROM (SELECT substr(l.text,1,300) text FROM transcript_lines l
        WHERE l.startAt >= m.at-m.beforeMillis-COALESCE((SELECT duration FROM history_bounds WHERE source='transcript_lines'),1e25)
        AND l.startAt<=m.at+m.afterMillis AND l.endAt>=m.at-m.beforeMillis
        AND (l.eventId IS NULL OR EXISTS(SELECT 1 FROM memory_events e WHERE e.id=l.eventId AND e.deleted=0))
        ORDER BY l.startAt LIMIT 4)) FROM marks m WHERE m.at>=?1 AND m.at<?2""", CollectionMode.OnDemand, kinds = setOf("mark"), orderByTime = "m.at DESC") { c, _ ->
    Observation(AskSource("mark", c.getLong(0), c.getLong(1), "手动标记", (c.text(2)+" "+c.text(3)).trim().ifBlank { "标记于 "+time(c.getLong(1)) }.take(900)))
}
