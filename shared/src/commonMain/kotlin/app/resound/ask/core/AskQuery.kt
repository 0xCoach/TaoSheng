package app.resound.ask.core

import app.resound.net.Arr
import app.resound.net.Obj

/** 区间两端均包含。省略 from、to 表示全部可见历史，明细按时间倒序，total 为筛选后的总数。
 * limit 只限制展示。stats 使用同一组筛选；带关键词或同义词时按 details 执行。 */
data class AskQuery(
    val source: String, val range: AskRange, val keywords: List<String>, val synonyms: List<String>,
    val filters: Obj, val mode: String, val limit: Int,
) {
    internal val keepFullList get() = source == "skills" ||
        source == "sleep" && range.from != null && range.to != null ||
        source == "people" && (mode == "details" || !filters.has("name"))
    internal val searchWords get() = (keywords + synonyms).distinct().take(8)

    fun json() = range.fields().put("source", source).put("keywords", Arr(keywords))
        .put("synonyms", Arr(synonyms)).put("filters", filters).put("mode", mode).put("limit", limit)

    internal fun arguments() = range.fields().put("source", source).put("mode", mode)
        .put("keywords", Arr(searchWords)).put("limit", limit).apply {
            for (key in filters.keys()) put(key, filters.get(key))
        }

    companion object {
        private val fields = setOf("source","type","from","to","keywords","synonyms","filters","mode","limit")

        internal fun parse(raw: Obj, ids: Set<String>, zone: kotlinx.datetime.TimeZone,
            info: AskSourceInfo?, dropped: (String,String) -> Unit): AskQuery? {
            val id = raw.optString("source", raw.optString("type"))
            fun reject(field: String): Nothing? { dropped(id, field); return null }
            if (id !in ids) return reject("source")
            // 空字符串与省略相同，表示不限时间。
            fun endpoint(key: String) = if (raw.isNull(key)) null else (raw.opt(key) as? String
                ?: throw IllegalArgumentException(key)).trim().ifEmpty { null }
            val range = try {
                AskRange(endpoint("from"),endpoint("to")).also { require(it.start(zone) < it.end(zone)) }
            } catch (_: IllegalArgumentException) { return reject("range") }
            val filters = Obj()
            fun filter(key: String, value: Any?) {
                if (info?.filters?.any { it.name == key && it.accepts(value) } == true) filters.put(key,value)
                else dropped(id,key)
            }
            for (key in raw.keys() - fields) filter(key,raw.opt(key))
            if (!raw.isNull("filters")) {
                val supplied = raw.optJSONObject("filters")
                if (supplied == null) dropped(id,"filters")
                else for (key in supplied.keys().filterNot(supplied::isNull)) filter(key,supplied.opt(key))
            }
            fun words(key: String): List<String> {
                val array = raw.optJSONArray(key) ?: return emptyList<String>().also { if (!raw.isNull(key)) dropped(id,key) }
                val valid = (0 until array.length()).mapNotNull { (array.get(it) as? String)?.trim()?.takeIf { s -> s.length in 1..80 } }
                if (valid.size != array.length() || valid.size > 8) dropped(id,key)
                return valid.distinct().take(8)
            }
            val keywords = words("keywords")
            val synonyms = words("synonyms")
            var mode = if (raw.isNull("mode")) "details" else raw.getString("mode")
            if (mode !in setOf("stats","details")) return reject("mode")
            if (mode == "stats" && (keywords.isNotEmpty() || synonyms.isNotEmpty())) {
                dropped(id, "stats_to_details")
                mode = "details"
            }
            val limit = (if (raw.isNull("limit")) 40 else raw.optString("limit").toIntOrNull())?.takeIf { it in 1..40 } ?: return reject("limit")
            return AskQuery(id,range,keywords,synonyms,filters,mode,limit)
        }

        internal fun schema(infos: List<AskSourceInfo>): Obj {
            fun string() = Obj().put("type","string")
            val words = Obj().put("type","array").put("items",string().put("minLength",1).put("maxLength",80)).put("maxItems",8)
            val properties = Obj().put("source",string().put("enum",Arr(infos.map { it.id })))
                .put("from",string()).put("to",string()).put("keywords",words).put("synonyms",words)
                .put("filters",Obj().put("type","object")).put("mode",string().put("enum",Arr(listOf("details","stats"))))
                .put("limit",Obj().put("type","integer").put("minimum",1).put("maximum",40))
            val variants = infos.map { info ->
                val filters = Obj()
                info.filters.forEach { filters.put(it.name,it.schema()) }
                Obj().put("properties",Obj().put("source",string().put("enum",Arr(listOf(info.id))))
                    .put("filters",objSchema(filters)))
            }
            return objSchema(properties,"source").put("anyOf",Arr(variants))
        }
    }
}

