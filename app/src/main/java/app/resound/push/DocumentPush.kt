package app.resound.push

import app.resound.OutputTime

import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal enum class PushDocumentApi(val step: String, val subject: String) {
    ImaList("list_note", "ima 返回的笔记列表"),
    ImaSearch("search_note", "ima 返回的笔记搜索结果"),
    ImaAppend("append_doc", "ima 追加笔记后的回复"),
    ImaImport("import_doc", "ima 新建笔记后的回复"),
    NotionDatabase("get_database", "Notion 返回的数据库信息"),
    NotionQuery("query_database", "Notion 返回的数据库查询结果"),
    NotionCreate("create_page", "Notion 新建页面后的回复"),
    NotionAppend("append_blocks", "Notion 追加页面内容后的回复"),
    NotionArchive("archive_page", "Notion 归档页面后的回复"),
}

internal class NotionPush(private val http: PushHttp) {
    // 按数据库和 token 隔离，避免更换账号后用到另一数据库的属性名。
    private val titles = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Synchronized fun send(values: Map<String, String>, format: PushFormat, message: PushMessage, archiveOnly: Boolean = false) {
        val http = http.context(PushKind.Notion, values)
        val database = PushFields.databaseId(values.getValue("databaseId"))
        fun <T> call(api: PushDocumentApi, path: String, method: String = "GET", json: JSONObject? = null, parse: (JSONObject) -> T): T {
            val request = Request.Builder().url("https://api.notion.com/v1/$path")
                .header("Authorization", "Bearer ${values.getValue("token")}").header("Notion-Version", "2022-06-28")
                .method(method, json?.body()).build()
            val response = http.execute(request, api = api)
            return response.json {
                if (response.code != 200) throw JSONException("预期 HTTP 200")
                parse(it)
            }
        }
        val key = database + ":" + java.security.MessageDigest.getInstance("SHA-256").digest(values.getValue("token").toByteArray()).joinToString("") { "%02x".format(it) }
        val property = titles[key] ?: call(PushDocumentApi.NotionDatabase, "databases/$database") { response ->
            val properties = response.getJSONObject("properties")
            properties.keys().asSequence().firstOrNull { properties.getJSONObject(it).optString("type") == "title" }
                ?: throw JSONException("缺少标题属性")
        }.also { titles[key] = it }
        val data = message.memory
        val daily = data?.takeIf { it.optString("type") == "daily_memory" || archiveOnly || !it.has("type") && it.has("date") }
        val title = if (daily == null) truncate(message.title, 2000) else "${daily.getString("date")} 的记忆文档"
        val oldPages = mutableListOf<String>()
        if (daily != null) {
            var cursor: String? = null
            do {
                val query = JSONObject().put("page_size", 10).put("filter", JSONObject().put("property", property).put("title", JSONObject().put("equals", title)))
                cursor?.let { query.put("start_cursor", it) }
                cursor = call(PushDocumentApi.NotionQuery, "databases/$database/query", "POST", query) { result ->
                    val rows = result.getJSONArray("results")
                    repeat(rows.length()) { oldPages += rows.getJSONObject(it).getString("id") }
                    if (!result.optBoolean("has_more")) null else result.getString("next_cursor")
                        .takeIf { it.isNotBlank() && it != "null" && it != cursor } ?: throw JSONException("缺少有效的后续游标")
                }
            } while (cursor != null)
        }
        fun archiveOldPages() = oldPages.forEach { call(PushDocumentApi.NotionArchive, "pages/$it", "PATCH", JSONObject().put("archived", true)) {} }
        if (archiveOnly) return archiveOldPages()
        val blocks = if (data != null) blocks(data.getString("markdown"), true) else blocks(message.rendered(if (format == PushFormat.Text) format else PushFormat.Markdown), false).take(90)
        val id = call(PushDocumentApi.NotionCreate, "pages", "POST", JSONObject().put("parent", JSONObject().put("database_id", database))
            .put("properties", JSONObject().put(property, JSONObject().put("title", rich(title))))
            .put("children", JSONArray(blocks.take(90)))) { if (blocks.size > 90) it.getString("id") else null }
        if (id != null) {
            blocks.drop(90).chunked(90).forEach {
                call(PushDocumentApi.NotionAppend, "blocks/$id/children", "PATCH", JSONObject().put("children", JSONArray(it))) {}
            }
        }
        archiveOldPages() // 新页面的全部内容写入成功后，再替换上次的完整页面。
    }
    companion object {
        private fun rich(text: String) = JSONArray().put(JSONObject().put("type", "text").put("text", JSONObject().put("content", text)))
        internal fun blocks(markdown: String, styled: Boolean): List<JSONObject> = markdown.lines().filter(String::isNotBlank).flatMap { line ->
            var content = line
            val type = if (!styled) "paragraph" else when {
                line.startsWith("### ") -> { content = line.drop(4); "heading_3" }
                line.startsWith("## ") -> { content = line.drop(3); "heading_2" }
                line.startsWith("# ") -> { content = line.drop(2); "heading_1" }
                line.startsWith("- ") || line.startsWith("* ") -> { content = line.drop(2); "bulleted_list_item" }
                line.startsWith("> ") -> { content = line.drop(2); "quote" }
                else -> "paragraph"
            }
            splitText(content, 2000).map { JSONObject().put("object", "block").put("type", type).put(type, JSONObject().put("rich_text", rich(it))) }
        }
        private fun splitText(text: String, limit: Int): List<String> {
            val parts = mutableListOf<String>(); var start = 0
            while (start < text.length) {
                var end = minOf(start + limit, text.length)
                if (end < text.length && text[end - 1].isHighSurrogate()) end--
                parts += text.substring(start, end); start = end
            }
            return parts.ifEmpty { listOf("") }
        }
    }
}
internal class MarkdownFolderPush(private val http: PushHttp) {
    /** 同一进程内串行读改写；外部客户端并发由 ETag/If-Match 防止覆盖。 */
    @Synchronized fun send(values: Map<String, String>, format: PushFormat, message: PushMessage) {
        val http = http.context(PushKind.MarkdownFolder, values)
        val daily = message.memory
        val time = Instant.ofEpochMilli(message.at).atZone(ZoneId.systemDefault())
        val date = daily?.getString("date") ?: time.toLocalDate().toString()
        val root = PushFields.default(values, "url", "https://dav.jianguoyun.com/dav/").toHttpUrl()
        val parts = values.getValue("folder").split('/') + if (daily == null) listOf("推送记录") else emptyList()
        fun url(path: List<String>) = root.newBuilder().apply {
            if (!root.encodedPath.endsWith('/')) addPathSegment("")
            path.forEach { addPathSegment(it) }
        }.build()
        fun request(path: List<String>) = Request.Builder().url(url(path)).header("Authorization", Credentials.basic(values.getValue("account"), values.getValue("password"), Charsets.UTF_8))
        val file = parts + "$date.md"
        val old = if (daily == null) http.execute(request(file).get().build(), setOf(404)) else null
        // MKCOL 已存在时标准应答为 405；其它错误不当作成功吞掉。
        parts.indices.forEach { i -> http.execute(request(parts.take(i + 1) + "").method("MKCOL", ByteArray(0).toRequestBody()).build(), setOf(405), false) }
        val content = if (daily != null) daily.getString("markdown") else {
            val prefix = old!!.text.takeIf { old.code != 404 }.orEmpty().trimEnd()
            (if (prefix.isEmpty()) "" else "$prefix\n\n") + "## ${OutputTime().moment(message.at)} ${message.title}\n\n${message.rendered(if (format == PushFormat
                .Text) format else PushFormat.Markdown)}\n"
        }
        val put = request(file)
        if (old?.code == 404) put.header("If-None-Match", "*") else old?.etag?.let { put.header("If-Match", it) }
        http.execute(put.put(content.toRequestBody("text/markdown; charset=utf-8".toMediaType())).build(), readBody = false)
    }
}

