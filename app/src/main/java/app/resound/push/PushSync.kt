package app.resound.push

import app.resound.platform.SharedJson
import app.resound.transcribe.VoiceInputMetadata

import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

internal fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
internal fun canonical(value: Any?): String = when (value) {
    is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
    is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
    null, JSONObject.NULL -> "null"
    is String -> JSONObject.quote(value)
    else -> value.toString()
}

/** 保存本通道的指纹与已发布模板；模板记录上次成功投递的内容。绝不存凭据。 */
internal class PushSyncState(private val file: File, indexed: Boolean=false, partial: Boolean=false) {
    private val groups=listOf("records","recordDates","generatedPaths","files","templates","dayThreads","nightWeeks")
    private fun readLegacy(file: File): JSONObject = try {
        (if (file.exists()) JSONObject(file.readText()) else JSONObject()).also { j ->
            listOf("files", "records", "templates").forEach { if (j.has(it)) j.getJSONObject(it) }
            if (j.has("since") && !j.isNull("since")) LocalDate.parse(j.getString("since"))
            j.optJSONObject("records")?.let { records -> records.keys().forEach { key ->
                require(key.matches(Regex("(event|item|card|review|line):[0-9]+"))); records.getString(key)
            } }
            j.optJSONObject("templates")?.let { templates -> templates.keys().forEach { templates.getString(it) } }
        }
    } catch (e: Exception) {
        if (e !is org.json.JSONException && e !is IllegalArgumentException && e !is java.time.DateTimeException) throw e
        PushTrace.current()?.notices?.add("同步状态损坏，已重置该通道，下次全量重推")
        JSONObject().also { file.writeText(it.toString()) }
    }
    private val index=if(indexed) PublicationStateFile(file,groups,::readLegacy) else null
    init { if(!partial) index?.all() }
    val json: JSONObject = index?.json ?: readLegacy(file)
    fun loadAll() { index?.all() }
    fun loadDays(dates: Set<LocalDate>) {
        val days=dates.map(LocalDate::toString)
        index?.keys("dayThreads",days)
        index?.keys("nightWeeks",days)
        val paths=dates.flatMap { listOf(MemoryFolder.dailyPath(it),MemoryFolder.transcriptPath(it),MemoryFolder.weekPath(it),
            app.resound.night.NightWeeks.path(kotlinx.datetime.LocalDate.parse(it.toString()))) }+"README.md"
        index?.keys("templates",paths)
        index?.keys("files",paths)
        index?.keys("generatedPaths",paths)
    }
    fun loadPaths(paths: Collection<String>) {
        for (section in listOf("templates", "files", "generatedPaths")) index?.keys(section,paths)
    }
    fun loadRecordDates(dates:Set<LocalDate>) = index?.recordDates(dates.mapTo(mutableSetOf(),LocalDate::toString))
    fun recordDate(value: JSONObject,zone: java.time.ZoneId): LocalDate = when {
        value.has("startDate") -> LocalDate.parse(value.getString("startDate"))
        value.has("date") -> LocalDate.parse(value.getString("date"))
        else -> day(value.optLong("start",value.optLong("at")),zone)
    }
    fun acknowledgeRecords(current: Map<String,JSONObject>,zone: java.time.ZoneId,summaryOnly:Boolean=false) {
        val dates=json.optJSONObject("recordDates") ?: JSONObject().also { json.put("recordDates",it) }
        val removed=records.keys().asSequence().filter { key ->
            (!summaryOnly || key.startsWith("card:") || key.startsWith("review:")) &&
                key !in current && key !in PushTrace.current()?.skipped.orEmpty()
        }.toList()
        for(key in removed) { records.remove(key);dates.remove(key) }
        for((key,value) in current) {
            records.put(key,sha256(canonical(value)))
            if(index!=null)dates.put(key,recordDate(value,zone).toString())
        }
        save()
    }
    val files: JSONObject = json.optJSONObject("files") ?: JSONObject().also { json.put("files", it) }
    val records: JSONObject = json.optJSONObject("records") ?: JSONObject().also { json.put("records", it) }
    val templates: JSONObject = json.optJSONObject("templates") ?: JSONObject().also { json.put("templates", it) }
    init {
        if (json.has("deferredDays") || json.has("repairDay") || json.has("deferralCounts")) {
            for (key in listOf("deferredDays", "repairDay", "deferralCounts")) json.remove(key)
            index?.discardDeferrals()
            save()
        }
    }
    fun save() {
        if(index!=null)return index.save()
        file.parentFile!!.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.outputStream().use { out -> out.write(json.toString().toByteArray(Charsets.UTF_8)); out.fd.sync() }
        check(tmp.renameTo(file)) { "同步状态保存失败" }
    }
    fun since(subscription: PushSubscription, today: LocalDate, rebuild: Boolean = false): LocalDate? {
        if (rebuild || !json.has("since")) {
            json.put("since", subscription.backfillDays?.let { today.minusDays((it.toLong() - 1).coerceAtLeast(0)).toString() } ?: JSONObject.NULL)
            save()
        }
        return if (json.isNull("since")) null else LocalDate.parse(json.getString("since"))
    }
}

