package app.resound.review

import app.resound.envsound.EnvSoundPresentation

import android.content.SharedPreferences
import app.resound.data.*
import app.resound.digest.*
import app.resound.push.*
import app.resound.platform.ZoneProvider
import app.resound.digest.core.ReviewPrompt as CorePrompt
import app.resound.digest.core.ReviewInput as PromptInput
import app.resound.official.LedgerRun
import app.resound.official.RunAction
import app.resound.official.strategy.FeatureAttempt
import app.resound.official.strategy.FeatureStrategy
import app.resound.usage.UsagePurpose
import kotlinx.coroutines.*
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toJavaLocalDate

/** 回顾开始前会先补转写和整理；先单独带着，真正生成回顾时才用，免得那些请求也记成回顾。 */
private class ReviewLedger(val run: LedgerRun) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<ReviewLedger>
}

/** 安卓系统任务、模型、通知、偏好与旧日期调用的适配。 */
class RoomReviewRepository(
    dao: ReviewDao, memory: MemoryDao, prefs: SharedPreferences, scope: CoroutineScope,
    credentials: () -> Pair<LlmPreset, String>, chat: suspend (LlmPreset, String, String, String) -> LlmReply,
    template: () -> String, appName: String, private val notifier: Notifier, reschedule: (Int) -> Unit,
    now: () -> Long, zone: () -> ZoneId,
    dailyMemory: suspend (LocalDate) -> Unit = {}, beforeReview: suspend () -> Boolean = { true },
    work: androidx.work.WorkManager? = null, hasBackup: (LlmPreset) -> Boolean = { false },
    io: CoroutineDispatcher,
    settings: AndroidDigestSettings? = null,
    modelRequest: suspend (LlmPreset, String, String, String) -> LlmReply = chat,
    digestProblem: () -> String? = { null },
) : ReviewRepository {
    private var generation: ManualReviewGeneration? = null
    private val store = ReviewStoreRepository(dao, memory,
        ReviewStoredSettings(prefs.getString("lastError", null), prefs.getInt("dailyAtMinutes", 22 * 60),
            prefs.getBoolean("pushEnabled", true), prefs.getString("lastErrorDate", null)),
        credentials, { preset, key, system, input -> chat(preset, key, system, input).let { ReviewReply(it.content, it.promptTokens, it.completionTokens, it.actualModel, it.cachedTokens) } },
        template, appName, ::notify, reschedule, now, ZoneProvider { zone().id }, io,
        { dailyMemory(it.toJavaLocalDate()) }, beforeReview, hasBackup, LlmPreset::allowsEmptyKey, LlmInputBudget::inputChars,
        { (it as? LlmException)?.let { e -> ReviewFailure(e.detail, e.type.retryable) } },
        if (work == null) null else { date -> generation!!.generate(date.toJavaLocalDate()) },
        { generation?.isActive() == true }, EnvSoundPresentation::changes,
        EnvSoundPresentation::decorate,
        { prefs.edit().putInt("dailyAtMinutes", it).apply() }, { prefs.edit().putBoolean("pushEnabled", it).apply() },
        { message, date -> prefs.edit().putString("lastError", message).putString("lastErrorDate", date).apply() },
        digestProblem = digestProblem,
        modelReview = settings?.let { configured ->
            { preset, key, date, material, timezone, minutes ->
                val task = FeatureStrategy()
                lateinit var attempt: FeatureAttempt
                var source = material
                val run = currentCoroutineContext()[ReviewLedger]?.run ?: LedgerRun(LedgerRun.newId(), null, RunAction.Manual)
                val reply = withContext(run) { configured.failover.featureChat(LlmUse.Review, preset, key, memory, prepare = { actual ->
                    attempt = task.resolve("review", actual)
                    source = limitReviewEvents(material, attempt.param("maxEvents"))
                    val system = CorePrompt.system(attempt.prompt(template, date.toString()), appName)
                    val input = CorePrompt.input(date, source, timezone, minutes)
                    system to ReviewInputBudgetRules.fit(input, system, LlmInputBudget.inputChars(actual))
                }) { actual, secret, system, input -> attempt.request { modelRequest(actual, secret, system, input) } }
                }
                ReviewReply(reply.content, reply.promptTokens, reply.completionTokens, reply.actualModel, reply.cachedTokens, source, attempt::report)
            }
        })
    init {
        generation = work?.let { ManualReviewGeneration(it, scope, store::generationChanged,
            { date, message -> store.generationFailed(date.toKotlinLocalDate(), message) }) }
    }
    override val state get() = store.state
    override fun daily(date: kotlinx.datetime.LocalDate) = store.daily(date)
    fun daily(date: LocalDate) = store.daily(date.toKotlinLocalDate())
    override fun recent() = store.recent()
    override fun generateNow(date: kotlinx.datetime.LocalDate) = store.generateNow(date)
    fun generateNow(date: LocalDate) = store.generateNow(date.toKotlinLocalDate())
    override fun hasMaterial(date: kotlinx.datetime.LocalDate) = store.hasMaterial(date)
    fun hasMaterial(date: LocalDate) = store.hasMaterial(date.toKotlinLocalDate())
    override fun waitingLines(date: kotlinx.datetime.LocalDate) = store.waitingLines(date)
    override fun windowText(date: kotlinx.datetime.LocalDate) = store.windowText(date)
    fun windowText(date: LocalDate) = store.windowText(date.toKotlinLocalDate())
    override fun setDailyAt(minutes: Int) = store.setDailyAt(minutes)
    override fun setPushEnabled(enabled: Boolean) = store.setPushEnabled(enabled)
    internal suspend fun run(date: LocalDate, scheduled: Boolean) =
        withContext(ReviewLedger(LedgerRun(LedgerRun.newId(), null, if (scheduled) RunAction.Auto else RunAction.Manual))) { store.run(date.toKotlinLocalDate(), scheduled) }
    private suspend fun notify(title: String, body: String, link: String, row: ReviewEntity) {
        if (notifier is ChannelNotifier) notifier.send(title, body, link, PushTopic.DailyReview, remoteReview = store.review(row))
        else notifier.send(title, body, link, PushTopic.DailyReview)
    }
}

internal fun limitReviewEvents(source: PromptInput, maxEvents: Int?): PromptInput {
    if (maxEvents == null || source.events.size <= maxEvents) return source
    val ids = source.events.sortedByDescending { it.starred }.take(maxEvents).mapTo(hashSetOf()) { it.id }
    return source.copy(events = source.events.filter { it.id in ids },
        items = source.items.filter { it.eventId == null || it.eventId in ids })
}
