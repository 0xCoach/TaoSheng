package app.resound.digest

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.data.saveDigest
import app.resound.importer.refreshImportDates
import app.resound.digest.core.DigestOutcome
import app.resound.diagnostics.FailureNotes
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

import app.resound.digest.core.DigestEvidence
import android.content.Context
import app.resound.appName
import app.resound.data.DigestCandidate
import app.resound.data.MemoryDao
import app.resound.data.MemoryEventEntity
import app.resound.data.TranscriptLineEntity
import app.resound.data.PendingDigest
import app.resound.data.SegmentPlayback
import app.resound.official.OfficialFeature
import app.resound.official.OfficialLlmRequest
import app.resound.official.BillingTask
import app.resound.official.LedgerRun
import app.resound.official.RunAction
import app.resound.official.OfficialError
import app.resound.official.strategy.FeatureAttempt
import app.resound.official.strategy.FeatureStrategy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import org.json.JSONArray
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId



/**
 * 把已转写的句子整理成事件。按“段落”处理：相邻两句间隔超过停顿时长（默认 [GAP_MS]，可在设置里调）就算另一段；
 * 一段要等最后一句过去停顿时长、且这段时间附近没有还没转写完的录音，才算说完了，才整理，避免一件事被切成两半。
 * 一直在说、段落迟迟不结束时，超过最长等待（默认 [LONG_MS]）就先在已过去停顿时长的部分里挑最长的停顿切开，整理前半截。
 * 格式错误先拆小重试；不能再拆的小批连续 [MAX_FORMAT_FAILURES] 次失败才放弃（标为已整理、不出事件），避免反复花钱。
 */
