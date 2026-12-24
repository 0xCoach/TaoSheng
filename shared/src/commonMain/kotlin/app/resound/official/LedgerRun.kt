package app.resound.official

import app.resound.skills.Skill
import app.resound.skills.SkillOrigin
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 一次运行：用户看得懂的一件事（一次会议速记、一份录音的整理）。额度明细靠它合并成一行，只管展示，不影响扣点。
 * 续跑、重试、拆批沿用同一个 [id]；用户点重做取新的。只发固定代号，[localName]（自定义技能名）留在本机。
 */
class LedgerRun(
    val id: String, private val name: String?, private val action: RunAction,
    val localName: String? = null,
    private val stage: String? = null, private val part: Int? = null, private val total: Int? = null,
) : AbstractCoroutineContextElement(Key) {
    /** 长录音的第 [part] 段（从 1 开始），按录音时间编号，与并发完成的先后无关。 */
    val auto: Boolean get() = action == RunAction.Auto
    fun part(part: Int, total: Int) = LedgerRun(id, name, action, localName, "part", part, total)
    /** 同一次使用里换一个功能名，编号和触发方式不变（如重新整理一份导入的文件）。 */
    fun named(name: String?) = LedgerRun(id, name, action, localName)
    fun summary() = LedgerRun(id, name, action, localName, "summary")

    fun wire(): JsonObject = buildJsonObject {
        put("id", id)
        name?.let { put("name", it) }
        put("action", action.wire)
        stage?.let { put("stage", it) }
        if (part != null && total != null) { put("part", part); put("total", total) }
    }

    companion object Key : CoroutineContext.Key<LedgerRun> {
        const val CUSTOM_SKILL = "custom"
        private val builtinSkills = setOf("meeting", "evening_note", "mood_diary", "weekly", "class_notes")

        fun skill(skill: Skill, action: RunAction, id: String = newId()): LedgerRun {
            val builtin = skill.origin == SkillOrigin.Builtin && skill.id in builtinSkills
            return LedgerRun(id, if (builtin) skill.id else CUSTOM_SKILL, action,
                if (builtin) null else skill.name.filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }.trim().take(80).ifEmpty { null })
        }
        /** 实时转写片段很碎，一天合成一行。 */
        fun liveTranscription(dayStart: Long) = LedgerRun("asr-day-" + dayStart.toString().padStart(13, '0'), null, RunAction.Auto)
        fun newId() = Random.nextBytes(16).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }
}

/** 界面只分自动、手动、重做；更细的由服务端归类，留给后台看。 */
enum class RunAction(val wire: String) {
    Auto("auto"), Daily("daily"), AfterDigest("after_digest"), Manual("manual"), EventManual("event_manual"), Trial("trial"), Redo("redo");
    companion object { fun of(wire: String) = entries.firstOrNull { it.wire == wire } ?: Manual }
}

/** 自定义技能当时的名字，按运行编号存在本机。改名、删除后明细仍显示旧名；换机或清除数据后显示“自定义技能”。 */
interface RunNameStore {
    fun remember(runId: String, name: String)
    fun lookup(runId: String): String?
}
