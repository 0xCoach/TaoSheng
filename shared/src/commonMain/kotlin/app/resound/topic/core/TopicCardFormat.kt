package app.resound.topic.core

import app.resound.skills.FieldType
import app.resound.skills.FieldValue
import app.resound.skills.SkillField
import kotlinx.serialization.json.*

/**
 * 专题卡片的格式只有一种：交给模型看的、要求模型写的、本地解析的都是这一种。
 * 模型常见的偏差（少收尾括号、一次写几张卡、用类型名或中文名当键、值的形状不对）都在本地修好，
 * 不再为格式问题多请求模型。只修包装和结构，不新增内容。
 */
object TopicCardFormat {
    private val json = Json { isLenient = false }

    /** 模型要按这个结构输出；只给结构，不给内容。 */
    fun skeleton(fields: List<SkillField>): String = buildJsonObject {
        putJsonArray("cards") { addJsonObject {
            put("title", "…"); put("summary", "…")
            put("values", buildJsonObject { fields.forEach { put(it.key, shape(it.type)) } })
            putJsonArray("evidence") { add("L行号") }
        } }
    }.toString()

    private fun shape(type: FieldType): JsonElement = when (type) {
        FieldType.Text, FieldType.Paragraph -> JsonPrimitive("…")
        FieldType.Bullets, FieldType.Tags -> buildJsonArray { add("…") }
        FieldType.Checklist -> buildJsonObject { putJsonArray("items") { add("…") }; putJsonArray("checked") { add(false) } }
        FieldType.Quotes -> buildJsonArray { add("L行号") }
        FieldType.Number -> buildJsonObject { put("number", 1); put("unit", "…") }
        FieldType.Rating -> JsonPrimitive(3)
    }

    /** 时间段整理的回答结构：一句概括加各列表。 */
    fun sectionSkeleton(keys: List<String>): String = buildJsonObject {
        put("summary", "…"); put("values", buildJsonObject { keys.forEach { putJsonArray(it) { add("…") } } })
    }.toString()

    /** 解析时间段整理的回答：返回（概括，各列表）；没有概括算不合格。 */
    fun section(raw: String, keys: List<String>): Pair<String, Map<String, List<String>>> {
        val root = json.parseToJsonElement(TopicJsonRepair.repair(raw)) as? JsonObject ?: throw IllegalArgumentException("不是 JSON 对象")
        val summary = (root["summary"] as? JsonPrimitive)?.contentOrNull?.let { cleanText(it, true) }.orEmpty()
        require(summary.isNotBlank()) { "没有概括" }
        val values = root["values"] as? JsonObject ?: root
        return summary to keys.associateWith { k -> strings(values[k]).map { cleanText(it, true) }.filter { it.isNotEmpty() && !placeholder(it) }.distinct() }
    }

    /** 已解析的字段值转回模型输出用的形状；原话引用由本地合并，不交给模型。 */
    fun output(fields: List<SkillField>, values: Map<String, FieldValue>): JsonObject = buildJsonObject {
        for (field in fields) {
            val v = values[field.key] ?: continue
            when (field.type) {
                FieldType.Text, FieldType.Paragraph -> v.text?.takeIf { it.isNotBlank() }?.let { put(field.key, it) }
                FieldType.Bullets, FieldType.Tags -> if (v.items.isNotEmpty()) put(field.key, JsonArray(v.items.map(::JsonPrimitive)))
                FieldType.Checklist -> if (v.items.isNotEmpty()) put(field.key, buildJsonObject {
                    put("items", JsonArray(v.items.map(::JsonPrimitive)))
                    put("checked", JsonArray(v.items.indices.map { JsonPrimitive(v.checked.getOrElse(it) { false }) }))
                })
                FieldType.Number -> v.number?.let { n -> put(field.key, buildJsonObject { put("number", n); v.unit?.let { put("unit", it) } }) }
                FieldType.Rating -> v.rating?.let { put(field.key, it) }
                FieldType.Quotes -> Unit
            }
        }
    }

