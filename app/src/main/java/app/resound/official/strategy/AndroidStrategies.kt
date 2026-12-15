package app.resound.official.strategy

import android.content.Context
import android.os.SystemClock
import androidx.work.*
import app.resound.AppGraph
import app.resound.BuildConfig
import app.resound.ResoundApp
import app.resound.digest.DigestBatches
import app.resound.digest.core.DigestCoalesce
import app.resound.official.*
import app.resound.diagnostics.FailureNotes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal class AndroidStrategies(
    app: ResoundApp, identity: AndroidOfficialIdentity, private val registered: () -> Boolean,
    request: suspend (path: String, etag: String?, body: ByteArray?) -> StrategyResponse,
) {
    private val prefs = app.getSharedPreferences("official-strategy", Context.MODE_PRIVATE)
    private val signature = StrategySignature(BuildConfig.STRATEGY_PUBLIC_KEY)
    private val installId by lazy {
        identity.anonymousInstallId() ?: prefs.getString("localInstallId", null)
            ?: java.util.UUID.randomUUID().toString().also { save("localInstallId", it) }
    }
    private fun save(key: String, value: String) = check(prefs.edit().putString(key, value).commit())

    private val cache by lazy {
        StrategyCache(signature::verify, { installId }, { meta ->
            val locale = app.resources.configuration.locales[0]
            meta.schema == 1 && meta.minApp <= BuildConfig.VERSION_CODE &&
                (meta.locale.equals(locale.toLanguageTag(), true) || meta.locale == locale.language)
        }, { prefs.getString("cache", null) }, { save("cache", it) }, { path, tag -> request(path, tag, null) })
    }
    private val outcomes by lazy {
        StrategyOutcomes({ prefs.getString("outcomes", null) }, { save("outcomes", it) }, { batch ->
            check(request("/v1/strategy/outcomes", null, batch).status in 200..299)
        }, SystemClock::elapsedRealtime)
    }

    val provider = StrategyProvider(::builtin, { cache.active() }, { module, version, group, outcome ->
        if (signature.configured) outcomes.report(module, version, group, outcome)
    })
    private val signals = Channel<Unit>(Channel.CONFLATED)
    private val advertised = AtomicLong()

    fun officialResponse(version: Long?) {
        if (!signature.configured) return
        version?.let { advertised.accumulateAndGet(it, ::maxOf) }
        signals.trySend(Unit)
    }

    fun start(app: ResoundApp) {
        if (!signature.configured) return
        app.scope.launch {
            sync(force = true)
            for (signal in signals) sync(force = false)
        }
        WorkManager.getInstance(app).enqueueUniquePeriodicWork("official-strategy", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<StrategyWork>(6, TimeUnit.HOURS)
                .setInitialDelay(6, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
    }

    suspend fun sync(force: Boolean): Boolean {
        // 官方身份由用户第一次使用官方服务时建立；后台刷新复用已注册的身份。
        if (!signature.configured) return true
        val hasIdentity = try { registered() } catch (e: Exception) {
            FailureNotes.record("official/strategy/identity", e)
            return false
        }
        if (!hasIdentity) return true
        val hint = advertised.getAndSet(0)
        return syncRegistered({
            if (force || hint > cache.manifestVersion) cache.refresh()
        }, { outcomes.flush() })
    }

    fun diagnosticVersions(): String {
        val active = cache.active()
        val custom = if (AppGraph.isPromptsReady) AppGraph.prompts.list.value.filter { it.customized }.map { it.id } else emptyList()
        val current = strategyModules.joinToString(" ") { module ->
            val version = active[module]?.takeUnless {
                module in custom && (module == "ask" || (it.overrides.params.isEmpty() && it.overrides.switches.isEmpty()))
            }?.version ?: "builtin"
            "$module=$version"
        }
        val used = featureModules.joinToString(" ") { module -> "$module=${prefs.getString("used:$module", null) ?: "暂无"}" }
        return "官方策略版本 $current\n最近任务策略版本 $used"
    }

    fun recordUsed(module: String, version: String) {
        prefs.edit().putString("used:$module", version).apply()
    }

    private fun builtin(module: String): StrategyValues {
        require(module in strategyModules)
        val prompt = AppGraph.prompts.defaultText(module)
        val prompts = mapOf((if (module == "ask") "answer" else module) to prompt)
        return when (module) {
            "ask" -> app.resound.ask.core.AskStrategyDefaults.values
            "digest" -> StrategyValues(prompts, mapOf("maxBatchLines" to DigestBatches.OFFICIAL_MAX_LINES,
                "maxBatchChars" to DigestBatches.OFFICIAL_MAX_CHARS), mapOf("includeContext" to JsonPrimitive(true)))
            "merge" -> StrategyValues(prompts, mapOf("maxGapMinutes" to (DigestCoalesce.MAX_GAP_MS / 60000).toInt(),
                "maxSpanMinutes" to (DigestCoalesce.MAX_SPAN_MS / 60000).toInt(), "maxMergesPerBatch" to DigestCoalesce.MAX_MERGE_CALLS))
            else -> StrategyValues(prompts)
        }
    }
}

internal suspend fun syncRegistered(refresh: suspend () -> Unit, flush: suspend () -> Unit): Boolean {
    var complete = true
    for (action in listOf(refresh, flush)) {
        try { action() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            // 缺钥时保留待发数据，不再触发后台重试。下一轮仍会重新检查密钥。
            if (e is OfficialException && e.error == OfficialError.IdentityLost) return true
            FailureNotes.record("official/strategy", e)
            complete = false
        }
    }
    return complete
}

class StrategyWork(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // 顺带重新读取服务发现文件：长时间不重启的进程也能跟上服务地址的变化
        (AppGraph.official as? OfficialClient)?.let { client ->
            try { client.refreshDiscovery() } catch (e: CancellationException) { throw e }
            catch (e: Exception) { FailureNotes.record("official/discovery", e) }
        }
        val strategies = (applicationContext as ResoundApp).officialStrategies
        return if (strategies.sync(force = true)) Result.success() else Result.retry()
    }
}
