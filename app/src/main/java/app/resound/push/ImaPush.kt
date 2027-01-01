package app.resound.push

import android.content.SharedPreferences
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject

/** 新笔记按笔记本编号导入，已记住编号的旧笔记直接追加。 */
internal class ImaPush(private val http: PushHttp, private val prefs: SharedPreferences?) {
    private data class Notebook(val id: String, val duplicate: Boolean)
    private data class Page<T>(val value: T, val nextCursor: String?)
    private class NotebookGone(val failure: PushFailure) : Exception()

    fun forgetNotebook(channelId: Long) {
        prefs?.edit()?.remove(notebookKey(channelId))?.apply()
    }

    fun forgetPending(channelId: Long) {
        prefs?.edit()?.remove(pendingKey(channelId))?.remove(splitKey(channelId))?.apply()
    }

    fun send(values: Map<String, String>, format: PushFormat, message: PushMessage, channelId: Long?) {
        val http = http.context(PushKind.Ima, values)
        val clientId = values.getValue("clientId")
        val name = values["folder"].orEmpty().trim()
        val key = channelId?.let(::notebookKey)
        val account = key?.let { sha256(clientId) }

        fun <T> call(api: PushDocumentApi, payload: JSONObject, parse: (JSONObject) -> T): T {
            val request = Request.Builder().url("https://ima.qq.com/openapi/note/v1/${api.step}")
                .header("ima-openapi-clientid", clientId)
                .header("ima-openapi-apikey", values.getValue("apiKey")).post(payload.body()).build()
            val response = http.execute(request, setOf(401), api = api)
            if (response.code == 401) throw PushFailure(AUTH)
            return response.json { json ->
                val code = json.opt("code") as? Number ?: throw JSONException("缺少业务状态码")
                if (code.toDouble() != 0.0) {
                    val reason = PushErrors.refused(PushKind.Ima, json, values)
                    if ((api == PushDocumentApi.ImaImport || api == PushDocumentApi.ImaAppend) &&
                        (reason.contains("content size exceed", ignoreCase = true) || "内容超过限制" in reason)) {
                        throw PushFailure(IMA_TOO_LARGE)
                    }
                    val failure = PushFailure(reason)
                    if (code.toInt() in NOTEBOOK_GONE_CODES) throw NotebookGone(failure)
                    throw failure
                }
                parse(json)
            }
        }

        fun saveNotebook(notebook: Notebook) {
            if (key == null || prefs == null) return
            val row = JSONObject().put("name", name).put("account", account)
                .put("id", notebook.id).put("duplicate", notebook.duplicate)
            prefs.edit().putString(key, row.toString()).apply()
        }

        fun cachedNotebook(): Notebook? {
            val value = key?.let { prefs?.getString(it, null) } ?: return null
            val row = try { JSONObject(value) } catch (_: JSONException) { return null }
            if (name != row.optString("name") || account != row.optString("account")) return null
            val id = row.optString("id").takeIf(String::isNotBlank) ?: return null
            return Notebook(id, row.optBoolean("duplicate"))
        }

        fun lookupNotebook(): Notebook {
            val ids = linkedSetOf<String>()
            for (matches in pages("0") { cursor ->
                // 官方技能（ima-skills 1.1.10）的笔记本列表接口；旧接口 list_note_folder_by_cursor 返回嵌套结构，两种都能读。
                call(PushDocumentApi.ImaListNotebooks, pageRequest(cursor)) {
                    val data = it.getJSONObject("data")
                    val matches = data.rows("note_folder_infos", "note_book_folders").mapNotNull { row ->
                        val folder = row.optJSONObject("folder")?.optJSONObject("basic_info") ?: row
                        if (folder.optInt("folder_type", 0) == 0 && folder.optInt("status", 0) != 1 &&
                            folder.optString("name").trim() == name) folder.requiredId("folder_id") else null
                    }
                    Page(matches, if (data.optBoolean("is_end")) null else data.requiredId("next_cursor"))
                }
            }) ids += matches
            val first = ids.firstOrNull() ?: throw PushFailure("ima 里没有叫『$name』的笔记本，请检查名字或先在 ima 里建好")
            return Notebook(first, ids.size > 1).also(::saveNotebook)
        }

        var notebook: Notebook? = null
        var refreshed = false
        fun notebookId(): String? {
            if (name.isEmpty()) return null
            val selected = notebook ?: (cachedNotebook() ?: lookupNotebook()).also { notebook = it }
            if (selected.duplicate) PushTrace.current()?.deliveryNotice("ima 里有多个同名笔记本")
            return selected.id
        }

        fun <T> inNotebook(operation: (String?) -> T): T {
            val id = notebookId()
            try { return operation(id) }
            catch (e: NotebookGone) {
                if (id == null) throw e.failure
                channelId?.let(::forgetNotebook)
                if (refreshed) throw e.failure
                refreshed = true
                notebook = lookupNotebook()
                try { return operation(notebookId()) }
                catch (again: NotebookGone) {
                    channelId?.let(::forgetNotebook)
                    throw again.failure
                }
            }
        }

        fun note(markdown: String) = JSONObject().put("content_format", 1).put("content", markdown)
        fun <T> create(markdown: String, parse: (JSONObject) -> T): T = inNotebook { id ->
            call(PushDocumentApi.ImaImport, note(markdown).apply { id?.let { put("folder_id", it) } }, parse)
        }

        fun find(title: String): String? {
            if (name.isNotEmpty()) {
                val found = inNotebook { id ->
                    pages("") { cursor ->
                        call(PushDocumentApi.ImaList, pageRequest(cursor).put("folder_id", id).put("sort_type", 0)) {
                            val data = it.getJSONObject("data")
                            val noteId = exact(data.rows("note_book_list"), title)
                            Page(noteId, if (noteId == null) data.nextNoteCursor() else null)
                        }
                    }.firstNotNullOfOrNull { it }
                }
                if (found != null) return found
            }
            // 新建的笔记会先出现在最近列表，较早的再按标题搜。
            val (recentId, listEnd) = call(PushDocumentApi.ImaList, pageRequest("").put("folder_id", "").put("sort_type", 0)) {
                val data = it.getJSONObject("data")
                exact(data.rows("note_book_list"), title) to data.optBoolean("is_end")
            }
            if (recentId != null || listEnd) return recentId
            // 搜索按偏移分两批，仍只检查前 20 条。
            for (start in 0 until 20 step 10) {
                val (hitId, searchEnd) = call(PushDocumentApi.ImaSearch, JSONObject().put("search_type", 0)
                    .put("query_info", JSONObject().put("title", title)).put("start", start).put("end", start + 10)) {
                    val data = it.getJSONObject("data")
                    val notes = data.rows("search_note_infos").mapNotNull { row -> row.optJSONObject("note_book_info") }
                    exact(notes, title) to data.optBoolean("is_end")
                }
                if (hitId != null || searchEnd) return hitId
            }
            return null
        }

        // 写入请求发出后没等到回复：记下写的是什么，下次先核对有没有写进去，再决定要不要重写。
        val pendingKey = channelId?.let(::pendingKey)
        fun clearPending() { if (pendingKey != null && prefs?.contains(pendingKey) == true) prefs.edit().remove(pendingKey).commit() }
        fun <T> tracked(content: String, noteId: String?, write: () -> T): T = try {
            write().also { clearPending() }
        } catch (e: PushFailure) {
            if (pendingKey != null && (e.reach == PushReach.Uncertain || e.responseProblem != null)) {
                prefs?.edit()?.putString(pendingKey, JSONObject().put("account", sha256(clientId)).put("title", message.title)
                    .put("note", noteId).put("stamp", ImaAppend.stamp(content)).put("hash", sha256(ImaAppend.unstamped(content))).toString())?.commit()
            }
            throw e
        }

        fun pending(): JSONObject? = pendingKey?.let { prefs?.getString(it, null) }?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?.takeIf { it.optString("account") == sha256(clientId) && it.optString("title") == message.title }

        /** 上次追加没等到回复的那段，已经在笔记 [noteId] 里了 */
        fun landed(row: JSONObject, noteId: String, append: String): Boolean {
            if (row.optString("note") != noteId || row.optString("hash") != sha256(ImaAppend.unstamped(append))) return false
            val text = try {
                call(PushDocumentApi.ImaContent, JSONObject().put("note_id", noteId).put("target_content_format", 0)) {
                    it.getJSONObject("data").optString("content")
                }
            } catch (e: PushFailure) {
                if (e.reach != null) throw e // 网络还没恢复，留到下次再核对。
                return false
            }
            return ImaAppend.landed(text, append, row.optString("stamp"))
        }

        fun split(content: String, original: String?, resumeOnly: Boolean): String? {
            val key = channelId?.let(::splitKey)
            val saved = key?.let { prefs?.getString(it, null) }?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (resumeOnly && saved == null) return null
            val hash = sha256("$clientId\n$name\n${message.title}\n${original.orEmpty()}\n" + ImaAppend.unstamped(content))
            val progress = saved?.takeIf { it.optString("hash") == hash }
            if (resumeOnly && progress == null) return null
            val parts = ImaNoteParts(message.title, hash, progress, ::find, { body ->
                create(body) { it.getJSONObject("data").requiredId("note_id") }
            }) { row ->
                if (prefs != null && key != null && !prefs.edit().putString(key, row.toString()).commit())
                    throw PushFailure("ima 分篇进度保存失败")
            }
            val first = parts.send(content)
            clearPending()
            PushTrace.current()?.deliveryNotice("ima 长文已分篇")
            return original ?: first
        }

        try {
            val daily = message.memory?.takeIf { it.optString("type") == "daily_memory" }
            if (daily == null) {
                create("# ${message.title}\n\n${message.rendered(if (format == PushFormat.Text) format else PushFormat.Markdown)}") {}
                return
            }
            val append = daily.optString("imaAppend").takeIf(String::isNotBlank)
            val whole = daily.getString("markdown")
            val savedId = daily.optString("imaNoteId").takeIf(String::isNotBlank)
            if (savedId == null) split(whole, null, true)?.let {
                daily.put("imaNoteId", it)
                return
            }
            val pending = pending()
            if (pending != null && !pending.has("note") && pending.optString("hash") == sha256(ImaAppend.unstamped(whole))) {
                // 上次新建没等到回复。新建之前没有这篇，现在按标题找得到，就是那次建成的。
                find(message.title)?.let {
                    daily.put("imaNoteId", it)
                    clearPending()
                    return
                }
            }
            val known = savedId ?: find(message.title)
            if (known != null) {
                daily.put("imaNoteId", known)
                if (append == null) return
                if (split(append, known, true) != null) return
                if (pending != null && landed(pending, known, append)) {
                    clearPending()
                    return
                }
                try {
                    tracked(append, known) { call(PushDocumentApi.ImaAppend, note(append).put("note_id", known)) {} }
                    return
                } catch (e: PushFailure) {
                    if (e.message == IMA_TOO_LARGE) {
                        split(append, known, false)
                        return
                    }
                    // 没连上、没等到回复或没读懂回复时，不能据此判断笔记没了，直接报出原错误。
                    if (e.reach != null || e.responseProblem != null || find(message.title) != null) throw e
                }
            }
            val id = try {
                tracked(whole, null) { create(whole) { it.getJSONObject("data").requiredId("note_id") } }
            } catch (e: PushFailure) {
                if (e.message != IMA_TOO_LARGE) throw e
                split(whole, null, false)
            }
            daily.put("imaNoteId", id)
        } catch (e: NotebookGone) {
            throw e.failure
        }
    }

