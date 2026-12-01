package app.resound.skills

import app.resound.diagnostics.FailureNotes

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File

/** 所有写入和备份共用锁；先落盘，再发布 StateFlow。 */
class SkillFiles(private val root: File, private val official: () -> List<Pair<SkillDefinition, String>>) : SkillDefinitionStore {
    constructor(context: Context) : this(File(context.filesDir, "skills"), {
        context.assets.list("skills").orEmpty().filterNot { it in setOf("import_meeting", "import_training", "import_call") }.map { id ->
            SkillJson.parse(context.assets.open("skills/$id/skill.json").bufferedReader().use { it.readText() }, SkillOrigin.Builtin) to
                context.assets.open("skills/$id/prompt.md").bufferedReader().use { it.readText() }
        }
    })
    override fun setEnabled(id: String, enabled: Boolean) = change(id) { it.put("enabled", enabled) }
    override fun setSchedule(id: String, schedule: SkillTrigger.Daily) = change(id) { it.put("schedule", SkillJson.trigger(schedule)) }
    override fun setPush(id: String, push: Boolean) = change(id) { it.put("push", push) }
    override fun setPreset(id: String, presetId: String?) = change(id) { it.put("presetId", presetId ?: JSONObject.NULL) }
    companion object { val fileLock = Any() }
    private val definitions = linkedMapOf<String, Pair<SkillDefinition, String>>()
    /** 我的版本的“默认要求”：复制来的是官方默认，新建的是创建时那份；旧数据没有时等于当前基础要求 */
    private val mineDefaults = mutableMapOf<String, String>()
    private val state = MutableStateFlow<List<Skill>>(emptyList())
    override val skills = state.asStateFlow()
    private val windows = MutableStateFlow<Map<String, SkillPushWindow>>(emptyMap())
    val pushWindows = windows.asStateFlow()
    init { reload() }
    private fun read(file: File): String? = AtomicFile(file).let { a ->
        if (file.exists() || File(file.path + ".bak").exists()) a.openRead().bufferedReader().use { it.readText() } else null
    }
    private fun write(file: File, text: String) {
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        val a = AtomicFile(file); val out = a.startWrite()
        try { out.write(text.toByteArray(Charsets.UTF_8)); a.finishWrite(out) }
        catch (e: Exception) { a.failWrite(out); throw e }
    }
    private fun overrides() = read(File(root, "overrides.json"))?.let(::JSONObject) ?: JSONObject()
    fun reload() = synchronized(fileLock) {
        definitions.clear(); mineDefaults.clear()
        official().filterNot { it.first.skill.id in setOf("import_meeting", "import_training", "import_call") }.sortedBy { it.first.order }.forEach { definitions[it.first.skill.id] = it }
        File(root, "mine").listFiles()?.filter { it.isDirectory && SkillJson.validKey(it.name) }?.sortedBy { it.name }?.forEach { dir ->
            // 单个损坏的自建技能不能阻止 App 启动；不覆盖损坏文件。
            runCatching {
                val d = SkillJson.parse(requireNotNull(read(File(dir, "skill.json"))), SkillOrigin.Mine)
                require(d.skill.id == dir.name && d.skill.id.startsWith("my_"))
                definitions[d.skill.id] = d to requireNotNull(read(File(dir, "prompt.md")))
                read(File(dir, "default.md"))?.let { mineDefaults[d.skill.id] = it }
            }.onFailure {
                FailureNotes.record("skills/SkillFiles.kt:44", it)
            }
        }
        val overrides = overrides()
        windows.value = definitions.values.mapNotNull { (definition, _) ->
            val skill = definition.skill
            if (skill.trigger !is SkillTrigger.AfterDigest) return@mapNotNull null
            val json = overrides.optJSONObject(skill.id)?.optJSONObject("pushWindow") ?: return@mapNotNull null
            val start = json.optInt("start", -1)
            val end = json.optInt("end", -1)
            if (start in 0..1439 && end in 0..1439 && start != end) skill.id to SkillPushWindow(start, end) else null
        }.toMap()
        state.value = cores() + definitions.values.map { (d, _) ->
            val s = d.skill; val o = overrides.optJSONObject(s.id) ?: JSONObject()
            s.copy(enabled = o.optBoolean("enabled", s.enabled), push = o.optBoolean("push", s.push),
                gate = if (!d.gateSpecified && d.sourceId != null) definitions[d.sourceId]?.first?.skill?.gate else s.gate,
                trigger = if (s.trigger is SkillTrigger.Daily && o.has("schedule")) SkillJson.trigger(o.getJSONObject("schedule")) else s.trigger,
                presetId = if (o.has("presetId")) o.nullString("presetId") else s.presetId,
                promptCustomized = read(File(root, "prompts/${s.id}.md")) != null ||
                    (mineDefaults[s.id]?.let { it != definitions[s.id]?.second } ?: false),
                upstreamUpdated = d.sourceId?.let { (definitions[it]?.first?.skill?.version ?: 0) > (d.sourceVersion ?: 0) } ?: false)
        }
    }
    private fun cores() = listOf("timeline" to "时间线整理", "review" to "每日回顾").map { (id, name) ->
        Skill(id, name, "核心功能，沿用原来的设置", id, SkillOrigin.Core, 1, true, SkillTrigger.Manual,
            SkillScope(), emptyList(), 1, false, null, false)
    }
    fun change(id: String, edit: (JSONObject) -> Unit) = synchronized(fileLock) {
        if (id !in definitions) return@synchronized
        val all = overrides(); val o = all.optJSONObject(id) ?: JSONObject()
        edit(o); all.put(id, o); write(File(root, "overrides.json"), all.toString(2)); reload()
    }
    fun setPushWindow(id: String, window: SkillPushWindow?) = synchronized(fileLock) {
        require(definitions[id]?.first?.skill?.trigger is SkillTrigger.AfterDigest) { "只有整理后技能可设置推送时段" }
        change(id) { it.putWindow(window) }
    }
    private fun JSONObject.putWindow(window: SkillPushWindow?) {
        if (window == null || window.startMinute == window.endMinute) remove("pushWindow")
        else put("pushWindow", JSONObject().put("start", window.startMinute).put("end", window.endMinute))
    }
    /** 删除服务商后持久回到“跟随整理模型”，也覆盖我的版本定义里的默认引用。 */
    fun resetProviders(ids: Set<String>) = synchronized(fileLock) {
        reload()
        val affected = skills.value.filter { it.presetId in ids }
        if (affected.isEmpty()) return@synchronized
        val all = overrides()
        affected.forEach { s ->
            val o = all.optJSONObject(s.id) ?: JSONObject()
            all.put(s.id, o.put("presetId", JSONObject.NULL))
        }
        write(File(root, "overrides.json"), all.toString(2)); reload()
    }
    override fun prompt(id: String): String = synchronized(fileLock) {
        if (id !in definitions) "" else read(File(root, "prompts/$id.md")) ?: definitions[id]?.second.orEmpty()
    }
    override fun defaultPrompt(id: String): String = synchronized(fileLock) { mineDefaults[id] ?: definitions[id]?.second.orEmpty() }
    override fun savePrompt(id: String, text: String): Result<Unit> = runCatching { synchronized(fileLock) {
        if (id in setOf("timeline", "review")) return@synchronized
        require(id in definitions && text.isNotBlank()) { "要求不能为空" }
        write(File(root, "prompts/$id.md"), text); reload()
    } }.onFailure {
        FailureNotes.record("skills/SkillFiles.kt:88", it)
    }
    override fun resetPrompt(id: String) = synchronized(fileLock) {
        if (id !in definitions) return@synchronized
        AtomicFile(File(root, "prompts/$id.md")).delete()
        // 我的版本：把基础要求也换回默认那份
        mineDefaults[id]?.let { if (it != definitions[id]?.second) write(File(root, "mine/$id/prompt.md"), it) }
        reload()
    }
    override fun copyAsMine(id: String): Result<String> = runCatching { synchronized(fileLock) {
        val (d, _) = requireNotNull(definitions[id]); require(d.skill.origin == SkillOrigin.Builtin)
        var target = "my_$id"; var n = 2
        while (target in definitions || File(root, "mine/$target").exists()) target = "my_${id}_${n++}"
        val copy = requireNotNull(skills.value.find { it.id == id }).copy(id = target, name = "${d.skill.name}（我的版本）",
            origin = SkillOrigin.Mine, promptCustomized = false, upstreamUpdated = false)
        val definition = SkillDefinition(copy.copy(gate = null), d.order, id, d.skill.version, gateSpecified = false)
        write(File(root, "mine/$target/prompt.md"), prompt(id))
        write(File(root, "mine/$target/default.md"), defaultPrompt(id))
        write(File(root, "mine/$target/skill.json"), SkillJson.encode(definition))
        windows.value[id]?.let { window ->
            val all = overrides().put(target, JSONObject().apply { putWindow(window) })
            write(File(root, "overrides.json"), all.toString(2))
        }
        reload(); target
    } }.onFailure {
        FailureNotes.record("skills/SkillFiles.kt:100", it)
    }
    override fun saveMine(s: Skill, prompt: String): Result<Unit> = synchronized(fileLock) {
        saveMine(s, prompt, windows.value[s.id])
    }
    fun saveMine(s: Skill, prompt: String, window: SkillPushWindow?): Result<Unit> = runCatching { synchronized(fileLock) {
        require(s.origin == SkillOrigin.Mine && s.id.startsWith("my_")); SkillJson.validate(s); require(prompt.isNotBlank())
        val old = definitions[s.id]?.first
        val version = if (old == null) 1 else old.skill.version + if (old.skill.fields != s.fields) 1 else 0
        // 保存改名/提示词等无关编辑时，不把当前继承值固化。改过门槛（包括改成 null）才显式保存。
        val inherit = old?.sourceId != null && !old.gateSpecified && s.gate == skills.value.find { it.id == s.id }?.gate
        val d = (old ?: SkillDefinition(s)).copy(skill = s.copy(version = version, gate = if (inherit) null else s.gate),
            gateSpecified = !inherit)
        write(File(root, "mine/${s.id}/prompt.md"), prompt)
        // 新建时留一份默认要求，以后改坏了能恢复；已有的不覆盖
        if (read(File(root, "mine/${s.id}/default.md")) == null) write(File(root, "mine/${s.id}/default.md"), prompt)
        write(File(root, "mine/${s.id}/skill.json"), SkillJson.encode(d))
        // 整份保存包含生效设置；旧覆盖不能盖住这次编辑。
        val all = overrides(); all.remove(s.id)
        if (s.trigger is SkillTrigger.AfterDigest && window != null && window.startMinute != window.endMinute)
            all.put(s.id, JSONObject().apply { putWindow(window) })
        write(File(root, "overrides.json"), all.toString(2))
        AtomicFile(File(root, "prompts/${s.id}.md")).delete(); reload()
    } }.onFailure {
        FailureNotes.record("skills/SkillFiles.kt:111", it)
    }
    override fun deleteMine(id: String) = synchronized(fileLock) {
        if (definitions[id]?.first?.skill?.origin != SkillOrigin.Mine) return@synchronized
        check(File(root, "mine/$id").deleteRecursively()); AtomicFile(File(root, "prompts/$id.md")).delete()
        val all = overrides(); all.remove(id); write(File(root, "overrides.json"), all.toString(2)); reload()
    }
}