internal fun objSchema(properties: Obj, vararg required: String) = Obj().put("type","object")
    .put("properties",properties).put("required",Arr(required.toList())).put("additionalProperties",false)

private fun queryArray(schema: Obj) = Obj().put("type","array").put("items",schema)
internal fun planSchema(schema: Obj) = objSchema(Obj().put("needsLookup",Obj().put("type","boolean"))
    .put("followUp",Obj().put("type","boolean")).put("queries",queryArray(schema)),"needsLookup","followUp","queries")
internal fun answerSchema(schema: Obj, proposal: Obj? = null): Obj {
    val alternatives = listOfNotNull(objSchema(Obj().put("queries",queryArray(schema)),"queries"),
        objSchema(Obj().put("answer",Obj().put("type","string")),"answer"),
        proposal?.let { objSchema(Obj().put("propose_change",it),"propose_change") })
    return Obj().put("type","object").put("anyOf",Arr(alternatives))
}

/** 文本与原生工具只在这里解包。查询内容与出处与传输协议无关。 */
internal sealed interface AskTurn {
    data class Answer(val text: String) : AskTurn
    data class Queries(val rows: List<Obj>) : AskTurn
    data class Proposal(val args: Obj) : AskTurn
    data object Invalid : AskTurn

    companion object {
        fun envelope(text: String) = text.trimStart().let {
            it.startsWith("{") || it.startsWith("`") || it.startsWith("[{")
        }

        fun decode(reply: AskReply, delivery: AskDelivery, catalog: AskSourceCatalog): AskTurn {
            if (reply.calls.isNotEmpty()) {
                if (delivery != AskDelivery.tools) return Invalid
                val single = reply.calls.singleOrNull()
                if (single?.name == "propose_change")
                    return responseObject(single.arguments)?.let(::Proposal) ?: Invalid
                return Queries(reply.calls.map {
                    val args = responseObject(it.arguments) ?: return Invalid
                    catalog.queryInput(args,it.name) ?: return Invalid
                })
            }
            if (!envelope(reply.content)) return Answer(reply.content)
            val obj = responseObject(reply.content) ?: return Invalid
            if (obj.keys().count { !obj.isNull(it) } != 1) return Invalid
            (obj.opt("answer") as? String)?.let { return Answer(it) }
            if (delivery != AskDelivery.structured) return Invalid
            obj.optJSONObject("propose_change")?.let { args ->
                val clearDue = args.optString("operation") == "item_due"
                args.keys().filter { args.isNull(it) && !(clearDue && it == "due") }.forEach(args::remove)
                return Proposal(args)
            }
            val array = obj.optJSONArray("queries") ?: return Invalid
            return Queries(List(array.length()) { array.optJSONObject(it) ?: return Invalid })
        }
    }
}

/** 严格输出要求每个对象的属性齐全。可选项用 null 表示，来源分支放在数组项内。 */
internal fun strictResponseSchema(schema: Obj): Obj {
    val variants = schema.rows("anyOf")
    val properties = schema.optJSONObject("properties")
    if (variants.isNotEmpty() && properties != null) {
        return Obj().put("anyOf",Arr(variants.map { variant ->
            val fields = Obj(properties.toString())
            val branch = variant.getJSONObject("properties")
            for (key in branch.keys()) fields.put(key,branch.get(key))
            strictResponseSchema(objSchema(fields,"source"))
        }))
    }
    if (variants.isNotEmpty()) {
        val choices = Obj()
        for (variant in variants) {
            val fields = variant.getJSONObject("properties")
            for (key in fields.keys()) choices.put(key,fields.get(key))
        }
        return strictResponseSchema(objSchema(choices))
    }
    if (properties != null) {
        val required = schema.getJSONArray("required")
        val mandatory = (0 until required.length()).map(required::getString)
        val fields = Obj()
        for (key in properties.keys()) {
            val field = strictResponseSchema(properties.getJSONObject(key))
            fields.put(key,if (key in mandatory) field else Obj().put("anyOf",Arr(listOf(field,Obj().put("type","null")))))
        }
        return objSchema(fields,*fields.keys().toTypedArray())
    }
    return schema.optJSONObject("items")?.let { Obj(schema.toString()).put("items",strictResponseSchema(it)) } ?: schema
}
