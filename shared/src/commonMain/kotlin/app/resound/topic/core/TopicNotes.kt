package app.resound.topic.core

import app.resound.digest.core.DigestPrompt
import app.resound.digest.core.TranscriptLineData
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/** 一条笔记：[lineIds] 是依据的原话；[marked] 表示依据落在用户标的重点里。 */
@Serializable data class TopicNote(val head: String, val text: String, val lineIds: List<Long> = emptyList(), val marked: Boolean = false) {
    val line get() = (if (marked) "★ " else "") + (if (head.isBlank()) "" else "$head：") + text
}
@Serializable data class TopicNoteSection(val title: String, val notes: List<TopicNote>)
/** 决定或待办候选。[mine]：依据的原话能确定是用户本人说的；[quote] 供最后核对时参考。 */
@Serializable data class TopicClaim(val text: String, val who: String = "", val due: String = "", val lineIds: List<Long> = emptyList(),
    val quote: String = "", val mine: Boolean = false) {
    val line get() = listOf(who, due).filter { it.isNotBlank() }.let { if (it.isEmpty()) text else "$text（${it.joinToString(" · ")}）" }
}
/** 一段原话只读一遍得到的全部内容。 */
@Serializable data class TopicExtract(val sections: List<TopicNoteSection> = emptyList(), val decisions: List<TopicClaim> = emptyList(),
    val actions: List<TopicClaim> = emptyList(), val people: List<String> = emptyList(),
    /** 模型拒收、没能整理的几句所在时刻。 */ val skipped: List<TopicBlockRange> = emptyList()) {
    val notes get() = sections.joinToString("\n\n") { s -> s.title + "\n" + s.notes.joinToString("\n") { "· ${it.line}" } }
    operator fun plus(o: TopicExtract) = TopicExtract(sections + o.sections, decisions + o.decisions, actions + o.actions, (people + o.people).distinct(), skipped + o.skipped)
}
enum class TopicTodoKind(val label: String) { Assigned("安排"), Promised("承诺"), Suggested("建议"), Method("方法"), Immediate("当场") }
data class TopicTodoCheck(val kind: TopicTodoKind, val due: String?)
data class TopicHighlight(val text: String, val notes: List<Int>)
/** 编排结果：[assign] 把小节（从 1 数）归到章节（从 0 数）；编号都已校验，漏掉的由本地补。 */
data class TopicOutline(val title: String, val summary: String, val chapters: List<String>, val assign: Map<Int, Int>,
    val highlights: List<TopicHighlight>, val todos: Map<Int, TopicTodoCheck>)
data class TopicChapter(val title: String, val notes: List<TopicNote>)

/**
 * 专题笔记的规则：模型只负责“从原话提取”和“编排目录”，正文由本地按目录拼出来，
 * 所以编排漏了、错了都不会丢内容，也不会改写已经提取好的数字和条件。
 */
