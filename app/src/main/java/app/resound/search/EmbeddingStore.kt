package app.resound.search

import app.resound.data.CaptureDatabase
import app.resound.data.readSql
import app.resound.data.writeSql
import java.lang.ref.WeakReference

interface Embedder {
    val model: String
    fun ready(): Boolean
    fun embed(text: String, query: Boolean = false): FloatArray
}

class EmbeddingStore(private val db: CaptureDatabase) {
    data class Document(val kind: String, val id: Long, val text: String)

    // 先按 (kind,refId) 排除已有向量；仅对本批缺少向量的行拼接正文。
    // 保存时直接按对应表的主键校验快照，避免逐条扫描整个 UNION。
    private enum class Source(val kind: String, val text: String, val from: String) {
        Event("event", "d.title||char(10)||d.summary||char(10)||d.pointsJson", "memory_events d WHERE d.deleted=0"),
        Item("item", "d.category||char(10)||d.content", """memory_items d LEFT JOIN memory_events e ON e.id=d.eventId
            WHERE d.deleted=0 AND (e.id IS NULL OR e.deleted=0)""");

        fun missing(fields: String) = """SELECT $fields FROM $from AND d.id>? AND d.id<=?
            AND NOT EXISTS (SELECT 1 FROM embeddings v WHERE v.kind='$kind' AND v.refId=d.id AND v.model=?)
            ORDER BY d.id LIMIT ?"""
    }

    // 一轮固定两个主键上界，持续写入事件也不会饿死旧条目。游标只作提示，走到尾部从头补查
    // 本轮新插入或编辑的低编号记录。重启丢掉游标也只会多查一次已完成的行。
    internal data class Cursor(val eventEnd: Long, val itemEnd: Long, val event: Long = Long.MIN_VALUE, val item: Long = Long.MIN_VALUE)
    internal data class Page(val documents: List<Document>, val next: Cursor?)
    private data class Hint(val db: WeakReference<CaptureDatabase>, val model: String, val cursor: Cursor)
    private companion object { @Volatile var hint: Hint? = null }

    private fun cursor(model: String) = hint?.takeIf { it.db.get() === db && it.model == model }?.cursor
    internal fun advance(model: String, next: Cursor?) {
        hint = next?.let { Hint(WeakReference(db), model, it) }
    }

    private suspend fun read(model: String, cursor: Cursor, probe: Boolean): List<Document> {
        val limit = if (probe) 1 else 64
        val result = mutableListOf<Document>()
        suspend fun append(source: Source, after: Long, end: Long) {
            if (after >= end || result.size == limit) return
            val fields = if (probe) "d.id" else "d.id,${source.text}"
            db.readSql(source.missing(fields), arrayOf(after, end, model, limit - result.size)) { c ->
                while (c.step()) result.add(Document(source.kind, c.getLong(0), if (probe) "" else c.getText(1)))
            }
        }
        append(Source.Event, cursor.event, cursor.eventEnd)
        append(Source.Item, cursor.item, cursor.itemEnd)
        return result
    }

    internal suspend fun hasPending(model: String): Boolean {
        val current = cursor(model)
        if (current != null && read(model, current, true).isNotEmpty()) return true
        return read(model, Cursor(Long.MAX_VALUE, Long.MAX_VALUE), true).isNotEmpty()
    }

    internal suspend fun page(model: String, current: Cursor? = cursor(model)): Page {
        val start = current ?: db.readSql("SELECT (SELECT MAX(id) FROM memory_events), (SELECT MAX(id) FROM memory_items)") {
            check(it.step())
            Cursor(if (it.isNull(0)) Long.MIN_VALUE else it.getLong(0), if (it.isNull(1)) Long.MIN_VALUE else it.getLong(1))
        }
        val docs = read(model, start, false)
        if (docs.isEmpty() && current != null) return page(model, null)
        val last = docs.lastOrNull()
        val next = when {
            last == null || docs.size < 64 -> null
            last.kind == "event" -> start.copy(event = last.id)
            else -> start.copy(event = start.eventEnd, item = last.id)
        }
        return Page(docs, next)
    }

    suspend fun pending(model: String): List<Document> = page(model, null).documents

    suspend fun save(document: Document, model: String, vector: FloatArray) {
        val source = Source.entries.firstOrNull { it.kind == document.kind } ?: return
        val normalized = Vectors.normalize(vector)
        db.writeSql("""INSERT OR REPLACE INTO embeddings(kind,refId,model,dim,vector,updatedAt)
            SELECT '${source.kind}',d.id,?,?,?,? FROM ${source.from} AND d.id=? AND ${source.text}=?""",
            arrayOf(model, normalized.size, Vectors.encode(normalized), System.currentTimeMillis(), document.id, document.text))
    }
}