    /**
     * 把模型的回答整理成恰好一张、键与形状都符合字段表的卡；拿不出任何内容才算格式错误（抛 IllegalArgumentException）。
     * [fallbackTitle] 只在模型没写标题时使用。
     */
    fun normalize(raw: String, fields: List<SkillField>, fallbackTitle: String, single: Boolean = false): String {
        val root = json.parseToJsonElement(TopicJsonRepair.repair(raw)) as? JsonObject ?: throw IllegalArgumentException("不是 JSON 对象")
        val cards = when (val c = root["cards"]) {
            is JsonArray -> c.mapNotNull { it as? JsonObject }
            is JsonObject -> listOf(c)
            else -> if (root.containsKey("values")) listOf(root) else emptyList()
        }
        require(cards.isNotEmpty()) { "没有卡片" }
        // 整场汇总写成多张卡等于逐块复述，合并后摘要会是各块拼接：按不合格处理，修复不了再由本地合成。
        require(!single || cards.size == 1) { "汇总写成了多张卡" }
        val values = cards.map { values(it["values"] as? JsonObject ?: JsonObject(emptyMap()), fields) }
        val merged = linkedMapOf<String, JsonElement>()
        for (field in fields) {
            val parts = values.mapNotNull { it[field.key] }
            if (parts.isEmpty()) continue
            merged[field.key] = when (field.type) {
                FieldType.Text -> JsonPrimitive(parts.map { it.jsonPrimitive.content }.distinct().joinToString("；"))
                FieldType.Paragraph -> JsonPrimitive(parts.map { it.jsonPrimitive.content }.distinct().joinToString("\n\n"))
                FieldType.Bullets, FieldType.Tags, FieldType.Quotes -> JsonArray(parts.flatMap { it.jsonArray }.distinct())
                FieldType.Checklist -> {
                    val items = parts.flatMap { it.jsonObject["items"]!!.jsonArray }.distinct()
                    buildJsonObject { put("items", JsonArray(items)); put("checked", JsonArray(items.map { JsonPrimitive(false) })) }
                }
                FieldType.Number, FieldType.Rating -> parts.first()
            }
        }
        fun text(card: JsonObject, key: String) = (card[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
        val title = cards.firstNotNullOfOrNull { text(it, "title") }
            ?: fields.firstOrNull { it.type == FieldType.Text }?.let { (merged[it.key] as? JsonPrimitive)?.content } ?: fallbackTitle
        val summary = cards.mapNotNull { text(it, "summary") }.distinct().joinToString("\n")
        // 模型自己一点内容都没给（没有字段、标题和摘要）才算不合格。
        require(merged.isNotEmpty() || summary.isNotBlank() || cards.any { text(it, "title") != null }) { "卡片没有内容" }
        // 必填项缺了用标题、摘要补，不因此丢掉整张卡。
        for (field in fields.filter { it.required && it.key !in merged }) {
            val filler = summary.ifBlank { title }
            when (field.type) {
                FieldType.Text -> merged[field.key] = JsonPrimitive(title)
                FieldType.Paragraph -> merged[field.key] = JsonPrimitive(filler)
                FieldType.Bullets, FieldType.Tags -> merged[field.key] = buildJsonArray { add(filler) }
                FieldType.Checklist -> merged[field.key] = buildJsonObject { putJsonArray("items") { add(filler) }; putJsonArray("checked") { add(false) } }
                else -> Unit
            }
        }
        val evidence = cards.flatMap { (it["evidence"] as? JsonArray).orEmpty().mapNotNull(::lineRef) }.distinct()
        return buildJsonObject {
            putJsonArray("cards") { addJsonObject {
                put("entity", "topic"); put("title", title); put("summary", summary)
                put("at", "00:00"); put("end", JsonNull)
                put("values", JsonObject(merged)); put("evidence", JsonArray(evidence))
            } }
        }.toString()
    }

    /** 按字段表找每一项：键 → 不分大小写的键 → 中文名 → 类型名（含复数），各取一次。 */
    private fun values(raw: JsonObject, fields: List<SkillField>): Map<String, JsonElement> {
        val left = raw.toMutableMap()
        fun take(match: (String) -> Boolean): JsonElement? = left.keys.firstOrNull(match)?.let { left.remove(it) }
        val found = linkedMapOf<String, JsonElement>()
        for (pass in 0..2) for (field in fields) {
            if (field.key in found) continue
            val hit = when (pass) {
                0 -> take { it == field.key }
                1 -> take { it.equals(field.key, true) || it.trim() == field.label }
                else -> take { it.removeSuffix("s").equals(field.type.name, true) || it.equals(field.type.name, true) }
            }
            hit?.let { value(it, field.type) }?.let { found[field.key] = it }
        }
        return found
    }

    internal fun strings(raw: JsonElement?): List<String> = when (raw) {
        null, JsonNull -> emptyList()
        is JsonArray -> raw.flatMap { strings(it) }
        is JsonObject -> listOf("text", "content", "items").flatMap { strings(raw[it]) }
        is JsonPrimitive -> if (!raw.isString) listOf(raw.content) else raw.content.lines()
            .map { it.trim().removePrefix("-").removePrefix("•").removePrefix("*").trim() }.filter { it.isNotEmpty() }
    }

    private fun value(raw: JsonElement, type: FieldType): JsonElement? = when (type) {
        FieldType.Text, FieldType.Paragraph -> {
            val text = when (raw) {
                is JsonPrimitive -> if (raw is JsonNull) "" else raw.content.trim()
                else -> strings(raw).joinToString(if (type == FieldType.Text) "；" else "\n")
            }
            text.takeIf { it.isNotEmpty() }?.let(::JsonPrimitive)
        }
        FieldType.Bullets, FieldType.Tags -> strings(raw).distinct().takeIf { it.isNotEmpty() }?.let { JsonArray(it.map(::JsonPrimitive)) }
        FieldType.Checklist -> strings(raw).distinct().takeIf { it.isNotEmpty() }?.let { items -> buildJsonObject {
            put("items", JsonArray(items.map(::JsonPrimitive)))
            val checked = ((raw as? JsonObject)?.get("checked") as? JsonArray).orEmpty()
            put("checked", JsonArray(items.indices.map { JsonPrimitive((checked.getOrNull(it) as? JsonPrimitive)?.booleanOrNull ?: false) }))
        } }
        FieldType.Quotes -> (raw as? JsonArray).orEmpty().mapNotNull(::lineRef).distinct().takeIf { it.isNotEmpty() }?.let { JsonArray(it) }
        FieldType.Number -> raw as? JsonObject ?: (raw as? JsonPrimitive)?.doubleOrNull?.let { buildJsonObject { put("number", it) } }
        FieldType.Rating -> (raw as? JsonPrimitive)?.doubleOrNull?.let { JsonPrimitive(it.toInt()) }
    }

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

    /** 分块卡：去掉文字中的行号；该块没有用户打点时去掉“★ 重点”。 */
    fun clean(card: app.resound.skills.core.SkillCardData, marked: Boolean): app.resound.skills.core.SkillCardData {
        val values = app.resound.skills.core.SkillJson.values(app.resound.net.Obj(card.valuesJson)).mapValues { (_, v) ->
            val kept = v.items.indices.filter { cleanText(v.items[it], marked).let { t -> t.isNotEmpty() && !placeholder(t) } }
            v.copy(text = v.text?.let { cleanText(it, marked) }, items = kept.map { cleanText(v.items[it], marked) },
                checked = if (v.checked.isEmpty()) v.checked else kept.map { v.checked.getOrElse(it) { false } })
        }
        return card.copy(title = cleanText(card.title, marked), summary = cleanText(card.summary, marked),
            valuesJson = app.resound.skills.core.SkillJson.values(values).toString())
    }

    /** 各块列表合并后去重：去掉标点空白后相同、或被另一条完整包含的条目只留一条（保留较完整的那条，位置按先出现）。 */
    fun compact(items: List<String>): List<String> = keep(items).map { items[it] }
    /** [compact] 保留下来的条目下标，用于让附带的信息（如所属时间段）跟着条目走。 */
    fun keep(items: List<String>): List<Int> {
        fun key(s: String) = s.filter { it.isLetterOrDigit() }.lowercase()
        val keys = items.map(::key)
        return items.indices.filter { i ->
            val k = keys[i]
            k.isNotEmpty() && keys.indices.none { j -> j != i && keys[j].length >= k.length && keys[j].contains(k) && (keys[j].length > k.length || j < i) }
        }
    }

    private fun lineRef(raw: JsonElement): JsonPrimitive? = when (raw) {
        is JsonObject -> raw["lineId"]?.let(::lineRef)
        is JsonPrimitive -> raw.content.trim().removePrefix("[").removeSuffix("]").let { s ->
            val id = s.removePrefix("L").removePrefix("l"); if (id.toLongOrNull() != null) JsonPrimitive("L$id") else null
        }
        else -> null
    }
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
