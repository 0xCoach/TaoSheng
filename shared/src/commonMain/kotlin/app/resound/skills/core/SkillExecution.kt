package app.resound.skills.core

import app.resound.diagnostics.FailureNotes
import app.resound.skills.*
import app.resound.official.LedgerRun
import app.resound.official.RunAction
import app.resound.platform.NowMillis
import kotlinx.datetime.LocalDate
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 调用、用量和通知由平台提供；串行运行、重试、门槛和完成凭据在这里。 */
class SkillExecution(
 private val files: SkillDefinitionStore,
 private val dao: SkillRunStore,
 private val clock: NowMillis,
 private val models: (String?) -> SkillModel,
 private val hotwords: () -> List<String>,
 private val appName: () -> String,
 private val usage: suspend (String, SkillReply) -> Unit,
 private val push: suspend (SkillCard, Boolean) -> Unit,
 private val decorate: suspend (SkillCard) -> SkillCard,
 private val beforeWeeklyReview: suspend () -> Unit,
 private val running: (String,Boolean) -> Unit,
) {
 private val gate = Mutex()
 private val fingerprints = SkillInputFingerprint()
 private fun now() = clock.now()
    suspend fun runDue() {
        for (s in files.skills.value) if (s.trigger !is SkillTrigger.AfterDigest) isolated { runDays(s, SkillSchedule.DAILY) }
    }
    /** manual：用户点“现在整理”触发的，跳过最短间隔，整理完立刻出卡。 */
    suspend fun afterDigest(manual: Boolean = false) {
        for (s in files.skills.value) if (s.trigger is SkillTrigger.AfterDigest) isolated { runDays(s, SkillSchedule.AFTER, manual) }
    }
    /** “上次以来”的技能按事件发生日出卡：昨天下午的会凌晨才整理出来，先补跑昨天，卡片归昨天，再跑今天。 */
    private suspend fun runDays(s: Skill, kind: String, skipGap: Boolean = false) {
        val today = SkillSchedule.date(now())
        if (s.scope.range == SkillRange.SinceLastRun) {
            val last = dao.runsOf(s.id).lastOrNull { it.ok && it.kind != SkillSchedule.TRIAL && it.kind != SkillSchedule.EVENT_MANUAL }?.at
            if (last != null) dao.newEventStarts(last, now()).map(SkillSchedule::date).distinct().filter { it < today }.sorted()
                .forEach { day -> isolated { run(s.id, day, kind, skipGap = skipGap) } }
        }
        run(s.id, today, kind, skipGap = skipGap)
    }
    private suspend fun isolated(block: suspend () -> Unit) {
        try { block() } catch (e: CancellationException) { throw e } catch (caught: Exception) {
            FailureNotes.record("skills/core/SkillExecution.kt:43", caught)
            /* 单个技能失败不阻断后续技能。 */ }
    }
    suspend fun run(id: String, date: LocalDate, kind: String, promptOverride: String? = null, background: Boolean = false, canRetry: Boolean = true,
        skipGap: Boolean = false, sourceOverride: SkillSource? = null, skipGate: Boolean = false): SkillAttempt = gate.withLock {
        val skill = files.skills.value.find { it.id == id } ?: return@withLock SkillAttempt(SkillRunResult.Failed("技能不存在"))
        if (skill.origin == SkillOrigin.Core) return@withLock SkillAttempt(SkillRunResult.Nothing("请使用原来的整理或回顾设置"))
        var started = now(); val history = dao.runsOf(id)
        val auto = kind == SkillSchedule.DAILY || kind == SkillSchedule.AFTER
        val preview = kind == SkillSchedule.TRIAL
        SkillRunRules.skip(skill,date,kind,history,started,skipGap)?.let {
            return@withLock SkillAttempt(SkillRunResult.Nothing(it))
        }
        running(id, true)
        var sourceEvents = emptyList<app.resound.digest.core.MemoryEventData>()
        var tokens = 0L; var retryable = false; var gateDiscarded = 0
        var completedFingerprint: String? = null
        val runAttempt = try {
            // 每周回顾实际是内置 weekly 技能；通过共用入口覆盖自动、手动和试跑。
            if (id == "weekly") { beforeWeeklyReview(); started = now() }
            val result = try {
                val model = models(skill.presetId)
                if (!model.ready) SkillRunResult.Failed("还没填写大模型密钥") else {
                    // 每个归属日各记各的进度，别的日子的运行不算。
                    val since = history.lastOrNull { it.ok && it.kind != SkillSchedule.TRIAL && it.kind != SkillSchedule.EVENT_MANUAL && it.date == date.toEpochDay() }?.at
                    val fullSource = sourceOverride ?: SkillInputs.source(dao, skill, date, since, started)
                    sourceEvents = fullSource.events
                    val gateLines = SkillInputs.gateLines(fullSource.lines, skill.scope.speakers, fullSource.events)
                    // 卡 299：有门槛的“上次以来”技能（如会议纪要）按一段段对话过门槛，只把过了门槛的那几段交给模型；
                    // 一段都没过就不调模型。以前把这一小时所有零碎对话当成一整段判断，常常过了门槛、出了卡又被逐卡复核丢掉。
                    val gated = if (skipGate || sourceOverride != null || skill.gate == null || skill.scope.range != SkillRange.SinceLastRun) null
                        else SkillInputs.gatedSource(fullSource, skill.gate, skill.scope.speakers)
                    val source = gated?.source ?: fullSource
                    val gateFailure = if (skipGate) null else gated?.failure ?: SkillGateRules.failure(skill.gate, gateLines)
                    // 卡 299：“上次以来”没有新事件，自动运行不调模型
                    val nothingNew = auto && skill.scope.range == SkillRange.SinceLastRun && source.events.isEmpty()
                    // 卡 299：今天的卡已满，新内容又碰不到已有的卡（只能出新卡、出了也存不下），自动运行不调模型
                    val full = if (!auto || gateFailure != null || nothingNew) null else SkillInputs.fullFor(dao, skill, date, source)
                    val system = SkillPrompt.system(skill, promptOverride ?: files.prompt(id), date, appName())
                    val fingerprint = if (auto && !nothingNew && gateFailure == null && full == null) fingerprints.of(system,
                        SkillInputs.user(SkillInputs.prepare(dao, skill, date, started, source, existing = false), hotwords())) else null
                    if (gateFailure != null) SkillRunResult.Nothing(gateFailure)
                    else if (nothingNew) SkillRunResult.Nothing("没有新的事件")
                    else if (full != null) SkillRunResult.Nothing(full)
                    else if (fingerprint != null && fingerprints.unchanged(id, date, fingerprint)) SkillRunResult.Nothing("资料和上次一样，没有新内容")
                    else {
                        val input = SkillInputs.prepare(dao, skill, date, started, source)
                        if (skill.scope.speakers == SkillSpeakers.MeOnly && skill.scope.includeLines && input.lines.isEmpty()) {
                            SkillRunResult.Nothing(if (skill.id == "mood_diary") "今天没有明显的情绪表达" else "今天记录太少")
                        } else {
                            val generateCards: suspend () -> SkillRunResult = {
                                var parsed: SkillOutput.Parsed? = null
                                val ledgerRun = LedgerRun.skill(skill, RunAction.of(kind))
                                for (attempt in 0..1) {
                                    try {
                                        val reply = withContext(ledgerRun) { model.request(system, SkillInputs.user(input, hotwords())) }
                                        tokens += reply.promptTokens + reply.completionTokens
                                        withContext(NonCancellable) { usage(SkillSchedule.date(started).toString(), reply) }
                                        parsed = try { SkillOutput.parse(reply.content, skill, date, input, now(), manual = !auto) } catch (
                                            caught: SkillFormatException) {
                                                FailureNotes.record("skills/core/SkillExecution.kt:79", caught)
                                                throw SkillCallException("Format", "模型回复格式不对", "模型回复格式不对") }
                                        break
                                    } catch (e: SkillCallException) {
                                        if (e.kind != "Format" || attempt == 1) throw e
                                    }
                                }
                                val output = requireNotNull(parsed)
                                if (output.allInvalid) {
                                    val reason = "模型返回的卡片缺少必填内容或时间不正确，请检查卡片字段和提示词"
                                    throw SkillCallException("InvalidCards", reason, reason)
                                }
                                val cards = mutableListOf<SkillCard>()
                                var skippedReason = output.reason
                                val rows = output.rows.map { if (skill.gate == null) it else SkillCardTiming.complete(it, source.lines, source.events) }.filter { row ->
                                    if (sourceOverride != null && sourceOverride.events.none {
                                        val lastLineEnd = source.lines.filter { line ->
                                            line.startAt >= it.startAt && line.startAt <= it.endAt
                                        }.maxOfOrNull { line -> line.endAt } ?: it.endAt
                                        row.at >= it.startAt && row.at <= it.endAt &&
                                            (row.endAt ?: row.at) <= maxOf(it.endAt, lastLineEnd)
                                    }) {
                                        skippedReason = "整理出的内容超出会议事件范围"
                                        return@filter false
                                    }
                                    val reason = if (skipGate) null else SkillGateRules.cardFailure(skill.gate, gateLines, row.at, row.endAt)
                                    if (reason != null) {
                                        if (gateDiscarded == 0) skippedReason = reason
                                        gateDiscarded++
                                    }
                                    reason == null
                                }
                                if (preview) cards += rows.take(skill.maxCardsPerDay).map { decorate(it.card()) }
                                else {
                                    for (row in rows) {
                                        val saved = when (val merged = dao.mergeWithReason(row, skill.maxCardsPerDay, manual = !auto)) {
                                            SkillMergeResult.Deleted -> { skippedReason = "这天的卡你删过，自动运行跳过了"; continue }
                                            is SkillMergeResult.Full -> { skippedReason = "今天已经有 ${merged.count} 张，达到每天上限"; continue }
                                            is SkillMergeResult.Saved -> merged
                                        }
                                        val card = decorate(saved.row.card())
                                        cards.removeAll { it.id == saved.row.id }; cards += card
                                        if (auto && skill.push && saved.isNew) {
                                            try { push(card, saved.row.phoneNotificationPending) }
                                            catch (e: CancellationException) { throw e }
                                            catch (caught: Exception) {
                                                FailureNotes.record("skills/core/SkillExecution.kt:109", caught)
                                                /* 卡已保存；推送通道记录自己的错误，不重复生成。 */ }
                                        }
                                    }
                                }
                                completedFingerprint = fingerprint
                                if (cards.isEmpty()) SkillRunResult.Nothing(skippedReason) else SkillRunResult.Cards(cards)
                            }
                            generateCards()
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: SkillCallException) {
                retryable = canRetry && e.kind in setOf("Network", "Server", "RateLimit")
                SkillRunResult.Failed(if (e.detail != e.human) e.detail else when (e.kind) {
                    "Network", "Server" -> if (canRetry) "网络不通，稍后会再试" else "网络或服务器异常，已重试 2 次，请稍后再试"
                    "Format" -> "模型回复格式不对"
                    else -> e.human
                })
            } catch (caught: Exception) {
                FailureNotes.record("skills/core/SkillExecution.kt:125", caught)
                SkillRunResult.Failed("技能运行失败，请重试") }
            record(id, date, started, kind, result, tokens, retryable, gateDiscarded)
            if (id == "meeting" && !preview) {
                for (event in sourceEvents.filter { it.scene == "会议" }) {
                    dao.run(SkillRunData(skillId = "meeting:event:${event.id}", date = date.toEpochDay(),
                        at = started, ok = result !is SkillRunResult.Failed, tokens = 0,
                        kind = if (result is SkillRunResult.Nothing) "event_nothing" else "event_result",
                        result = SkillRunRules.resultText(result, gateDiscarded)))
                }
            }
            SkillAttempt(result, retryable)
        } catch (e: CancellationException) {
            // 被系统中断的已计费用量仍留痕；不会被当成成功的增量游标。
            withContext(NonCancellable) { record(id, date, started, kind, SkillRunResult.Failed(if (background) "系统暂停，等待后台重试" else "运行已中断"), tokens, true, gateDiscarded) }
            throw e
        } finally { running(id, false) }
        // 卡片和运行记录都处理完，才更新上次成功运行的资料。
        completedFingerprint?.let { fingerprints.remember(id, date, it) }
        runAttempt
    }
    private suspend fun record(id: String, date: LocalDate, at: Long, kind: String, result: SkillRunResult, tokens: Long, retryable: Boolean, gateDiscarded: Int = 0) {
        val text = SkillRunRules.resultText(result,gateDiscarded)
        dao.run(SkillRunData(skillId = id, date = date.toEpochDay(), at = at, ok = result !is SkillRunResult.Failed,
            result = text, tokens = tokens, kind = kind, retryable = retryable))
        dao.trimRuns(now() - 30L * 86_400_000L)
    }
}
data class SkillAttempt(val result: SkillRunResult,val retryable: Boolean = false)
data class SkillReply(val content: String,val promptTokens: Long,val completionTokens: Long, val cachedTokens: Long = 0)
interface SkillModel {
 val ready: Boolean
 suspend fun request(system: String,user: String): SkillReply
}
class SkillCallException(val kind: String,val human: String,val detail: String) : Exception(detail)
sealed interface SkillMergeResult {
 data class Saved(val row: SkillCardData,val isNew: Boolean) : SkillMergeResult
 data object Deleted : SkillMergeResult
 data class Full(val count: Int) : SkillMergeResult
}
interface SkillRunStore : SkillInputStore {
 suspend fun runsOf(id: String): List<SkillRunData>
 suspend fun newEventStarts(since: Long,until: Long): List<Long>
 suspend fun mergeWithReason(row: SkillCardData,max: Int,manual: Boolean): SkillMergeResult
 suspend fun run(row: SkillRunData)
 suspend fun trimRuns(before: Long)
}
