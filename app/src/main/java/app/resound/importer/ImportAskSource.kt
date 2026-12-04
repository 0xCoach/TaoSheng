package app.resound.importer

import app.resound.ask.core.*
import app.resound.ask.AskSource
import app.resound.ask.sources.*
import app.resound.net.Obj
import java.util.UUID

internal fun SourceDatabase.imports(): AskSourceProvider {
    val records = rows("imports", "导入录音", "导入的录音文件，含来源、录音时间、时长和关联原话",
        "import_records", "startAt", """
            SELECT r.id,r.startAt,r.endAt,r.importedAt,substr(r.fileName,1,160),r.kind,r.pendingId,
                EXISTS(SELECT 1 FROM folder_recordings f WHERE f.importRecordId=r.id),
                (SELECT group_concat(d.key, char(10)) FROM device_transfers d WHERE d.phoneStart=r.startAt AND d.imported=1),
                l.id,substr(l.text,1,360)
            FROM import_records r LEFT JOIN transcript_lines l ON l.id=(
                SELECT t.id FROM segments s CROSS JOIN transcript_lines t ON t.segmentId=s.id
                WHERE s.importRecordId=r.id AND (t.eventId IS NULL OR EXISTS(
                    SELECT 1 FROM memory_events e WHERE e.id=t.eventId AND e.deleted=0))
                ORDER BY t.startAt,t.id LIMIT 1)
            WHERE (${overlap("import_records","r.startAt","r.endAt")}) OR (r.importedAt>=?1 AND r.importedAt<?2)
           """, CollectionMode.OnDemand,
        setOf("device_transfers","folder_recordings","segments","transcript_lines"), setOf("import_record"), orderByTime = "coalesce(r.importedAt,r.startAt) DESC,r.id DESC") { c, range ->
        val start = c.getLong(1)
        val end = c.getLong(2)
        val imported = if (c.isNull(3)) null else c.getLong(3)
        val pendingId = c.text(6)
        val origin = when {
            c.getInt(7) != 0 -> "录音文件夹"
            c.text(8).lineSequence().any { it.isNotEmpty() && UUID.nameUUIDFromBytes(it.toByteArray()).toString() == pendingId } -> "外接设备"
            else -> "录音文件"
        }
        val duration = (end - start).coerceAtLeast(0)
        val fields = Obj().put("origin",origin).put("start",time(start)).put("end",time(end))
            .put("durationMs",duration).put("importedAt",imported?.let(::time))
        val quote = buildString {
            append(origin).append("，").append(ImportKind.entries.find { it.name == c.text(5) }?.title ?: "录音")
            append("，录音于 ").append(time(start)).append("，时长 ").append(duration / 1000).append(" 秒")
            imported?.let { append("，导入于 ${time(it)}") }
            if (!c.isNull(9)) {
                fields.put("lineId",c.getLong(9))
                append("，关联原话：").append(c.text(10))
            }
        }
        val at = imported?.takeIf { it >= range.start(zone) && it < range.end(zone) } ?: start
        Observation(AskSource("import_record", c.getLong(0), at, c.text(4), quote), origin, duration, counts = mapOf("missingImportTime" to if (imported == null) 1L else 0L), fields = fields)
    }
    return object : AskSourceProvider by records {
        override suspend fun stats(range: AskRange, filters: Obj): AskPage {
            val page = records.stats(range)
            return page.copy(records = page.records.map { row ->
                val missing = row.fields.getLong("missingImportTime")
                val summary = "共 ${row.fields.getLong("count")} 条导入录音，其中 $missing 条缺导入时间。"
                row.copy(source = row.source.copy(quote = summary))
            })
        }
    }
}
