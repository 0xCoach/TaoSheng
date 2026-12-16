package app.resound.skills.core

import app.resound.skills.*

import app.resound.net.Arr as JSONArray
import app.resound.net.Obj as JSONObject

object SkillJson {
    private val keyPattern = Regex("[a-z0-9_]+")
    fun validKey(key: String) = key.matches(keyPattern)
    fun validate(s: Skill) {
        s.gate?.let(SkillGateRules::validate)
        require(validKey(s.id)) { "技能 id 只能使用小写英文、数字和下划线" }
        require(s.name.isNotBlank() && s.version >= 1)
        require(s.maxCardsPerDay in 1..20)
        require(s.fields.isNotEmpty() && s.fields.map { it.key }.distinct().size == s.fields.size)
        s.fields.forEach { require(validKey(it.key) && it.label.isNotBlank()) { "字段 key 无效或名称为空" } }
        when (val t = s.trigger) {
            is SkillTrigger.Daily -> require(t.minutes in 0..1439 && t.weekdays.all { it in 1..7 })
            is SkillTrigger.AfterDigest -> require(t.minGapMinutes >= 0)
            SkillTrigger.Manual -> Unit
        }
    }
    fun parse(text: String, origin: SkillOrigin): SkillDefinition {
        val j = JSONObject(text)
        val gate = SkillGateJson.read(text)
        require(j.getInt("formatVersion") == 1) { "不支持的技能文件格式" }
        val scope = j.getJSONObject("scope")
        val s = Skill(j.getString("id"), j.getString("name"), j.getString("summary"), j.getString("icon"),
            origin, j.getInt("version"), j.optBoolean("enabled", true), trigger(j.getJSONObject("trigger")),
            SkillScope(SkillRange.valueOf(scope.getString("range")), SkillSpeakers.valueOf(scope.getString("speakers")), scope.getBoolean("includeLines")),
            fields(j.getJSONArray("fields")), j.getInt("maxCardsPerDay"), j.getBoolean("push"), j.nullString("presetId"), false,
            gate = gate.gate)
        validate(s)
        val source = j.nullString("sourceId")
        require(source == null || validKey(source))
        return SkillDefinition(s, j.optInt("order", 0), source, if (j.isNull("sourceVersion")) null else j.getInt("sourceVersion"), gate.specified)
    }
    fun trigger(j: JSONObject): SkillTrigger = when (j.getString("type")) {
        "Daily" -> SkillTrigger.Daily(j.getInt("minutes"), j.optJSONArray("weekdays").elements().map { (it as Number).toInt() }.toSet())
        "AfterDigest" -> SkillTrigger.AfterDigest(j.getInt("minGapMinutes"))
        "Manual" -> SkillTrigger.Manual
        else -> error("未知触发方式")
    }
    fun trigger(t: SkillTrigger) = JSONObject().apply {
        when (t) {
            is SkillTrigger.Daily -> put("type", "Daily").put("minutes", t.minutes).put("weekdays", JSONArray(t.weekdays.sorted()))
            is SkillTrigger.AfterDigest -> put("type", "AfterDigest").put("minGapMinutes", t.minGapMinutes)
            SkillTrigger.Manual -> put("type", "Manual")
        }
    }
    fun fields(a: JSONArray): List<SkillField> = a.elements().map { raw ->
        val f = raw as JSONObject
        SkillField(f.getString("key"), f.getString("label"), FieldType.valueOf(f.getString("type")), f.getString("hint"), f.optBoolean("required"))
    }
    fun fields(fields: List<SkillField>) = JSONArray(fields.map { f -> JSONObject().put("key", f.key).put("label", f.label)
        .put("type", f.type.name).put("hint", f.hint).put("required", f.required) })
    fun encode(d: SkillDefinition): String = with(d.skill) {
        JSONObject().put("formatVersion", 1).put("id", id).put("name", name).put("summary", summary).put("icon", icon)
            .put("version", version).put("enabled", enabled).put("trigger", trigger(trigger))
            .put("scope", JSONObject().put("range", scope.range.name).put("speakers", scope.speakers.name).put("includeLines", scope.includeLines))
            .put("fields", fields(fields)).put("maxCardsPerDay", maxCardsPerDay).put("push", push).put("presetId", presetId ?: JSONObject.NULL)
            .put("order", d.order).put("sourceId", d.sourceId ?: JSONObject.NULL).put("sourceVersion", d.sourceVersion ?: JSONObject.NULL).toString(2)
            .let { SkillGateJson.write(it, gate, d.gateSpecified) }
    }
    fun values(values: Map<String, FieldValue>) = JSONObject().apply {
        values.forEach { (key, v) -> put(key, JSONObject().put("text", v.text ?: JSONObject.NULL).put("items", JSONArray(v.items))
            .put("checked", JSONArray(v.checked)).put("number", v.number ?: JSONObject.NULL).put("unit", v.unit ?: JSONObject.NULL)
            .put("rating", v.rating ?: JSONObject.NULL).apply { if (v.sections.isNotEmpty()) put("sections", JSONArray(v.sections))
                if (v.refs.any { it.isNotEmpty() }) put("refs", JSONArray(v.refs.map { JSONArray(it) })) }.put("quotes", JSONArray(v.quotes.map { q -> JSONObject()
                .put("lineId", q.lineId ?: JSONObject.NULL).put("speaker", q.speaker).put("at", q.at).put("text", q.text) }))) }
    }
    fun values(j: JSONObject): Map<String, FieldValue> = j.keys().asSequence().associateWith { key ->
        val v = j.getJSONObject(key)
        FieldValue(v.nullString("text"), v.optJSONArray("items").elements().mapNotNull { it as? String },
            v.optJSONArray("quotes").elements().mapNotNull { raw -> val q = raw as? JSONObject ?: return@mapNotNull null
                val text = q.nullString("text") ?: return@mapNotNull null
                CardQuote(if (q.isNull("lineId")) null else q.getLong("lineId"), q.nullString("speaker").orEmpty(), q.getLong("at"), text) },
            if (v.isNull("number")) null else v.getDouble("number"), v.nullString("unit"),
            v.optJSONArray("checked").elements().map { it == true }, if (v.isNull("rating")) null else v.getInt("rating"),
            v.optJSONArray("sections").elements().mapNotNull { it as? String },
            v.optJSONArray("refs").elements().map { row -> (row as? JSONArray).elements().mapNotNull { (it as? Number)?.toLong() } })
    }
}
internal fun JSONArray?.elements(): List<Any> = if (this == null) emptyList() else (0 until length()).map { get(it) }
internal fun JSONObject.nullString(key: String): String? = if (isNull(key)) null else optString(key).trim().takeIf { it.isNotEmpty() }
