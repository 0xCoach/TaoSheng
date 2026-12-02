package app.resound.ask.core

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.ask.*
import app.resound.net.Arr as JSONArray
import app.resound.net.Obj as JSONObject

data class AskContextRecord(val eventId: Long?, val at: Long, val title: String, val summary: String, val content: String?, val category: String?)
data class AskContextLine(val id: Long, val at: Long, val text: String, val speaker: String, val voiceInput: String?)
interface AskContextStore {
    suspend fun refresh(source: AskSource): String?
    suspend fun record(source: AskSource): AskContextRecord
    suspend fun lines(eventId: Long?): List<AskContextLine>
}
class AskContextCore(private val store: AskContextStore) {
    /** 追问只刷新最近回答引用的少量记录；不重发旧来源快照，不额外调用模型。 */
    suspend fun followUp(history: List<AskMessage>, followUp: Boolean? = null): AskContext? {
        if (followUp == false) return null
        val recent = history.takeLast(12)
        val previous = recent.lastOrNull { it.role == AskRole.Assistant }?.sources.orEmpty()
        val candidates = previous.ifEmpty { recent.lastOrNull { it.role == AskRole.User && it.sources.isNotEmpty() }?.sources.orEmpty() }
            .distinctBy { it.kind to it.id }.take(8)
        if (candidates.isEmpty()) return null
        val results = JSONArray(); val previousRows = mutableListOf<Pair<AskSource, String>>()
        for (candidate in candidates) {
            val row = store.refresh(candidate)?.let(::JSONObject) ?: continue
            row.put("ref", previousRows.size + 1)
            results.put(row)
            if (results.toString().length > 6000) { results.remove(results.length() - 1); break }
            previousRows += AskSource(candidate.kind, candidate.id, row.getLong("at"), row.getString("title"), row.getString("quote")) to row.toString()
        }
        return AskContext("", emptyList(), previous = previousRows, followUp = followUp)
    }

    suspend fun read(source: AskSource): AskContext {
        require(source.kind in setOf("event", "item"))
        val item = source.kind == "item"
        val record = store.record(source)
        val data = JSONObject().put("title", record.title.take(300)).put("summary", record.summary.take(2000))
        if (item) data.put("content", requireNotNull(record.content).take(2000)).put("category", record.category)
        val sources = mutableListOf(AskSource(source.kind, source.id, record.at, if (item) requireNotNull(record.category) else record.title, ""))
        val lines = JSONArray(); var budget = 12000 - data.toString().length
        for (row in store.lines(record.eventId)) {
            if (budget <= 0) break
            val quote = row.text.take(minOf(900, budget))
            sources += AskSource("line", row.id, row.at, row.speaker, quote)
            val line = JSONObject().put("ref", sources.size).put("text", quote).put("speaker", row.speaker)
            row.voiceInput?.let { raw ->
                val meta = JSONObject(raw)
                if (meta.toString().length < budget - quote.length - 100) { line.put("voice_input", meta); budget -= meta.toString().length }
            }
            lines.put(line)
            budget -= quote.length + 100
        }
        data.put("ref", 1).put("kind", source.kind).put("id", source.id).put("lines", lines)
        return AskContext(BuiltinPromptTemplates.render("ask.selected_user", "DATA" to data.toString()), sources, selected = true)
    }
}
