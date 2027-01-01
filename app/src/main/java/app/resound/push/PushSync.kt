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
import java.time.format.DateTimeParseException
import java.util.UUID

internal fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
internal fun canonical(value: Any?): String = when (value) {
    is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
    is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
    null, JSONObject.NULL -> "null"
    is String -> JSONObject.quote(value)
    else -> value.toString()
}

internal fun publicationDate(value: Any?): LocalDate? {
    val text = value as? String ?: return null
    return try { LocalDate.parse(text) } catch (_: DateTimeParseException) { null }
}

internal fun dailyReceiptDate(path: String): LocalDate? {
    if (!path.startsWith("daily/")) return null
    return publicationDate(path.substringAfterLast('/').take(10))?.takeIf { MemoryFolder.dailyPath(it) == path }
}

internal fun folderDocumentPaths(dates: Set<LocalDate>): Set<String> = dates.flatMapTo(mutableSetOf()) {
    listOf(MemoryFolder.dailyPath(it), MemoryFolder.transcriptPath(it), MemoryFolder.weekPath(it))
}

internal enum class PublicationCursor(prefix: String) {
    Archive("archive"), Summary("summary"), FinalDay("dayFinal"), Replay("replay");

    val token = prefix + "Cursor"
    val date = token + "Date"
    val config = prefix + "Config"
}

/** 保存本通道的指纹与已发布模板；模板记录上次成功投递的内容。绝不存凭据。 */
internal class PushSyncState(private val file: File, indexed: Boolean=false, partial: Boolean=false, folder: Boolean=false) {
    private val extraGroups = setOf("sleepPush", "topicPush", "thingPush", "topicPushPaths")
    private val groups = listOf("records", "recordDates", "files", "templates", "dayThreads", "nightWeeks", "timedDays") + extraGroups
    private val loadedExtraKeys = mutableMapOf<String, MutableSet<String>>()
    private val loadedExtraSections = mutableSetOf<String>()
    private fun readLegacy(file: File): JSONObject = try {
        (if (file.exists()) JSONObject(PushErrors.localState { file.readText() }) else JSONObject()).also { j ->
            listOf("files", "records", "templates").forEach { if (j.has(it)) j.getJSONObject(it) }
            j.optJSONObject("records")?.let { records -> records.keys().forEach { key ->
                records.getString(key)
            } }
            j.optJSONObject("templates")?.let { templates -> templates.keys().forEach { templates.getString(it) } }
            val recordDates = j.optJSONObject("recordDates")
            if (j.optJSONObject("records")?.keys()?.asSequence()?.any { publicationDate(recordDates?.opt(it)) == null } == true) {
                j.remove("recordDatesReady")
                j.remove("summaryDatesReady")
            }
            j.remove("generatedCount")
            j.remove("generatedPaths")
        }
    } catch (e: org.json.JSONException) {
        PushTrace.current()?.apply {
            notices += "同步状态损坏，无法读取旧回执"
            exception = PushExceptionLocation(e)
        }
        JSONObject()
    }
    private val index=if(indexed) PublicationStateFile(file,groups,folder,::readLegacy) else null
    val json: JSONObject = index?.json ?: readLegacy(file)
    init {
        if (json.has("generatedCount")) {
            json.remove("generatedCount")
            index?.discard("generatedPaths")
        }
        if (!partial) index?.all()
    }

    data class Checkpoint(val token: String, val date: LocalDate)

    fun checkpoint(cursor: PublicationCursor, config: String, today: LocalDate): Checkpoint? {
        if (json.opt(cursor.config) != config) return null
        val token = (json.opt(cursor.token) as? String)?.takeIf(String::isNotEmpty) ?: return null
        val date = publicationDate(json.opt(cursor.date))?.takeIf { it <= today } ?: return null
        return Checkpoint(token, date)
    }

    fun invalidate(cursor: PublicationCursor) {
        for (key in listOf(cursor.token, cursor.config, cursor.date)) json.remove(key)
    }

