package app.resound.skills

import app.resound.diagnostics.FailureNotes

import app.resound.appDisplayName
import app.resound.envsound.EnvSoundPresentation
import app.resound.skills.core.SkillCallException
import app.resound.skills.core.SkillModel
import app.resound.skills.core.SkillReply

import app.resound.data.MemoryDao
import app.resound.digest.*
import app.resound.push.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.time.LocalDate
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate

/** 安卓文件、模型、任务与旧日期入口。 */
class LocalSkillRepository(
    private val files: SkillFiles,
    private val dao: SkillDao,
    private val memory: MemoryDao,
    private val scope: CoroutineScope,
    private val credentials: (String?) -> Pair<LlmPreset, String>,
    private val request: suspend (LlmPreset, String, String, String) -> LlmReply,
    private val hotwords: () -> List<String>,
    private val notifier: Notifier,
    private val schedule: (Long?, Boolean) -> Unit,
    now: () -> Long,
    private val generation: SkillGeneration? = null,
    private val beforeWeeklyReview: suspend () -> Unit = {},
    private val hasBackup: (LlmPreset) -> Boolean = { false },
    private val draftHasBackup: (LlmPreset) -> Boolean = hasBackup,
    private val draftRequest: suspend (LlmPreset, String, String, String) -> LlmReply = request,
    io: CoroutineDispatcher,
    localNotifier: Notifier = notifier,
    private val wakePhoneQueue: () -> Unit = {},
) : SkillRepository {
    private val phoneQueue = SkillPhoneNotifications(dao, files, localNotifier, now)
    private val store = SkillStoreRepository(files, dao, memory, scope,
        { model(it, request) }, { model(null, draftRequest, draftHasBackup) }, RoomSkillRunStore(dao, memory, phoneQueue::defer), hotwords, { appDisplayName },
        { title, body, link -> notifier.send(title, body, link, PushTopic.SkillCard) }, SkillCardPush::body, schedule, now,
        generation?.let { g -> { id, date -> g.generate(id, date.toJavaLocalDate()) } },
        generation?.generating ?: MutableStateFlow(emptySet<Pair<String, kotlinx.datetime.LocalDate>>()).asStateFlow(),
        generation?.generated ?: MutableStateFlow(emptyMap<Pair<String, kotlinx.datetime.LocalDate>, SkillRunResult>()).asStateFlow(),
        beforeWeeklyReview, EnvSoundPresentation::changes, { it.card() },
        EnvSoundPresentation::decorate, io,
        deferredPhonePush = { title, body, link ->
            requestPhoneDispatch()
            if (notifier is ChannelNotifier) notifier.sendRemote(title, body, link, PushTopic.SkillCard)
        },
    )
    override val skills get() = store.skills
    override val status get() = store.status
    override val generating get() = store.generating
    override val generated get() = store.generated
    override val skillsWithCards get() = store.skillsWithCards
    override fun cards(date: kotlinx.datetime.LocalDate) = store.cards(date)
    fun cards(date: LocalDate) = store.cards(date.toKotlinLocalDate())
    override fun cardsOf(skillId: String) = store.cardsOf(skillId)
    override fun card(id: Long) = store.card(id)
    override fun generate(skillId: String, date: kotlinx.datetime.LocalDate) = store.generate(skillId, date)
    fun generate(skillId: String, date: LocalDate) = store.generate(skillId, date.toKotlinLocalDate())
    override suspend fun runNow(skillId: String, date: kotlinx.datetime.LocalDate) = store.runNow(skillId, date)
    suspend fun runNow(skillId: String, date: LocalDate) = store.runNow(skillId, date.toKotlinLocalDate())
    override suspend fun trial(skillId: String, date: kotlinx.datetime.LocalDate, promptOverride: String?) = store.trial(skillId, date, promptOverride)
    suspend fun trial(skillId: String, date: LocalDate, promptOverride: String? = null) = store.trial(skillId, date.toKotlinLocalDate(), promptOverride)
    internal suspend fun runGeneration(skillId: String, date: LocalDate, canRetry: Boolean = true) = store.runGeneration(skillId, date.toKotlinLocalDate(), canRetry)
    suspend fun meetingNothingReason(eventId: Long) = store.meetingNothingReason(eventId)
    suspend fun generateMeetingEvent(eventId: Long) = store.generateMeetingEvent(eventId)
    suspend fun backfillMeetings207(date: kotlinx.datetime.LocalDate) = store.backfillMeetings207(date)
    suspend fun runDue() = store.runDue()
    suspend fun afterDigest(manual: Boolean = false) = store.afterDigest(manual)
    suspend fun reschedule(runningWorker: Boolean = false) = store.reschedule(runningWorker)
    override fun setEnabled(skillId: String, enabled: Boolean) {
        store.setEnabled(skillId, enabled)
        if (skills.value.any { it.id == skillId && it.trigger is SkillTrigger.AfterDigest }) requestPhoneDispatch()
    }
    override fun setSchedule(skillId: String, minutes: Int, weekdays: Set<Int>) = store.setSchedule(skillId, minutes, weekdays)
    override fun setPush(skillId: String, push: Boolean) {
        store.setPush(skillId, push)
        if (skills.value.any { it.id == skillId && it.trigger is SkillTrigger.AfterDigest }) requestPhoneDispatch()
    }
    val pushWindows get() = files.pushWindows
    fun setPushWindow(skillId: String, window: SkillPushWindow?) = runCatching {
        files.setPushWindow(skillId, window)
        requestPhoneDispatch()
    }
    fun saveMine(skill: Skill, prompt: String, window: SkillPushWindow?) =
        files.saveMine(skill, prompt, window).onSuccess {
            scope.launch { reschedule() }
            requestPhoneDispatch()
        }
    internal suspend fun dispatchPhoneNotifications() = phoneQueue.dispatch()
    suspend fun originalCard(id: Long): SkillCard? = dao.activeCard(id)?.originalFields()
    suspend fun editCardFields(id: Long, values: Map<String, FieldValue>) = try {
        dao.editCardFields(id, values)
        Result.success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        FailureNotes.record("skills/LocalSkillRepository.editCardFields", e)
        Result.failure(e)
    }
    override fun setPreset(skillId: String, presetId: String?) = store.setPreset(skillId, presetId)
    override fun prompt(skillId: String) = store.prompt(skillId)
    override fun defaultPrompt(skillId: String) = store.defaultPrompt(skillId)
    override fun savePrompt(skillId: String, text: String) = store.savePrompt(skillId, text)
    override fun resetPrompt(skillId: String) = store.resetPrompt(skillId)
    override fun copyAsMine(skillId: String) = store.copyAsMine(skillId)
    override fun saveMine(skill: Skill, prompt: String) = store.saveMine(skill, prompt).onSuccess { requestPhoneDispatch() }
    override fun deleteMine(skillId: String) {
        store.deleteMine(skillId)
        requestPhoneDispatch()
    }
    override fun deleteCard(id: Long) = store.deleteCard(id)
    override suspend fun draft(conversation: List<DraftTurn>) = store.draft(conversation)
    private fun requestPhoneDispatch() {
        try { wakePhoneQueue() }
        catch (e: Exception) { FailureNotes.record("skills/LocalSkillRepository.requestPhoneDispatch", e) }
    }
    private fun model(presetId: String?, call: suspend (LlmPreset,String,String,String) -> LlmReply, backup: (LlmPreset) -> Boolean = hasBackup): SkillModel {
        val (preset, key) = credentials(presetId)
        return object : SkillModel {
            override val ready = !(key.isBlank() && !preset.allowsEmptyKey() && !backup(preset))
            override suspend fun request(system: String,user: String): SkillReply {
                val reply = try { call(preset,key,system,user) }
                catch (e: LlmException) {
                    if (e.truncated || e.type == LlmError.Truncated) {
                        val hint = "模型输出没有写完。请缩小记录范围或减少要求，整天的原话可在“语音转写”里全选导出。"
                        throw SkillCallException("Truncated", hint, hint)
                    }
                    throw SkillCallException(e.type.name, e.type.human, e.detail)
                }
                // 先归还成功调用以记用量；坏 JSON 保留给共用解析器报格式错。
                val content = runCatching { org.json.JSONObject(reply.content.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()).toString() }.onFailure {
                    FailureNotes.record("skills/LocalSkillRepository.kt:84", it)
                }.getOrDefault(reply.content)
                return SkillReply(content,reply.promptTokens,reply.completionTokens,reply.cachedTokens)
            }
        }
    }
}
