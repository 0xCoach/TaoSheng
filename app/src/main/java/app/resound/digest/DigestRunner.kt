package app.resound.digest

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.data.saveDigest
import app.resound.digest.core.DigestOutcome
import app.resound.digest.core.DigestRecovery
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

import app.resound.digest.core.DigestEvidence
import android.content.Context
import app.resound.appName
import app.resound.data.MemoryDao
import app.resound.data.MemoryEventEntity
import app.resound.data.MemoryItemEntity
import app.resound.data.TranscriptLineEntity
import app.resound.data.PendingDigest
import app.resound.data.SegmentPlayback
import app.resound.official.OfficialFeature
import app.resound.official.OfficialLlmRequest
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
    private val voiceprintReady: suspend () -> Boolean = { false },
    private val readKey: () -> String = settings::readKey,
    private val hotwords: () -> List<String> = { emptyList() },
    /** 参数为 true 表示用户点了“现在整理”。 */
    private val afterDigest: suspend (Boolean) -> Unit = {},
    private val isMedia: suspend (Long, Long) -> Boolean = { _, _ -> false },
    private val unseparated: suspend (List<Long>) -> List<Long> = { emptyList() },
    /** 片段编号 → 手机麦克风片段的外放毫秒数快照；空表示无外放资料（生产装配 [app.resound.data.TranscribeDao.playbackMillis]）。 */
    private val playbackMillis: suspend (List<Long>) -> List<SegmentPlayback> = { emptyList() },
    private val thingExtraction: app.resound.things.DigestThingExtraction? = null,
    private val request: suspend (LlmPreset, String, String, String) -> LlmReply = settings.digestRequest(client),
    private val situation: app.resound.context.SituationLookup? = null,
    private val marks: suspend (Long, Long) -> List<app.resound.marks.MarkRow> = { _, _ -> emptyList() },
    /** 合并提示词；空表示相邻碎事件只机械拼接，不请模型重写 */
    private val mergeTemplate: () -> String = { "" },
) {
    private val diagnostics = app.resound.diagnostics.LlmDiagnostics(context)
    private val responseTraces = mutableMapOf<String, app.resound.diagnostics.LlmResponseTrace>()
    private val appContext = context.applicationContext
    private val appName = context.appName

    private val prefs = context.getSharedPreferences("digest-state", Context.MODE_PRIVATE)
    private val gate = Mutex()
    @Volatile private var lastForegroundAt: Long? = null
    // 数据库暂时不能写时保留本进程已收到的响应；进程死亡则由请求标记阻止自动重发。
    private var unsavedReply: Pair<PendingDigest, Long>? = null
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

    internal suspend fun shouldOrganizeOnForeground(): Boolean =
        !gate.isLocked && foregroundCooldownReady() && official(settings.preset) && dao.undigestedCount() > 0

    /** 取消始终抛出，不把取消包装成正常返回，更不能发布成功。 */
    internal suspend fun runOutcome(
        force: Boolean? = null,
        manual: Boolean = false,
        foreground: Boolean = false,
        onIntervalDeferred: (() -> Unit)? = null,
    ): DigestOutcome {
        if (!gate.tryLock()) return DigestOutcome.NothingToDo
        var madeEvents = false
        // 前台整理跳过对话停顿等待，只有用户主动点击才能解除未知请求保护。
        val forceNow = foreground || (force ?: forceOnce.also { forceOnce = false })
        _progress.value = DigestProgress(startedAt = elapsed())
        _running.value = true
        probe = null
        try {
            val (preset, key) = synchronized(settings.providers.guard) { settings.preset to readKey() }
            if (foreground && (!foregroundCooldownReady() || !official(preset))) return DigestOutcome.NothingToDo
            if (key.isBlank() && !settings.canUseWithoutKey(preset) && !settings.failover.hasBackup(preset))
                return needsUser("还没填写大模型密钥", null)
            replayUnsavedReply()
            val undigested = dao.undigestedLines()
            if (foreground) {
                if (undigested.isEmpty()) return DigestOutcome.NothingToDo
                lastForegroundAt = elapsed()
            }
            val activeIds = undigested.mapTo(hashSetOf()) { it.id }
            val staleSplits = prefs.all.filter { (key, first) -> key.startsWith("split-batch-v2:") && (first as? Long)?.let { kotlin.math.abs(it) } !in activeIds }
            if (staleSplits.isNotEmpty()) prefs.edit().also { editor -> staleSplits.keys.forEach(editor::remove) }.apply()
            val chunks = verifiedPendingChunks(preset)
            if (!resolveInFlight(undigested, manual))
                return needsUser("上次整理结果未能保存，已暂停自动请求；请检查存储后点“现在整理”重试")
            val deferred = appendReadyChunks(chunks, undigested, forceNow, preset,
                onIntervalDeferred.takeUnless { forceNow || manual || settings.timing.mode.value != DigestMode.Interval })
            _progress.value = _progress.value.copy(total = chunks.sumOf { it.size }, batches = chunks.size)
            val result = runBatches(chunks, preset, key) { madeEvents = true }
            currentCoroutineContext().ensureActive()
            if (result == DigestOutcome.Done || (result == DigestOutcome.NothingToDo && !deferred)) record(now(), null)
            return result
        } catch (e: CancellationException) { throw e }
        catch (e: LlmInputLimitException) { return needsUser(e.message.orEmpty()) }
        catch (e: DigestBatchLimitException) { return needsUser(e.message.orEmpty()) }
        catch (_: Exception) {
            return needsUser("整理的本地数据暂时无法读取或保存，请检查存储后重试")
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

    private fun foregroundCooldownReady() = lastForegroundAt?.let { elapsed() - it >= FOREGROUND_COOLDOWN_MS } ?: true

    private fun official(preset: LlmPreset) = preset.id == OfficialLlmProvider.ID || settings.failover.expected(preset).id == OfficialLlmProvider.ID
    private suspend fun batches(lines: List<TranscriptLineEntity>, preset: LlmPreset, actual: LlmPreset,
        attempt: FeatureAttempt): List<List<TranscriptLineEntity>> {
        val actualOfficial = actual.id == OfficialLlmProvider.ID
        val maxLines = if (actualOfficial) attempt.param("maxBatchLines", DigestBatches.OFFICIAL_MAX_LINES) else DigestBatches.MAX_LINES
        val officialChars = attempt.param("maxBatchChars", DigestBatches.OFFICIAL_MAX_CHARS)
        val maxChars = if (actualOfficial && actual.id == preset.id) officialChars else {
            val primary = settings.batchBudget.current(preset, settings.deepThinking.value)
            val budget = if (actual.id == preset.id) primary else minOf(primary, settings.batchBudget.current(actual, settings.deepThinking.value))
            if (actualOfficial) minOf(budget, officialChars) else budget
        }
        return DigestBatches.batches(lines, maxChars, maxLines, { it.startAt }) { it.text }
    }
    private suspend fun replayUnsavedReply() {
        // rememberDigest 可能返回 false（来源已删除）；必须等调用完成后才能清内存与在途状态。
        unsavedReply?.let { dao.rememberDigest(it.first, it.second); unsavedReply = null; clearInFlight() }
    }

    private suspend fun verifiedPendingChunks(preset: LlmPreset): MutableList<List<TranscriptLineEntity>> {
        val chunks = mutableListOf<List<TranscriptLineEntity>>()
        for (pending in dao.pendingDigests()) {
            val source = dao.refreshLines(pending.ids())
            // 保留短路顺序：来源不完整时不再查主题或核对模型。
            if (source.size == pending.ids().size && dao.topicLineCount(pending.ids()) == 0 && matches(pending, source, preset))
                chunks += source
            else dao.removePendingDigest(pending.id)
        }
        return chunks
    }

    private suspend fun resolveInFlight(undigested: List<TranscriptLineEntity>, manual: Boolean): Boolean {
        val inFlight = prefs.getString("inflight", null) ?: return true
        val ids = prefs.getString("inflight-lines", "")!!.split(',').mapNotNull(String::toLongOrNull).toSet()
        if (!DigestRecovery.mayClearInFlight(dao.pendingDigest(inFlight) != null,
                undigested.none { it.id in ids }, manual)) return false
        clearInFlight()
        return true
    }

    private suspend fun appendReadyChunks(
        chunks: MutableList<List<TranscriptLineEntity>>,
        undigested: List<TranscriptLineEntity>,
        force: Boolean,
        preset: LlmPreset,
        onIntervalDeferred: (() -> Unit)?,
    ): Boolean {
        val replayIds = chunks.flatten().map { it.id }.toSet()
        val readySessions = sessions(undigested.filterNot { it.id in replayIds }, gapMillis()).map { session ->
            if (closed(session, force)) session else settledPrefix(session)
        }
        var batchInputs: Collection<List<TranscriptLineEntity>> = readySessions
        if (onIntervalDeferred != null && official(preset)) {
            val ready = readySessions.flatten()
            if (ready.isEmpty()) return false
            val deferredIds = prefs.getStringSet(DEFERRED_INTERVAL_LINES, emptySet()).orEmpty()
            if (ready.any { it.id.toString() in deferredIds }) {
                // 上轮碎片与这轮已就绪原话共用请求预算。原话时间只显示时分秒，合批按日期隔开。
                val zone = ZoneId.systemDefault()
                batchInputs = ready.groupBy { Instant.ofEpochMilli(it.startAt).atZone(zone).toLocalDate() }.values
            } else if (ready.sumOf { (it.endAt - it.startAt).coerceAtLeast(0L) } < MIN_INTERVAL_SPEECH_MS) {
                // 按原话保留凭据，新增、删除或进程重启都不会让剩余原话再推迟一轮。
                val retainedIds = undigested.mapNotNull { it.id.toString().takeIf(deferredIds::contains) }.toSet()
                check(prefs.edit().putStringSet(DEFERRED_INTERVAL_LINES, retainedIds + ready.map { it.id.toString() }).commit())
                onIntervalDeferred()
                return true
            }
        }
        for (ready in batchInputs) {
            val actual = settings.failover.expected(preset)
            chunks.addAll(batches(ready, preset, actual, FeatureStrategy().resolve("digest", actual)))
        }
        return false
    }

    private suspend fun runBatches(chunks: List<List<TranscriptLineEntity>>, preset: LlmPreset,
                                   key: String, onEvents: () -> Unit): DigestOutcome {
        for ((index, chunk) in chunks.withIndex()) {
            if (!networkAllowed() && cached(chunk, preset) == null) {
                record(now(), "等待网络")
                return DigestOutcome.Retryable("等待网络")
            }
            _progress.value = _progress.value.copy(batch = index + 1, batchStartedAt = elapsed(), reasoningChars = 0, contentChars = 0)
            val refreshed = dao.refreshLines(chunk.map { it.id })
            when (val error = if (refreshed.isEmpty()) null else digest(refreshed, preset, key, onEvents)) {
                null -> _progress.value = _progress.value.copy(done = _progress.value.done + chunk.size)
                LlmError.Auth, LlmError.Quota, LlmError.OfficialNeedsUser -> return needsUser(failureDetail ?: error.human)
                else -> {
                    val reason = failureDetail ?: error.human
                    record(now(), reason)
                    return if (retryFailure) DigestOutcome.Retryable(reason) else DigestOutcome.NeedsUser(reason)
                }
            }
        }
        return if (chunks.isEmpty()) DigestOutcome.NothingToDo else DigestOutcome.Done
    }

    internal suspend fun withIdle(block: suspend () -> Unit) { gate.lock(); try { block() } finally { gate.unlock() } }

    private var failureDetail: String? = null
    private var retryFailure = true

    private fun hash(value: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun identity(lines: List<TranscriptLineEntity>) = "batch-v2:" + hash(JSONArray(lines.map { it.toString() }).toString())

    private fun matches(row: PendingDigest, lines: List<TranscriptLineEntity>, primary: LlmPreset): Boolean {
        if (row.id.startsWith("batch-v2:")) return row.id == identity(lines)
        val presets = (settings.presets + primary).distinct()
        return presets.any { row.id == hash(it.toString() + JSONArray(lines.map { line -> line.toString() })) }
    }
    private suspend fun cached(lines: List<TranscriptLineEntity>, primary: LlmPreset): PendingDigest? =
        dao.pendingDigest(identity(lines)) ?: dao.pendingDigests().firstOrNull { it.ids() == lines.map { l -> l.id } && matches(it, lines, primary) }

    private fun clearInFlight() {
        check(prefs.edit().remove("inflight").remove("inflight-lines").commit())
    }

    private class ResizeBatch(val parts: List<List<TranscriptLineEntity>>, val actual: LlmPreset) : Exception()

    /** 整理一块；成功返回 null，否则返回错误类型 */
    private suspend fun digest(lines: List<TranscriptLineEntity>, preset: LlmPreset, key: String, onEvents: () -> Unit,
        task: FeatureStrategy = FeatureStrategy(), preferred: LlmPreset? = null): LlmError? {
        failureDetail = null
        retryFailure = true
        val batchId = identity(lines)
        var storedId = batchId
        var usedPreset = preset
        var requested = false
        return try {
            // 当前轮后续批次也读取最新预算；已经付费并缓存的结果必须直接重放。
            val cached = cached(lines, preset)
            if (cached == null && prefs.contains("split-$batchId")) {
                val minLines = if (prefs.getLong("split-$batchId", 0) < 0) 2 else MIN_SPLIT_LINES
                splitForRetry(lines, minLines)?.let { (left, right) ->
                    return digest(left, preset, key, onEvents) ?: digest(right, preset, key, onEvents)
                }
            }
            val indexed = lines
            val unfinished = dao.unfinishedForDigest()
            val candidates = unfinished.map { it.id }.toSet()
            var thingBatch = thingExtraction?.prepare(indexed)
            val thingTask = thingBatch?.let { FeatureStrategy() }
            var requireEvidence = false
            var digestAttempt: FeatureAttempt? = null
            var thingAttempt: FeatureAttempt? = null
            storedId = cached?.id ?: batchId
            val stored = cached ?: run {
                val settingsAllowContext = settings.includeSituation.value
                val segmentIds = lines.map { it.segmentId }.distinct()
                val contextInputs = mutableMapOf<Boolean, Pair<SituationPrompt, String>>()
                val received = try {
                    val adaptiveRequest: suspend (LlmPreset, String, String, String) -> LlmReply = { p, secret, a, b ->
                        check(prefs.edit().putString("inflight", batchId).putString("inflight-lines", lines.joinToString(",") { it.id.toString() }).commit())
                        usedPreset = p; requested = true
                        var thinkingChars = 0
                        _progress.value = _progress.value.copy(reasoningChars = 0, contentChars = 0)
                        try {
                            val reply = kotlinx.coroutines.withContext(app.resound.net.LlmReceiveProgress { reasoning, content ->
                                thinkingChars = reasoning
                                _progress.value = _progress.value.copy(reasoningChars = reasoning, contentChars = content)
                            }) {
                                digestAttempt!!.request {
                                    val thing = thingAttempt
                                    kotlinx.coroutines.withContext(OfficialLlmRequest(OfficialFeature.Digest, batchId, digestAttempt!!.deterministicDigest)) {
                                        if (thing == null) request(p, secret, a, b) else thing.request { request(p, secret, a, b) }
                                    }
                                }
                            }
                            thinkingChars = maxOf(thinkingChars, reply.reasoningChars)
                            settings.slowStreak.result(p, false)
                            reply
                        } catch (e: LlmException) {
                            if (thinkingChars > 0) settings.batchBudget.observedThinking(p, settings.deepThinking.value)
                            settings.batchBudget.failed(p, e.type == LlmError.TooSlow)
                            val hint = settings.slowStreak.result(p, e.type == LlmError.TooSlow)
                            if (hint != null) throw LlmException(e.type, e.status, hint, e.usage, e.truncated)
                            throw e
                        } finally {
                            if (thinkingChars > 0) settings.batchBudget.observedThinking(p, settings.deepThinking.value)
                        }
                    }
                    kotlinx.coroutines.withContext(LlmSplitsOnSlow + OfficialLlmRequest(OfficialFeature.Digest, batchId)) {
                        settings.failover.chatPrepared("整理", preset, key, preferred, failedUsage = { usage ->
                            dao.addUsage(LocalDate.now().toString(), usage.promptTokens, usage.completionTokens, app.resound.usage.UsagePurpose.Digest, usage.cachedTokens)
                        }, prepare = { p ->
                            val attempt = task.resolve("digest", p)
                            val resized = batches(lines, preset, p, attempt)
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
                            val today = LocalDate.now()
                            val prompt = attempt.prompt(template, today.toString()) {
                                app.resound.digest.core.DigestPrompt.withUserRules(it, settings.userRules.value)
                            }
                            requireEvidence = DigestEvidence.required(prompt)
                            val thingSystem = thingAttempt?.let { "\n\n${thingExtraction!!.system(it)}" }.orEmpty()
                            contextPrompt.system(DigestPrompt.system(prompt, today, appName)) + thingSystem to user
                        }, request = adaptiveRequest)
                    }.also { actualModels[batchId] = it.actualModel ?: preset.model
                        it.diagnostics?.let { trace -> responseTraces[batchId] = trace } }
                } catch (e: LlmException) { clearInFlight(); throw e }
                catch (e: LlmInputLimitException) { clearInFlight(); throw e }
                catch (e: ResizeBatch) { if (requested) clearInFlight(); throw e }
                thingAttempt?.let { thingExtraction!!.report(it, received.content) }
                PendingDigest(batchId, lines.joinToString(",") { it.id.toString() },
                    (if (requireEvidence) EVIDENCE_PREFIX else "") + received.content,
                    LocalDate.now().toString(), received.promptTokens, received.completionTokens, thingBatch?.revision)
                    .also {
                        unsavedReply = it to received.cachedTokens
                        val saved = dao.rememberDigest(it, received.cachedTokens)
                        unsavedReply = null
                        if (!saved) { responseTraces.remove(batchId); actualModels.remove(batchId); clearInFlight(); return null }
                    }
            }
            clearInFlight()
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
            val (content, parsed) = digestAttempt?.parse(reply.content, { it.second.first.isEmpty() && it.second.second.isEmpty() }, ::parse) ?: parse()
            val (events, items) = coalesceWithStrategy(parsed, settings, preset, key, dao, mergeTemplate, appName, networkAllowed, requireEvidence) { index, actual, secret, system, user ->
                kotlinx.coroutines.withContext(OfficialLlmRequest(OfficialFeature.Digest, "$storedId-merge-$index")) {
                    request(actual, secret, system, user)
                }
            }
            // 整理体检：只记结构计数，换模型、换提示词后哪里坏了一眼可见
            runCatching {
                DigestHealthLog.record(appContext, actualModels[stored.id] ?: preset.model, app.resound.digest.core.DigestHealth.measure(
                    content, indexed.size, events.map { it.startAt to it.endAt }, items.count { it.category == "待办" }))
            }.onFailure { app.resound.diagnostics.FailureNotes.record("digest/DigestRunner.kt:health", it) }
            val at = now()
            val save: suspend () -> Unit = { dao.saveDigest(
                events = events.mapIndexed { eventIndex, e ->
                    MemoryEventEntity(
                        startAt = e.startAt, endAt = e.endAt, scene = if (items.none { it.eventIndex == eventIndex && it.category in setOf("待办", "约定") } && isMedia(e.startAt, e.endAt)) "媒体" else e.scene, title = e.title, summary = e.summary,
                        pointsJson = JSONArray(e.points).toString(), peopleJson = JSONArray(e.people).toString(),
                        place = e.place, emotion = e.emotion, intensity = e.intensity, important = e.important,
                        createdAt = at, model = actualModels[stored.id] ?: preset.model,
                    ) to e.lineIds
                },
                items = { ids ->
                    items.map { i ->
                        MemoryItemEntity(
                            eventId = ids[i.eventIndex], category = i.category, kind = i.kind, content = i.content,
                            dueText = i.dueText, dueAt = i.dueAt, who = i.who, lineId = i.lineId,
                            status = ItemStatus.Pending.name, createdAt = at,
                        )
                    }
                },
                allLineIds = lines.map { it.id },
                at = at,
                doneHints = DigestPrompt.doneHints(content, indexed, candidates),
                hintCandidates = candidates,
            ) }
            if (thingExtraction != null) thingExtraction.commit(thingBatch, content, events, save) else save()
            dao.removePendingDigest(storedId)
            actualModels.remove(storedId)
            prefs.edit().remove("local-$batchId").apply()
            if (events.isNotEmpty()) onEvents()
            runCatching { app.resound.search.EmbeddingScheduler.enqueue(appContext) }
            clearFailures(lines.first().id)
            if (requested) settings.batchBudget.succeeded(usedPreset)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: ResizeBatch) {
            for (part in e.parts) digest(part, preset, key, onEvents, task, e.actual)?.let { return it }
            null
        } catch (e: LlmInputLimitException) {
            throw e
        } catch (e: LlmException) {
            diagnostics.error(e.type, now())
            if (e.type == LlmError.Format) runCatching {
                DigestHealthLog.record(appContext, preset.model, app.resound.digest.core.DigestHealth.formatFailure())
            }
            failureDetail = e.detail
            if (e.type == LlmError.Format) settings.batchBudget.failed(usedPreset, shrink = false)
            if (e.type in setOf(LlmError.Format, LlmError.TooSlow, LlmError.Truncated)) {
                dao.removePendingDigest(storedId)
                actualModels.remove(storedId)
                val truncated = e.truncated || e.type == LlmError.Truncated
                splitForRetry(lines, if (truncated) 2 else MIN_SPLIT_LINES)?.let { (first, second) ->
                    if (truncated || e.type == LlmError.Format) check(prefs.edit()
                        .putLong("split-$batchId", if (truncated) -lines.first().id else lines.first().id).commit())
                    // 同一轮按时间处理两半，各自沿用原来的 identity、缓存及在途标记；大批不累计失败。
                    return digest(first, preset, key, onEvents) ?: digest(second, preset, key, onEvents)
                }
            }
            if (e.rejected) {
                when (configAccepts(preset, key)) {
                    null -> return e.type
                    false -> {
                        failureDetail = "大模型拒收了整理请求，请到设置里点“检测”检查模型配置"
                        retryFailure = false
                        return e.type
                    }
                    true -> Unit
                }
                // 配置没问题，是这批内容被拒：切小重试，最后只跳过被拒的几句，后面的批次照常整理。
                dao.removePendingDigest(storedId)
                actualModels.remove(storedId)
                splitForRetry(lines, MIN_REJECT_SPLIT_LINES)?.let { (first, second) ->
                    return digest(first, preset, key, onEvents) ?: digest(second, preset, key, onEvents)
                }
                dao.markDigested(lines.map { it.id }, now())
                diagnostics.abandoned(lines.size, now())
                clearFailures(lines.first().id)
                failureDetail = null
                return null
            }
            if (e.type == LlmError.Format && failed(lines.first().id) >= MAX_FORMAT_FAILURES) {
                // 这段连续几次都整理不出来：放弃，原话仍在“原话”页
                dao.markDigested(lines.map { it.id }, now())
                diagnostics.abandoned(lines.size, now())
                clearFailures(lines.first().id)
                null
            } else e.type
        } catch (_: Exception) {
            val failures = prefs.getInt("local-$batchId", 0) + 1
            prefs.edit().putInt("local-$batchId", failures).apply()
            retryFailure = failures < MAX_FORMAT_FAILURES
            failureDetail = "整理结果本地保存失败，将保留结果重试，不重复请求模型"
            LlmError.Format
        }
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

    private val windows = DigestWindows(RoomDigestWindowStore(dao), app.resound.platform.NowMillis(now))
    internal suspend fun closed(session: List<TranscriptLineEntity>, force: Boolean): Boolean =
        windows.closed(session.map { it.snapshot() }, force, gapMillis(), voiceprintReady())

    internal suspend fun settledPrefix(session: List<TranscriptLineEntity>): List<TranscriptLineEntity> =
        session.take(windows.settledPrefixSize(session.map { it.snapshot() }, gapMillis(), settings.maxWaitMinutes.value * 60_000L, voiceprintReady()))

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
        private const val MIN_INTERVAL_SPEECH_MS = 60_000L
        private const val FOREGROUND_COOLDOWN_MS = 120_000L
        private const val DEFERRED_INTERVAL_LINES = "deferred-interval-lines"
        private const val EVIDENCE_PREFIX = "digest-evidence-v1\n"
        const val GAP_MS = AndroidDigestSettings.DEFAULT_PAUSE * 60_000L
        const val LONG_MS = AndroidDigestSettings.DEFAULT_MAX_WAIT * 60_000L
        /**
         * 一批最多交给大模型多少句、多少字。模型能读 12.8 万 token，限制主要防回答太长被截断：
         * 实测 600 句（约 2.1 万字）不思考回答约 4600 token、思考约 1.8 万，都在上限内；再超出还有拆小重试兜底。
         */
        const val MAX_LINES = 600
        const val MAX_FORMAT_FAILURES = 3
        internal val PROBE_SYSTEM get() = DigestBatches.PROBE_SYSTEM
        internal val PROBE_USER get() = DigestBatches.PROBE_USER
        const val MAX_BATCH_CHARS = 40_000
        /** 每句除正文外的编号、时间、说话人（如“[123] 12:34:56 说话人1：”）约 20 字，留点余量 */
        const val LINE_OVERHEAD_CHARS = 30

        internal fun batches(lines: List<TranscriptLineEntity>) = DigestBatches.batches(lines) { it.text }
        fun sessions(lines: List<TranscriptLineEntity>, gapMillis: Long = GAP_MS) = DigestBatches.sessions(lines, gapMillis, { it.startAt }, { it.endAt })

    }
}
