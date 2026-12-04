package app.resound.smoke

import android.app.Application
import androidx.room.useWriterConnection
import androidx.room.immediateTransaction
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.ask.*
import app.resound.ask.core.*
import app.resound.data.CaptureDatabase
import app.resound.data.HistoryBounds
import app.resound.data.executeSql
import app.resound.search.SearchIndex
import kotlinx.datetime.toKotlinLocalDate
import app.resound.digest.DigestPrompt
import app.resound.digest.OfficialLlmProvider
import app.resound.digest.LlmClient
import app.resound.digest.LlmPreset
import app.resound.digest.LlmException
import app.resound.net.NetStreamReply
import app.resound.net.NetToolCall
import app.resound.digest.preset
import app.resound.official.strategy.FeatureStrategy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class AskSmoke247Test {
    @Test fun replay() {
        val root = (System.getenv("TS_ASK_SMOKE_ROOT")?.let(::File)
            ?: File(System.getProperty("user.home"), "Developer/taosheng-testdata/ask-smoke")).canonicalFile
        val run = System.getenv("TS_ASK_SMOKE_RUN")
        assumeTrue(run != null)
        val dir = File(root, requireNotNull(run)).canonicalFile
        require(dir.parentFile == root && dir.isDirectory)
        val config = JSONObject(File(dir, "run.json").readText())
        val scripted = config.optBoolean("scripted")
        val exporting = config.has("sourceExportDays")
        val input = if (exporting) root else dir
        val snapshot = JSONObject(File(input, "snapshot.json").readText())
        val context = RuntimeEnvironment.getApplication()
        val oldZone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(snapshot.getString("zone")))
        val snapshotDb = File(input, "snapshot.db")
        val working = if (exporting || config.optBoolean("queryMatrix") || scripted || config.optBoolean("localEvidence"))
            File.createTempFile("evidence-", ".db", dir).also { snapshotDb.copyTo(it, overwrite = true) }
        else snapshotDb
        val db = Room.databaseBuilder(context, CaptureDatabase::class.java, working.absolutePath)
            .allowMainThreadQueries().setDriver(AndroidSQLiteDriver()).addMigrations(*CaptureDatabase.MIGRATIONS).addCallback(HistoryBounds.callback).build()
        // JVM 卡在编译代码的安全点时，协程超时和同进程的线程栈采集也可能一起停住。
        val timeout = config.optInt("questionTimeoutSeconds",180).also { require(it > 0) }
        val monitor = if (exporting) null else ProcessBuilder("python3",
            File("../tools/ask-smoke/watchdog.py").canonicalPath,dir.path,timeout.toString(),
            File(System.getProperty("java.home"),"bin/jcmd").path).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val phases = monitor?.outputStream?.bufferedWriter()
        if (phases != null) Runtime.getRuntime().addShutdownHook(Thread { phases.close() })
        fun phase(name: String) {
            phases?.apply { write(name); newLine(); flush() }
        }
        phase("初始化")
        try {
            runBlocking {
                // 日卷不含派生的全文索引，用 App 的建索引 SQL 恢复，否则带关键词的题会全空。
                val indexSql = mutableListOf<String>()
                SearchIndex.install(indexSql::add, backfill = true)
                db.useWriterConnection { connection ->
                    connection.immediateTransaction { indexSql.forEach { connection.executeSql(it) } }
                }
                if (config.optBoolean("queryMatrix")) {
                    val data = SmokeSources(context, db, File("src/main/assets/prompts"), snapshot)
                    File(dir, "matrix.tsv").bufferedWriter().use { log ->
                        queryMatrix(data.catalog, data.prefetch.core, data.date,
                            java.time.LocalDate.parse(config.getString("historyStart")), ::phase) { label, ms ->
                            log.appendLine("$label\t$ms")
                            log.flush()
                        }
                    }
                    return@runBlocking
                }
                if (exporting) {
                    val data = SmokeSources(context, db, File("src/main/assets/prompts"), snapshot)
                    data.exportSources(config.getInt("sourceExportDays"), File(dir, "sources.json"))
                    return@runBlocking
                }
                if (config.optBoolean("localEvidence")) {
                    val data = SmokeSources(context, db, File("src/main/assets/prompts"),snapshot)
                    val questions = JSONObject(File(dir,"questions.json").readText()).getJSONArray("ask").objects()
                    val byId = questions.associateBy { it.getString("id") }
                    val rows = JSONArray()
                    for (case in questions.filter { it.optBoolean("replay", true) }) {
                        phase("本地资料 ${case.getString("id")}")
                        val question = case.getString("question")
                        val previous = byId[case.optString("followUpTo")]?.getString("question")
                        val evidence = if (previous == null) data.prefetch.read(question,null)
                            else data.prefetch.core.readFollowing(question,previous,null)
                        rows.put(JSONObject().put("id",case.getString("id"))
                            .put("sources",JSONArray(AskCitations.encode(evidence.sources))))
                    }
                    File(dir,"local-evidence.json").writeText(rows.toString())
                    return@runBlocking
                }
                val direct = !scripted && config.getString("strategy") == "deepseek"
                val service = if (direct || scripted) null else SmokeService(config).also { it.start() }
                val ownClient = if (direct) LlmClient() else null
                val key = if (direct) File(System.getProperty("user.home"), ".config/resound/deepseek.key").readText().trim() else ""
                val preset = LlmPreset("deepseek", "DeepSeek", "https://api.deepseek.com", "deepseek-flash")
                val assets = File("src/main/assets/prompts")
                val data = SmokeSources(context, db, assets, snapshot)
                val definitions = data.catalog.definitions()
                // 用合成消息检查传输，准备失败不占用留出题的唯一运行机会。
                val ping = JSONArray().put(JSONObject().put("role", "user").put("content", "回复一个好字。"))
                ownClient?.streamChat(preset, key, ping, JSONArray(), {}, { _, _ -> })
                if (config.getString("strategy") == "tools") {
                    service!!.chat("ask", ping, tools = definitions)
                } else if (config.has("group") && service != null) {
                    service!!.chat("ask", ping)
                }
                val profiles = app.resound.net.Obj(File(assets.parentFile,"ask-model-profiles.json").readText())
                val suite = JSONObject(File(dir, "questions.json").readText())
                val histories = mutableMapOf<String, List<AskMessage>>()
                val output = File(dir, "observations.jsonl")
                if (config.has("marker")) {
                    val lock = File(root, config.getString("marker")).canonicalFile
                    require(lock.parentFile == root && lock.createNewFile()) { "该策略已开始运行" }
                    lock.writeText(dir.name + "\n")
                }
                for (case in suite.getJSONArray("ask").objects()) {
                    phase("问问 ${case.getString("id")}")
                    val parent = case.optString("after")
                    val history = if (parent.isEmpty()) emptyList() else histories.getValue(parent)
                    val question = case.getString("question")
                    val strategy = service?.provider?.pin()?.resolve("ask", true, false)
                    if (strategy != null) check(strategy.version == config.getString("askVersion") && strategy.group == "rollout" &&
                        strategy.switches.getValue("strategy").content == config.getString("strategy"))
                    var planning = false
                    val plans = JSONArray()
                    val droppedFilters = JSONArray()
                    val replies = JSONArray()
                    val before = data.queries.length()
                    val reportsBefore = service?.reports?.size ?: 0
                    val idsBefore = service?.requestIds?.size ?: 0
                    var modelCalls = 0
                    var toolCalls = 0
                    var toolEvidence: List<AskSource> = emptyList()
                    var input = 0L
                    var generated = 0L
                    var observation = JSONObject()
                    var outcome = ""
                    var firstText: Long? = null
                    val sent = JSONArray()
                    val engine = AskEngineCore(AskModel { messages, tools, delta, usage ->
                        modelCalls++
                        // 私有运行目录逐次保留实际请求，便于核对提示词和资料的拼装。
                        sent.put(JSONObject().put("planning", planning).put("messages", JSONArray(messages))
                            .put("tools", JSONArray(tools).length()))
                        val reply = if (scripted) {
                            val frame = case.getJSONArray("replies").getJSONObject(modelCalls-1)
                            val text = frame.optString("content")
                            delta(text)
                            NetStreamReply(text,frame.optJSONArray("calls")?.objects().orEmpty().mapIndexed { i, call ->
                                NetToolCall("fixture-$i",call.getString("name"),call.getJSONObject("arguments").toString(),null)
                            },null)
                        } else if (service != null) service.chat("ask", JSONArray(messages), delta, tools)
                        else {
                            val r = try {
                                ownClient!!.streamChat(preset, key, JSONArray(messages),
                                    JSONArray(tools), delta, usage, tools != "[]")
                            } catch (e: LlmException) { throw e.toAskNet() }
                            NetStreamReply(r.content, r.calls.map { NetToolCall(it.id, it.name, it.arguments, it.extraContent?.toString()) },
                                r.reasoningContent)
                        }
                        if (planning) plans.put(runCatching { JSONObject(reply.content) }.getOrElse { reply.content })
                        else replies.put(reply.content)
                        AskReply(reply)
                    }, definitions, { name, args, sources ->
                        toolEvidence = sources
                        toolCalls++
                        data.search(name, JSONObject(args), sources).toString()
                    }, { p, c -> input += p; generated += c },
                        propose = { raw, refs -> AskChanges(db).propose(JSONObject(raw),refs).toCore() },
                        modelProfile = { AskModelProfile.match(profiles, if (direct) preset.id else OfficialLlmProvider.ID,
                            if (direct) preset.model else "") },
                        overrideProfile = { base -> config.optJSONObject("profile")?.let {
                            base.overlay(app.resound.net.Obj(it.toString()))
                        } ?: base },
                        observeEvidence = { toolEvidence = it },
                        observeQuestion = { observation = JSONObject(it.toString()) },
                        prefetch = data.prefetch::read,
                        resolveStrategy = { strategy }, planningChanged = { planning = it }, observeOutcome = { outcome = it }, reader = data.prefetch.core,
                        observeDroppedFilter = { source,key -> droppedFilters.put(JSONObject().put("source",source).put("filter",key)) })
                    lateinit var answer: AskEngineCore.Update
                    val system = data.catalog.systemPrompt(File(assets, "ask.md").readText(), data.date.toKotlinLocalDate(), "涛声")
                    var initial = emptyList<AskSource>()
                    val start = System.nanoTime()
                    fun elapsed() = (System.nanoTime() - start) / 1_000_000
                    try {
                        engine.answerWithContext(system, history, question, { AskContextReader(db,data.catalog).followUp(history, it)?.also { ctx -> initial = ctx.sources } }) {
                            if (firstText == null && it.text.isNotBlank()) firstText = elapsed()
                            answer = it
                        }
                    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                        answer = AskEngineCore.Update("", emptyList(), null, e.javaClass.simpleName)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // 引擎已分类回报。错误只记类型，继续取得本轮其余题的结果。
                        answer = AskEngineCore.Update("", emptyList(), null, e.javaClass.simpleName)
                    }
                    if (scripted) check(modelCalls == case.getJSONArray("replies").length()) { "回放响应数量不匹配" }
                    val total = elapsed()
                    val id = case.getString("id")
                    histories[id] = history + AskMessage(0, AskRole.User, question, emptyList(), data.at, false) +
                        AskMessage(0, AskRole.Assistant, answer.text, answer.sources, data.at, false)
                    val sources = answer.sources.map {
                        JSONObject().put("kind", it.kind).put("id", it.id).put("quote", it.quote)
                            .put("date", Instant.ofEpochMilli(it.at).atZone(data.zone).toLocalDate().toString())
                    }
                    val queries = (before until data.queries.length()).map(data.queries::getJSONObject)
                    val label = service?.reports?.drop(reportsBefore)?.single()
                    val roundRows = observation.optJSONArray("rounds")?.objects().orEmpty()
                    if (observation.optJSONObject("profile")?.optString("delivery") == "tools")
                        toolCalls += roundRows.filter { it.getString("stage") != "program" }.sumOf { it.getJSONArray("queries").length() }
                    val metrics = JSONObject().put("modelCalls", modelCalls).put("toolCalls", toolCalls)
                        .put("firstMs", firstText ?: JSONObject.NULL).put("totalMs", total)
                    if (direct) metrics.put("inputTokens", input).put("outputTokens", generated)
                    val ids = service?.requestIds?.drop(idsBefore).orEmpty()
                    val row = JSONObject().put("id", id).put("question", question).put("plans", plans).put("droppedFilters",droppedFilters)
                        .put("flow", observation).put("modelReplies", replies).put("requests", sent)
                        .put("queries", JSONArray(queries)).put("answer", answer.text).put("sources", JSONArray(sources))
                        .put("toolEvidence", JSONArray(AskCitations.encode(toolEvidence)))
                        .put("mode", answer.mode.name).put("initialSources", JSONArray(AskCitations.encode(initial)))
                        .put("requestIds", JSONArray(ids)).put("metrics", metrics).put("localOutcome", outcome)
                        .put("report", label ?: JSONObject.NULL).put("error", answer.error ?: JSONObject.NULL)
                    output.appendText(row.toString() + "\n")
                }
                for (case in suite.getJSONArray("digest").objects()) {
                    phase("整理 ${case.getString("id")}")
                    requireNotNull(service)
                    val used = mutableListOf<String>()
                    val attempt = FeatureStrategy(service.provider.pin(), { false }) { _, v -> used += v }
                        .resolve("digest", OfficialLlmProvider.entry.preset())
                    val ids = case.getJSONArray("lineIds")
                    val lines = db.memory().refreshLines((0 until ids.length()).map(ids::getLong)).sortedBy { it.startAt }
                    check(lines.size == ids.length() && lines.size <= requireNotNull(attempt.param("maxBatchLines")))
                    val system = attempt.prompt({ DigestPrompt.system(File(assets, "digest.md").readText(), data.date, "涛声") },
                        data.date.toString())
                    val prompt = DigestPrompt.transcript(lines, data.zone).first
                    val reportsBefore = service.reports.size
                    var content = ""
                    val row = JSONObject().put("id", case.getString("id")).put("lineIds", ids)
                    try {
                        val messages = JSONArray()
                            .put(JSONObject().put("role", "system").put("content", system))
                            .put(JSONObject().put("role", "user").put("content", prompt))
                        content = attempt.request { service.chat("digest", messages).content }
                        val parsed = attempt.parse(content, { it.first.isEmpty() }) { DigestPrompt.parse(content, lines, data.zone) }
                        row.put("events", parsed.first.size)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        row.put("error", e.javaClass.simpleName)
                    }
                    val report = service.reports.drop(reportsBefore).single()
                    check(used.single() == config.getString("digestVersion") && used.single() == report.getString("version"))
                    output.appendText(row.put("report", report).put("answer", content).toString() + "\n")
                }
                phase("保存结果")
                service?.flush()
            }
        } finally {
            phase("关闭数据库与测试执行器")
            db.close()
            java.util.TimeZone.setDefault(oldZone)
            if (working != snapshotDb) working.delete()
        }
    }

    private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
}