    fun complete(cursor: PublicationCursor, config: String, token: String, date: LocalDate?) {
        if (date == null) invalidate(cursor)
        else json.put(cursor.token, token).put(cursor.config, config).put(cursor.date, date.toString())
        save()
    }

    fun useDestination(identity: String, pendingBaseline: Long): Boolean {
        val switched = json.has("destination") && json.opt("destination") != identity
        if (switched) {
            index?.all()
            for (key in json.keys().asSequence().toList()) {
                val section = json.optJSONObject(key)
                if (key in groups && section != null) section.keys().asSequence().toList().forEach(section::remove)
                else json.remove(key)
            }
            if (pendingBaseline != 0L) json.put("messageBaselineAt", pendingBaseline)
        }
        json.put("destination", identity)
        save()
        return switched
    }

    val folderIndex get() = index
    fun releaseFolderPage() {
        index?.release("timedDays", "templates", "files", "dayThreads", "nightWeeks", "sleepPush")
        loadedExtraKeys.remove("sleepPush")
        loadedExtraSections.remove("sleepPush")
    }
    fun loadAll(transcriptBodies: Boolean = true) { index?.all(extraGroups, transcriptBodies) }
    /** 本轮已核对、与上次发布相同的文件。只留路径不带正文，同步时按“在清单里且没变”处理。 */
    var unchangedPaths: Set<String> = emptySet()
    // 滚动范围只限制新投递。旧日文件、逐字稿和卡片不随范围收窄删除。
    var folderStart: LocalDate? = null
    fun outsideWindow(path: String): Boolean {
        val start = folderStart ?: return false
        if (!(path.startsWith("daily/") || path.startsWith("transcripts/") || path.startsWith("summaries/"))) return false
        return publicationDate(path.substringAfterLast('/').take(10))?.isBefore(start) == true
    }
    fun loadDays(dates: Set<LocalDate>) {
        val days=dates.map(LocalDate::toString)
        index?.keys("timedDays", days)
        index?.keys("dayThreads",days)
        index?.keys("nightWeeks",days)
        val nightPaths = days.map { app.resound.night.NightWeeks.path(kotlinx.datetime.LocalDate.parse(it)) }
        loadPaths(folderDocumentPaths(dates) + nightPaths)
    }
    fun extraRows(section: String, keys: Collection<String>?): JSONObject {
        if (section !in loadedExtraSections && index != null) {
            if (keys == null) {
                index.loadSection(section)
                loadedExtraSections += section
            } else {
                val loaded = loadedExtraKeys.getOrPut(section, ::mutableSetOf)
                val missing = keys.filterNot { it in loaded }
                index.keys(section, missing)
                loaded.addAll(missing)
            }
        }
        return json.optJSONObject(section) ?: JSONObject().also { json.put(section, it) }
    }
    fun nightWeekDates() = (index?.sectionKeys("nightWeeks") ?: json.optJSONObject("nightWeeks")?.keys()?.asSequence()?.toSet().orEmpty())
        .mapNotNull(::publicationDate).toSet()