internal class FolderRemote(private val values: Map<String, String>, http: PushHttp) : FolderStorage {
    private val http = http.context(PushKind.MarkdownFolder, values, combineFolder = true)
    private val root = PushFields.default(values, "url", "https://dav.jianguoyun.com/dav/").toHttpUrl()
    private val folder = values.getValue("folder").split('/')
    private val directories = mutableSetOf<String>()
    private fun url(path: String) = root.newBuilder().apply {
        if (!root.encodedPath.endsWith('/')) addPathSegment("")
        (folder + path.split('/').filter { it.isNotEmpty() }).forEach { addPathSegment(it) }
        if (path.endsWith('/')) addPathSegment("")
    }.build()
    private fun request(path: String) = Request.Builder().url(url(path)).header("Authorization", Credentials.basic(values.getValue("account"), values.getValue("password"), Charsets.UTF_8))
    override fun directories(path: String) {
        val parents = folder + path.split('/').filter { it.isNotEmpty() }
        parents.indices.forEach { i ->
            val key = parents.take(i + 1).joinToString("/")
            if (key !in directories) {
                val target = root.newBuilder().apply { if (!root.encodedPath.endsWith('/')) addPathSegment(""); parents.take(i + 1).forEach { addPathSegment(it) }; addPathSegment("") }.build()
                http.execute(Request.Builder().url(target).header("Authorization", Credentials.basic(values.getValue("account"), values.getValue("password"), Charsets.UTF_8))
                    .method("MKCOL", ByteArray(0).toRequestBody()).build(), setOf(405), false)
                directories += key
            }
        }
    }
    override fun put(path: String, content: String, state: PushSyncState) {
        val part = "$path.part-${UUID.randomUUID()}"
        state.json.put("temporary", part); state.save()
        putTemporary(part, content)
        finish(part, path)
    }
    fun putTemporary(path: String, content: String) {
        directories(path.substringBeforeLast('/', ""))
        http.execute(request(path).put(content.toRequestBody()).build(), readBody = false)
    }
    fun finish(part: String, target: String) {
        val exists = http.execute(request(target).head().build(), setOf(404), false).code != 404
        if (exists) delete(target)
        http.execute(request(part).header("Destination", url(target).toString()).header("Overwrite", "F").method("MOVE", null).build(), readBody = false)
    }
    override fun delete(path: String) { http.execute(request(path).delete().build(), setOf(404), false) }
}

internal data class SyncBatch(val updated: Int, val deleted: Int, val more: Boolean) {
    val description get() = "更新 $updated 个文件" + if (deleted > 0) "，删除 $deleted 个文件" else ""
}
internal class FolderSync(private val remote: FolderStorage, private val state: PushSyncState) {
    companion object {
        // 本地指纹表也按白名单校验，避免恢复/损坏状态把删除扩大到用户目录。
        fun owned(path: String): Boolean = path in setOf("README.md", "recent-days-index.md", "starred-highlights.md", "todos-and-appointments.md", "ideas.md", "decisions-and-facts.md") ||
            path.matches(Regex("(?:daily|transcripts)/[0-9]{4}-[0-9]{2}/[0-9]{4}-[0-9]{2}-[0-9]{2}-[A-Za-z]{3}_(?:daily-record|transcript)\\.md")) ||
            path.matches(Regex("周报/[0-9]{4}-W(?:0[1-9]|[1-4][0-9]|5[0-3])[.]md")) ||
            path.matches(Regex("weekly/[0-9]{4}-W[0-9]{2}_[0-9]{4}-[0-9]{4}_weekly-review\\.md")) ||
            path.matches(Regex("archive/[0-9]{4}/(?:ideas|decisions-and-facts)\\.md"))
    }
    fun run(files: Map<String, String>, category: Boolean, now: Long, limit: Int = 20, partial: Boolean=false): SyncBatch {
        require(files.keys.all(::owned))
        require(limit in 1..20)
        // 卡 210：没东西要传/删、目录也建过，就不连云端（原先每次先建目录，“更新 0 个文件”也要发好几次请求，容易被坚果云限流）
        val idle = state.json.optString("temporary").isEmpty() && !state.json.optBoolean("rebuilding") && state.json.optBoolean("directoriesReady") &&
            (partial || state.files.keys().asSequence().none { PushTrace.current()?.skipped.isNullOrEmpty() && owned(it) && it !in files }) &&
            files.all { (path, content) -> state.files.optJSONObject(path)?.optString("sourceHash") == sha256(content) }
        if (idle) return SyncBatch(0, 0, false)
        return try { sync(files, category, now, limit,partial) } catch (e: Exception) {
            // 出错后下次重新建目录，远端文件夹被删也能自己补回
            state.json.remove("directoriesReady"); state.save(); throw e
        }
    }
    private fun sync(files: Map<String, String>, category: Boolean, now: Long, limit: Int, partial:Boolean): SyncBatch {
        state.json.optString("temporary").takeIf { it.isNotEmpty() }?.let { part ->
            if (owned(part.substringBefore(".part-")) && part.substringAfter(".part-", "").matches(Regex("[a-f0-9-]+"))) remote.delete(part)
            state.json.remove("temporary"); state.save()
        }
        remote.directories()
        if (category) remote.directories("inbox") // my-notes 永不创建、访问或删除。
        state.json.put("directoriesReady", true); state.save()
        var deleted = 0; var updated = 0
        val rebuilding = state.json.optBoolean("rebuilding")
        val stale = if(partial) emptyList() else state.files.keys().asSequence().toList().filter { PushTrace.current()?.skipped.isNullOrEmpty() && owned(it) && (rebuilding || it !in files) }
        stale.take(20).forEach { path -> remote.delete(path); state.files.remove(path); state.templates.remove(path); state.save(); deleted++ }
        if (stale.size > 20) return SyncBatch(0, deleted, true)
        if (rebuilding) { state.json.remove("rebuilding"); state.save() }
        val changed = files.filter { (path, content) -> state.files.optJSONObject(path)?.optString("sourceHash") != sha256(content) }
        changed.entries.take(limit).forEach { (path, template) ->
            val content = template.replace(MemoryFolder.UPDATED, MemoryFolder.updatedText(now))
            remote.put(path, content, state)
            state.files.put(path, JSONObject().put("sourceHash", sha256(template)).put("sha256", sha256(content)))
            state.templates.put(path, template)
            state.json.remove("temporary"); state.save(); updated++
        }
        return SyncBatch(updated, deleted, changed.size > limit)
    }
}

