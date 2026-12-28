package app.resound.redo

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.context.SituationLookup
import app.resound.update.UpdateDiagnostics

import android.content.Context
import app.resound.appName
import app.resound.data.*
import app.resound.digest.*
import app.resound.transcribe.*
import app.resound.digest.snapshot
import app.resound.official.strategy.FeatureAttempt
import app.resound.official.BillingTask
import app.resound.official.LedgerRun
import app.resound.official.RunAction
import app.resound.official.strategy.FeatureStrategy
import app.resound.skills.*
import app.resound.usage.UsagePurpose
import kotlinx.coroutines.*
import org.json.JSONArray
import java.io.File
import java.time.LocalDate

private class ResizeRedo(val batches: List<List<TranscriptLineEntity>>, val actual: LlmPreset) : Exception()

internal fun createRedoEngine(context: Context, db: CaptureDatabase, chooser: AndroidAsrChooser,
    settings: AndroidTranscribeSettings, digestSettings: AndroidDigestSettings, llm: LlmClient,
    hotwords: () -> List<String>, template: () -> String, mergeTemplate: () -> String,
    identify: suspend (List<Long>) -> Unit,
    network: (TranscribeSource) -> Boolean,
    provider: SourceAsrProvider,
    situation: SituationLookup? = null,
    files: SkillFiles = SkillFiles(context),
    importCheckpoints: app.resound.importer.ImportCheckpoints = app.resound.importer.ImportCheckpoints(context, db),
): RedoEngine {
    return RedoEngine(db, chooser, recognize = { segment, source ->
        val timing = SegmentTimings(segment.id, source, segment.endAt - segment.startAt)
        withContext(timing) {
        if (!network(source)) throw AsrException(AsrError.Network)
        val began = System.currentTimeMillis()
        val key = settings.credential(source)
        var sent = 0L; var error: AsrError? = null; var outcome = "Failed"; var log: String? = null
        try {
            val file = File(segment.path)
            val audio = AsrAudio(file, file.extension, segment.endAt - segment.startAt, separateSpeakers = segment.separateSpeakers ?: true)
            val dao = db.transcribe()
            val beforeAudio = dao.audioSendGuard(segment.id) {
                if (source != TranscribeSource.Local) {
                    if (source == TranscribeSource.OfficialCloud) dao.addSegmentUsage(segment.id, audio.durationMillis)
                    else dao.reserveAudio(LocalDate.now().toString(), audio.durationMillis, segment.id)
                    sent = audio.durationMillis
                }
            }
            val result = provider.recognize(source, audio, key, beforeAudio)
            if (source != TranscribeSource.OfficialCloud) withContext(NonCancellable) { db.transcribe().recordTokens(LocalDate.now().toString(), result.inputTokens, result.outputTokens) }
            outcome = if (result.sentences.isEmpty()) "Empty" else "Done"
            log = TranscribePolicy.safeLogId(result.logId, key)
            chooser.record(source, segment.endAt - segment.startAt, System.currentTimeMillis() - began)
            result
        } catch (e: CancellationException) { error = AsrError.Interrupted; throw e }
        catch (e: AsrException) { error = e.type; throw e }
        finally { withContext(NonCancellable) { db.transcribe().attempt(AsrAttemptEntity(segmentId = segment.id, at = began,
            result = outcome, errorType = error?.name, elapsedMillis = System.currentTimeMillis() - began, sentMillis = sent, logId = log))
            timing.outcome = outcome; PipelineTimes.recordSegment(context, timing.line()) } }
        }
    }, digest = { lines, presetId ->
        val (preset, key) = synchronized(digestSettings.providers.guard) {
            require(presetId == null || digestSettings.presets.any { it.id == presetId }) { "重做所选服务商已删除，请重新选择" }
            digestSettings.skillCredentials(presetId)
        }
        val task = FeatureStrategy()
        val memory = db.memory()
        val request = digestSettings.digestRequest(llm)
        val includeSituation = digestSettings.includeSituation.value
        val events = mutableListOf<DigestPrompt.ParsedEvent>()
        val items = mutableListOf<DigestPrompt.ParsedItem>()
        val models = mutableListOf<String>()
        suspend fun generate(batch: List<TranscriptLineEntity>, billingTask: String, preferred: LlmPreset? = null) {
            var requireEvidence = false
            var hiddenSpeakers = emptySet<Long>()
            lateinit var attempt: FeatureAttempt
            val reply = try {
                digestSettings.failover.chatPrepared("重新整理", preset, key, preferred, failedUsage = {
                    memory.addUsage(LocalDate.now().toString(), it.promptTokens, it.completionTokens, UsagePurpose.Digest, it.cachedTokens)
                }, prepare = { actual ->
                    attempt = task.resolve("digest", actual)
                    val maxLines = attempt.param("maxBatchLines")
                    val maxChars = attempt.param("maxBatchChars")
                    if (maxLines != null || maxChars != null) {
                        val batches = DigestBatches.batches(batch, maxChars ?: DigestBatches.OFFICIAL_MAX_CHARS,
                            maxLines ?: DigestBatches.OFFICIAL_MAX_LINES, { it.startAt }) { it.text }
                        if (batches.size > 1) throw ResizeRedo(batches, actual)
                    }
                    val segments = batch.map { it.segmentId }.distinct()
                    val recordings = db.transcribe().playbackMillis(segments)
                    val contextPrompt = SituationPrompt(attempt.includeContext(includeSituation), situation,
                        recordings.associate { it.id to it.playbackMillis }, db.marks()::overlapping, recordings)
                    hiddenSpeakers = db.transcribe().unseparated(segments).toSet()
                    val (text, _) = contextPrompt.transcript(batch, unseparated = hiddenSpeakers)
                    val input = DigestPrompt.withTodoContext(DigestPrompt.withHotwords(text, hotwords()), memory.unfinishedForDigest(),
                        memory.ignoredForDigest(System.currentTimeMillis() - 60L * 86_400_000))
                    val today = if (db.transcribe().originId(batch.first().segmentId) == null) LocalDate.now()
                        else java.time.Instant.ofEpochMilli(batch.first().startAt).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
                    val prompt = attempt.prompt(template, today.toString()) {
                        app.resound.digest.core.DigestPrompt.withUserRules(it, digestSettings.userRules.value)
                    }
                    requireEvidence = app.resound.digest.core.DigestEvidence.required(prompt)
                    contextPrompt.system(DigestPrompt.system(prompt, today, context.appName)) to input
                }) { actual, secret, system, input -> attempt.request {
                    withContext(app.resound.official.OfficialLlmRequest(app.resound.official.OfficialFeature.Digest,
                        deterministic = attempt.deterministicDigest) + BillingTask(billingTask)) { request(actual, secret, system, input) }
                } }
            } catch (e: LlmException) {
                if (!e.truncated && e.type != LlmError.Truncated) throw e
                val (left, right) = splitForRetry(batch, 2) ?: throw e
                generate(left, BillingTask.part(billingTask, 0), preferred)
                generate(right, BillingTask.part(billingTask, 1), preferred)
                return
            } catch (e: ResizeRedo) {
                for ((i, part) in e.batches.withIndex()) generate(part, BillingTask.part(billingTask, i), e.actual)
                return
            }
            withContext(NonCancellable) {
                memory.addUsage(LocalDate.now().toString(), reply.promptTokens, reply.completionTokens, UsagePurpose.Digest, reply.cachedTokens)
            }
            val parsed = attempt.parse(reply.content, { it.first.isEmpty() && it.second.isEmpty() }) {
                DigestPrompt.parse(reply.content, batch, unseparated = hiddenSpeakers, diagnostics = reply.diagnostics, requireEvidence = requireEvidence)
            }
            val (merged, extracted) = coalesceWithStrategy(parsed, digestSettings, preset, key, memory, mergeTemplate, context.appName,
                requireEvidence = requireEvidence, digestStrategy = attempt.strategyLabel) { _, actual, secret, system, input ->
                request(actual, secret, system, input)
            }
            items += extracted.map { it.copy(eventIndex = it.eventIndex + events.size) }
            events += merged
            models += merged.map { reply.actualModel ?: preset.model }
        }
        generate(lines, currentCoroutineContext()[BillingTask]?.id ?: BillingTask.newId())
        val at = System.currentTimeMillis()
        RedoDigest(events.mapIndexed { eventIndex, e -> MemoryEventEntity(startAt = e.startAt, endAt = e.endAt,
            scene = if (items.none { it.eventIndex == eventIndex && it.category in setOf("待办", "约定") } && db.envSound().media(e.startAt, e.endAt)) "媒体" else e.scene, title = e.title, summary = e.summary,
            pointsJson = JSONArray(e.points).toString(), peopleJson = JSONArray(e.people).toString(), place = e.place,
            emotion = e.emotion, intensity = e.intensity, important = e.important, createdAt = at, model = models[eventIndex], strategy = e.strategy) to e.lineIds },
            { ids -> items.map { i -> i.pendingEntity(ids[i.eventIndex], at) } })
    }, merge = { events, lines, presetId ->
        val (preset, key) = synchronized(digestSettings.providers.guard) {
            require(presetId == null || digestSettings.presets.any { it.id == presetId }) { "重做所选服务商已删除，请重新选择" }
            digestSettings.skillCredentials(presetId)
        }
        val contextPrompt = SituationPrompt(digestSettings.includeSituation.value, situation)
        val memory = db.memory()
        val request = digestSettings.digestRequest(llm)
        val task = FeatureStrategy()
        val input = contextPrompt.merge(events)
        lateinit var attempt: FeatureAttempt
        val reply = digestSettings.failover.featureChat(LlmUse.Merge, preset, key, memory, prepare = { actual ->
            attempt = task.resolve("merge", actual)
            contextPrompt.system(MergePrompt.system(attempt.prompt(mergeTemplate), LocalDate.now(), context.appName)) to input
        }) { actual, secret, system, user -> attempt.request { request(actual, secret, system, user) } }
        withContext(NonCancellable) {
            memory.addUsage(LocalDate.now().toString(), reply.promptTokens, reply.completionTokens, UsagePurpose.Digest, reply.cachedTokens)
        }
        val (event, details) = attempt.parse(reply.content, { false }) {
            MergePrompt.parse(reply.content, lines.sortedBy { it.startAt })
        }
        val created = System.currentTimeMillis()
        val scene = if (db.envSound().media(event.startAt, event.endAt)) "媒体" else event.scene
        val merged = MemoryEventEntity(
            startAt = event.startAt, endAt = event.endAt, scene = scene, title = event.title,
            summary = event.summary, pointsJson = JSONArray(event.points).toString(),
            peopleJson = JSONArray(event.people).toString(), place = event.place, emotion = event.emotion,
            intensity = event.intensity, important = event.important, createdAt = created,
            model = reply.actualModel ?: preset.model, strategy = attempt.strategyLabel,
        )
        RedoDigest(listOf(merged to event.lineIds)) { ids ->
            details.map { detail ->
                detail.pendingEntity(ids[detail.eventIndex], created)
            }
        }
    }, identify = identify, regenerate = { oldCards, events, lines ->
        files.reload()
        // 以候选新事件构造输入，技能结果也先暂存；失败时整个事件替换不落库。
        oldCards.groupBy { it.skillId to it.date }.flatMap { (group, _) ->
            val skill = files.skills.value.find { it.id == group.first } ?: error("相关技能已删除，无法重新生成")
            val date = LocalDate.ofEpochDay(group.second)
            val start = date.atStartOfDay(SKILL_ZONE(date)).toInstant().toEpochMilli()
            val end = date.plusDays(1).atStartOfDay(SKILL_ZONE(date)).toInstant().toEpochMilli()
            val raw = lines.filter { it.startAt < end && it.endAt > start }
            val gateLines = SkillInputs.gateLines(raw.map { it.snapshot() }, skill.scope.speakers, events.map { it.first.snapshot() })
            val gateFailure = SkillGateRules.failure(skill.gate, gateLines)
            if (gateFailure != null) {
                UpdateDiagnostics.record(context, "重做技能 ${skill.id}：$gateFailure")
                return@flatMap emptyList()
            }
            val bounded = SkillInputs.boundedLines(raw, skill.scope.speakers)
            val indexed = bounded.mapIndexed { i, l -> "L${i + 1}" to l }.toMap()
            val input = SkillInput(buildString {
                appendLine(BuiltinPromptTemplates.render("redo.skill_input_header", "DATE" to date.toString()))
                events.filter { it.first.startAt < end && it.first.endAt > start }.forEach { (e, _) -> appendLine("${SkillInputs.time(e.startAt)}～${SkillInputs.time(e
                    .endAt)} ${e.title}：${e.summary}") }
                appendLine(BuiltinPromptTemplates.render("skill.input_lines"))
                indexed.forEach { (id, l) -> appendLine("[$id] ${SkillInputs.time(l.startAt)} ${SkillInputs.speaker(l)}：${l.text}") }
            }, indexed)
            val (preset, key) = digestSettings.skillCredentials(skill.presetId)
            // 重新整理顺带重做的技能单独成行，用户才看得到是哪个技能扣的；同一次任务里同一技能合在一起
            val outer = currentCoroutineContext()[LedgerRun]?.id ?: LedgerRun.newId()
            val run = LedgerRun.skill(skill, RunAction.Redo, java.util.UUID.nameUUIDFromBytes("$outer:${skill.id}".encodeToByteArray()).toString())
            val reply = withContext(run) {
                digestSettings.failover.request(LlmUse.RedoSkill, db.memory(), llm::chatJson)(preset, key,
                    SkillPrompt.system(skill, files.prompt(skill.id), date), SkillInputs.user(input, hotwords()))
            }
            withContext(NonCancellable) { db.memory().addUsage(LocalDate.now().toString(), reply.promptTokens, reply.completionTokens, UsagePurpose.Skill, reply.cachedTokens) }
            val rows = SkillOutput.parse(reply.content, skill, date, input, System.currentTimeMillis(), false).rows
            val timed = rows.map { row ->
                if (skill.gate == null) row else app.resound.skills.core.SkillCardTiming.complete(
                    row.snapshot(), raw.map { it.snapshot() }, events.map { it.first.snapshot() }).android()
            }
            val accepted = timed.filter { SkillGateRules.cardFailure(skill.gate, gateLines, it.at, it.endAt) == null }
            if (accepted.size < rows.size) UpdateDiagnostics.record(context,
                "重做技能 ${skill.id}：门槛复核丢弃 ${rows.size - accepted.size} 张")
            accepted.take(skill.maxCardsPerDay)
        }
    }, pauseMillis = { digestSettings.pauseMinutes.value * 60_000L }, importSummary = { presetId ->
        app.resound.importer.AndroidImportKinds.generator(context, db, digestSettings, llm, hotwords, importCheckpoints.files, presetId)
    })
}
