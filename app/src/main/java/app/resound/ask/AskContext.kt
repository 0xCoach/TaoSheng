package app.resound.ask

import app.resound.ask.core.AskContextCore
import app.resound.ask.core.AskContextLine
import app.resound.ask.core.AskContextRecord
import app.resound.ask.core.AskContextStore
import app.resound.transcribe.VoiceInputMetadata

import app.resound.data.*
import app.resound.importer.notesFor
import app.resound.importer.withNotes
import org.json.JSONObject

class AskContextReader(private val db: CaptureDatabase, private val catalog: app.resound.ask.core.AskSourceCatalog? = null) : AskContextStore {
    private val core = AskContextCore(this, catalog?.zone ?: kotlinx.datetime.TimeZone.currentSystemDefault())
    suspend fun followUp(history: List<AskMessage>, followUp: Boolean? = null) = core.followUp(history, followUp)
    suspend fun read(source: AskSource) = core.read(source)

    override suspend fun refresh(source: AskSource): String? {
        val eventQuote = "COALESCE((SELECT group_concat(text,char(10)) FROM (SELECT substr(text,1,900) AS text FROM transcript_lines WHERE eventId=e.id ORDER BY startAt,id LIMIT 8)), '')"
        val lineEnd = if (catalog != null) "l.endAt AS endMillis," else ""
        val eventEnd = if (catalog != null) "e.endAt AS endMillis," else ""
        val sql = when (source.kind) {
            "line" -> """SELECT l.id,l.startAt AS at,${lineEnd}COALESCE(l.speakerName,l.speakerTag,'某人') AS title,l.text AS quote
                FROM transcript_lines l WHERE l.id=? AND (l.eventId IS NULL OR EXISTS(SELECT 1 FROM memory_events e WHERE e.id=l.eventId AND e.deleted=0))"""
            "event" -> "SELECT e.id,e.startAt AS at,${eventEnd}e.title,e.summary,$eventQuote AS quote FROM memory_events e WHERE e.id=? AND e.deleted=0"
            "item" -> """SELECT i.id,COALESCE(e.startAt,i.createdAt) AS at,i.category AS title,i.content AS summary,i.status,
                COALESCE((SELECT l.text FROM transcript_lines l WHERE l.id=i.lineId),NULLIF($eventQuote,''),i.sourceText,'') AS quote
                FROM memory_items i LEFT JOIN memory_events e ON e.id=i.eventId
                WHERE i.id=? AND i.deleted=0 AND i.mergedInto IS NULL AND (e.id IS NULL OR e.deleted=0)"""
            else -> return catalog?.refresh(source)?.toString()
        }
        val refreshed = db.readSql(sql, arrayOf(source.id)) { c ->
            if (!c.step()) null else JSONObject().apply {
                put("kind", source.kind)
                c.columnNames.forEachIndexed { i, name ->
                    put(name, if (name in setOf("id", "at","endMillis")) c.getLong(i) else if (c.isNull(i)) "" else c.getText(i).take(if (name == "title") 100 else 900))
                }
            }
        } ?: return null
        if (source.kind == "event") db.imports().notesFor(listOf(source.id))[source.id]?.let {
            refreshed.put("notes", it.take(900))
        }
        return refreshed.toString()
    }

    override suspend fun record(source: AskSource): AskContextRecord {
        require(source.kind in setOf("event", "item"))
        // 只信库里的当前内容；不用调用方传来的标题/摘要，以免已删除内容继续被上传。
        val item = source.kind == "item"
        val sql = if (item) """SELECT e.id,COALESCE(e.title,i.category),COALESCE(e.summary,i.sourceText,''),COALESCE(e.startAt,i.createdAt),i.content,i.category FROM memory_items i
            LEFT JOIN memory_events e ON e.id=i.eventId WHERE i.id=? AND i.deleted=0 AND (e.id IS NULL OR e.deleted=0)"""
            else "SELECT id,title,summary,startAt FROM memory_events WHERE id=? AND deleted=0"
        val record = db.readSql(sql, arrayOf(source.id)) { c ->
            require(c.step()) { "这条记录已不存在" }
            AskContextRecord(if (c.isNull(0)) null else c.getLong(0), c.getLong(3), c.getText(1), c.getText(2),
                if (item) c.getText(4) else null, if (item) c.getText(5) else null)
        }
        if (item) return record
        val notes = db.imports().notesFor(listOf(source.id))[source.id]
        return record.copy(summary = record.summary.withNotes(notes))
    }
    override suspend fun lines(eventId: Long?): List<AskContextLine> =
        db.readSql("SELECT id,startAt,text,coalesce(speakerName,speakerTag,'某人'),voiceInputJson FROM transcript_lines WHERE eventId=? ORDER BY startAt,id LIMIT 40", arrayOf(eventId)) { c ->
            buildList {
                while (c.step()) {
                    val meta = if (c.isNull(4)) null else VoiceInputMetadata.read(c.getText(4))?.let {
                        VoiceInputMetadata.json(it.copy(before = it.before?.take(500), after = it.after?.take(500))).toString()
                    }
                    add(AskContextLine(c.getLong(0), c.getLong(1), c.getText(2), c.getText(3), meta))
                }
            }
        }
}
