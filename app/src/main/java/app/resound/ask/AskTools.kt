package app.resound.ask

import app.resound.diagnostics.FailureNotes

import app.resound.ask.core.AskDateException
import app.resound.ask.core.AskTime
import app.resound.ask.core.AskToolStore
import app.resound.ask.core.AskToolsCore
import app.resound.search.Embedder
import app.resound.search.SearchTokens
import app.resound.search.Vectors
import app.resound.things.FindThingsTool
import app.resound.transcribe.VoiceInputMetadata

import app.resound.data.*
import app.resound.importer.notesFor
import app.resound.importer.noteMatches
import app.resound.context.PlaceAt
import org.json.JSONObject
import kotlinx.coroutines.ensureActive
import java.time.ZoneId

/** 保留原有 SQL 投影和过滤约定；所有模型参数只作为 SQL 绑定值。 */
class AskTools(
    private val db: CaptureDatabase,
    private val spec: JSONObject,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val embedder: () -> Embedder? = { null },
) {
    data class Query(val sql: String, val args: List<Any>, val kind: String)
    internal val core = AskToolsCore(object : AskToolStore {
        override suspend fun read(query: AskToolsCore.Query) = read(Query(query.sql, query.args, query.kind)).map { it.toString() }
        override suspend fun visitTitles(query: AskToolsCore.Query, accept: (Long, String, Long?, Long) -> Unit) =
            db.readSql(query.sql, query.args.toTypedArray()) { clock ->
                while (clock.step()) accept(clock.getLong(0),clock.getText(1),if (clock.isNull(2)) null else clock.getLong(2),clock.getLong(3))
            }
        override fun terms(words: List<String>) = SearchTokens.terms(words)
        override suspend fun noteMatches(words: List<String>) = db.noteMatches(words)
        override suspend fun semantic(names: List<String>, args: String, text: String, stays: List<PlaceAt>?) = semantic(names, JSONObject(args), text, stays)
        override fun merge(keyword: List<Long>, semantic: List<Long>) = Vectors.merge(keyword, semantic)
        override suspend fun findThings(args: String, sources: MutableList<AskSource>) = FindThingsTool(db, zone).execute(JSONObject(args), sources).toString()
    }, spec.toString(), kotlinx.datetime.TimeZone.of(zone.id))
    fun query(name: String, input: JSONObject, ids: List<Long>? = null, stays: List<PlaceAt>? = null): Query = dateResult {
        core.query(name, input.toString(), ids, stays).let { Query(it.sql, it.args, it.kind) }
    }

    private suspend fun read(q: Query): List<JSONObject> {
        val rows = readRows(q)
        if (q.kind == "event" && rows.firstOrNull()?.has("summary") == true) {
            val notes = db.imports().notesFor(rows.map { it.getLong("id") })
            for (row in rows) notes[row.getLong("id")]?.let { row.put("notes", it.take(900)) }
        }
        return rows
    }

    private suspend fun readRows(q: Query): List<JSONObject> = db.readSql(q.sql, q.args.toTypedArray()) { cursor ->
        buildList {
            while (cursor.step()) {
                val row = JSONObject()
                cursor.columnNames.forEachIndexed { i, column ->
                    row.put(if (column == "voiceInputJson") "voice_input" else column, when {
                        cursor.isNull(i) -> JSONObject.NULL
                        column == "voiceInputJson" -> VoiceInputMetadata.read(cursor.getText(i))?.let { VoiceInputMetadata.json(it.copy(before = it.before?.take(750),
                            after = it.after?.take(750))) } ?: JSONObject.NULL
                        column in setOf("points", "people") && cursor.getText(i).length > 900 -> {
                            // 先解析完整列表再限长，避免从 JSON 字符串中间截断。
                            val values = runCatching { org.json.JSONArray(cursor.getText(i)) }.getOrNull()
                            val list = org.json.JSONArray()
                            var remaining = 900
                            if (values != null) for (j in 0 until values.length()) {
                                if (remaining <= 0) break
                                val value = values.opt(j) as? String ?: continue
                                list.put(value.take(remaining))
                                remaining -= value.length + 1
                            }
                            list.toString()
                        }
                        column == "starred" -> cursor.getInt(i) != 0
                        column in setOf("id", "at", "starred_at", "endMillis") -> cursor.getLong(i)
                        else -> cursor.getText(i).take(900)
                    })
                }
                add(row.put("kind", q.kind))
            }
        }
    }

    private fun withoutKeywords(args: JSONObject) = JSONObject(args.toString()).apply { remove("keywords") }

    private suspend fun semanticIds(name: String, args: JSONObject, vector: FloatArray, model: String, stays: List<PlaceAt>?): List<Pair<Long, Double>> {
        val base = query(name, withoutKeywords(args), stays = stays)
        val kind = base.kind
        val prefix = if (kind == "item") "i" else "e"
        val table = spec.getJSONObject(name).getString("table")
        val from = table + " WHERE " + base.sql.substringAfterLast(" FROM $table WHERE ").substringBeforeLast(" ORDER BY ")
        // 使用与关键词完全相同的时间/类别/状态/删除过滤；向量不进入云端。
        val sql = "SELECT v.refId,v.dim,v.vector FROM embeddings v JOIN $from AND v.kind=? AND v.refId=$prefix.id AND v.model=?"
        val best = mutableListOf<Pair<Long,Double>>()
        var after: Long? = null
        do {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val page = if(after==null) sql else "$sql AND v.refId>?"
            val argsForPage = base.args + listOf(kind,model) + listOfNotNull(after)
            var count=0
            db.readSql("$page ORDER BY v.refId LIMIT 256",argsForPage.toTypedArray()) { c ->
                while(c.step()) {
                    count++
                    after=c.getLong(0)
                    val values=runCatching { Vectors.decode(c.getBlob(2),c.getLong(1).toInt()) }.onFailure {
                        FailureNotes.record("ask/AskTools.kt:69",it)
                    }.getOrNull() ?: continue
                    val score=Vectors.cosine(vector,values)
                    if(score.isFinite())best+=c.getLong(0) to score
                }
            }
            best.sortByDescending { it.second }
            if(best.size>20)best.subList(20,best.size).clear()
        } while(count==256)
        return best
    }

    private suspend fun semantic(names: List<String>, args: JSONObject, text: String, stays: List<PlaceAt>? = null): Map<String, List<Pair<Long, Double>>> {
        val local = embedder() ?: return emptyMap()
        return try {
            if (!local.ready()) emptyMap() else {
                val vector = Vectors.normalize(local.embed(text, query = true))
                names.associateWith { semanticIds(it, args, vector, local.model, stays) }
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (caught: Exception) {
            FailureNotes.record("ask/AskTools.kt:85", caught)
            emptyMap() } // 模型缺失或无法加载时静默退回关键词。
        finally { if (local is AutoCloseable) local.close() }
    }

    suspend fun execute(name: String, args: JSONObject, sources: MutableList<AskSource>): JSONObject = execute(name, args, sources, null)
    internal suspend fun execute(name: String, args: JSONObject, sources: MutableList<AskSource>, stays: List<PlaceAt>?): JSONObject = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        dateResult { JSONObject(core.execute(name, args.toString(), sources, stays)) }
    }
    companion object {
        fun timestamp(value: String, end: Boolean, zone: ZoneId): Long = dateResult {
            AskTime.timestamp(value, end, kotlinx.datetime.TimeZone.of(zone.id))
        }
    }
}

/** 日期异常保留旧安卓入口类型，供既有调用方处理。 */
private inline fun <T> dateResult(block: () -> T): T = try { block() }
catch (e: AskDateException) { throw java.time.DateTimeException(e.message, e) }
