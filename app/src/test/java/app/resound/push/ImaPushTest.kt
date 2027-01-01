package app.resound.push

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import app.resound.data.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.*
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.Collections
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class ImaPushTest {
    @get:Rule val temp = TemporaryFolder()
    private val context: Context get() = RuntimeEnvironment.getApplication()
    // 被测代码按手机当前时区（和未注入时的时区历史）分日，测试时刻也按系统时区构造；
    // 写死上海时，西半球机器上的上午 10 点会落到前一天。
    private val zone = ZoneId.systemDefault()
    private val date = LocalDate.of(2026, 10, 24)
    private val at = date.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
    private val ima = mapOf("clientId" to "fake-client-id", "apiKey" to "fake-api-key", "folder" to "涛声")
    private val message = PushMessage("每日记忆文档 · $date", "$date 的记忆文档", PushTopic.DailyMemory, null, at)
    private val channel = PushChannel(1, PushKind.Ima, "测试", true, setOf(PushTopic.DailyMemory), PushFormat.Markdown, "")
    private fun prefs() = context.getSharedPreferences(UUID.randomUUID().toString(), 0)
    private fun daily(markdown: String = "# 每日记忆文档 · $date\n\n正文", append: String? = null, noteId: String? = null): PushMessage {
        val memory = JSONObject().put("type", "daily_memory").put("date", "$date").put("markdown", markdown)
        append?.let { memory.put("imaAppend", it) }
        noteId?.let { memory.put("imaNoteId", it) }
        return message.copy(memory = memory)
    }
    private fun event(id: Long, title: String = "讨论测试方案") = MemoryEventEntity(id, at, at + 60_000, "工作", title, "确定虚构样例的验证范围",
        "[\"采用模拟服务\"]", "[\"我\"]", null, null, null, true, false, at, "test", true, at)

    /** 假的 ima 笔记接口：记下每篇笔记的内容；recent 是最近修改的那一页，search 决定按标题能搜到什么。 */
    private class Ima(private val notebookPrefs: SharedPreferences? = null) : AutoCloseable {
        val notes = mutableMapOf<String, String>()
        val folders = mutableMapOf("0" to page("note_folder_infos", JSONArray().put(folder("f1", "涛声"))))
        val folderNotes = mutableMapOf<Pair<String, String>, JSONObject>()
        var staleFolder: String? = null
        var recent = JSONArray()
        var listEnd = true
        var search = JSONArray()
        var refuseAppend: String? = null
        var silentAfterWrite: String? = null
        var refuseImport: String? = null
        var importLimit = Int.MAX_VALUE
        var stopAfter = Int.MAX_VALUE
        var refuseAuth = false
        var refuseAll: String? = null
        var overrideResponse: Pair<String, MockResponse>? = null
        val calls = Collections.synchronizedList(mutableListOf<Pair<String, JSONObject>>())
        val originals = Collections.synchronizedList(mutableListOf<Request>())
        val server = MockWebServer().apply { dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath.substringAfterLast('/')
                val body = JSONObject(request.body.readUtf8())
                calls += path to body
                overrideResponse?.takeIf { it.first == path }?.let { return it.second }
                fun ok(data: JSONObject) = MockResponse().setResponseCode(200).setBody(JSONObject().put("code", 0).put("msg", "成功").put("data", data).toString())
                fun refuse(msg: String, code: Int = 210006) = MockResponse().setResponseCode(200).setBody(JSONObject().put("code", code).put("msg", msg).toString())
                if (refuseAuth) return MockResponse().setResponseCode(401).setBody(JSONObject().put("code", 200002).put("msg", "skill auth failed").toString())
                refuseAll?.let { return refuse(it) }
                if (path == "import_doc") {
                    if (body.getString("content").toByteArray().size > importLimit) return refuse("content size exceed", 210003)
                    if (notes.size == stopAfter) return refuse("限频", 210003)
                }
                return when (path) {
                    silentAfterWrite -> {
                        // 内容已经写进去，但回复没有送回来
                        val id = body.optString("note_id").ifEmpty { "n${notes.size + 1}" }
                        notes[id] = notes[id].orEmpty() + body.getString("content")
                        MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    }
                    "import_doc" -> if (staleFolder != null && body.optString("folder_id") == staleFolder) {
                        refuse("文件夹不存在", 310001)
                    } else refuseImport?.let { refuse(it, 210003) } ?: run {
                        val id = "n${notes.size + 1}"; notes[id] = body.getString("content"); ok(JSONObject().put("note_id", id))
                    }
                    "append_doc" -> refuseAppend?.let { refuse(it) } ?: run {
                        val id = body.getString("note_id"); notes[id] = notes[id].orEmpty() + body.getString("content"); ok(JSONObject().put("note_id", id))
                    }
                    "list_note" -> ok(if (body.getString("folder_id").isEmpty()) JSONObject().put("note_book_list", recent).put("is_end", listEnd)
                        else folderNotes[body.getString("folder_id") to body.getString("cursor")] ?: page("note_book_list", JSONArray()))
                    "list_notebook" -> folders[body.getString("cursor")]?.let(::ok) ?: refuse("无效游标")
                    "search_note" -> {
                        val end = body.getInt("end")
                        val rows = JSONArray((body.getInt("start") until minOf(end, search.length())).map { search.getJSONObject(it) })
                        ok(JSONObject().put("search_note_infos", rows).put("is_end", end >= search.length()))
                    }
                    "get_doc_content" -> ok(JSONObject().put("content", notes[body.getString("note_id")].orEmpty().replace(Regex("[*#-]"), "")))
                    else -> refuse("unknown $path")
                }
            }
        }; start() }
        // 保留并检查生产请求的地址，再只在测试里转到本地假服务器。localhost 有两个地址，超时后会换到没监听的那个，所以写死。
        fun newTransport() = PushTransport(OkHttpClient.Builder().addInterceptor { chain ->
            originals += chain.request()
            chain.proceed(chain.request().newBuilder().url(server.url(chain.request().url.encodedPath).newBuilder().host("127.0.0.1").build()).build())
        }.build(), localPrefs = notebookPrefs, limits = { PushLimits(2_000, 1_000) })
        val transport = newTransport()
        override fun close() = server.shutdown()

        companion object {
            fun page(field: String, rows: JSONArray, next: String? = null): JSONObject =
                JSONObject().put(field, rows).put("is_end", next == null).put("next_cursor", next)
            fun folder(id: String, name: String, type: Int = 0, status: Int = 0): JSONObject =
                JSONObject().put("folder_id", id).put("name", name).put("folder_type", type).put("status", status)
        }
    }

    @Test fun oversizeResumesAfterFirstPieceWithoutRepeatingIt() = runBlocking {
        Ima(prefs()).use { f ->
            val text = "测试中文🌊".repeat(600)
            f.importLimit = 1450
            f.stopAfter = 1
            assertTrue(f.transport.send(channel, ima, daily(text)).isFailure)
            assertEquals(1, f.notes.size)
            f.stopAfter = Int.MAX_VALUE
            val retry = daily(text)
            f.newTransport().send(channel, ima, retry).getOrThrow()
            assertEquals(text, f.notes.values.joinToString("") { it.substringAfter("\n\n") })
            assertEquals("n1", retry.memory!!.getString("imaNoteId"))
            val count = f.calls.size
            f.newTransport().send(channel, ima, daily(text)).getOrThrow()
            assertEquals(count, f.calls.size)
        }
    }

    @Test fun fullExistingNoteSpillsOnlyNewContent() = runBlocking {
        Ima(prefs()).use { f ->
            val addition = "新增一段\n".repeat(80)
            f.refuseAppend = "content size exceed"
            val change = daily("历史内容", addition, "old")
            f.transport.send(channel, ima, change).getOrThrow()
            assertEquals(addition, f.notes.values.joinToString("") { it.substringAfter("\n\n") })
            assertEquals("old", change.memory!!.getString("imaNoteId"))
            assertEquals(1, f.calls.count { it.first == "append_doc" })
        }
    }

    @Test fun plainAndDayNotesGoToOfficialApiWithCredentialHeadersAndNotebook() = runBlocking {
        Ima().use { f ->
            f.transport.send(PushKind.Ima, PushFormat.Markdown, ima, message.copy(title = "测试推送", body = "## 内容\n**重点**", topic = null)).getOrThrow()
            assertEquals(listOf("list_notebook", "import_doc"), f.calls.map { it.first })
            assertEquals("0", f.calls.first().second.getString("cursor"))
            assertEquals(20, f.calls.first().second.getInt("limit"))
            val create = f.calls.last()
            assertEquals("import_doc", create.first)
            assertEquals(1, create.second.getInt("content_format"))
            assertEquals("# 测试推送\n\n## 内容\n**重点**", create.second.getString("content"))
            assertEquals("f1", create.second.getString("folder_id"))
            assertFalse(create.second.has("folder_name"))
            val request = f.originals.last()
            assertEquals("https://ima.qq.com/openapi/note/v1/import_doc", request.url.toString())
            assertEquals("POST", request.method)
            assertEquals("fake-client-id", request.header("ima-openapi-clientid"))
            assertEquals("fake-api-key", request.header("ima-openapi-apikey"))
            assertTrue(request.body!!.contentType().toString().startsWith("application/json"))

            val day = daily("# 标题\n\n正文")
            f.transport.send(PushKind.Ima, PushFormat.Markdown, ima - "folder", day).getOrThrow()
            // 没有笔记编号：先在最近的笔记里按标题找一次，找不到才新建
            assertEquals(listOf("list_note", "import_doc"), f.calls.drop(2).map { it.first })
            assertEquals("# 标题\n\n正文", f.calls.last().second.getString("content"))
            assertFalse(f.calls.last().second.has("folder_name"))
            assertFalse(f.calls.last().second.has("folder_id"))
            assertEquals("n2", day.memory!!.getString("imaNoteId"))

            // 凭证放在请求头里：缺了、带换行或非 ASCII 都不发请求
            listOf(ima - "apiKey", ima + ("apiKey" to "密钥"), ima + ("apiKey" to "fake-api-key\r\nX-Injected: 1")).forEach { values ->
                assertTrue(f.transport.send(PushKind.Ima, PushFormat.Markdown, values, message).isFailure)
            }
            assertEquals(4, f.calls.size)
        }
    }

    @Test fun appendsToKnownNoteAndRebuildsOnlyWhenNoteIsGone() = runBlocking {
        Ima().use { f ->
            f.transport.send(PushKind.Ima, PushFormat.Markdown, ima, daily(append = "新增", noteId = "n7")).getOrThrow()
            val append = f.calls.single()
            assertEquals("append_doc", append.first); assertEquals("n7", append.second.getString("note_id")); assertEquals("新增", append.second.getString("content"))
            // 没有新内容就不连 ima
            f.transport.send(PushKind.Ima, PushFormat.Markdown, ima, daily(noteId = "n7")).getOrThrow()
            assertEquals(1, f.calls.size)
            // 追加被拒、笔记被用户删了：按标题搜不到才重建
            f.refuseAppend = "笔记已被删除"
            val rebuilt = daily(append = "新增", noteId = "n7")
            f.transport.send(PushKind.Ima, PushFormat.Markdown, ima, rebuilt).getOrThrow()
            assertEquals(listOf("append_doc", "list_notebook", "list_note", "list_note", "import_doc"), f.calls.drop(1).map { it.first })
            assertEquals("n2", rebuilt.memory!!.getString("imaNoteId"))
            assertEquals("# 每日记忆文档 · $date\n\n正文", f.notes.getValue("n2"))
            // 追加被拒但笔记还在（限频、断网）：照常报错，不另建一篇
            f.recent = JSONArray().put(JSONObject().put("note_id", "n2").put("title", message.title))
            val error = f.transport.send(PushKind.Ima, PushFormat.Markdown, ima, daily(append = "新增", noteId = "n2")).exceptionOrNull()!!
            assertTrue(error.message!!.contains("笔记已被删除"))
            assertEquals(listOf("append_doc", "list_notebook", "list_note", "list_note"), f.calls.drop(6).map { it.first })
        }
    }

    @Test fun findsTheExactTitleAmongRecentNotesThenBySearch() = runBlocking {
        Ima().use { f ->
            val allNotes = ima - "folder"
            f.recent = JSONArray().put(JSONObject().put("note_id", "other").put("title", "${message.title} 备份"))
            f.transport.send(PushKind.Ima, PushFormat.Markdown, allNotes, daily(append = "新增")).getOrThrow()
            // 标题相近的不算；笔记不到一页时列表已是全部，不用再搜，直接新建
            assertEquals(listOf("list_note", "import_doc"), f.calls.map { it.first })
            f.recent.put(JSONObject().put("note_id", "recent").put("title", message.title))
            f.transport.send(PushKind.Ima, PushFormat.Markdown, allNotes, daily(append = "新增")).getOrThrow()
            assertEquals(listOf("list_note", "append_doc"), f.calls.drop(2).map { it.first }); assertEquals("recent", f.calls.last().second.getString("note_id"))
            // 笔记超过一页：列表里没有的更早笔记再按标题搜
            f.recent = JSONArray(); f.listEnd = false
            f.search = JSONArray().put(JSONObject().put("note_book_info", JSONObject().put("note_id", "old").put("title", message.title)))
            f.transport.send(PushKind.Ima, PushFormat.Markdown, allNotes, daily(append = "新增")).getOrThrow()
            assertEquals(listOf("list_note", "search_note", "append_doc"), f.calls.drop(4).map { it.first }); assertEquals("old", f.calls.last().second.getString("note_id"))
        }
    }

    /** ima 省掉空字段：列表里有没有标题的笔记、搜索结果缺笔记信息时，照常找到同名笔记 */
    @Test fun notesWithoutTitleDoNotBreakTheLookup() = runBlocking {
        Ima().use { f ->
            val allNotes = ima - "folder"
            f.recent = JSONArray().put(JSONObject().put("note_id", "untitled"))
                .put(JSONObject().put("basic_info", JSONObject().put("note_id", "untitled-2")))
                .put(JSONObject().put("note_id", "recent").put("title", message.title))
            f.transport.send(PushKind.Ima, PushFormat.Markdown, allNotes, daily(append = "新增")).getOrThrow()
            assertEquals(listOf("list_note", "append_doc"), f.calls.map { it.first }); assertEquals("recent", f.calls.last().second.getString("note_id"))
            f.recent = JSONArray().put(JSONObject().put("note_id", "untitled")); f.listEnd = false
            f.search = JSONArray().put(JSONObject()).put(JSONObject().put("note_book_info", JSONObject().put("note_id", "old").put("title", message.title)))
            f.transport.send(PushKind.Ima, PushFormat.Markdown, allNotes, daily(append = "新增")).getOrThrow()
            assertEquals(listOf("list_note", "search_note", "append_doc"), f.calls.drop(2).map { it.first }); assertEquals("old", f.calls.last().second.getString("note_id"))
        }
    }

    @Test fun largeRecentAndSearchResponsesStillAppendToTheExactNote() = runBlocking {
        Ima().use { f ->
            f.listEnd = false
            f.recent.put(JSONObject().put("note_id", "unrelated").put("title", "相近标题").put("summary", "a".repeat(100 * 1024)))
            f.search.put(JSONObject().put("note_book_info", JSONObject().put("note_id", "near").put("title", "${message.title} 副本")))
            f.search.put(JSONObject().put("note_book_info", JSONObject().put("note_id", "exact").put("title", message.title)
                .put("summary", "b".repeat(1536 * 1024))))
            val day = daily(append = "追加正文")
            f.transport.send(PushKind.Ima, PushFormat.Markdown, ima - "folder", day).getOrThrow()
            assertEquals(listOf("list_note", "search_note", "append_doc"), f.calls.map { it.first })
            assertEquals("exact", day.memory!!.getString("imaNoteId"))
            assertEquals(mapOf("exact" to "追加正文"), f.notes)
        }
    }

    @Test fun checksTheSecondSearchPageWithinTheOriginalTwentyResults() = runBlocking {
        Ima().use { f ->
            f.listEnd = false
            repeat(10) { f.search.put(JSONObject().put("note_book_info", JSONObject().put("note_id", "other-$it").put("title", "${message.title} $it"))) }
            f.search.put(JSONObject().put("note_book_info", JSONObject().put("note_id", "older").put("title", message.title)))
            f.transport.send(PushKind.Ima, PushFormat.Markdown, ima - "folder", daily(append = "追加正文")).getOrThrow()
            assertEquals(listOf("list_note", "search_note", "search_note", "append_doc"), f.calls.map { it.first })
            assertEquals(20, f.calls.first().second.getInt("limit"))
            assertEquals(listOf(0 to 10, 10 to 20), f.calls.filter { it.first == "search_note" }.map { it.second.getInt("start") to it.second.getInt("end") })
            assertEquals(mapOf("older" to "追加正文"), f.notes)
        }
    }

    @Test fun rejectsOversizedBodiesWithDeclaredOrStreamedByteCounts() = runBlocking {
        val cap = 2 * 1024 * 1024
        val prefix = """{"code":0,"data":{"is_end":true}}"""
        val body = prefix.padEnd(cap + 100, ' ')
        for (chunked in listOf(false, true)) {
            Ima().use { f ->
                f.overrideResponse = "list_note" to if (chunked) MockResponse().setChunkedBody(Buffer().writeUtf8(body), 8192) else MockResponse().setBody(body)
                val problem = recordedFailure(f, daily(append = "追加正文"), "ima 返回的笔记列表太大，涛声没能读完", "P1")
                assertEquals("ima/list_note", problem.getString("endpoint"))
                assertEquals(if (chunked) cap + 1 else body.length, problem.getInt("bytes"))
                assertEquals(chunked, problem.getBoolean("atLeast"))
                assertEquals(listOf("list_note"), f.calls.map { it.first })
            }
        }
    }

    @Test fun unreadableResponsesRecordOnlySafeDetailsAndDoNotStartAnotherWrite() = runBlocking {
        Ima().use { f ->
            val body = """{"code":0,"data":{"private":"不应出现在问题记录里的正文"}"""
            f.overrideResponse = "append_doc" to MockResponse().setBody(body)
            val problem = recordedFailure(f, daily(append = "新增", noteId = "existing"), "ima 追加笔记后的回复格式异常，涛声没能读懂", "P2")
            assertEquals("ima/append_doc", problem.getString("endpoint"))
            assertEquals(body.toByteArray(Charsets.UTF_8).size, problem.getInt("bytes"))
            assertEquals(listOf("append_doc"), f.calls.map { it.first })
        }
    }

    private suspend fun recordedFailure(f: Ima, day: PushMessage, hint: String, category: String): JSONObject = PushTrace.run { trace ->
        val result = f.transport.send(PushKind.Ima, PushFormat.Markdown, ima - "folder", day)
        val prefs = context.getSharedPreferences("ima-problem-${UUID.randomUUID()}", 0)
        val channel = PushChannel(1, PushKind.Ima, "测试", true, setOf(PushTopic.DailyMemory), PushFormat.Markdown, "")
        PushDiagnostics.record(prefs, channel, day.topic, result, trace)
        val dump = PushDiagnostics.dump(prefs)
        assertFalse(dump.contains("不应出现在问题记录里的正文"))
        assertFalse(dump.contains("fake-api-key"))
        val problem = JSONArray(prefs.getString("diagnostics", "[]")).getJSONObject(0).getJSONObject("responseProblem")
        val code = problem.getString("code")
        assertTrue(code.matches(Regex("$category-[0-9A-F]{4}")))
        assertEquals("$hint（错误码 $code）", result.exceptionOrNull()?.message)
        assertTrue(dump.contains(code))
        problem
    }

    @Test fun wrongCredentialsAndUnrelatedImportErrorAreExplained() = runBlocking {
        Ima().use { f ->
            f.refuseAuth = true
            assertEquals("ima 笔记：Client ID 或 API Key 不对或已过期，到 ima.qq.com/agent-interface 重新获取",
                f.transport.send(PushKind.Ima, PushFormat.Markdown, ima, message).exceptionOrNull()!!.message)
            f.refuseAuth = false; f.refuseImport = "ImportDoc Markdown2Json fail"
            assertEquals("ima 笔记：ImportDoc Markdown2Json fail",
                f.transport.send(PushKind.Ima, PushFormat.Markdown, ima, message).exceptionOrNull()!!.message)
            assertEquals(listOf("list_notebook", "import_doc"), f.calls.drop(1).map { it.first })
            assertEquals("ima 笔记：ImportDoc Markdown2Json fail",
                f.transport.send(PushKind.Ima, PushFormat.Markdown, ima - "folder", message).exceptionOrNull()!!.message)
        }
    }

    @Test fun matchesAllNotebookPagesAndRecordsDuplicateInPushLog() = runBlocking {
        Ima(prefs()).use { f ->
            f.folders["0"] = Ima.page("note_folder_infos", JSONArray()
                .put(Ima.folder("system", "笔记本", type = 1))
                .put(Ima.folder("deleted", "笔记本", status = 1))
                .put(Ima.folder("uncategorized", "笔记本", type = 2)), next = "p2")
            f.folders["p2"] = Ima.page("note_folder_infos", JSONArray()
                .put(Ima.folder("similar", "笔记本备份"))
                .put(Ima.folder("first", " 笔记本 ")), next = "p3")
            f.folders["p3"] = Ima.page("note_folder_infos", JSONArray().put(Ima.folder("second", "笔记本")))
            val repo = channels(f)
            val id = repo.save(null, PushKind.Ima, "测试", ima + ("folder" to " 笔记本 "), emptySet(), PushFormat.Markdown, false).getOrThrow()
            repeat(2) { repo.test(id).getOrThrow() }
            assertEquals(listOf("0", "p2", "p3"), f.calls.filter { it.first == "list_notebook" }.map { it.second.getString("cursor") })
            assertEquals(listOf("first", "first"), f.calls.filter { it.first == "import_doc" }.map { it.second.getString("folder_id") })
            val logs = repo.logs(2).first()
            assertEquals(2, logs.size)
            assertTrue(logs.all { it.ok && "ima 里有多个同名笔记本" in it.title })
        }
    }

    @Test fun notebookCacheSurvivesTransportRecreationAndUsesTheNewName() = runBlocking {
        Ima(prefs()).use { f ->
            f.transport.send(channel, ima, message).getOrThrow()
            f.newTransport().send(channel, ima, message).getOrThrow()
            f.folders["0"] = Ima.page("note_folder_infos", JSONArray().put(Ima.folder("f2", "新笔记本")))
            f.transport.send(channel, ima + ("folder" to "新笔记本"), message).getOrThrow()
            assertEquals(listOf("list_notebook", "import_doc", "import_doc", "list_notebook", "import_doc"), f.calls.map { it.first })
            assertEquals(listOf("f1", "f1", "f2"), f.calls.filter { it.first == "import_doc" }.map { it.second.getString("folder_id") })
        }
    }

    @Test fun largeNotebookListStillImportsTheDayNoteIntoTheConfiguredNotebook() = runBlocking {
        Ima(prefs()).use { f ->
            f.folders["0"] = Ima.page("note_folder_infos", JSONArray()
                .put(Ima.folder("other", "其他笔记本").put("description", "x".repeat(500 * 1024)))
                .put(Ima.folder("target", ima.getValue("folder"))))
            val day = daily()
            f.transport.send(channel, ima, day).getOrThrow()

            assertEquals(listOf("list_notebook", "list_note", "list_note", "import_doc"), f.calls.map { it.first })
            assertEquals("target", f.calls[1].second.getString("folder_id"))
            val imported = f.calls.last().second
            assertEquals("target", imported.getString("folder_id"))
            assertFalse(imported.has("folder_name"))
            val noteId = day.memory!!.getString("imaNoteId")
            assertEquals(day.memory.getString("markdown"), f.notes.getValue(noteId))
        }
    }

    @Test fun unknownNotebookFailsWithoutImportingToTheDefaultLocation() = runBlocking {
        Ima(prefs()).use { f ->
            val result = f.transport.send(channel, ima + ("folder" to " 不存在 "), daily())
            assertEquals("ima 里没有叫『不存在』的笔记本，请检查名字或先在 ima 里建好", result.exceptionOrNull()?.message)
            assertEquals(listOf("list_notebook"), f.calls.map { it.first })
        }
    }

    @Test fun incompleteNotebookListWithoutCursorFailsBeforeImporting() = runBlocking {
        Ima(prefs()).use { f ->
            f.folders.getValue("0").put("is_end", false)

            val result = f.transport.send(channel, ima, message)

            assertEquals(listOf("list_notebook"), f.calls.map { it.first })
            val failure = result.exceptionOrNull() as? PushFailure
            assertEquals("P2-C18A", failure?.responseProblem?.code)
        }
    }

    @Test fun refreshesAStaleNotebookIdAtMostOnce() = runBlocking {
        Ima(prefs()).use { f ->
            f.transport.send(channel, ima, message).getOrThrow()
            f.staleFolder = "f1"
            f.folders["0"] = Ima.page("note_folder_infos", JSONArray().put(Ima.folder("f2", "涛声")))
            f.transport.send(channel, ima, message).getOrThrow()
            assertEquals(listOf("import_doc", "list_notebook", "import_doc"), f.calls.drop(2).map { it.first })
            assertEquals("f2", f.calls.last().second.getString("folder_id"))
            f.staleFolder = "f2"
            val error = f.transport.send(channel, ima, message).exceptionOrNull()?.message
            assertEquals("ima 笔记：文件夹不存在", error)
            assertEquals(listOf("import_doc", "list_notebook", "import_doc"), f.calls.drop(5).map { it.first })
            assertEquals(setOf("n1", "n2"), f.notes.keys)
        }
    }

    @Test fun findsTheNotebookNoteBeforeFallingBackToTheLegacyNote() = runBlocking {
        Ima(prefs()).use { f ->
            f.folderNotes["f1" to ""] = Ima.page("note_book_list", JSONArray(), next = "older")
            f.folderNotes["f1" to "older"] = Ima.page("note_book_list",
                JSONArray().put(JSONObject().put("note_id", "inside").put("title", message.title)))
            f.recent = JSONArray().put(JSONObject().put("note_id", "outside").put("title", message.title))
            f.transport.send(channel, ima, daily(append = "新增")).getOrThrow()
            assertEquals(listOf("list_notebook", "list_note", "list_note", "append_doc"), f.calls.map { it.first })
            assertEquals("inside", f.calls.last().second.getString("note_id"))
            f.folderNotes.clear()
            f.transport.send(channel, ima, daily(append = "新增")).getOrThrow()
            assertEquals(listOf("list_note", "list_note", "append_doc"), f.calls.drop(4).map { it.first })
            assertEquals("outside", f.calls.last().second.getString("note_id"))
            assertFalse(f.calls.last().second.has("folder_id"))
        }
    }

    /** ima 的笔记列表不是末页时也不带 next_cursor（官方只约定了 is_end）：只查这一页，接着按标题搜，不报格式异常 */
    @Test fun noteListWithoutNextCursorOnlyChecksThatPage() = runBlocking {
        Ima(prefs()).use { f ->
            f.folderNotes["f1" to ""] = JSONObject().put("note_book_list", JSONArray((0 until 20).map {
                JSONObject().put("note_id", "other-$it").put("title", "每日记忆文档 · 更早的日子 $it")
            }))
            f.recent = JSONArray(); f.listEnd = false
            f.search = JSONArray().put(JSONObject().put("note_book_info", JSONObject().put("note_id", "old").put("title", message.title)))
            f.transport.send(channel, ima, daily(append = "新增")).getOrThrow()
            assertEquals(listOf("list_notebook", "list_note", "list_note", "search_note", "append_doc"), f.calls.map { it.first })
            assertEquals("old", f.calls.last().second.getString("note_id"))
        }
    }

    @Test fun noteListWithJsonNullCursorOnlyChecksThatPage() = runBlocking {
        Ima(prefs()).use { f ->
            f.folderNotes["f1" to ""] = Ima.page("note_book_list", JSONArray())
                .put("is_end", false).put("next_cursor", JSONObject.NULL)
            f.recent.put(JSONObject().put("note_id", "recent").put("title", message.title))

            f.transport.send(channel, ima, daily(append = "新增")).getOrThrow()

            val noteListRequests = f.calls.filter { it.first == "list_note" }.map { it.second }
            assertEquals(listOf("f1" to "", "" to ""), noteListRequests.map {
                it.getString("folder_id") to it.getString("cursor")
            })
            assertEquals(mapOf("recent" to "新增"), f.notes)
        }
    }

    /** 卡 322：追加已写进笔记但没等到回复，重试时先读笔记核对，不重复写；没写进去的照常补上 */
    @Test fun appendWithoutReplyIsCheckedBeforeWritingAgain() = runBlocking {
        Ima(prefs()).use { f ->
            fun day(time: String) = daily(append = "\n\n---\n\n**追加于 2026-10-24 $time**\n\n### E2 补一条\n- 核对范围", noteId = "n7")
            f.silentAfterWrite = "append_doc"
            val error = f.transport.send(channel, ima, day("10:00")).exceptionOrNull() as PushFailure
            assertEquals(PushErrors.REPLY_TIMEOUT, error.message); assertEquals(PushReach.Uncertain, error.reach)
            assertEquals(listOf("append_doc"), f.calls.map { it.first })
            f.silentAfterWrite = null
            f.transport.send(channel, ima, day("10:01")).getOrThrow()
            assertEquals("已写进去就只读不写", listOf("append_doc", "get_doc_content"), f.calls.map { it.first })
            // 核对过一次就翻篇：之后同样的内容照常追加
            f.transport.send(channel, ima, day("10:02")).getOrThrow()
            assertEquals("append_doc", f.calls.last().first)

            f.silentAfterWrite = "append_doc"
            f.transport.send(channel, ima, day("10:03")).exceptionOrNull()!!
            f.silentAfterWrite = null; f.notes["n7"] = "同一分钟追加的别的内容 追加于 2026-10-24 10:03 其他"
            f.transport.send(channel, ima, day("10:04")).getOrThrow()
            assertEquals(listOf("append_doc", "get_doc_content", "append_doc"), f.calls.takeLast(3).map { it.first })
        }
    }

    /** 卡 322：新建已成功但没等到回复，重试时按标题找到那篇，不再把整篇追加一遍 */
    @Test fun createdNoteWithoutReplyIsAdoptedInsteadOfAppendedAgain() = runBlocking {
        Ima(prefs()).use { f ->
            f.silentAfterWrite = "import_doc"
            assertTrue(f.transport.send(channel, ima - "folder", daily(append = "正文")).isFailure)
            f.silentAfterWrite = null
            f.recent.put(JSONObject().put("note_id", "n1").put("title", message.title))
            val again = daily(append = "正文", noteId = "deleted")
            f.transport.send(channel, ima - "folder", again).getOrThrow()
            assertEquals("n1", again.memory!!.getString("imaNoteId"))
            assertEquals(listOf("list_note", "import_doc", "list_note"), f.calls.map { it.first })
        }
    }

    private fun channels(f: Ima, directory: File = temp.newFolder()): AndroidPushChannels =
        AndroidPushChannels(prefs(), prefs(), object : PushSecrets {
            private val secrets = mutableMapOf<String, String>()
            override fun read(ref: String) = secrets[ref].orEmpty()
            override fun write(ref: String, value: String) { secrets[ref] = value }
            override fun remove(ref: String) { secrets.remove(ref) }
        }, f.transport, {}, stateDirectory = directory)

    @Test fun changingTheNotebookKeepsTheLegacyNoteIdAndAppendHistory() = runBlocking {
        Ima(prefs()).use { f ->
            val directory = temp.newFolder()
            val repo = channels(f, directory)
            val sub = PushSubscription.ForAgents.copy(backfillDays = null, fullCheckAt = null, rangeDays = null)
            val id = repo.saveWithSubscription(null, PushKind.Ima, "测试", ima - "folder", sub, PushFormat.Markdown, false).getOrThrow()
            val today = LocalDate.now(zone)
            val currentAt = today.atStartOfDay(zone).toInstant().toEpochMilli()
            var events = listOf(event(1, "旧记录").copy(startAt = currentAt, endAt = currentAt + 60_000, createdAt = currentAt))
            repo.subscriptions.withFixtureSource { _, _ -> PushSnapshot(events = events) }
            repo.pushNow(id).getOrThrow()
            // 模拟旧版已推到全部笔记的回执。
            val legacy = PushSyncState(File(directory, "$id.json"))
            legacy.json.put("destination", sha256("Ima" + canonical(JSONObject().put("folder", ""))))
            legacy.save()
            repo.saveWithSubscription(id, PushKind.Ima, "测试", ima, sub, PushFormat.Markdown, false).getOrThrow()
            events = events + events.single().copy(id = 2, title = "新增记录")
            repo.pushNow(id).getOrThrow()
            assertEquals(listOf("list_note", "import_doc", "append_doc"), f.calls.map { it.first })
            val append = f.calls.last().second
            assertEquals("n1", append.getString("note_id"))
            assertTrue("新增记录" in append.getString("content"))
            assertFalse("旧记录" in append.getString("content"))
        }
    }

    @Test fun refusedCodesAreReportedWithoutLeakingTheKey() = runBlocking {
        Ima().use { f ->
            f.refuseAll = "apikey auth failed fake-api-key fake-client-id https://ima.qq.com/openapi/note/v1/import_doc"
            val error = f.transport.send(PushKind.Ima, PushFormat.Markdown, ima, message).exceptionOrNull()!!
            assertTrue(error.message!!.contains("ima 笔记：")); assertTrue(error.message!!.contains("auth failed"))
            assertFalse(error.message!!.contains("fake-api-key")); assertFalse(error.message!!.contains("fake-client-id")); assertFalse(error.message!!.contains("https://"))
        }
    }

    private suspend fun runtime(f: Ima, clock: () -> Long = { at }): Triple<SubscriptionRuntime, PushChannel, File> {
        val sub = PushSubscription.ForAgents.copy(backfillDays = null, fullCheckAt = null)
        val ch = PushChannel(1, PushKind.Ima, "测试", true, Subscriptions.topics(sub), PushFormat.Markdown, "", subscription = sub)
        val directory = temp.newFolder()
        val r = SubscriptionRuntime(prefs(), directory, { ch }, { ch to (ima - "folder") }, f.transport, { _, _, _ -> }, { _, _, _ -> }, clock, { zone })
        return Triple(r, ch, directory)
    }

    @Test fun subscriptionCreatesOneNotePerDayThenAppendsOnlyWhatChanged() = runBlocking {
        Ima().use { f ->
            var snapshot = PushSnapshot(events = listOf(event(1)), reviews = listOf(ReviewEntity(1, "daily", "$date", "$date", "完成讨论", "[]", at, "test")))
            val (r, _, directory) = runtime(f)
            r.withFixtureSource { _, _ -> snapshot }
            r.run(1).getOrThrow()
            // 第一次没有笔记编号：先在最近的笔记里按标题找（重装后接着写同一篇），找不到才新建
            assertEquals(listOf("list_note", "import_doc"), f.calls.map { it.first })
            val create = f.calls.last().second.getString("content")
            assertTrue(create.startsWith("# 每日记忆文档 · $date\n\n本文时间为"))
            assertTrue(create.contains("E1")); assertTrue(create.contains("完成讨论")); assertFalse("不带文件头", create.contains("类型:"))
            val path = MemoryFolder.dailyPath(date)
            val state = PushSyncState(File(directory, "1.json"))
            assertEquals("n1", state.files.getJSONObject(path).getString("noteId"))
            assertEquals(setOf("event:1", "review:1"), state.files.getJSONObject(path).getJSONObject("records").keys().asSequence().toSet())

            val count = f.calls.size; r.run(1).getOrThrow(); assertEquals("没变化不再连 ima", count, f.calls.size)
            snapshot = snapshot.copy(events = listOf(event(1), event(2, "补一条")))
            r.run(1).getOrThrow()
            val append = f.calls.last()
            assertEquals("append_doc", append.first); assertEquals("n1", append.second.getString("note_id"))
            val content = append.second.getString("content")
            assertTrue(content.contains("追加于")); assertTrue(content.contains("E2")); assertFalse(content.contains("### E1"))
            assertEquals(count + 1, f.calls.size)
            // 回顾内容变了：只追加回顾这一段
            snapshot = snapshot.copy(reviews = listOf(ReviewEntity(1, "daily", "$date", "$date", "换个说法", "[]", at, "test")))
            r.run(1).getOrThrow()
            val review = f.calls.last().second.getString("content")
            assertEquals("append_doc", f.calls.last().first); assertTrue(review.contains("换个说法")); assertFalse(review.contains("E2"))
        }
    }

    @Test fun summaryPushAppendsNewRecordsFromTheSameDay() = runBlocking {
        Ima().use { f ->
            var clock = at
            var snapshot = PushSnapshot(events = listOf(event(1)))
            val (r, ch, directory) = runtime(f) { clock }
            r.withFixtureSource { _, _ -> snapshot }
            r.run(1).getOrThrow()
            snapshot = snapshot.copy(events = listOf(event(1), event(2, "等整理结果自己的触发点")),
                reviews = listOf(ReviewEntity(1, "daily", "$date", "$date", "新回顾", "[]", at, "test")))
            // 摘要触发点到达后，追加这一天新出现的回顾和事件。
            clock += 30 * 60_000 + 1000; r.changed(ch, summary = true); assertFalse(r.scheduled(1))
            val content = f.calls.last().second.getString("content")
            assertEquals("append_doc", f.calls.last().first)
            assertTrue(content.contains("新回顾")); assertTrue(content.contains("等整理结果自己的触发点"))
            assertEquals(setOf("event:1", "event:2", "review:1"), PushSyncState(File(directory, "1.json")).files.getJSONObject(MemoryFolder.dailyPath(date)).getJSONObject("records").keys().asSequence().toSet())
        }
    }
}
