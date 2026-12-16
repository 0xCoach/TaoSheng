package app.resound.topic.core

import kotlinx.serialization.json.*

/** 模型写进正文的多余标记在本地去掉，不为这类问题多请求一次。 */
object TopicCardFormat {
    // 文字中夹带的行号，如“（L92497-L92501）”“[L12、L15]”；引用另有字段，不留在正文里。
    private val inlineRefs = Regex("""\s*[（(\[【]\s*(?:依据|见|出处|原话)?\s*[：:]?\s*L\d+(?:\s*[-–—~～、,，]\s*L?\d+)*\s*[）)\]】]""")
    private val star = Regex("""^\s*★\s*(重点\s*[：:]?)?\s*""")
    // 条目开头的“某人”“某人：”“某人（发言者）”只是没有主语，去掉称呼保留内容。
    private val nobody = Regex("""^\s*某人\s*(?:[（(][^）)]*[）)])?\s*[：:]?\s*""")
    // 列表里的占位话：“未提及明确决议”“暂无行动项”之类，不是内容。
    private val placeholder = Regex("""^\s*(?:未提及|没有提及|未涉及|无明确|没有明确|暂无|尚未形成明确|未形成明确|未达成明确)[^。；;]{0,12}(?:决议|决定|行动|约定|作业|练习|结论|事项)""")
    fun cleanText(text: String, marked: Boolean): String =
        nobody.replace(inlineRefs.replace(text, ""), "").let { if (marked) it else star.replace(it, "") }.trim()
    fun placeholder(item: String) = placeholder.containsMatchIn(item)
}

/**
 * 修正模型回答的收尾：补上漏掉的引号和括号，把写错类型的收尾括号换成应有的那个，去掉 JSON 前后多出来的文字。
 * 只动结构符号，不改内容；修不好就原样返回。
 */
object TopicJsonRepair {
    private fun valid(text: String) = runCatching { Json.parseToJsonElement(text) }.isSuccess
    /** 回答以 JSON 开头、到结尾还有没收的括号：模型没写完就停了（有的模型此时也报正常结束），按输出未完成处理。 */
    fun cutOff(raw: String): Boolean {
        val text = raw.trim()
        if (!(text.startsWith("{") || text.startsWith("[")) || valid(text)) return false
        var depth = 0; var inString = false; var escaped = false
        for (ch in text) {
            if (inString) { when { escaped -> escaped = false; ch == '\\' -> escaped = true; ch == '"' -> inString = false }; continue }
            when (ch) { '"' -> inString = true; '{', '[' -> depth++; '}', ']' -> { depth--; if (depth == 0) return false } }
        }
        return depth > 0
    }
    fun repair(raw: String): String {
        val text = raw.trim()
        if (valid(text)) return text
        val start = text.indexOfFirst { it == '{' || it == '[' }
        if (start < 0) return text
        val stack = ArrayDeque<Char>()
        val out = StringBuilder()
        var inString = false; var escaped = false
        for (i in start until text.length) {
            val ch = text[i]
            if (inString) {
                out.append(ch)
                when { escaped -> escaped = false; ch == '\\' -> escaped = true; ch == '"' -> inString = false }
                continue
            }
            when (ch) {
                '"' -> { inString = true; out.append(ch) }
                '{' -> { stack.addLast('}'); out.append(ch) }
                '[' -> { stack.addLast(']'); out.append(ch) }
                '}', ']' -> {
                    if (stack.isEmpty()) break
                    out.append(stack.removeLast())
                }
                else -> out.append(ch)
            }
            if (stack.isEmpty()) break
        }
        var body = out.toString().trimEnd()
        if (stack.isNotEmpty()) {
            // 只补“内容已写完、只差收尾”的情况；断在字符串里、逗号冒号后或刚开括号，说明回答没写完，补上会悄悄丢内容。
            if (inString || body.last() in "{[,:") return text
            while (stack.isNotEmpty()) body += stack.removeLast()
        }
        return if (valid(body)) body else text
    }
}
