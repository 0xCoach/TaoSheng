package app.resound.skills.core

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.diagnostics.FailureNotes

import app.resound.skills.*


import app.resound.net.Obj as JSONObject

/**
 * 智能生成：把一段“我想要什么”的描述交给大模型，起草技能定义和要求。
 * 模型输出按官方 skill.json 的格式；程序再逐项收紧（key、类型、范围、图标都只取允许的值），不信任原样。
 */
object SkillDrafter {
    private val ICONS = listOf("star", "chat", "heart", "bulb", "mic", "meeting", "sunset", "calendar_week", "review", "timeline")

    fun system(appDisplayName: String, offset: String) = BuiltinPromptTemplates.render(
        "draft.system", "APP_NAME" to appDisplayName, "UTC_OFFSET" to offset, "ICONS" to ICONS.joinToString(" / "),
    )

    /** 用户回答到第几轮后不许再问 */
    const val MAX_ASKS = 3

    fun user(conversation: List<DraftTurn>): String {
        val turns = buildString {
            conversation.forEach { append(if (it.fromUser) "用户：" else "你问：").append(it.text.trim()).append('\n') }
        }
        val finish = if (conversation.count { it.fromUser } > MAX_ASKS) BuiltinPromptTemplates.render("draft.finish") else ""
        return BuiltinPromptTemplates.render("draft.user", "TURNS" to turns, "FINISH_RULE" to finish)
    }

    /** 解析一步：追问或草稿 */
    fun step(content: String, id: String, mustFinish: Boolean): DraftStep {
        val j = JSONObject(content.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim())
        if (j.has("skill")) return DraftStep.Done(parse(j.getJSONObject("skill"), id))
        val q = j.optString("ask").trim()
        require(q.isNotEmpty() && !mustFinish) { "没有给出技能" }
        val options = j.optJSONArray("options").elements().map { it.toString().trim().take(20) }.filter { it.isNotEmpty() }.take(4)
        return DraftStep.Ask(q.take(80), options)
    }

    /** 解析并收紧技能定义；门槛非法则拒绝，其余设置沿用原有默认/裁剪规则。 */
    fun parse(j: JSONObject, id: String): SkillDraft {
        val trigger = runCatching { SkillJson.trigger(j.getJSONObject("trigger")) }.onFailure {
            FailureNotes.record("skills/core/SkillDrafter.kt:72", it)
        }.getOrNull()?.let {
            when (it) {
                is SkillTrigger.Daily -> SkillTrigger.Daily(it.minutes.coerceIn(0, 1439), it.weekdays.filter { d -> d in 1..7 }.toSet().let { w -> if (w.size == 7) emptySet() else w })
                is SkillTrigger.AfterDigest -> SkillTrigger.AfterDigest(it.minGapMinutes.coerceIn(30, 24 * 60))
                SkillTrigger.Manual -> it
            }
        } ?: SkillTrigger.Daily(21 * 60)
        val scopeJ = j.optJSONObject("scope") ?: JSONObject()
        val scope = SkillScope(
            SkillRange.entries.firstOrNull { it.name == scopeJ.optString("range") } ?: SkillRange.Day,
            SkillSpeakers.entries.firstOrNull { it.name == scopeJ.optString("speakers") } ?: SkillSpeakers.All,
            scopeJ.optBoolean("includeLines", true),
        ).let { if (it.speakers == SkillSpeakers.MeOnly) it.copy(includeLines = true) else it } // 分辨“我”要靠原话
        val used = mutableSetOf<String>()
        val fields = j.optJSONArray("fields").elements().mapNotNull { it as? JSONObject }.take(8).mapIndexedNotNull { i, f ->
            val label = f.optString("label").trim().take(16).ifEmpty { return@mapIndexedNotNull null }
            var key = f.optString("key").lowercase().replace(Regex("[^a-z0-9_]"), "_").trim('_').take(24)
            if (key.isEmpty() || !key[0].isLetter() || key in used) key = "f${i + 1}"
            while (key in used) key += "_"
            used += key
            SkillField(key, label, FieldType.entries.firstOrNull { it.name == f.optString("type") } ?: FieldType.Bullets,
                f.optString("hint").trim().take(80), f.optBoolean("required"))
        }
        require(fields.isNotEmpty()) { "没有生成卡片内容" }
        val prompt = j.optString("prompt").trim()
        require(prompt.isNotEmpty()) { "没有生成要求" }
        val skill = Skill(
            id = id, name = j.optString("name").trim().take(12).ifEmpty { "我的技能" },
            summary = j.optString("summary").trim().take(40), icon = j.optString("icon").takeIf { it in ICONS } ?: "star",
            origin = SkillOrigin.Mine, version = 1, enabled = true, trigger = trigger, scope = scope, fields = fields,
            maxCardsPerDay = j.optInt("maxCardsPerDay", 1).coerceIn(1, 20), push = trigger is SkillTrigger.Daily,
            presetId = null, promptCustomized = false,
            gate = SkillGateJson.read(j.toString()).gate,
        )
        SkillJson.validate(skill)
        return SkillDraft(skill, prompt)
    }
}
