package app.resound.ask

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.AppGraph
import app.resound.ask.core.AskDefinitions
import app.resound.ask.core.AskScreenToolsCore
import app.resound.digest.LlmFailover
import app.resound.platform.NowMillis
import app.resound.search.EmbeddingScheduler
import app.resound.search.LocalEmbedder
import kotlinx.datetime.TimeZone

import app.resound.usage.UsagePurpose

import android.content.Context
import app.resound.appName
import app.resound.data.CaptureDatabase
import app.resound.digest.AndroidDigestSettings
import app.resound.digest.DigestPrompt
import app.resound.digest.LlmClient
import app.resound.digest.LlmReply
import app.resound.digest.LlmError
import app.resound.digest.LlmException
import app.resound.digest.OfficialLlmProvider
import app.resound.official.OfficialFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

private typealias AskToolHandler = suspend (JSONObject, MutableList<AskSource>) -> JSONObject

private fun androidToolSearch(placeTools: AskPlaceTools): suspend (String, JSONObject, MutableList<AskSource>) -> JSONObject {
    val usageHistory = AskScreenToolsCore(
        reader = AppGraph::screenTimeReader,
        zone = TimeZone.of(ZoneId.systemDefault().id),
        includeAppPlayback = { AppGraph.digestSettingsIfReady?.includeAppPlayback?.value == true },
        screenEnabled = { AppGraph.screenTimeSettingsIfReady?.enabled?.value == true },
        playbackTitlesEnabled = { AppGraph.playbackTitleSettingsIfReady?.enabled?.value == true },
    )
    val readUsageHistory: AskToolHandler = { arguments, sources ->
        JSONObject(usageHistory.execute(arguments.toString(), sources))
    }
    val deviceQueries = mapOf("apps_during" to readUsageHistory)
    return { name, arguments, sources ->
        val query = deviceQueries[name]
        if (query == null) placeTools.execute(name, arguments, sources) else query(arguments, sources)
    }
}