object TopicNotes {
    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
        .lines().joinToString(" ") { it.trim() }.trim()
    private fun JsonObject.objects(key: String) = (this[key] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    private val number = Regex("""\s*[\[SsAa]?(\d+)[\].]?\s*""")
    /** 章节标题只比文字，忽略空格和标点的出入。 */
    private fun plain(text: String) = text.filter { it.isLetterOrDigit() }
    /** 编号写成 3、"3"、"S3"、"[3]" 都认；认不出返回 0，由调用处按“没写”处理。 */
    private fun number(raw: JsonElement?): Int = (raw as? JsonPrimitive)?.contentOrNull?.let { number.matchEntire(it) }?.groupValues?.get(1)?.toIntOrNull() ?: 0
    private fun numbers(raw: JsonElement?): List<Int> = when (raw) { is JsonArray -> raw.map(::number); null -> emptyList(); else -> listOf(number(raw)) }

    /** 解析一段原话的提取结果；行号越界的忽略。没有 sections 算格式不对，空列表是正常结果（这段可能只有闲谈）。 */
    fun extract(raw: String, lines: List<TranscriptLineData>, marked: Set<Long> = emptySet()): TopicExtract {
        val json = TopicReply.extract(raw)
        fun refs(o: JsonObject) = numbers(o["lines"]).filter { it in 1..lines.size }.distinct().map { lines[it - 1] }
        fun claims(key: String) = json.objects(key).mapNotNull { o ->
            val text = TopicCardFormat.cleanText(o.text("text"), true)
            if (text.isEmpty() || TopicCardFormat.placeholder(text)) return@mapNotNull null
            val cited = refs(o)
            TopicClaim(text, o.text("who"), o.text("due"), cited.map { it.id }.distinct(), cited.joinToString(" / ") { it.text }.take(QUOTE_CHARS),
                cited.isNotEmpty() && cited.any { !DigestPrompt.attributionUncertain(it) })
        }
        return TopicExtract(json.objects("sections").mapNotNull { s ->
            val notes = s.objects("notes").mapNotNull { n ->
                val text = TopicCardFormat.cleanText(n.text("text"), true)
                val ids = refs(n).map { it.id }.distinct()
                if (text.isEmpty()) null else TopicNote(n.text("head"), text, ids, ids.any { it in marked })
            }
            if (notes.isEmpty()) null else TopicNoteSection(s.text("title").ifEmpty { notes.first().head }, notes)
        }, claims("decisions"), claims("actions"))
    }

    /** 章节数与重点数由内容多少决定，直接给模型固定的空位，避免它把目录抄成几十章或重点写成几十条。 */
    fun chapterCount(sections: Int) = (sections / 8.0 + 1).let { kotlin.math.round(it).toInt() }.coerceIn(2, 8)
    fun highlightCount(notes: Int) = when { notes < 15 -> 3; notes < 40 -> 4; notes < 90 -> 6; else -> 7 }
    /** 要写成带空格的常规排版：压成紧凑格式时，模型照抄空位偶尔会写坏引号，整份目录作废。 */
    fun skeleton(chapters: Int, highlights: Int): String {
        fun slots(n: Int, empty: String) = (1..n).joinToString(", ", "{", "}") { "\"$it\": $empty" }
        return """{"chapters": ${slots(chapters, "\"\"")}, "assign": [{"s": 1, "t": "小节标题", "c": "章节标题"}], """ +
            """"highlights": ${slots(highlights, """{"text": "", "n": []}""")}, "todos": [{"a": 1, "k": "安排", "due": ""}], "title": "", "summary": ""}"""
    }
    fun outlineInput(parts: TopicExtract): String = buildString {
        var note = 0
        parts.sections.forEachIndexed { i, s ->
            appendLine("S${i + 1} ${s.title}")
            s.notes.forEach { appendLine("${++note}. ${it.line}") }
        }
        if (parts.actions.isNotEmpty()) {
            appendLine(); appendLine("待办候选")
            parts.actions.forEachIndexed { i, a -> appendLine("A${i + 1}. ${a.line}（原话：${a.quote}）") }
        }
    }.trimEnd()

    /** [strict]：几乎每节都归了章、重点基本写满才算合格；放宽时只要大半归了章就能用，缺的由本地补。 */
    fun outline(raw: String, parts: TopicExtract, strict: Boolean): TopicOutline {
        val json = TopicReply.outline(raw)
        fun slots(key: String): List<JsonElement> = when (val v = json[key]) { is JsonObject -> v.values.toList(); is JsonArray -> v; else -> emptyList() }
        val limit = chapterCount(parts.sections.size); val notes = parts.sections.sumOf { it.notes.size }
        val chapters = slots("chapters").mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.replace('｜', ' ')?.trim()?.takeIf { t -> t.isNotEmpty() } }.distinct()
        require(chapters.size in 1..limit) { "章节数不对" }
        val assign = linkedMapOf<Int, Int>()
        json.objects("assign").forEach { o ->
            val s = number(o["s"]); val name = plain(o.text("c"))
            val c = chapters.indexOfFirst { plain(it) == name }.let { if (it < 0) number(o["c"]) - 1 else it }
            if (s in 1..parts.sections.size && c in chapters.indices && s !in assign) assign[s] = c
        }
        require(assign.size >= parts.sections.size * (if (strict) 0.9 else 0.5)) { "有小节没有归章" }
        val highlights = slots("highlights").mapNotNull { v ->
            val o = v as? JsonObject ?: JsonObject(mapOf("text" to v))
            o.text("text").takeIf { it.isNotEmpty() }?.let { TopicHighlight(it, numbers(o["n"]).filter { n -> n in 1..notes }.distinct()) }
        }.take(highlightCount(notes))
        require(!strict || highlights.size >= highlightCount(notes) - 1) { "重点没写全" }
        val todos = json.objects("todos").mapNotNull { o ->
            val a = number(o["a"]); val kind = TopicTodoKind.entries.firstOrNull { it.label == o.text("k") }
            if (a !in 1..parts.actions.size || kind == null) null else a to TopicTodoCheck(kind, o.text("due").ifEmpty { null })
        }.toMap()
        return TopicOutline(json.text("title"), json.text("summary"), chapters, assign, highlights, todos)
    }

    /** 按目录拼正文；漏排的小节跟着时间上最近、已经归章的小节走，一条都不丢。 */
    fun chapters(parts: TopicExtract, outline: TopicOutline): List<TopicChapter> {
        if (parts.sections.isEmpty()) return emptyList()
        val to = (1..parts.sections.size).associateWith { i ->
            outline.assign[i] ?: outline.assign.keys.minByOrNull { kotlin.math.abs(it - i) * 2 + if (it > i) 1 else 0 }?.let(outline.assign::getValue) ?: 0
        }
        return outline.chapters.mapIndexed { c, title ->
            TopicChapter(title, parts.sections.indices.filter { to[it + 1] == c }.flatMap { parts.sections[it].notes })
        }.filter { it.notes.isNotEmpty() }
    }
    /** 编排不成时的本地目录：每个小节就是一章，合并同名的；内容照样完整。 */
    fun plainChapters(parts: TopicExtract): List<TopicChapter> = parts.sections.groupBy { it.title.replace('｜', ' ') }
        .map { (title, same) -> TopicChapter(title, same.flatMap { it.notes }) }

    private const val QUOTE_CHARS = 300
    /** 一次读多少字（含每句的编号等占用）：约十分钟的发言装进一次请求。 */
    const val READ_CHARS = 12_000
    /** 被拒收时最多拆到这么几句，仍不行就跳过并注明。 */
    const val SKIP_LINES = 6
}