class DigestRunner(
    context: Context,
    private val dao: MemoryDao,
    private val client: LlmClient,
    private val settings: AndroidDigestSettings,
    private val template: () -> String,
    private val networkAllowed: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val readKey: () -> String = settings::readKey,
    private val hotwords: () -> List<String> = { emptyList() },
    /** 参数为 true 表示用户点了“现在整理”。 */
    private val afterDigest: suspend (Boolean) -> Unit = {},
    private val isMedia: suspend (Long, Long) -> Boolean = { _, _ -> false },
    private val unseparated: suspend (List<Long>) -> List<Long> = { emptyList() },
    /** 片段编号 → 手机麦克风片段的外放毫秒数快照；空表示无外放资料（生产装配 [app.resound.data.TranscribeDao.playbackMillis]）。 */
    private val playbackMillis: suspend (List<Long>) -> List<SegmentPlayback> = { emptyList() },
    private val thingExtraction: app.resound.things.DigestThingExtraction? = null,
    request: (suspend (LlmPreset, String, String, String) -> LlmReply)? = null,
    private val situation: app.resound.context.SituationLookup? = null,
    private val marks: suspend (Long, Long) -> List<app.resound.marks.MarkRow> = { _, _ -> emptyList() },
    /** 合并提示词；空表示相邻碎事件只机械拼接，不请模型重写 */
    private val mergeTemplate: () -> String = { "" },
    /** 这一轮先不整理的句子编号（点数到账后还没决定补不补的旧原话）。第二个参数：这一轮会不会用官方点数 */
    private val parked: suspend (List<LineTiming>, Boolean) -> Set<Long> = { _, _ -> emptySet() },
) {
    private val diagnostics = app.resound.diagnostics.LlmDiagnostics(context)
    private val responseTraces = mutableMapOf<String, app.resound.diagnostics.LlmResponseTrace>()
    private val appContext = context.applicationContext
    private val appName = context.appName

    private val prefs = context.getSharedPreferences("digest-state", Context.MODE_PRIVATE)
    private val gate = Mutex()
    private val customRequest = request
    private val request = request ?: settings.digestRequest(client)
    private val journal = DigestJournal(prefs, dao, now)
    private var consent: String? = null
    private val actualModels = mutableMapOf<String, String>()
    private val _running = MutableStateFlow(false)
    val running = _running.asStateFlow()
    private val _progress = MutableStateFlow(DigestProgress())
    val progress = _progress.asStateFlow()
    // 旧版把“N 句等待转写、声纹或对话结束后整理”当错误存着，升级后不再显示
    private val _last = MutableStateFlow(prefs.getLong("lastRunAt", 0).takeIf { it > 0 } to
        prefs.getString("lastError", null)?.takeUnless { it.contains("等待转写、声纹或对话结束") })
    val last = _last.asStateFlow()

    /** 兼容旧调用的单次 force；生产流水线用 run 的显式参数，避免自动任务消费手动意图。 */
    @Volatile var forceOnce = false

    /** true 表示有暂时性错误，希望稍后重试；保留已有调用语义。 */
    suspend fun run(force: Boolean? = null, manual: Boolean = false): Boolean =
        runOutcome(force, manual) is DigestOutcome.Retryable

    /** 取消始终抛出，不把取消包装成正常返回，更不能发布成功。 */
    internal suspend fun runOutcome(
        force: Boolean? = null,
        manual: Boolean = false,
        onIntervalDeferred: (() -> Unit)? = null,
    ): DigestOutcome {
        if (!gate.tryLock()) return DigestOutcome.NothingToDo
        var madeEvents = false
        val forceNow = force ?: forceOnce.also { forceOnce = false }
        _progress.value = DigestProgress(startedAt = elapsed())
        _running.value = true
        probe = null
        try {
            val preset = settings.preset
            consent = if (manual) currentCoroutineContext()[DigestRetryConsent]?.id ?: java.util.UUID.randomUUID().toString() else null
            val restoring = journal.restore()
            val (held, retries, recent) = journal.holds(consent, release = official(preset))
            val mayWait = onIntervalDeferred != null && !forceNow && !manual && settings.timing.mode.value == DigestMode.Interval
            val plan = plan(preset, forceNow, mayWait, held, retries, recent, restoring)
            val chunks = plan.chunks
            if (plan.deferred && chunks.isEmpty()) onIntervalDeferred?.invoke()
            _progress.value = _progress.value.copy(total = chunks.sumOf { it.size }, batches = chunks.size)
            val key = lazy {
                synchronized(settings.providers.guard) {
                    if (settings.preset == preset) readKey() else settings.providers.readKey(preset.id)
                }
            }
            if (chunks.isEmpty() && !plan.hasLines && key.value.isBlank() && !settings.canUseWithoutKey(preset) && !settings.failover.hasBackup(preset))
                return needsUser("还没填写大模型密钥", null)
            val result = withContext(LedgerRun(LedgerRun.newId(), null, if (manual) RunAction.Manual else RunAction.Auto)) {
                runBatches(plan, preset, key) { madeEvents = true }
            }
            currentCoroutineContext().ensureActive()
            if (result == DigestOutcome.Done || result == DigestOutcome.NothingToDo) {
                plan.limitFailure?.let { return needsUser(it.message.orEmpty()) }
                if (restoring.isNotEmpty()) return retryLocal(LOCAL_RETRY)
                if (plan.hasHeld) {
                    if (chunks.isEmpty() && plan.hasRecent) return needsUser(UNKNOWN)
                    record(now(), UNKNOWN)
                    return result
                }
            }
            if (result == DigestOutcome.Done || (result == DigestOutcome.NothingToDo && !plan.deferred)) record(now(), null)
            return result
        } catch (e: CancellationException) { throw e }
        catch (e: LlmInputLimitException) { return needsUser(e.message.orEmpty()) }
        catch (e: DigestBatchLimitException) { return needsUser(e.message.orEmpty()) }
        catch (e: Exception) {
            FailureNotes.record("digest/读取恢复状态", e)
            return retryLocal(LOCAL_RETRY)
        } finally {
            _progress.value = _progress.value.copy(finishedAt = elapsed())
            _running.value = false
            gate.unlock()
            if (madeEvents) {
                app.resound.PipelineProgress.stage(app.resound.PipelineProgress.Stage.Skills)
                try { afterDigest(manual) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* 技能调度失败不影响已完成的整理。 */ }
            }
        }
    }

    private fun needsUser(reason: String, at: Long? = now()): DigestOutcome.NeedsUser {
        record(at, reason)
        return DigestOutcome.NeedsUser(reason)
    }

    private fun official(preset: LlmPreset) = preset.id == OfficialLlmProvider.ID || settings.failover.expected(preset).id == OfficialLlmProvider.ID
    /** 计划与正文分离。离开 plan 后只保留每批行号，等待网络时不持有整轮原话。 */
    private class Plan(
        val chunks: List<LongArray>, val replayCount: Int, val hasLines: Boolean, val hasHeld: Boolean, val hasRecent: Boolean,
        val deferred: Boolean, val limitFailure: DigestBatchLimitException?,
    )

    private fun List<LineTiming>.lineIds() = LongArray(size) { this[it].id }

    private suspend fun plan(
        preset: LlmPreset, force: Boolean, mayWait: Boolean, held: Set<Long>, retries: List<List<Long>>,
        recent: Set<Long>, restoring: Set<Long>,
    ): Plan {
        val lines = dao.digestCandidates()
        val skipped = parked(lines, official(preset))
        val splits = prefs.all.filterKeys { it.startsWith("split-batch-v2:") }
        val pending = dao.pendingDigests()
        // 只为待核对的少量行号建集合，避免积压时为所有句子构造多份映射。
        val needed = mutableSetOf<Long>()
        splits.values.forEach { if (it is Long) needed.add(kotlin.math.abs(it)) }
        pending.forEach { needed.addAll(it.ids()) }
        val active = mutableSetOf<Long>()
        if (needed.isNotEmpty()) for (line in lines) if (line.id in needed) active.add(line.id)
        val stale = splits.filterValues { (it as? Long)?.let { id -> kotlin.math.abs(id) } !in active }
        if (stale.isNotEmpty()) prefs.edit().also { editor -> stale.keys.forEach(editor::remove) }.apply()
        val chunks = verifiedPendingChunks(preset, active, pending)
        val replayCount = chunks.size
        val reserved = mutableSetOf<Long>()
        for (chunk in chunks) for (id in chunk) reserved.add(id)
        val resume = journal.tasks().values + retries
        val resumeIds = resume.flatten().toHashSet()
        val byId = mutableMapOf<Long, DigestCandidate>()
        // 改时间后仍挂在旧事件上的原话只重算日期，和新原话分别提交。
        val daily = null to false
        fun source(line: DigestCandidate) = if (line.originId == null) daily else line.originId to line.dateReview
        val groups = linkedMapOf<Pair<Long?, Boolean>, MutableList<DigestCandidate>>()
        val excluded = held.isNotEmpty() || restoring.isNotEmpty() || skipped.isNotEmpty() || reserved.isNotEmpty()
        for (line in lines) {
            if (excluded && (line.id in held || line.id in restoring || line.id in skipped || line.id in reserved)) continue
            if (resumeIds.isNotEmpty() && line.id in resumeIds) byId[line.id] = line
            else groups.getOrPut(source(line)) { mutableListOf() }.add(line)
        }
        // 恢复时保持原批次、顺序和任务编号。未决请求仍由原凭据保护。
        for (ids in resume) {
            for (group in ids.mapNotNull(byId::remove).groupBy(::source).values) chunks.add(group.lineIds())
        }
        var limitFailure: DigestBatchLimitException? = null
        var deferred = false
        for ((origin, group) in groups) {
            try {
                if (appendReadyChunks(chunks, group, force, preset, origin.first, mayWait)) deferred = true
            } catch (e: DigestBatchLimitException) {
                limitFailure = e
            }
        }
        return Plan(chunks, replayCount, lines.isNotEmpty(), held.isNotEmpty() && lines.any { it.id in held },
            recent.isNotEmpty() && lines.any { it.id in recent }, deferred, limitFailure)
    }

    private suspend fun <T : LineTiming> batches(lines: List<T>, preset: LlmPreset, actual: LlmPreset,
        attempt: FeatureAttempt, length: (T) -> Int): List<List<T>> {
        val actualOfficial = actual.id == OfficialLlmProvider.ID
        val maxLines = if (actualOfficial) attempt.param("maxBatchLines", DigestBatches.OFFICIAL_MAX_LINES) else DigestBatches.MAX_LINES
        val officialChars = attempt.param("maxBatchChars", DigestBatches.OFFICIAL_MAX_CHARS)
        val maxChars = if (actualOfficial && actual.id == preset.id) officialChars else {
            val primary = settings.batchBudget.current(preset, settings.deepThinking.value)
            val budget = if (actual.id == preset.id) primary else minOf(primary, settings.batchBudget.current(actual, settings.deepThinking.value))
            if (actualOfficial) minOf(budget, officialChars) else budget
        }
        return DigestBatches.batchesByLength(lines, maxChars, maxLines, { it.startAt }, length)
    }
    private fun retryLocal(reason: String): DigestOutcome.Retryable {
        record(now(), reason)
        return DigestOutcome.Retryable(reason)
    }

    private suspend fun verifiedPendingChunks(
        preset: LlmPreset, activeIds: Set<Long>, rows: List<PendingDigest>,
    ): MutableList<LongArray> {
        val chunks = mutableListOf<LongArray>()
        for (pending in rows) {
            val source = dao.refreshLines(pending.ids())
            // 保留短路顺序：来源不完整时不再查主题或核对模型。
            if (source.size == pending.ids().size && dao.singleOrigin(source) &&
                (source.all { it.id in activeIds } || dao.segmentOrigins(listOf(source.first().segmentId)).single().originId == null) &&
                dao.topicLineCount(pending.ids()) == 0 && matches(pending, source, preset))
                chunks += source.lineIds()
            else dao.removePendingDigest(pending.id)
        }
        return chunks
    }

    private suspend fun appendReadyChunks(
        chunks: MutableList<LongArray>,
        undigested: List<DigestCandidate>,
        force: Boolean,
        preset: LlmPreset,
        origin: Long?,
        mayWait: Boolean,
    ): Boolean {
        val windows = windows(origin)
        val gap = gapMillis()
        val readySessions = DigestBatches.sessions(undigested, gap, { it.startAt }, { it.endAt }).map { session ->
            if (windows.closed(session, force, gap)) session
            else session.take(windows.settledPrefixSize(session, gap, settings.maxWaitMinutes.value * 60_000L))
        }
        val actual = settings.failover.expected(preset)
        val attempt = FeatureStrategy().resolve("digest", actual)
        suspend fun append(ready: List<DigestCandidate>) {
            for (batch in batches(ready, preset, actual, attempt) { it.textLength }) chunks.add(batch.lineIds())
        }
        if (!official(preset)) {
            for (ready in readySessions) append(ready)
            return false
        }
        // 每次请求都带同样一大段说明，零碎原话单独发最不划算：先攒着，到点再把相邻的小段合成一次发。
        if (mayWait && DigestBatches.tooFewByLength(readySessions.flatten(), now(), { it.endAt }) { it.textLength }) return true
        val zone = ZoneId.systemDefault()
        val merged = DigestBatches.mergeSmallByLength(readySessions, attempt.param("maxBatchLines", DigestBatches.OFFICIAL_MAX_LINES),
            attempt.param("maxBatchChars", DigestBatches.OFFICIAL_MAX_CHARS),
            { Instant.ofEpochMilli(it.startAt).atZone(zone).toLocalDate() }) { it.textLength }
        for (ready in merged) append(ready)
        return false
    }

    private suspend fun runBatches(plan: Plan, preset: LlmPreset,
                                   credentials: Lazy<String>, onEvents: () -> Unit): DigestOutcome {
        val chunks = plan.chunks
        var batchFailure: DigestOutcome? = null
        for ((index, chunk) in chunks.withIndex()) {
            // 已核对的本地回复排在最前，断网也能提交。其余批次在联网前不读正文。
            val replay = index < plan.replayCount
            val key = if (replay) "" else credentials.value
            if (!replay && key.isBlank() && !settings.canUseWithoutKey(preset) && !settings.failover.hasBackup(preset))
                return needsUser("还没填写大模型密钥", null)
            if (!replay && !networkAllowed()) {
                record(now(), "等待网络")
                return DigestOutcome.Retryable("等待网络")
            }
            val ids = chunk.asList()
            val refreshed = dao.refreshLines(ids)
            if (refreshed.size != chunk.size || refreshed.any { it.digestedAt != null } || !dao.singleOrigin(refreshed) ||
                dao.topicLineCount(ids) != 0) continue
            if (replay && cached(refreshed, preset) == null) continue
            _progress.value = _progress.value.copy(batch = index + 1, batchStartedAt = elapsed(), reasoningChars = 0, contentChars = 0)
            val error = try {
                digest(refreshed, preset, key, onEvents)
            } catch (e: BatchInterrupted) {
                journal.parkActive()
                if (batchFailure == null || e.result is DigestOutcome.Retryable) batchFailure = e.result
                continue
            }
            when (error) {
                null -> _progress.value = _progress.value.copy(done = _progress.value.done + chunk.size)
                LlmError.Auth, LlmError.Quota, LlmError.OfficialNeedsUser -> return needsUser(failureDetail ?: error.human)
                else -> {
                    val reason = failureDetail ?: error.human
                    record(now(), reason)
                    return if (retryFailure) DigestOutcome.Retryable(reason) else DigestOutcome.NeedsUser(reason)
                }
            }
        }
        when (val failure = batchFailure) {
            is DigestOutcome.NeedsUser -> return needsUser(failure.reason)
            is DigestOutcome.Retryable -> return retryLocal(failure.reason)
            else -> Unit
        }
        return if (chunks.isEmpty()) DigestOutcome.NothingToDo else DigestOutcome.Done
    }

    internal suspend fun withIdle(block: suspend () -> Unit) { gate.lock(); try { block() } finally { gate.unlock() } }

    private var failureDetail: String? = null

    /** 给界面看的失败原因：第一行结论，第二行是服务的原话。只存在本机的状态里，问题反馈不导出。 */
    private fun reason(e: LlmException, preset: LlmPreset): String = explain(e, preset.id == OfficialLlmProvider.ID)
    private var retryFailure = true

    private fun hash(value: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun identity(lines: List<TranscriptLineEntity>): String {
        // 后台认人补齐的字段不应让已收到的整理回复失效；人工编辑仍参与校验。
        val source = lines.map {
            if (!it.speakerManual && (it.speakerPersonId != null || it.speakerScore != null))
                it.copy(speakerName = null, speakerScore = null, speakerPersonId = null) else it
        }
        return "batch-v2:" + hash(JSONArray(source.map { it.toString() }).toString())
    }

    private fun matches(row: PendingDigest, lines: List<TranscriptLineEntity>, primary: LlmPreset): Boolean {
        if (row.id.startsWith("batch-v2:")) return row.id == identity(lines) ||
            row.id == "batch-v2:" + hash(JSONArray(lines.map { it.toString() }).toString())
        val presets = (settings.presets + primary).distinct()
        return presets.any { row.id == hash(it.toString() + JSONArray(lines.map { line -> line.toString() })) }
    }
    private suspend fun cached(lines: List<TranscriptLineEntity>, primary: LlmPreset, batchId: String = identity(lines)): PendingDigest? =
        dao.pendingDigest(batchId) ?: dao.pendingDigests().firstOrNull { it.ids() == lines.map { l -> l.id } && matches(it, lines, primary) }

    private class BatchInterrupted(val result: DigestOutcome) : Exception()

    /** 排队或切换服务期间原话被删：不再外发旧内容，剩下的原话下一轮重新成批。 */
    private class SourceDeleted : Exception()
    private suspend fun present(lines: List<TranscriptLineEntity>) = dao.refreshLines(lines.map { it.id }).size == lines.size

    private class ResizeBatch(val parts: List<List<TranscriptLineEntity>>, val actual: LlmPreset) : Exception()

    /** 整理一块；成功返回 null，否则返回错误类型 */
    private suspend fun digest(lines: List<TranscriptLineEntity>, preset: LlmPreset, key: String, onEvents: () -> Unit,
        task: FeatureStrategy = FeatureStrategy(), preferred: LlmPreset? = null, taskId: String? = null): LlmError? {
        failureDetail = null
        retryFailure = true
        // 拆批后的后半批可能等了很久，开始前再核对一次。
        if (!present(lines)) return null
        val batchId = identity(lines)
        val billingTask = taskId ?: journal.taskOf(lines.map { it.id })
        var storedId = batchId
        var usedPreset = preset
        var requested = false
        var stage = "准备批次"
        var receivedRow: PendingDigest? = null
        var sourcePresent = true

        suspend fun finishSkippedBatch() {
            dao.markDigested(lines.map { it.id }, now())
            diagnostics.abandoned(lines.size, now())
            clearFailures(lines.first().id)
        }

        suspend fun handleRequestFailure(e: LlmException): LlmError? {
            // 已存的回复本身解析不了时，重试同一份内容永远不会成功：丢掉它，按格式错误重新请求或拆批。
            // 其余阶段（如合并事件时网络失败）保留已存回复，下次直接用，不重复请求模型。
            if (receivedRow != null && stage != "解析回复") {
                FailureNotes.record("digest/$stage/${batchId.takeLast(12)}", e)
                return localFailure(storedId, lines)
            }
            diagnostics.error(e.type, now())
            if (e.type == LlmError.Format) runCatching {
                DigestHealthLog.record(appContext, actualModels[storedId] ?: usedPreset.model, app.resound.digest.core.DigestHealth.formatFailure())
            }
            failureDetail = reason(e, usedPreset)
            // 这一批还在处理或重试太密：只让它等下一轮，后面的批次照常整理。
            if (e.officialError == OfficialError.Concurrency) throw BatchInterrupted(DigestOutcome.Retryable(e.detail))
            if (e.type == LlmError.Format) settings.batchBudget.failed(usedPreset, shrink = false)
            if (e.type in setOf(LlmError.Format, LlmError.TooSlow, LlmError.Truncated)) {
                dao.removePendingDigest(storedId)
                actualModels.remove(storedId)
                val truncated = e.truncated || e.type == LlmError.Truncated
                splitForRetry(lines, if (truncated) 2 else MIN_SPLIT_LINES)?.let { (first, second) ->
                    if (truncated || e.type == LlmError.Format) check(prefs.edit()
                        .putLong("split-$batchId", if (truncated) -lines.first().id else lines.first().id).commit())
                    // 同一轮按时间处理两半，各自沿用原来的 identity、缓存及在途标记；大批不累计失败。
                    return digestParts(listOf(first, second), billingTask, preset, key, onEvents)
                }
            }
            if (e.rejected) {
                when (configAccepts(preset, key)) {
                    null -> return e.type
                    false -> {
                        failureDetail = ServiceReply.withReason("大模型拒收了整理请求，请到设置里点“检测”检查模型配置", e.received)
                        retryFailure = false
                        return e.type
                    }
                    true -> Unit
                }
                // 配置没问题，是这批内容被拒：切小重试，最后只跳过被拒的几句，后面的批次照常整理。
                dao.removePendingDigest(storedId)
                actualModels.remove(storedId)
                splitForRetry(lines, MIN_REJECT_SPLIT_LINES)?.let { (first, second) ->
                    return digestParts(listOf(first, second), billingTask, preset, key, onEvents)
                }
                finishSkippedBatch()
                failureDetail = null
                return null
            }
            val cutOff = usedPreset.id == OfficialLlmProvider.ID && (e.truncated || e.type == LlmError.Truncated)
            return if ((e.type == LlmError.Format || cutOff) && failed(lines.first().id) >= MAX_FORMAT_FAILURES) {
                // 这段连续几次都整理不出来：放弃，原话仍在“原话”页
                finishSkippedBatch()
                null
            } else e.type
        }

        return try {
            // 当前轮后续批次也读取最新预算；已经付费并缓存的结果必须直接重放。
            val cached = cached(lines, preset, batchId)
            receivedRow = cached
            if (cached == null && prefs.contains("split-$batchId")) {
                val minLines = if (prefs.getLong("split-$batchId", 0) < 0) 2 else MIN_SPLIT_LINES
                splitForRetry(lines, minLines)?.let { (left, right) ->
                    return digestParts(listOf(left, right), billingTask, preset, key, onEvents)
                }
            }
            val indexed = lines
            val imported = dao.segmentOrigins(listOf(lines.first().segmentId)).singleOrNull()?.originId != null
            if (imported && lines.any { it.eventId == null }) return null
            val refreshing = imported
            val oldEvents = if (refreshing) lines.mapNotNull { it.eventId }.toSet() else emptySet()
            val unfinished = dao.unfinishedForDigest().filterNot { it.eventId in oldEvents }
            val candidates = unfinished.map { it.id }.toSet()
            var thingBatch = if (refreshing) null else thingExtraction?.prepare(indexed)
            val thingTask = thingBatch?.let { FeatureStrategy() }
            var requireEvidence = false
            var digestAttempt: FeatureAttempt? = null
            var thingAttempt: FeatureAttempt? = null
            storedId = cached?.id ?: batchId
            suspend fun requestDigest(): PendingDigest? {
                val batch = settings.failover.DigestBatch(preset, lines.size)
                val settingsAllowContext = settings.includeSituation.value
                val segmentIds = lines.map { it.segmentId }.distinct()
                val contextInputs = mutableMapOf<Boolean, Pair<SituationPrompt, String>>()
                val received = try {
                    val adaptiveRequest: suspend (LlmPreset, String, String, String) -> LlmReply = { p, secret, a, b ->
                        val attempt = checkNotNull(digestAttempt)
                        if (!present(lines)) throw SourceDeleted()
                        stage = "写请求凭据"
                        val ids = lines.joinToString(",") { it.id.toString() }
                        journal.start(batchId, ids, consent, billingTask, p.id == OfficialLlmProvider.ID)
                        stage = "等待回复"
                        usedPreset = p; requested = true
                        var thinkingChars = 0
                        _progress.value = _progress.value.copy(reasoningChars = 0, contentChars = 0)
                        try {
                            val reply = kotlinx.coroutines.withContext(app.resound.net.LlmReceiveProgress { reasoning, content ->
                                thinkingChars = reasoning
                                _progress.value = _progress.value.copy(reasoningChars = reasoning, contentChars = content)
                            }) {
                                attempt.request {
                                    val thing = thingAttempt
                                    kotlinx.coroutines.withContext(OfficialLlmRequest(OfficialFeature.Digest, attempt.deterministicDigest) + BillingTask(billingTask)) {
                                        suspend fun persist(raw: LlmReply) {
                                            batch.received = true
                                            stage = "暂存回复"
                                            val row = PendingDigest(batchId, ids, (if (requireEvidence) EVIDENCE_PREFIX else "") + raw.content,
                                                LocalDate.now().toString(), raw.promptTokens, raw.completionTokens, thingBatch?.revision,
                                                attempt.strategyLabel)
                                            receivedRow = row
                                            sourcePresent = withContext(NonCancellable) { journal.receive(row, raw.cachedTokens) }
                                        }
                                        suspend fun receive(): LlmReply = customRequest?.invoke(p, secret, a, b)?.also { persist(it) }
                                            ?: client.chatJson(p, secret, a, b, settings.deepThinking.value, ::persist)
                                        if (thing == null) receive() else thing.request(attachStrategy = false) { receive() }
                                    }
                                }
                            }
                            thinkingChars = maxOf(thinkingChars, reply.reasoningChars)
                            settings.slowStreak.result(p, false)
                            reply
                        } catch (e: LlmException) {
                            batch.failed(e, p.id == OfficialLlmProvider.ID)
                            settings.batchBudget.failed(p, e.type == LlmError.TooSlow)
                            val hint = settings.slowStreak.result(p, e.type == LlmError.TooSlow)
                            // 只换展示文案，保留 silent 等分类字段，失败切换照原错误判断。
                            if (hint != null) throw LlmException(e.type, e.status, hint, e.usage, e.truncated,
                                silent = e.silent, officialError = e.officialError, diagnosis = e.diagnosis, received = e.received)
                            throw e
                        } finally {
                            if (thinkingChars > 0) settings.batchBudget.observedThinking(p, settings.deepThinking.value)
                        }
                    }
                    kotlinx.coroutines.withContext(LlmSplitsOnSlow + OfficialLlmRequest(OfficialFeature.Digest)) {
                        settings.failover.chatPrepared("整理", preset, key, preferred, batch = batch, failedUsage = { usage ->
                            dao.addUsage(LocalDate.now().toString(), usage.promptTokens, usage.completionTokens, app.resound.usage.UsagePurpose.Digest, usage.cachedTokens)
                        }, prepare = { p ->
                            val attempt = task.resolve("digest", p)
                            // 主模型刚缩小的预算只约束后续批次。备用必须能接下原批，不能拆掉未决凭据。
                            val resized = batches(lines, if (batch.unresolved == null) preset else p, p, attempt) { it.text.length }
                            if (resized.size > 1 && batch.unresolved != null) throw DigestBatchNeedsSplit()
                            if (resized.size > 1) throw ResizeBatch(resized, p)
                            digestAttempt = attempt
                            thingAttempt = thingTask?.resolve("things", p)
                            val enabled = attempt.includeContext(settingsAllowContext)
                            val (contextPrompt, user) = contextInputs.getOrPut(enabled) {
                                val recordings = playbackMillis(segmentIds)
                                val situationPrompt = SituationPrompt(enabled, situation,
                                    recordings.associate { it.id to it.playbackMillis }, marks, recordings)
                                val (text, _) = situationPrompt.transcript(lines, unseparated = unseparated(segmentIds).toSet())
                                val ignored = dao.ignoredForDigest(now() - 60L * 86_400_000)
                                val input = DigestPrompt.withTodoContext(DigestPrompt.withHotwords(text, hotwords()), unfinished, ignored)
                                situationPrompt to ((thingBatch?.input?.let {
                                    BuiltinPromptTemplates.render("digest.things_user_separator", "THINGS_DATA" to it)
                                } ?: "") + input)
                            }
                            val today = if (imported) Instant.ofEpochMilli(lines.first().startAt)
                                .atZone(ZoneId.systemDefault()).toLocalDate() else LocalDate.now()
                            val prompt = attempt.prompt(template, today.toString()) {
                                app.resound.digest.core.DigestPrompt.withUserRules(it, settings.userRules.value)
                            }
                            requireEvidence = DigestEvidence.required(prompt)
                            val thingSystem = thingAttempt?.let { "\n\n${thingExtraction!!.system(it)}" }.orEmpty()
                            contextPrompt.system(DigestPrompt.system(prompt, today, appName)) + thingSystem to user
                        }, request = adaptiveRequest)
                    }.also { actualModels[batchId] = it.actualModel ?: usedPreset.model
                        it.diagnostics?.let { trace -> responseTraces[batchId] = trace } }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    // 原话已全部删除：未决凭据没有可保护的内容，不再提示用户重试。
                    if (e is SourceDeleted && dao.refreshLines(lines.map { it.id }).isEmpty()) { journal.clearActive(); throw e }
                    if (!batch.received) batch.unresolved?.let {
                        FailureNotes.record("digest/等待回复/${batchId.takeLast(12)}", it)
                        if (batch.needsConsent) throw BatchInterrupted(DigestOutcome.NeedsUser(UNKNOWN))
                        journal.clearActive()
                        throw BatchInterrupted(DigestOutcome.Retryable(reason(it, usedPreset)))
                    }
                    if (requested && (e is LlmException || e is LlmInputLimitException || e is ResizeBatch || e is SourceDeleted)) {
                        val splitting = e is LlmException && e.type == LlmError.TooSlow && !batch.received
                        journal.clearActive(splitFirstLine = if (splitting) lines.first().id else null)
                    }
                    throw e
                }
                stage = "清请求凭据"
                journal.clearActive()
                if (!sourcePresent) { responseTraces.remove(batchId); actualModels.remove(batchId); return null }
                stage = "解析回复"
                thingAttempt?.let { thingExtraction!!.report(it, received.content) }
                return checkNotNull(receivedRow)
            }
            val stored = cached ?: requestDigest() ?: return null
            stage = "解析回复"
            // 用户关停/重新开启寻物后，不能把旧响应冒充新一轮提取。
            thingBatch = stored.thingRevision?.let { revision -> thingBatch?.copy(revision = revision) }
            requireEvidence = stored.content.startsWith(EVIDENCE_PREFIX)
            val reply = LlmReply(stored.content.removePrefix(EVIDENCE_PREFIX), stored.promptTokens, stored.completionTokens)
            val trace = responseTraces.remove(batchId) ?: runCatching {
                diagnostics.start("整理（缓存解析）", preset.copy(name = "暂无（历史缓存）", model = "暂无")).also { it.content(reply.content) }
            }.getOrNull()
            val hiddenSpeakers = if (requireEvidence) unseparated(indexed.map { it.segmentId }.distinct()).toSet() else emptySet()
            fun parse(): Pair<String, Pair<List<DigestPrompt.ParsedEvent>, List<DigestPrompt.ParsedItem>>> {
                val content = try { promptResult { app.resound.digest.core.normalizedDigest(reply.content) } }
                catch (e: LlmException) {
                    trace?.parsed(empty = reply.content.isBlank(), error = e.type)
                    throw e
                }
                return content to DigestPrompt.parse(content, indexed, unseparated = hiddenSpeakers, diagnostics = trace, requireEvidence = requireEvidence)
            }
            val (content, parsed) = try {
                digestAttempt?.parse(reply.content, { it.second.first.isEmpty() && it.second.second.isEmpty() }, ::parse) ?: parse()
            } catch (e: LlmException) { throw LlmException(e.type, e.status, e.detail, truncated = e.truncated, received = reply.content) }
            stage = "合并事件"
            val (events, items) = coalesceWithStrategy(parsed, settings, preset, key, dao, mergeTemplate, appName,
                { cached == null && networkAllowed() }, requireEvidence, stored.strategy) { _, actual, secret, system, user ->
                kotlinx.coroutines.withContext(OfficialLlmRequest(OfficialFeature.Digest)) {
                    request(actual, secret, system, user)
                }
            }
            val model = actualModels[storedId] ?: usedPreset.model
            // 整理体检：只记结构计数，换模型、换提示词后哪里坏了一眼可见
            runCatching {
                DigestHealthLog.record(appContext, model, app.resound.digest.core.DigestHealth.measure(
                    content, indexed.size, events.map { it.startAt to it.endAt }, items.count { it.category == "待办" }))
            }.onFailure { app.resound.diagnostics.FailureNotes.record("digest/DigestRunner.kt:health", it) }
            stage = "写事件和待办"
            val at = now()
            val save: suspend () -> Unit = { dao.transaction {
                if (refreshing) dao.refreshImportDates(lines, items, at)
                else dao.saveDigest(
                    events = events.mapIndexed { eventIndex, e ->
                        MemoryEventEntity(
                            startAt = e.startAt, endAt = e.endAt, scene = if (items.none { it.eventIndex == eventIndex && it.category in setOf("待办", "约定") } && isMedia(e.startAt, e.endAt)) "媒体" else e.scene, title = e.title, summary = e.summary,
                            pointsJson = JSONArray(e.points).toString(), peopleJson = JSONArray(e.people).toString(),
                            place = e.place, emotion = e.emotion, intensity = e.intensity, important = e.important,
                            createdAt = at, model = model, strategy = e.strategy,
                        ) to e.lineIds
                    },
                    items = { ids ->
                        items.map { i ->
                            i.pendingEntity(ids[i.eventIndex], at)
                        }
                    },
                    allLineIds = lines.map { it.id },
                    at = at,
                    doneHints = DigestPrompt.doneHints(content, indexed, candidates),
                    hintCandidates = candidates,
                )
                stage = "清已存回复"
                dao.removePendingDigest(storedId)
                stage = "写事件和待办"
            } }
            if (thingExtraction != null && !refreshing) thingExtraction.commit(thingBatch, content, events, save) else save()
            actualModels.remove(storedId)
            prefs.edit().remove("local-$batchId").remove("local-$storedId").apply()
            journal.finishTask(billingTask)
            if (!refreshing && events.isNotEmpty()) onEvents()
            runCatching { app.resound.search.EmbeddingScheduler.enqueue(appContext) }
            clearFailures(lines.first().id)
            if (requested) settings.batchBudget.succeeded(usedPreset)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: BatchInterrupted) {
            throw e
        } catch (_: SourceDeleted) {
            null
        } catch (e: ResizeBatch) {
            digestParts(e.parts, billingTask, preset, key, onEvents, task, e.actual)
        } catch (e: LlmInputLimitException) {
            throw e
        } catch (e: LlmException) {
            handleRequestFailure(e)
        } catch (e: Exception) {
            FailureNotes.record("digest/$stage/${batchId.takeLast(12)}", e)
            if (stage == "等待回复" && usedPreset.id == OfficialLlmProvider.ID) {
                journal.clearActive()
                throw BatchInterrupted(DigestOutcome.Retryable(LlmError.OfficialTemporary.human))
            }
            if (stage == "等待回复") throw BatchInterrupted(DigestOutcome.NeedsUser(UNKNOWN))
            return localFailure(storedId, lines)
        }
    }

    /** 拆开的几份按时间顺序处理，各自接着原任务编号，一份没成就停在那里，下轮从那份继续。 */
    private suspend fun digestParts(parts: List<List<TranscriptLineEntity>>, taskId: String, preset: LlmPreset, key: String,
        onEvents: () -> Unit, task: FeatureStrategy = FeatureStrategy(), preferred: LlmPreset? = null): LlmError? {
        val ids = journal.splitTask(taskId, parts.map { part -> part.map { it.id } })
        for ((part, id) in parts.zip(ids)) digest(part, preset, key, onEvents, task, preferred, id)?.let { return it }
        return null
    }

    /**
     * 本机处理（解析后的合并、写库等）失败：先保留已存回复，下轮重做，不重复请求模型。
     * 同一批连续失败到上限就放弃这批（原话保留，可手动重新整理），任何一批都不会无限重试、挡住后面的原话。
     */
    private suspend fun localFailure(storedId: String, lines: List<TranscriptLineEntity>): Nothing? {
        val key = "local-$storedId"
        val count = prefs.getInt(key, 0) + 1
        if (count < MAX_LOCAL_FAILURES) {
            prefs.edit().putInt(key, count).commit()
            throw BatchInterrupted(DigestOutcome.Retryable(LOCAL_RETRY))
        }
        val abandoned = runCatching {
            withContext(NonCancellable) {
                dao.removePendingDigest(storedId)
                dao.markDigested(lines.map { it.id }, now())
            }
        }.isSuccess
        if (!abandoned) throw BatchInterrupted(DigestOutcome.Retryable(LOCAL_RETRY))
        prefs.edit().remove(key).commit()
        FailureNotes.note("digest/本机连续失败已放弃本批")
        diagnostics.abandoned(lines.size, now())
        clearFailures(lines.first().id)
        return null
    }

    /** 本轮是否已确认“模型配置本身能用”：true 能用，false 连测试话也被拒，null 还没测。 */
    private var probe: Boolean? = null

    /** 发一句很短的测试话，分清是内容被拒还是配置被拒；网络等暂时问题返回 null，按原错误稍后重试。 */
    private suspend fun configAccepts(preset: LlmPreset, key: String): Boolean? {
        probe?.let { return it }
        val result = try { kotlinx.coroutines.withContext(app.resound.net.LlmProbeRequest()) { request(preset, key, PROBE_SYSTEM, PROBE_USER) }; true }
            catch (e: CancellationException) { throw e }
            catch (e: LlmException) { if (e.rejected) false else null }
            catch (_: Exception) { null }
        probe = result
        return result
    }

    private fun gapMillis() = settings.pauseMinutes.value * 60_000L

    private fun windows(origin: Long?) =
        DigestWindows(RoomDigestWindowStore(dao, origin), app.resound.platform.NowMillis(now))

    internal suspend fun closed(session: List<TranscriptLineEntity>, force: Boolean): Boolean {
        val origins = dao.originsOf(session)
        if (origins.values.distinct().size != 1 || session.any { it.segmentId !in origins }) return false
        return windows(origins.values.first()).closed(session, force, gapMillis())
    }

    private fun failed(firstLineId: Long): Int {
        val n = prefs.getInt("fail-$firstLineId", 0) + 1
        prefs.edit().putInt("fail-$firstLineId", n).apply()
        return n
    }

    private fun clearFailures(firstLineId: Long) = prefs.edit().remove("fail-$firstLineId").apply()

    private fun record(at: Long?, error: String?) {
        prefs.edit().putLong("lastRunAt", at ?: prefs.getLong("lastRunAt", 0)).putString("lastError", error).apply()
        _last.value = (at ?: _last.value.first) to error
    }

    companion object {
        private const val UNKNOWN = "有一批整理未收到确定结果，可点“重试整理”重新请求"
        private const val LOCAL_RETRY = "整理的本地数据暂时无法保存，将自动重试"
        private const val EVIDENCE_PREFIX = "digest-evidence-v1\n"
        const val GAP_MS = AndroidDigestSettings.DEFAULT_PAUSE * 60_000L
        const val LONG_MS = AndroidDigestSettings.DEFAULT_MAX_WAIT * 60_000L
        /**
         * 一批最多交给大模型多少句、多少字。模型能读 12.8 万 token，限制主要防回答太长被截断：
         * 实测 600 句（约 2.1 万字）不思考回答约 4600 token、思考约 1.8 万，都在上限内；再超出还有拆小重试兜底。
         */
        const val MAX_LINES = 600
        const val MAX_FORMAT_FAILURES = 3
        const val MAX_LOCAL_FAILURES = 10
        internal val PROBE_SYSTEM get() = DigestBatches.PROBE_SYSTEM
        internal val PROBE_USER get() = DigestBatches.PROBE_USER
        const val MAX_BATCH_CHARS = 40_000
        /** 每句除正文外的编号、时间、说话人（如“[123] 12:34:56 说话人1：”）约 20 字，留点余量 */
        const val LINE_OVERHEAD_CHARS = 30

        internal fun batches(lines: List<TranscriptLineEntity>) = DigestBatches.batches(lines) { it.text }
        fun sessions(lines: List<TranscriptLineEntity>, gapMillis: Long = GAP_MS) = DigestBatches.sessions(lines, gapMillis, { it.startAt }, { it.endAt })

    }
}

internal suspend fun MemoryDao.originsOf(lines: List<TranscriptLineEntity>): Map<Long, Long?> =
    lines.map { it.segmentId }.distinct().chunked(500).flatMap { segmentOrigins(it) }.associate { it.id to it.originId }

internal suspend fun MemoryDao.singleOrigin(lines: List<TranscriptLineEntity>): Boolean {
    val origins = originsOf(lines)
    return lines.all { it.segmentId in origins } && origins.values.distinct().size == 1
}