/** 只负责 Android 资源与现有服务装配；界面只依赖 AskRepository。 */
fun createAskRepository(
    context: Context, database: CaptureDatabase, client: LlmClient,
    settings: AndroidDigestSettings, scope: CoroutineScope, now: NowMillis,
    readKey: () -> String = settings::readKey,
): RoomAskRepository {
    fun asset(name: String) = context.assets.open("prompts/$name").bufferedReader().use { it.readText() }
    val definitions = JSONArray(AskDefinitions.json())
    val tools = AskTools(database, JSONObject(asset("ask-sql.json")), embedder = { LocalEmbedder(context) })
    val places by lazy { CachedAskPlaces(AppGraph.location, database) }
    val placeTools = AskPlaceTools(tools, { places.enabled() },
        // 卡 130 合并后统一用情境查询；没装配时退回问问自带的同语义实现
        { name, from, to -> if (AppGraph.isSituationReady) AppGraph.situation.staysAt(name, from, to) else places.staysAt(name, from, to) },
        { from, to -> places.placesDuring(from, to) })
    val search = androidToolSearch(placeTools)
    val changes = AskChanges(database, onChanged = { EmbeddingScheduler.enqueue(context) })
    val suggestions = AskSuggestions(
        context.getSharedPreferences("ask-suggestions", Context.MODE_PRIVATE),
        hasKey = { settings.hasKey.value || settings.failover.hasBackup(settings.preset, OfficialFeature.Ask) },
        recent = {
            val today = LocalDate.now()
            val rows = tools.execute("search_events", JSONObject().put("from", today.minusDays(3).toString())
                .put("to", today.toString()), mutableListOf()).getJSONArray("results")
            (0 until rows.length()).joinToString("\n") { i -> rows.getJSONObject(i).let {
                "${it.getString("time")} ${it.getString("title")}：${it.optString("summary").take(250)}"
            } }.take(6000)
        },
        generate = { recent ->
            val (preset, key) = synchronized(settings.providers.guard) { settings.preset to readKey() }
            if (key.isBlank() && !settings.canUseWithoutKey(preset) && !settings.failover.hasBackup(preset, OfficialFeature.Ask)) throw LlmException(LlmError.Auth)
            var usage: LlmReply? = null
            try {
                val reply = withTimeout(90_000) {
                    settings.failover.request("问答推荐", database.memory(), UsagePurpose.Ask, client::chatJson)(preset, key,
                        BuiltinPromptTemplates.render("ask.suggestions_system", "APP_NAME" to context.appName),
                        BuiltinPromptTemplates.render("ask.suggestions_user", "TODAY" to LocalDate.now().toString(), "RECENT_EVENTS" to recent))
                }
                usage = reply
                val questions = JSONObject(reply.content).getJSONArray("questions")
                (0 until questions.length()).map { questions.getString(it) }
            } finally {
                usage?.let { withContext(NonCancellable) { database.memory().addUsage(LocalDate.now().toString(), it.promptTokens, it.completionTokens, UsagePurpose.Ask, it.cachedTokens) } }
            }
        },
    )
    val selection = context.getSharedPreferences("ask-selection", Context.MODE_PRIVATE)
    val repository = RoomAskRepository(database.ask(), scope,
        { settings.hasKey.value || settings.failover.hasBackup(settings.preset, OfficialFeature.Ask) }, engine = {
        // 一轮问答固定服务和密钥，避免用户切换设置后同一轮混用模型。
        val compatibility = settings.providers.askCompatibility
        val (preset, key, generations) = synchronized(settings.providers.guard) {
            Triple(settings.preset, readKey(), settings.providers.saved.value.associate { it.id to compatibility.generation(it.id) })
        }
        if (key.isBlank() && !settings.canUseWithoutKey(preset) && !settings.failover.hasBackup(preset, OfficialFeature.Ask)) throw LlmException(LlmError.Auth)
        val session = LlmFailover.StreamSession(preset, key).also { it.askFallback = true }
        val localPrefetch = AskPrefetch(tools::execute)
        fun generation() = generations[session.primary.id] ?: -1L
        var prefetching = false
        AskEngine(
            stream = AskStream { messages, requested, delta, _ ->
                // Tools 额度耗尽仍带定义；Prefetch 完全不发送 tools / tool_choice。
                settings.failover.stream("问答", session, messages, if (prefetching) JSONArray() else definitions, client, delta,
                    { p, c, hit -> database.memory().addUsage(LocalDate.now().toString(), p, c, UsagePurpose.Ask, hit) }, allowTools = requested.length() > 0)
            },
            definitions = definitions,
            search = search,
            usage = { _, _ -> }, // 发送层已记账。
            propose = changes::propose,
            mode = {
                prefetching = preset.id == OfficialLlmProvider.ID || compatibility.state(preset).fallback != null
                if (prefetching) AskMode.Prefetch else AskMode.Tools
            },
            markFallback = { reason, actualFailure ->
                prefetching = true
                if (actualFailure) compatibility.mark(session.primary, reason, generation())
            },
            recordFailure = { compatibility.failed(session.primary, it, generation()) },
            prefetch = localPrefetch::read,
            adaptivePrefetch = {
                localPrefetch.core.takeIf {
                    session.primary.id == OfficialLlmProvider.ID && AppGraph.prompts.text("ask") == AppGraph.prompts.defaultText("ask")
                }
            },
        )
    }, system = {
        val today = LocalDate.now()
        DigestPrompt.system(AppGraph.prompts.text("ask"), today, context.appName).replace("{{TODAY}}", today.toString())
    }, recommended = suggestions, now = now::now,
        readSelected = { if (selection.contains("id")) selection.getLong("id", 0) else null },
        saveSelected = { selection.edit().putLong("id", it).apply() },
        changes = changes, contextReader = AskContextReader(database))
    scope.launch {
        combine(settings.hasKey, settings.presetId) { key, preset -> key to preset }
            .collect { suggestions.refresh() }
    }
    return repository
}