internal object RecordDelta {
    suspend fun records(input: PushSnapshot, s: PushSubscription): Map<String, JSONObject> {
        val data = input.validated()
        return selectedRecords(data, s, data.documentEvents(s))
    }

    fun selectedRecords(data: PushSnapshot, s: PushSubscription, timeline: List<app.resound.data.MemoryEventEntity>): Map<String, JSONObject> = buildMap {
        timeline.forEach { e ->
            put("event:${e.id}", JSONObject().put("id", e.id).put("start", e.startAt).put("end", e.endAt).put("title", e.title).put("summary", e.summary)
                .put("points", JSONArray(e.pointsJson)).put("people", JSONArray(e.peopleJson)).put("scene", e.scene).put("important", e.important).put("starred", e
                    .starred).put("starredAt", e.starredAt ?: JSONObject.NULL))
        }
        data.items.forEach { i -> put("item:${i.id}", JSONObject().put("id", i.id).put("eventId", i.eventId ?: JSONObject.NULL).put("origin", i.origin).put("sourceText",
            i.sourceText ?: JSONObject.NULL).put("category", i.category).put("kind", i.kind ?: JSONObject.NULL)
            .put("content", i.content).put("status", i.status).put("at", i.createdAt).put("due", i.dueAt ?: i.dueText ?: JSONObject.NULL)
            .put("doneAt", i.doneAt ?: JSONObject.NULL).put("who", i.who ?: JSONObject.NULL).put("repeats", data.repeats[i.id] ?: 1)) }
        data.cards.forEach { c -> put("card:${c.id}", JSONObject().put("id", c.id).put("date", LocalDate.ofEpochDay(c.date)).put("title", c.title)
            .put("skill", c.skillName).put("summary", c.summary).put("fields", JSONArray(c.fieldsJson)).put("values", JSONObject(c.valuesJson)).put("at", c.at)) }
        data.reviews.forEach { r -> put("review:${r.id}", JSONObject().put("id", r.id).put("type", r.type).put("startDate", r.startDate).put("endDate", r.endDate)
            .put("brief", r.brief).put("sections", JSONArray(r.sectionsJson))) }
        data.lines.forEach { l -> put("line:${l.id}", JSONObject().put("id", l.id).put("at", l.startAt).put("end", l.endAt)
            .put("eventId", l.eventId ?: JSONObject.NULL).put("speaker", l.speakerName ?: l.speakerTag ?: "某人").put("text", l.text).apply { VoiceInputMetadata.read(l
                .voiceInputJson)?.let { put("voice_input", VoiceInputMetadata.json(it, s.lineContext)) } }) }
    }
    fun changes(current: Map<String, JSONObject>, old: JSONObject): JSONObject = JSONObject(RecordDeltaRules.changes(
        current.mapValues { SharedJson.parseToJsonElement(it.value.toString()) as kotlinx.serialization.json.JsonObject },
        old.keys().asSequence().associateWith { old.optString(it) }, PushTrace.current()?.skipped.orEmpty(),
        { key -> sha256(canonical(current.getValue(key))) }).toString())
}
