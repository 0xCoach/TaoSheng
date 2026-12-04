package app.resound.ask

import app.resound.diagnostics.FailureNotes

import app.resound.net.Arr as JSONArray
import app.resound.net.Obj as JSONObject

object AskCitations {
    private val marker = Regex("\\[\\^(\\d+)\\]")
    private val definition = Regex("""^[ \t]*\[\^\d+\][ \t]*[:：].*\r?$""")
    private val unfinished = Regex("""^[ \t]*(?:\[|\[\^\d*|\[\^\d+\][ \t]*)\r?$""")

    internal fun body(text: String, streaming: Boolean = false): String {
        val lines = text.split('\n')
        var end = lines.size
        while (end > 0 && lines[end - 1].isBlank()) end--
        var cut = end
        if (streaming && cut > 0 && unfinished.matches(lines[cut - 1])) cut--
        while (cut > 0 && (definition.matches(lines[cut - 1]) || lines[cut - 1].isBlank())) cut--
        return if (cut < end) lines.take(cut).joinToString("\n").trimEnd() else text
    }

    data class Parsed(val text: String, val sources: List<AskSource>, val invalid: Boolean)
    /** 合约没有 ref 字段：按正文首次引用顺序重编号，正文 [^n] 始终对应 sources[n-1]。 */
    fun parse(text: String, available: List<AskSource>): Parsed {
        val selected = mutableListOf<AskSource>(); var invalid = false
        val normalized = marker.replace(body(text)) { m ->
            val source = m.groupValues[1].toIntOrNull()?.let { available.getOrNull(it - 1) }
            if (source == null) { invalid = true; "" }
            else {
                var index = selected.indexOf(source)
                if (index < 0) { selected += source; index = selected.lastIndex }
                "[^${index + 1}]"
            }
        }
        return Parsed(normalized, selected, invalid)
    }
    fun encode(sources: List<AskSource>): String = JSONArray(sources.map {
        JSONObject().put("kind", it.kind).put("id", it.id).put("at", it.at).put("title", it.title).put("quote", it.quote)
    }).toString()
    fun decode(json: String): List<AskSource> = runCatching {
        val array = if (json.trimStart().startsWith("{")) JSONObject(json).getJSONArray("sources") else JSONArray(json)
        (0 until array.length()).map { i -> array.getJSONObject(i).let {
            AskSource(it.getString("kind"), it.getLong("id"), it.getLong("at"), it.getString("title"), it.getString("quote"))
        } }
    }.onFailure {
        FailureNotes.record("ask/AskCitations.kt:26", it)
    }.getOrDefault(emptyList())
    /** 兼容旧数组，复用 sourcesJson 保存模式，不变更 Room 表。 */
    fun encodeMessage(sources: List<AskSource>, mode: AskMode): String = JSONObject()
        .put("sources", JSONArray(encode(sources))).put("mode", mode.name).toString()
    fun mode(json: String): AskMode = runCatching { AskMode.valueOf(JSONObject(json).getString("mode")) }.onFailure {
        FailureNotes.record("ask/AskCitations.kt:35", it)
    }.getOrDefault(AskMode.Tools)
    fun withoutMarkers(text: String): String = marker.replace(body(text), "")
}
