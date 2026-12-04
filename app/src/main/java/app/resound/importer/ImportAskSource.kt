package app.resound.importer

import app.resound.ask.AskSource
import app.resound.ask.sources.*
import app.resound.data.readSql
import app.resound.net.Obj
import java.util.UUID

internal fun SourceDatabase.imports() = rows("imports", "导入录音", "提供导入来源、导入与录音时间、录音时长和关联原话",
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
        ORDER BY coalesce(r.importedAt,r.startAt) DESC,r.id DESC""",
    setOf("device_transfers","folder_recordings","segments","transcript_lines"), setOf("import_record"),
    coverage = {
        val lastRecording = db.readSql("""SELECT max(endAt) FROM import_records WHERE startAt >=
            (SELECT max(startAt) FROM import_records)-coalesce((SELECT duration FROM history_bounds WHERE source='import_records'),1e25)""") { c ->
            if (c.step() && !c.isNull(0)) time(c.getLong(0)).take(10) else null
        }
        listOfNotNull(lastRecording, maximum("import_records","importedAt")).maxOrNull()
    }) { c, range ->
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
        append(imported?.let { "，导入于 ${time(it)}" } ?: "，导入时间未记录")
        if (!c.isNull(9)) {
            fields.put("lineId",c.getLong(9))
            append("，关联原话：").append(c.text(10))
        }
    }
    val at = imported?.takeIf { it >= range.start(zone) && it < range.end(zone) } ?: start
    Observation(AskSource("import_record", c.getLong(0), at, c.text(4), quote), origin, duration, fields = fields)
}