    private fun <T> pages(initial: String, request: (String) -> Page<T>): Sequence<T> = sequence {
        val seen = mutableSetOf<String>()
        var cursor = initial
        while (seen.add(cursor)) {
            val page = request(cursor)
            yield(page.value)
            cursor = page.nextCursor ?: return@sequence
        }
        throw PushFailure(PushErrors.INVALID_RESPONSE)
    }

    private fun pageRequest(cursor: String) = JSONObject().put("cursor", cursor).put("limit", 20)

    // list_note 的响应未约定 next_cursor，缺省时结束列表分页。
    private fun JSONObject.nextNoteCursor(): String? {
        if (optBoolean("is_end") || isNull("next_cursor")) return null
        val cursor = opt("next_cursor") as? String ?: throw JSONException("无效的 next_cursor")
        return cursor.takeIf(String::isNotBlank)
    }

    private fun JSONObject.rows(field: String, alternate: String = field): List<JSONObject> {
        val key = if (optJSONArray(field) == null && !isNull(alternate)) alternate else field
        return if (isNull(key)) emptyList() else getJSONArray(key).objects()
    }

    private fun JSONObject.requiredId(field: String): String =
        (opt(field) as? String)?.takeIf(String::isNotBlank) ?: throw JSONException("缺少有效的 $field")

    private fun exact(rows: List<JSONObject>, title: String): String? {
        for (row in rows) {
            val note = row.optJSONObject("basic_info")?.let { it.optJSONObject("basic_info") ?: it } ?: row
            // ima 返回按 protobuf 约定省掉空字段：没有标题的笔记（标题为空）只是对不上，不算格式错误
            if (note.optInt("status", 0) != 1 && note.optString("title") == title) {
                return if (note.has("note_id")) note.requiredId("note_id") else note.requiredId("docid")
            }
        }
        return null
    }

    private companion object {
        const val AUTH = "ima 笔记：Client ID 或 API Key 不对或已过期，到 ima.qq.com/agent-interface 重新获取"
        val NOTEBOOK_GONE_CODES = setOf(210035, 310001)
        // push 设置只备份 channels 键，此处的编号缓存留在本机。
        fun splitKey(channelId: Long) = "ima-split-$channelId"
        fun pendingKey(channelId: Long) = "ima-pending-$channelId"
        fun notebookKey(channelId: Long) = "ima-notebook-$channelId"
    }
}