/** ima 笔记正文：去掉文件头，原话另起一节接在后面（文件夹里原话是单独的文件）。 */
internal fun imaBody(daily: String, transcript: String?): String = PushBodyRules.noteBody(daily) +
    (transcript?.takeIf(String::isNotBlank)?.let { "\n\n## 原话\n\n" + PushBodyRules.noteBody(it) } ?: "")

/** ima 笔记只能往后追加：对比这一天已写入的记录指纹，只把新出现或有变化的记录排成一段。 */
internal class ImaAppend(val hashes: Map<String, String>, val markdown: String?) {
    companion object {
        suspend fun build(data: PushSnapshot, s: PushSubscription, records: Map<String, JSONObject>, previous: JSONObject?,
                          date: LocalDate, at: Long, zone: ZoneId): ImaAppend {
            val sent = previous?.optJSONObject("records") ?: JSONObject()
            val hashes = records.mapValues { sha256(canonical(it.value)) }
            // shortcut: 只追加新增和有变化的记录，涛声里删掉的不会从笔记里消失（ima 接口没有修改和删除）；ima 提供修改接口后再改成整篇替换。
            val changed = records.keys.filter { sent.optString(it) != hashes[it] }.toSet()
            if (changed.isEmpty()) return ImaAppend(hashes, null)
            val part = data.copy(events = data.events.filter { "event:${it.id}" in changed }, items = data.items.filter { "item:${it.id}" in changed },
                cards = data.cards.filter { "card:${it.id}" in changed }, reviews = data.reviews.filter { "review:${it.id}" in changed },
                lines = data.lines.filter { "line:${it.id}" in changed })
            val folder = MemoryFolder(day(at, zone), zone)
            val parts = folder.sections(date, part, s, part.events)
            val weekly = folder.weekly(part.reviews.filter { it.type != "daily" && it.startDate == date.toString() })
            val body = listOfNotNull(PushBodyRules.noteBody(parts.title + "\n\n" + parts.body.trimEnd()), weekly[MemoryFolder.weekPath(date)]?.let(PushBodyRules::noteBody),
                parts.transcript?.let { "## 原话\n\n" + PushBodyRules.noteBody(it) }).joinToString("\n\n")
            return ImaAppend(hashes, body.takeIf(String::isNotBlank)?.let { "\n\n---\n\n**追加于 ${MemoryFolder.updatedText(at)}**\n\n$it" })
        }
    }
}

