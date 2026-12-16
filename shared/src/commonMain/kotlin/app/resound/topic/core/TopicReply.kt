package app.resound.topic.core

import kotlinx.serialization.json.*

/**
 * 逐条认领模型的回答：正文里每条笔记、每行归章都是一个独立的小对象，按它自带的字段就能认出是什么，
 * 不要求外层括号、引号和嵌套一处不错。格式完好时原样使用；写坏时只要每条都认得出来就等于没坏。
 */
object TopicReply {
    private class Piece(val at: Int, val json: JsonObject)

    /** 去掉思考过程与代码围栏，其余不动。 */
    fun strip(raw: String): String {
        var text = raw.trim().removePrefix("﻿")
        text.lastIndexOf("</think>").let { if (it >= 0) text = text.substring(it + "</think>".length).trim() }
        if (text.startsWith("```")) text = text.substringAfter('\n', "").trim().removeSuffix("```").trim()
        return text
    }
    private fun parse(text: String) = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()

    /** 字符串里没转义的引号、换行补上转义：引号后面不是逗号、冒号或括号，就不是字符串的结尾。 */
    private fun escapeInside(text: String): String {
        val out = StringBuilder(text.length + 16)
        var inString = false; var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                !inString -> { if (ch == '"') inString = true; out.append(ch) }
                ch == '\\' && i + 1 < text.length -> { out.append(ch).append(text[++i]) }
                ch == '"' -> {
                    var next = i + 1
                    while (next < text.length && text[next].isWhitespace()) next++
                    if (next >= text.length || text[next] in ",:}]") { inString = false; out.append(ch) } else out.append("\\\"")
                }
                ch < ' ' -> out.append(' ')
                else -> out.append(ch)
            }
            i++
        }
        return out.toString()
    }
    /** 最里层、自身完整的对象；外层写坏不影响它们。 */
    private fun pieces(text: String): List<Piece> {
        val found = mutableListOf<Piece>()
        var open = -1; var inString = false; var i = 0
        while (i < text.length) {
            when (val ch = text[i]) {
                '\\' -> if (inString) i++
                '"' -> inString = !inString
                '{', '}' -> if (!inString) {
                    if (ch == '{') open = i
                    else if (open >= 0) { parse(text.substring(open, i + 1))?.let { found += Piece(open, it) }; open = -1 }
                }
            }
            i++
        }
        return found
    }
    private fun key(name: String) = Regex("\"$name\"\\s*:")
    private fun value(text: String, name: String) = Regex("\"$name\"\\s*:\\s*(\"(?:[^\"\\\\]|\\\\.)*\")").findAll(text).lastOrNull()
        ?.let { runCatching { Json.parseToJsonElement(it.groupValues[1]) }.getOrNull() }

    /** 目录：缺哪项就从正文里认领哪项；够不够用由调用处按归章比例和重点条数判断。 */
    fun outline(raw: String): JsonObject {
        val whole = strip(raw); val json = parse(whole)
        if (json != null && OUTLINE.all { it in json }) return json
        val text = escapeInside(whole); val all = pieces(text)
        fun having(vararg keys: String) = JsonArray(all.map { it.json }.filter { o -> keys.all { it in o } })
        val found = buildMap<String, JsonElement> {
            val at = key("chapters").find(text)?.range?.last ?: 0
            // 章节是对象时正好是其后第一个小对象；写成数组时单独取出。
            val array = Regex("\"chapters\"\\s*:\\s*(\\[[^\\]{]*])").find(text)?.let { m -> runCatching { Json.parseToJsonElement(m.groupValues[1]) }.getOrNull() }
            (array ?: all.firstOrNull { it.at >= at && it.json.isNotEmpty() && it.json.keys.all { k -> k.toIntOrNull() != null } }?.json)?.let { put("chapters", it) }
            having("s", "c").let { if (it.isNotEmpty()) put("assign", it) }
            having("text", "n").let { if (it.isNotEmpty()) put("highlights", it) }
            having("a", "k").let { if (it.isNotEmpty()) put("todos", it) }
            value(text, "title")?.let { put("title", it) }; value(text, "summary")?.let { put("summary", it) }
        }
        return JsonObject(found + json.orEmpty().filterKeys { it in OUTLINE })
    }
    /**
     * 一段原话的提取结果。认领的条数必须和正文里出现的条数一致，而且三个部分都写到了；
     * 少一条都当作格式不对重问，不悄悄丢内容。
     */
    fun extract(raw: String): JsonObject {
        val whole = strip(raw)
        parse(whole)?.let { if (it["sections"] is JsonArray) return it }
        val text = escapeInside(whole)
        val all = pieces(text).filter { "text" in it.json }
        fun at(name: String) = key(name).find(text)?.range?.first
        val sections = at("sections"); val decisions = at("decisions"); val actions = at("actions")
        require(sections != null && decisions != null && actions != null) { "没有 sections" }
        require(all.size == key("text").findAll(text).count()) { "有内容认不出来" }
        val marks = listOf("sections" to sections, "decisions" to decisions, "actions" to actions).sortedBy { it.second }
        fun part(at: Int) = marks.lastOrNull { it.second < at }?.first
        val titles = Regex("\"title\"\\s*:\\s*(\"(?:[^\"\\\\]|\\\\.)*\")").findAll(text)
            .mapNotNull { m -> runCatching { m.range.first to Json.parseToJsonElement(m.groupValues[1]) }.getOrNull() }.toList()
        val notes = all.filter { part(it.at) == "sections" }.groupBy { p -> titles.lastOrNull { it.first < p.at } }
        return JsonObject(mapOf(
            "sections" to JsonArray(notes.map { (title, same) -> JsonObject(mapOf(
                "title" to (title?.second ?: JsonPrimitive("")), "notes" to JsonArray(same.map { it.json }))) }),
            "decisions" to JsonArray(all.filter { part(it.at) == "decisions" }.map { it.json }),
            "actions" to JsonArray(all.filter { part(it.at) == "actions" }.map { it.json })))
    }
    private val OUTLINE = listOf("chapters", "assign", "highlights", "todos", "title", "summary")
}
