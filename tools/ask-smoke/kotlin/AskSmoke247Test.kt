package app.resound.smoke

import android.app.Application
import androidx.room.useWriterConnection
import androidx.room.immediateTransaction
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.ask.*
import app.resound.ask.core.*
import app.resound.data.CaptureDatabase
import app.resound.data.executeSql
import app.resound.search.SearchIndex
import app.resound.digest.DigestPrompt
import app.resound.digest.OfficialLlmProvider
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
        val root = File("../tools/ask-smoke/private").canonicalFile
        val run = System.getenv("TS_ASK_SMOKE_RUN")
        assumeTrue(run != null)
        val dir = File(root, requireNotNull(run)).canonicalFile
        require(dir.parentFile == root && dir.isDirectory)
        val config = JSONObject(File(dir, "run.json").readText())
        val snapshot = JSONObject(File(dir, "snapshot.json").readText())
        val context = RuntimeEnvironment.getApplication()
        val oldZone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(snapshot.getString("zone")))
        val working = File(dir, "snapshot.db")
        val db = Room.databaseBuilder(context, CaptureDatabase::class.java, working.absolutePath)
            .allowMainThreadQueries().setDriver(AndroidSQLiteDriver()).build()
        try {
            runBlocking {
                // 日卷不含派生的全文索引，用 App 的建索引 SQL 恢复，否则带关键词的题会全空。
                val indexSql = mutableListOf<String>()
                SearchIndex.install(indexSql::add, backfill = true)
                db.useWriterConnection { connection ->
                    connection.immediateTransaction { indexSql.forEach { connection.executeSql(it) } }
                }
                val service = SmokeService(config)
                service.start()
                val assets = File("src/main/assets/prompts")
                val data = SmokeSources(context, db, assets, snapshot)
                val suite = JSONObject(File(dir, "questions.json").readText())
                val histories = mutableMapOf<String, List<AskMessage>>()
                val output = File(dir, "observations.jsonl")
                for (case in suite.getJSONArray("ask").objects()) {
                    val parent = case.optString("after")
                    val history = if (parent.isEmpty()) emptyList() else histories.getValue(parent)
                    val question = case.getString("question")
                    val strategy = service.provider.pin().resolve("ask", true, false)
                    check(strategy.version == config.getString("askVersion") && strategy.group == "rollout" &&
                        strategy.switches.getValue("strategy").content == config.getString("strategy"))
                    var planning = false
                    val plans = JSONArray()
                    val replies = JSONArray()
                    val before = data.queries.length()
                    val reportsBefore = service.reports.size
                    val engine = AskEngineCore(AskModel { messages, tools, delta, _ ->
                        check(tools == "[]")
                        val reply = service.chat("ask", JSONArray(messages), delta)
                        if (planning) plans.put(runCatching { JSONObject(reply.content) }.getOrElse { reply.content })
                        else replies.put(reply.content)
                        AskReply(reply)
                    }, AskDefinitions.json(), { name, args, sources -> data.search(name, JSONObject(args), sources).toString() },
                        { _, _ -> }, mode = { AskMode.Prefetch }, prefetch = data.prefetch::read,
                        adaptivePrefetch = { data.prefetch.core }, resolveStrategy = { strategy }, planningChanged = { planning = it })
                    lateinit var answer: AskEngineCore.Update
                    val system = DigestPrompt.system(File(assets, "ask.md").readText(), data.date, "涛声")
                        .replace("{{TODAY}}", data.date.toString())
                    try {
                        engine.answerWithContext(system, history, question, { AskContextReader(db).followUp(history, it) }) { answer = it }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // 引擎已分类回报。错误只记类型，继续取得本轮其余题的结果。
                        answer = AskEngineCore.Update("", emptyList(), null, e.javaClass.simpleName)
                    }
                    val id = case.getString("id")
                    histories[id] = history + AskMessage(0, AskRole.User, question, emptyList(), data.at, false) +
                        AskMessage(0, AskRole.Assistant, answer.text, answer.sources, data.at, false)
                    val sources = answer.sources.map {
                        JSONObject().put("kind", it.kind).put("id", it.id).put("quote", it.quote)
                            .put("date", Instant.ofEpochMilli(it.at).atZone(data.zone).toLocalDate().toString())
                    }
                    val queries = (before until data.queries.length()).map(data.queries::getJSONObject)
                    val label = service.reports.drop(reportsBefore).single()
                    val row = JSONObject().put("id", id).put("question", question).put("plans", plans)
                        .put("modelReplies", replies)
                        .put("queries", JSONArray(queries)).put("answer", answer.text).put("sources", JSONArray(sources))
                        .put("report", label).put("error", answer.error ?: JSONObject.NULL)
                    output.appendText(row.toString() + "\n")
                }
                for (case in suite.getJSONArray("digest").objects()) {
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
                service.flush()
            }
        } finally {
            db.close()
            java.util.TimeZone.setDefault(oldZone)
            working.delete()
        }
    }

    private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
}