/** ima 笔记走腾讯官方 OpenAPI（社区的 ima MCP 写笔记用的也是这几个接口）：只能新建、追加、列出和搜索。 */
internal class ImaPush(private val http: PushHttp) {
    companion object {
        private const val AUTH = "ima 笔记：Client ID 或 API Key 不对或已过期，到 ima.qq.com/agent-interface 重新获取"
    }
    /** 每日记忆文档有笔记就只追加，没有就新建；新建或找到的笔记编号写回 memory 的 imaNoteId。 */
    fun send(values: Map<String, String>, format: PushFormat, message: PushMessage) {
        val http = http.context(PushKind.Ima, values)
        fun note(markdown: String) = JSONObject().put("content_format", 1).put("content", markdown)
            .apply { values["folder"]?.takeIf(String::isNotBlank)?.let { put("folder_name", it) } }
        fun <T> call(api: PushDocumentApi, payload: JSONObject, parse: (JSONObject) -> T): T {
            val request = Request.Builder().url("https://ima.qq.com/openapi/note/v1/${api.step}")
                .header("ima-openapi-clientid", values.getValue("clientId")).header("ima-openapi-apikey", values.getValue("apiKey")).post(payload.body()).build()
            // 凭证不对时 ima 回 401 和业务码 200002，单独说清楚怎么办。
            val response = http.execute(request, setOf(401), api = api)
            return response.json { json ->
                val code = json.opt("code") as? Number
                if (code?.toDouble() != 0.0) {
                    if (response.code == 401) throw PushFailure(AUTH)
                    if (code == null) throw JSONException("缺少业务状态码")
                    val reason = PushErrors.refused(PushKind.Ima, json, values)
                    throw PushFailure(if (code.toInt() == 210003 && values["folder"]?.isNotBlank() == true)
                        "$reason；填了笔记本时，多半是这个笔记本在 ima 里不存在" else reason)
                }
                parse(json)
            }
        }
        /** 找本人那篇标题完全一样的笔记。实测新建的笔记按标题搜不到（索引没跟上），但最近修改的 20 篇里马上就有，所以先查列表，再搜更早的。 */
        fun find(title: String): String? {
            fun exact(rows: List<JSONObject>) = rows.firstOrNull { it.getString("title") == title }?.getString("note_id")
            fun JSONObject.rows(key: String) = if (isNull(key)) emptyList() else getJSONArray(key).objects()
            // list_note 没有文档约定的续页游标，首批仍需覆盖最近 20 篇，避免漏掉未建索引的笔记。
            val (recentId, listEnd) = call(PushDocumentApi.ImaList, JSONObject().put("folder_id", "").put("sort_type", 0)
                .put("cursor", "").put("limit", 20)) {
                val data = it.getJSONObject("data")
                exact(data.rows("note_book_list")) to data.optBoolean("is_end")
            }
            if (recentId != null || listEnd) return recentId
            // 搜索按偏移分两批，仍只检查原来的前 20 条。
            for (start in 0 until 20 step 10) {
                val (hitId, searchEnd) = call(PushDocumentApi.ImaSearch, JSONObject().put("search_type", 0)
                    .put("query_info", JSONObject().put("title", title)).put("start", start).put("end", start + 10)) {
                    val data = it.getJSONObject("data")
                    exact(data.rows("search_note_infos").map { row -> row.getJSONObject("note_book_info") }) to data.optBoolean("is_end")
                }
                if (hitId != null || searchEnd) return hitId
            }
            return null
        }
        val daily = message.memory?.takeIf { it.optString("type") == "daily_memory" }
        if (daily == null) {
            call(PushDocumentApi.ImaImport, note("# ${message.title}\n\n${message.rendered(if (format == PushFormat.Text) format else PushFormat.Markdown)}")) {}
            return
        }
        val append = daily.optString("imaAppend").takeIf(String::isNotBlank)
        val known = daily.optString("imaNoteId").takeIf(String::isNotBlank) ?: find(message.title)
        if (known != null) {
            daily.put("imaNoteId", known)
            if (append == null) return
            try { call(PushDocumentApi.ImaAppend, note(append).put("note_id", known)) {}; return }
            catch (e: PushFailure) {
                // 笔记被用户删了才重建；限频、断网时笔记还在，照常报错，不另建一篇重复的。
                // 回复没有读完或读懂时，追加可能已经生效，不能凭这次回复新建笔记。
                if (e.responseProblem != null || find(message.title) != null) throw e
            }
        }
        daily.put("imaNoteId", call(PushDocumentApi.ImaImport, note(daily.getString("markdown"))) { it.getJSONObject("data").getString("note_id") })
    }
}