    fun loadPaths(paths: Collection<String>) {
        for (section in listOf("templates", "files")) index?.keys(section,paths)
    }
    fun sentDays(): Set<LocalDate> = files.keys().asSequence().mapNotNull(::dailyReceiptDate).toSet()
    fun folderFileCount(): Int = index?.folderFileCount() ?: files.keys().asSequence().count { FolderSync.counted(it) }
    val timedDays: JSONObject get() = json.optJSONObject("timedDays") ?: JSONObject().also { json.put("timedDays", it) }
    val timedCheckpoints: JSONObject get() =
        json.optJSONObject("timedCheckpoints") ?: JSONObject().also { json.put("timedCheckpoints", it) }
    fun timedDates(): Set<LocalDate> {
        val keys = index?.sectionKeys("timedDays") ?: timedDays.keys().asSequence().toSet()
        return keys.mapNotNullTo(sortedSetOf(), ::publicationDate)
    }
    fun loadTimedDays() { index?.timedDays() }
    fun categoryReceiptPaths() = (index?.sectionKeys("files") ?: files.keys().asSequence().toSet()).filter {
        it in setOf("starred-highlights.md", "todos-and-appointments.md", "ideas.md", "decisions-and-facts.md") || it.startsWith("archive/")
    }
    fun timedSince(s: PushSubscription, today: LocalDate): LocalDate? =
        if (json.has("since")) publicationDate(json.opt("since"))
        else s.backfillDays?.let { today.minusDays((it.toLong() - 1).coerceAtLeast(0)) }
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
        if (index != null) json.put(if (summaryOnly) "summaryDatesReady" else "recordDatesReady", true)
        save()
    }
    val files: JSONObject = json.optJSONObject("files") ?: JSONObject().also { json.put("files", it) }
    val records: JSONObject = json.optJSONObject("records") ?: JSONObject().also { json.put("records", it) }
    val templates: JSONObject = json.optJSONObject("templates") ?: JSONObject().also { json.put("templates", it) }
    init {
        if (json.has("deferredDays") || json.has("repairDay") || json.has("deferralCounts")) {
            for (key in listOf("deferredDays", "repairDay", "deferralCounts")) json.remove(key)
            index?.discard("deferralCounts")
            save()
        }
    }
    fun save() {
        if(index!=null)return index.save()
        file.parentFile!!.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        PushErrors.localState {
            tmp.outputStream().use { out ->
                out.write(json.toString().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
        }
        check(tmp.renameTo(file)) { "同步状态保存失败" }
    }
    fun since(subscription: PushSubscription, today: LocalDate, rebuild: Boolean = false): LocalDate? {
        if (!rebuild && json.has("since")) {
            if (json.isNull("since")) return null
            publicationDate(json.opt("since"))?.let { return it }
        }
        val start = subscription.backfillDays?.let { today.minusDays((it.toLong() - 1).coerceAtLeast(0)) }
        json.put("since", start?.toString() ?: JSONObject.NULL)
        PublicationCursor.entries.forEach(::invalidate)
        save()
        return start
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
            path == "物品.md" || path.matches(topicFile) ||
            path.matches(Regex("周报/[0-9]{4}-W(?:0[1-9]|[1-4][0-9]|5[0-3])[.]md")) ||
            path.matches(Regex("weekly/[0-9]{4}-W[0-9]{2}_[0-9]{4}-[0-9]{4}_weekly-review\\.md")) ||
            path.matches(Regex("summaries/[0-9]{4}-[0-9]{2}/[0-9]{4}-[0-9]{2}-[0-9]{2}_(?:DailyReview|SkillCards)\\.md")) ||
            path.matches(Regex("archive/[0-9]{4}/(?:ideas|decisions-and-facts)\\.md"))

        private val topicFile = Regex("""专题/[^\\/:*?"<>|\p{Cntrl}]+[.]md""")
        private fun additionalPath(path: String) = path == "物品.md" || path.startsWith("专题/") || path.startsWith("周报/")
        fun counted(path: String) = path != "README.md" && !path.startsWith("周报/")
        private val readmeCount = Regex("(?m)^条数: [0-9]+$")
    }

    /** null 对账所有自有文件。局部轮次只在明确重算过的路径中找待删除文件。 */
    fun run(files: Map<String, String>, category: Boolean, now: Long, limit: Int = 20, deleteWithin: Set<String>? = null): SyncBatch {
        require(files.keys.all(::owned))
        require(limit in 1..20)
        val rebuilding = state.json.optBoolean("rebuilding") && (deleteWithin == null || state.json.optBoolean("scopedRebuild"))
        val stale = if (!PushTrace.current()?.skipped.isNullOrEmpty()) emptySet() else state.files.keys().asSequence().filter { path ->
            val scoped = deleteWithin?.let { path in it } ?: !additionalPath(path)
            scoped && owned(path) && !state.outsideWindow(path) &&
                (rebuilding && remote !is LocalFolderStorage || path !in files && path !in state.unchangedPaths) &&
                (deleteWithin != null || SLEEP_MARKER !in state.templates.optString(path))
        }.toSet()
        val outgoing = files["README.md"]?.let { readme ->
            val count = state.folderFileCount() - stale.count(::counted) + files.keys.count { path ->
                counted(path) && (!state.files.has(path) || rebuilding && path in stale)
            }
            files + ("README.md" to readme.replace(readmeCount, "条数: $count"))
        } ?: files
        // 卡 210：没东西要传/删、目录也建过，就不连云端（原先每次先建目录，“更新 0 个文件”也要发好几次请求，容易被坚果云限流）
        // 未变化的文件只有手动或定期核对时才进清单。缺失时只使用本轮从源数据生成的正文。
        if (remote is LocalFolderStorage) {
            for ((path, body) in outgoing) {
                val receipt = state.files.optJSONObject(path) ?: continue
                if (!state.outsideWindow(path) && receipt.optString("sourceHash") == sha256(body) && !remote.exists(path)) {
                    receipt.remove("sourceHash")
                }
            }
        }
        val idle = state.json.optString("temporary").isEmpty() && !rebuilding && state.json.optBoolean("directoriesReady") &&
            stale.isEmpty() && outgoing.all { (path, content) -> state.files.optJSONObject(path)?.optString("sourceHash") == sha256(content) }
        if (idle) return SyncBatch(0, 0, false)
        return try { sync(outgoing, category, now, limit, stale, rebuilding) } catch (e: Exception) {
            // 出错后下次重新建目录，远端文件夹被删也能自己补回
            state.json.remove("directoriesReady"); state.save(); throw e
        }
    }
    private fun sync(files: Map<String, String>, category: Boolean, now: Long, limit: Int, stale: Set<String>, rebuilding: Boolean): SyncBatch {
        state.json.optString("temporary").takeIf { it.isNotEmpty() }?.let { part ->
            if (owned(part.substringBefore(".part-")) && part.substringAfter(".part-", "").matches(Regex("[a-f0-9-]+"))) remote.delete(part)
            state.json.remove("temporary"); state.save()
        }
        remote.directories()
        if (category) remote.directories("inbox") // my-notes 永不创建、访问或删除。
        state.json.put("directoriesReady", true); state.save()
        var deleted = 0; var updated = 0
        stale.take(20).forEach { path -> state.loadPaths(listOf(path)); remote.delete(path); state.files.remove(path); state.templates.remove(path); state.save(); deleted++ }
        if (stale.size > 20) return SyncBatch(0, deleted, true)
        // 本地重建只让旧回执失效，替换交给可回滚的写入过程。
        if (rebuilding && remote is LocalFolderStorage) {
            files.keys.forEach { state.files.optJSONObject(it)?.remove("sourceHash") }
        }
        if (rebuilding) { state.json.remove("rebuilding"); state.json.remove("scopedRebuild"); state.save() }
        val changed = files.filter { (path, content) -> state.files.optJSONObject(path)?.optString("sourceHash") != sha256(content) }
        changed.entries.take(limit).forEach { (path, template) ->
            val content = template.replace(MemoryFolder.UPDATED, MemoryFolder.updatedText(now))
            remote.put(path, content, state)
            val receipt = JSONObject().put("sourceHash", sha256(template)).put("sha256", sha256(content))
            if (dailyReceiptDate(path) != null) receipt.put(TODO_HISTORY, true)
            state.files.put(path, receipt)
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

    /** 与 [records] 的条数一致，不逐条生成 JSON。 */
    suspend fun count(input: PushSnapshot, s: PushSubscription, summaryOnly: Boolean): Int {
        val data = input.validated()
        val summaries = data.cards.size + data.reviews.size
        return if (summaryOnly) summaries else summaries + data.documentEvents(s).size + data.items.size + data.lines.size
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
        old.keys().asSequence().filter { key -> key.substringBefore(':') in setOf("event", "item", "card", "review", "line") &&
            key.substringAfter(':').toLongOrNull() != null }.associateWith { old.optString(it) }, PushTrace.current()?.skipped.orEmpty(),
        { key -> sha256(canonical(current.getValue(key))) }).toString())
}
