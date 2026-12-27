package app.resound.ask.core

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.diagnostics.FailureNotes
import app.resound.ask.*
import app.resound.net.*
import app.resound.official.OfficialAskPlan
import app.resound.official.OfficialStrategyTrace
import app.resound.net.Arr as JSONArray
import app.resound.net.Obj as JSONObject
import kotlin.time.TimeSource
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** 与 Android 生命周期解耦，工具预算按调用数计数（不是按 HTTP 轮数）。 */
class AskEngineCore(
    private val stream: AskModel,
    private val definitions: String,
    private val search: suspend (String, String, MutableList<AskSource>) -> String,
    private val usage: suspend (Long, Long) -> Unit,
    private val propose: (suspend (String, List<AskSource>) -> ChangeProposal)? = null,
    private val mode: () -> AskMode = { AskMode.Tools },
    private val markFallback: (AskFailure, Boolean) -> Unit = { _, _ -> },
    private val recordFailure: (AskFailure) -> Unit = {},
    private val prefetch: suspend (String, AskContext?) -> AskContext,
    private val resolveStrategy: () -> app.resound.official.ResolvedStrategy? = { null },
    private val planningChanged: (Boolean) -> Unit = {},
    private val observeOutcome: (String) -> Unit = {},
    private val reader: AskPrefetchCore? = null,
    private val modelProfile: (() -> AskModelProfile)? = null,
    private val overrideProfile: (AskModelProfile) -> AskModelProfile = { it },
    private val observeEvidence: (List<AskSource>) -> Unit = {},
    private val observeQuestion: (JSONObject) -> Unit = {},
    private val observeDroppedFilter: (String, String) -> Unit = { _, _ -> },
    private val strategyCustomized: Boolean = false,
) {
    data class Update(val text: String, val sources: List<AskSource>, val progress: String?, val error: String? = null, val proposal: ChangeProposal? = null, val mode: AskMode = AskMode.Tools)

    suspend fun answer(system: String, history: List<AskMessage>, question: String, update: (Update) -> Unit) =
        answer(system, history, question, null, update)

    suspend fun answer(system: String, history: List<AskMessage>, question: String, context: AskContext?, update: (Update) -> Unit) {
        answerWithContext(system, history, question, { context?.forFollowUp(it) }, update)
    }

    suspend fun answerWithContext(system: String, history: List<AskMessage>, question: String,
        loadContext: suspend (Boolean?) -> AskContext?, update: (Update) -> Unit) {
        val strategy = resolveStrategy()
        val strategyTrace = OfficialStrategyTrace("ask", strategy?.version, strategyCustomized)
        var formatError = false
        fun report(outcome: String) {
            if (outcome == "format_error") formatError = true
            val label = if (formatError && outcome !in setOf("timeout","upstream_error")) "format_error" else outcome
            observeOutcome(label)
            try { strategy?.report(outcome = label) }
            catch (e: Exception) { FailureNotes.record("ask/report", e) }
        }
        val base = modelProfile?.invoke() ?: if (reader?.catalog != null) AskModelProfile() else {
            // 旧调用方允许只注入工具或预查函数。
            AskModelProfile(delivery = if (mode() == AskMode.Tools) AskDelivery.tools else AskDelivery.structured,
                understand = false, maxQueriesPerRound = if (strategy == null) MAX_TOOLS else AskModelProfile().maxQueriesPerRound)
        }
        val profile = overrideProfile(base.withStrategy(strategy?.overrides))
        val native = profile.delivery == AskDelivery.tools
        var currentMode = if (native) AskMode.Tools else AskMode.Prefetch
        val start = TimeSource.Monotonic.markNow()
        val rounds = JSONArray()
        val discarded = JSONArray()
        var firstMs: Long? = null
        var requests = 0
        val measured = AskModel { messages, tools, delta, tokens ->
            requests++
            val context = if (profile.understand && !native && !formatError) strategyTrace + OfficialAskPlan else strategyTrace
            withContext(context) { stream.call(messages,tools,delta,tokens) }
        }
        fun drop(source: String, field: String) {
            discarded.put(JSONObject().put("source",source).put("field",field))
            observeDroppedFilter(source,field)
        }
        val batch = reader?.takeIf { it.catalog != null }?.let {
            AskQueryBatch(it,profile,question,::drop) { stage, results ->
                rounds.put(JSONObject().put("stage",stage).put("queries",JSONArray(results.map { (query,signal) ->
                    JSONObject(signal.toString()).put("query",query.json())
                })))
            }
        }
        fun emit(value: Update) {
            if (firstMs == null && value.text.isNotBlank()) firstMs = start.elapsedNow().inWholeMilliseconds
            value.error?.let { recordFailure(when (it) {
                AskFailure.Empty.human -> AskFailure.Empty
                AskFailure.AnswerFormat.human -> AskFailure.AnswerFormat
                else -> AskFailure.Citation
            }) }
            update(value.copy(mode = currentMode))
        }
        suspend fun run(): String {
            emit(Update("", emptyList(), "正在查找相关记录…"))
            val first = history.indices.filter { history[it].role == AskRole.User }.takeLast(profile.historyTurns).firstOrNull()
            val recent = if (reader?.catalog == null && !profile.understand) history.takeLast(profile.historyTurns)
                else first?.let(history::drop).orEmpty()
            val settings = AskStrategyDefaults.values.overlay(strategy?.overrides ?: app.resound.official.StrategyValues())
            val limits = settings.params + mapOf("evidenceChars" to profile.evidenceChars,"maxItemsPerSource" to profile.maxItemsPerSource)
            val execution = reader?.let {
                AskPlanExecution(it, settings.copy(params = limits), ::drop) { messages ->
                    val schema = batch?.catalog?.querySchema
                    val tools = if (native && batch != null) batch.catalog.queryDefinitions() else "[]"
                    var prompt = 0L
                    var completion = 0L
                    planningChanged(true)
                    try {
                        val call = suspend { measured.call(messages,tools,{}, { p,c -> prompt=p; completion=c }) }
                        if (!native && profile.constrainedOutput && schema != null)
                            withContext(AskResponseFormat(planSchema(schema))) { call() } else call()
                    } finally {
                        planningChanged(false)
                        withContext(NonCancellable) { usage(prompt,completion) }
                    }
                }
            }
            val plan = if (profile.understand && execution != null) {
                execution.plan(question,recent,native = native)
                    .also { if (it == null) formatError = true }
            } else null
            val noLookup = plan?.needsLookup == false
            val context = if (noLookup) null else loadContext(plan?.followUp)?.withinBudget(profile.evidenceChars)
            val annotated = when {
                noLookup -> null
                batch != null -> {
                    val prior = recent.lastOrNull { it.role == AskRole.User }?.text.takeIf { plan?.followUp == true }
                    val selected = if (plan == null || plan.programWhenEmpty) batch.program(prior) else plan.queries
                    batch.collect(if (plan == null || plan.programWhenEmpty) "program" else "initial",selected,context)
                }
                plan != null && execution != null -> execution.collectLegacy(plan,question,context)
                currentMode == AskMode.Tools -> context
                reader != null -> reader.readCompact(question,context,limits)
                else -> prefetch(question,context)
            }
            observeEvidence(annotated?.sources.orEmpty())
            val answerPrompt = settings.prompts["answer"]?.takeIf { strategy?.overrides?.prompts?.containsKey("answer") == true }
                ?.let { reader?.catalog?.sourceNames(it) ?: it }
                ?.replace("{{TODAY}}",reader?.today().toString())?.replace("{{SOURCES}}",reader?.description().orEmpty())
            return answerOnce(answerPrompt ?: system, if (plan?.followUp == false) emptyList() else recent,
                question,annotated,currentMode,reader,::emit, answerPrompt, if (noLookup || formatError) 0 else profile.maxSupplementRounds,
                limits,noLookup,plan?.needsLookup == true,profile.maxQueriesPerRound,batch,measured,{ formatError = true },
                if (plan == null || execution == null || batch != null) null else { request ->
                    val next = execution.plan(question,recent,request,native = native)
                    if (next?.needsLookup == true) execution.collectLegacy(next,question,annotated) else null
                })
        }
        try {
            val result = withTimeout(180_000L) {
                try {
                    run()
                } catch (fallback: AskPrefetchRequired) {
                    if (batch != null) throw fallback
                    // 无目录的旧工具入口只在本题回落；带目录的调用在循环内保留已有资料。
                    if (fallback.reason != AskFailure.NoLookup) {
                        formatError = true
                        markFallback(fallback.reason,false)
                    }
                    currentMode = AskMode.Prefetch
                    run()
                }
            }
            report(result)
        } catch (e: NetLlmException) {
            report(when (e.type) {
                NetLlmError.TooSlow -> "timeout"
                NetLlmError.Format -> "format_error"
                else -> "upstream_error"
            })
            recordFailure(AskFailure.from(e, withTools = currentMode == AskMode.Tools))
            when {
                e.type == NetLlmError.Server -> throw NetLlmException(NetLlmError.Server, e.status, usage = e.usage)
                e.type == NetLlmError.Format && !e.truncated -> throw NetLlmException(NetLlmError.Format, e.status, AskFailure.AnswerFormat.human, e.usage)
                else -> throw e
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            report("timeout"); recordFailure(AskFailure.Timeout); throw e
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: AskServiceChanged) { throw e
        } catch (e: Exception) { report("upstream_error"); recordFailure(AskFailure.Query); throw e }
        finally {
            observeQuestion(JSONObject().put("profile",profile.json()).put("rounds",rounds)
                .put("supplementRounds",batch?.supplementRounds ?: 0).put("dropped",discarded).put("formatError",formatError)
                .put("firstMs",firstMs ?: JSONObject.NULL).put("totalMs",start.elapsedNow().inWholeMilliseconds)
                .put("modelCalls",requests))
        }
    }

    private suspend fun answerOnce(system: String, history: List<AskMessage>, question: String,
        context: AskContext?, mode: AskMode, adaptive: AskPrefetchCore?, update: (Update) -> Unit,
        answerPrompt: String? = null, rounds: Int = 1, prefetchLimits: Map<String, Int> = emptyMap(),
        plannedNoLookup: Boolean, plannedLookup: Boolean, toolLimit: Int = MAX_TOOLS, batch: AskQueryBatch?, model: AskModel, formatFailed: () -> Unit,
        plannedSupplement: (suspend (AskEvidenceRequest) -> AskContext?)? = null,
    ): String {
        var proposal: ChangeProposal? = null
        fun emit(value: Update) = update(value.copy(proposal = proposal))
        val firstSystem = if (batch != null) system else if (adaptive == null) system else listOfNotNull(answerPrompt ?: adaptive.readOnlySystem(),
            AskEvidenceRequest.instruction.takeIf { rounds > 0 }).joinToString("\n\n")
        var messages = if (plannedNoLookup) JSONArray()
            .put(JSONObject().put("role", "system").put("content", BuiltinPromptTemplates.render("ask.plan_no_lookup")))
            .put(JSONObject().put("role", "user").put("content", question))
        else messages(firstSystem, history, question, context, mode)
        val initialSources = context?.sources.orEmpty()
        val currentSources = context?.currentSources.orEmpty().toMutableList()
        var evidence = context
        val proposalSchema = batch?.catalog?.proposalTool?.getJSONObject("function")?.getJSONObject("parameters")?.takeIf { propose != null }
        val questionMessage = messages.getJSONObject(messages.length() - 1)
        fun onlyPrevious(cited: List<AskSource>, current: List<AskSource>) =
            context?.previous?.isNotEmpty() == true && context.followUp != true &&
                cited.isNotEmpty() && cited.none { it in current }
        var supplemented: AskEvidenceRequest? = null
        var supplementOnlyReportsMissing = false
        fun finishPartial(request: AskEvidenceRequest?, fallbackText: String = ""): String {
            val partial = AskCitations.parse(displayText(request?.partial ?: fallbackText), initialSources)
            val text = partial.text.takeIf { !partial.invalid && partial.sources.isNotEmpty() &&
                !onlyPrevious(partial.sources, context?.currentSources.orEmpty()) && !it.contains("DSML") }
            val missing = request?.missing?.let { "没找到能核实这部分的记录：${AskCitations.withoutMarkers(displayText(it))}" } ?: "没找到可核实的后续记录。"
            emit(Update(listOfNotNull(text, missing).joinToString("\n\n"), if (text == null) emptyList() else partial.sources, null))
            return if (partial.invalid && (plannedSupplement == null || initialSources.isNotEmpty())) "citation_failed"
                else if (text == null) "empty" else "ok"
        }
        var finalOnly = plannedNoLookup || rounds == 0
        var count = 0
        var repairing = false
        var formatRetry = false
        var recovering = false
        repeat(MAX_ROUNDS + rounds) {
            val allowQuery = batch != null && !finalOnly && !repairing && batch.supplementRounds < rounds
            if (batch != null && !plannedNoLookup) {
                messages = if (repairing) messages else messages(firstSystem, history, question, evidence, mode,
                    if (allowQuery) {
                        val key = if (mode == AskMode.Tools) "ask.query_tools" else "ask.query_answer"
                        val format = batch.catalog.answerFormat(proposalSchema, native = mode == AskMode.Tools)
                        BuiltinPromptTemplates.render(key,"FORMAT" to format)
                    } else BuiltinPromptTemplates.render("ask.tools_exhausted_system"), batch.signals)
            }
            if (batch == null && count >= toolLimit) messages.put(JSONObject().put("role", "system").put("content",
                BuiltinPromptTemplates.render("ask.tools_exhausted_system")))
            val sources = evidence?.sources ?: currentSources
            // 工具只给本轮结果编号。每轮重新附上旧资料，旧 ref 不会占用下一次检索的编号。
            val requestMessages = if (batch == null && mode == AskMode.Tools && count > 0 && !evidence?.previousText.isNullOrEmpty()) {
                JSONArray(messages.toString()).put(JSONObject().put("role", "user")
                    .put("content", "${evidence?.previousText}\n\n$question"))
            } else messages
            val waitForCurrentCitation = !evidence?.previousText.isNullOrEmpty() &&
                (context?.followUp != true || (mode == AskMode.Tools && count == 0))
            suspend fun requestReply(): AskReply? {
                val text = StringBuilder()
                var nextPreview = 1L
                var prompt = 0L; var completion = 0L
                return try {
                    val offered = when {
                        mode != AskMode.Tools || plannedNoLookup || repairing -> "[]"
                        batch == null -> if (count < toolLimit) definitions else "[]"
                        allowQuery -> if (propose != null) definitions else batch.catalog.queryDefinitions()
                        else -> "[]"
                    }
                    val call = suspend { model.call(requestMessages.toString(), offered, preview@{ delta ->
                        text.append(delta)
                        if (text.length < nextPreview) return@preview
                        // 短回答逐字显示。长回答只在长度增长约 1/32 时再解析全文，最终答复仍立即完整核验。
                        nextPreview = text.length.toLong() + maxOf(1, (text.length + 31L) / 32)
                        val snapshot = text.toString()
                        val visible = if (adaptive == null) snapshot else AskEvidenceRequest.visibleText(snapshot)
                        if (!(batch != null && AskTurn.envelope(visible)) && visible.isNotBlank() && !visible.contains("DSML")) {
                            val parsed = AskCitations.parse(displayText(visible, streaming = true), sources, streaming = true)
                            if (!waitForCurrentCitation || parsed.sources.any { it in currentSources }) {
                                emit(Update(parsed.text, parsed.sources, null))
                            }
                        }
                    }, { p, c -> prompt = p; completion = c }) }
                    if (allowQuery && batch!!.profile.constrainedOutput && mode == AskMode.Prefetch)
                        withContext(AskResponseFormat(answerSchema(batch.catalog.querySchema,proposalSchema))) { call() }
                    else call()
                } catch (e: NetLlmException) {
                    if (batch != null && allowQuery && !e.truncated && (e.type == NetLlmError.Format || e.status in setOf(400,422))) {
                        formatFailed()
                        finalOnly = true
                        return null
                    }
                    if (batch == null && mode == AskMode.Tools && !e.truncated &&
                        ((e.type == NetLlmError.Format && !repairing) || e.status == 400)) throw AskPrefetchRequired(AskFailure.from(e))
                    throw e
                } finally {
                    // 取消也保留已收到的 usage；未返回 usage 时计一次调用、token 为 0，不捏造用量。
                    withContext(NonCancellable) { usage(prompt, completion) }
                }
            }
            val raw = requestReply() ?: return@repeat
            // 模型把补查格式的示例原样抄回来时，按普通回答处理（去掉那一行，不补查、不显示缺口）
            val received = if (batch == null) raw else {
                val turn = AskTurn.decode(raw,batch.profile.delivery,batch.catalog)
                when {
                    turn is AskTurn.Answer -> raw.copy(value = raw.value.copy(content = turn.text))
                    turn is AskTurn.Proposal && allowQuery && propose != null && proposal == null -> {
                        try {
                            proposal = propose.invoke(turn.args.toString(),currentSources)
                            emit(Update(BuiltinPromptTemplates.render("ask.proposal_notice"),emptyList(),null))
                            return "ok"
                        } catch (_: IllegalArgumentException) {
                            formatFailed()
                            finalOnly = true
                            return@repeat
                        }
                    }
                    else -> {
                        val queries = (turn as? AskTurn.Queries)?.rows?.mapNotNull(batch::parse).orEmpty()
                        if (allowQuery && queries.isNotEmpty()) {
                            val before = batch.supplementRounds
                            val expanded = batch.collect("supplement",queries,evidence) {
                                emit(Update("",emptyList(),"正在补查相关记录…"))
                            }
                            finalOnly = batch.supplementRounds == before
                            evidence = expanded
                            observeEvidence(expanded.sources)
                            currentSources.clear()
                            currentSources.addAll(expanded.currentSources)
                            return@repeat
                        }
                        formatFailed()
                        if (recovering) {
                            emit(Update("这次没有收到可显示的回答，请重新提问。",emptyList(),null,AskFailure.AnswerFormat.human))
                            return "format_error"
                        }
                        recovering = true
                        finalOnly = true
                        return@repeat
                    }
                }
            }
            val reply = if (received.calls.isEmpty()) {
                val answer = if (adaptive != null && AskEvidenceRequest.isTemplateEcho(received.content))
                    AskEvidenceRequest.visibleText(received.content) else received.content
                received.copy(value = received.value.copy(content = AskCitations.body(answer)))
            } else received
            // 返回 null 表示沿用外层轮次预算再试一次。
            suspend fun handleAnswer(): String? {
                val body = reply.content.trimStart().removePrefix(NO_RECORDS)
                if (body.isBlank() || NO_RECORDS in body || ((plannedNoLookup || (batch != null && plannedLookup)) && NO_RECORDS in reply.content)) {
                    reply.diagnostics?.parsed(0, body.isBlank(), NetLlmError.Format)
                    formatFailed()
                    if (!formatRetry) {
                        formatRetry = true
                        emit(Update("", emptyList(), "正在重新获取回答…"))
                        return null
                    }
                    emit(Update("这次没有收到可显示的回答，请重新提问。", emptyList(), null,
                        if (body.isBlank()) "没有收到回答，请重试" else AskFailure.AnswerFormat.human))
                    return "format_error"
                }
                if (batch != null && AskEvidenceRequest.isRequest(reply.content)) {
                    formatFailed()
                    if (recovering) return finishPartial(AskEvidenceRequest.parse(reply.content))
                    recovering = true
                    finalOnly = true
                    return null
                }
                if (adaptive != null && AskEvidenceRequest.isRequest(reply.content)) {
                    val request = AskEvidenceRequest.parse(reply.content)
                    if (rounds > 0 && request != null && supplemented == null && !repairing) {
                        emit(Update("", emptyList(), "正在补查相关记录…"))
                        val expanded = if (plannedSupplement != null) plannedSupplement(request) else adaptive.supplement(question, context, request, prefetchLimits)
                        if (expanded != null) {
                            supplemented = request
                            supplementOnlyReportsMissing = expanded.currentSources.size == context?.currentSources.orEmpty().size
                            evidence = expanded
                            observeEvidence(expanded.sources)
                            currentSources.clear()
                            currentSources.addAll(expanded.currentSources)
                            messages = supplementMessages(question, expanded, request.missing, answerPrompt)
                            return null
                        }
                    }
                    return finishPartial(supplemented ?: request, AskEvidenceRequest.visibleText(reply.content).take(500))
                }
                val casual = !reply.content.contains("[^") && (reply.content.trimStart().startsWith(NO_RECORDS) ||
                    plannedNoLookup)
                val parsed = AskCitations.parse(displayText(reply.content), sources)
                if (!repairing && !parsed.invalid && (plannedSupplement != null || batch != null) && !plannedNoLookup &&
                    sources.isEmpty() && batch?.hasMissing != true && context?.text?.contains("\"reason\"") != true) {
                    emit(Update("没找到与本题相关的记录。", emptyList(), null))
                    return "empty"
                }
                reply.diagnostics?.parsed(items = parsed.sources.size, empty = parsed.text.isBlank(),
                    filtered = sources.isNotEmpty() && parsed.sources.isEmpty(),
                    error = if (parsed.invalid || reply.content.contains("DSML") || parsed.text.isBlank()) NetLlmError.Format else null)
                if (supplemented != null && (parsed.invalid || parsed.text.isBlank() || reply.content.contains("DSML") ||
                        (parsed.sources.none { it in currentSources && it !in context?.currentSources.orEmpty() } &&
                            !(supplementOnlyReportsMissing && parsed.text.contains("没找到"))))) {
                    return finishPartial(supplemented)
                }
                if (reply.content.contains("DSML")) {
                    if (batch == null && mode == AskMode.Tools) throw AskPrefetchRequired(AskFailure.ToolFormat)
                    if (batch != null && !recovering) {
                        formatFailed()
                        recovering = true
                        finalOnly = true
                        return null
                    }
                    emit(Update("", emptyList(), null, AskFailure.AnswerFormat.human)); return "format_error"
                }
                if (batch == null && mode == AskMode.Tools && !casual && count == 0 && context?.selected != true &&
                    parsed.text.isNotBlank()) throw AskPrefetchRequired(AskFailure.NoLookup)
                val previousOnly = onlyPrevious(parsed.sources, currentSources)
                if (previousOnly && (currentSources.isEmpty() || repairing)) {
                    emit(Update("没找到与本题相关的记录。", emptyList(), null))
                    return "empty"
                }
                val needsCitation = !casual && proposal == null && parsed.sources.isEmpty() && !onlyReportsMissing(parsed.text)
                val missing = needsCitation && sources.isNotEmpty() && parsed.text.isNotBlank()
                if (!repairing && (parsed.invalid || missing || previousOnly)) {
                    repairing = true
                    emit(Update("", emptyList(), "正在核对回答出处…"))
                    messages.put(JSONObject().put("role", "assistant").put("content", reply.content.take(4000)))
                    val validRefs = if (sources.isEmpty()) "空（没有可引用记录）" else "1 至 ${sources.size}"
                    val repair = BuiltinPromptTemplates.render("ask.citation_repair_system", "VALID_REFS" to validRefs)
                    messages.put(JSONObject().put("role", "system").put("content", repair))
                    return null
                }
                val error = when {
                    parsed.text.isBlank() -> "没有收到回答，请重试"
                    // 程序查过也不能让没有出处的经历结论通过。本轮没有任何可引用记录、且查询确有未命中时，
                    // 回答只能是“没找到”，不再要求出处（无论是否经过一次出处修复）。
                    needsCitation && !(sources.isEmpty() && batch?.hasMissing == true) ->
                        if (mode == AskMode.Prefetch) "没找到可核实的记录，请补充关键词或缩小时间范围"
                        else "回答缺少出处，请重新提问；常出现可在设置里检测模型"
                    else -> null
                }
                reply.diagnostics?.parsed(items = parsed.sources.size, empty = parsed.text.isBlank(),
                    filtered = sources.isNotEmpty() && parsed.sources.isEmpty(), error = error?.let { NetLlmError.Format })
                emit(Update(parsed.text, parsed.sources, null, error))
                return when {
                    parsed.text.isBlank() -> "empty"
                    error != null && (repairing || sources.isNotEmpty()) -> "citation_failed"
                    casual -> "no_lookup"
                    parsed.sources.isEmpty() -> "empty"
                    else -> "ok"
                }
            }
            if (reply.calls.isEmpty()) return handleAnswer() ?: return@repeat
            reply.diagnostics?.parsed(items = reply.calls.size, empty = false,
                error = if (repairing) NetLlmError.Format else null)
            if (mode == AskMode.Prefetch || repairing) {
                emit(Update("", emptyList(), null, "模型未完成出处核对，已停止自动重试")); return "citation_failed"
            }
            if (context?.previous?.isNotEmpty() == true) questionMessage.put("content", question)
            messages.put(reply.message())
            suspend fun runTools() {
                for (call in reply.calls) {
                    val result = if (count >= toolLimit) {
                        JSONObject().put("error", BuiltinPromptTemplates.render("ask.tools_exhausted_reply"))
                    } else {
                        count++
                        try {
                            val args = try { JSONObject(call.arguments) } catch (e: Exception) {
                                throw AskArgumentFormatException(e)
                            }
                            emit(Update("", emptyList(), progress(call.name, args)))
                            if (call.name == "propose_change") {
                                require(proposal == null) { "一条回答最多一个改动" }
                                val handler = requireNotNull(propose)
                                proposal = handler(args.toString(), currentSources)
                                emit(Update("", emptyList(), "已准备确认卡片，等待你确认"))
                                JSONObject().put("pending", true).put("summary", proposal!!.action.summary)
                                    .put("detail", proposal!!.action.detail).put("notice", BuiltinPromptTemplates.render("ask.proposal_notice"))
                            } else {
                                JSONObject(search(call.name, args.toString(), currentSources))
                            }
                        } catch (caught: AskArgumentFormatException) {
                            FailureNotes.record("ask/core/AskEngineCore.kt:150", caught)

                            reply.diagnostics?.parsed(items = reply.calls.size, empty = false, error = NetLlmError.Format)
                            JSONObject().put("error", BuiltinPromptTemplates.render("ask.invalid_tool_arguments"))
                        } catch (caught: IllegalArgumentException) {
                            FailureNotes.record("ask/core/AskEngineCore.kt:153", caught)
                            JSONObject().put("error", BuiltinPromptTemplates.render("ask.invalid_tool_arguments"))
                        }
                    }
                    messages.put(JSONObject().put("role", "tool").put("tool_call_id", call.id).put("content", result.toString()))
                }
            }
            runTools()
            evidence = context?.withCurrent(context.currentText, currentSources.toList())
            emit(Update("", emptyList(), "正在整理找到的内容…"))
        }
        emit(Update("", emptyList(), null, "查询次数已达上限，请缩小问题范围"))
        return "citation_failed"
    }

    private fun supplementMessages(question: String, context: AskContext, missing: String, answerPrompt: String?): JSONArray = JSONArray()
        .put(JSONObject().put("role", "system").put("content",
            listOfNotNull(answerPrompt, BuiltinPromptTemplates.render("ask.supplement_system")).joinToString("\n\n")))
        .put(JSONObject().put("role", "user").put("content",
            BuiltinPromptTemplates.render("ask.supplement_user", "QUESTION" to question, "MISSING" to missing, "CONTEXT" to context.text)))

    private fun messages(system: String, history: List<AskMessage>, question: String, context: AskContext?, mode: AskMode, instruction: String? = null, signals: JSONArray? = null): JSONArray {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", system +
            (instruction?.let { "\n" + it } ?: if (mode == AskMode.Prefetch) BuiltinPromptTemplates.render("ask.prefetch_suffix") else "") +
            BuiltinPromptTemplates.render("ask.system_suffix")))
        val refreshed = context?.sources.orEmpty().associateBy { it.kind to it.id }
        history.forEach {
            // 上轮错误答案、以及未重新核验的旧回答不进入证据上下文，防止已删记录从聊天摘要复活。
            if (it.role == AskRole.Assistant && (it.error != null || it.sources.any { source ->
                refreshed[source.kind to source.id]?.quote != source.quote
            })) return@forEach
            messages.put(JSONObject().put("role", if (it.role == AskRole.User) "user" else "assistant")
                .put("content", AskCitations.withoutMarkers(it.text).take(4000)))
        }
        messages.put(JSONObject().put("role", "user").put("content", listOfNotNull(context?.text, signals?.takeIf { it.length() > 0 }?.let { JSONObject().put("queryStatus",it).toString() }, question).joinToString("\n\n")))
        return messages
    }

    private fun onlyReportsMissing(text: String): Boolean {
        val clauses = text.split('。','！','？','；','，',',',';','!','?','\n').filter(String::isNotBlank)
        return clauses.isNotEmpty() && clauses.all { clause ->
            listOf("没找到","未找到","没查到","未查到","没有记录","没有相关记录","无相关记录").any(clause::contains)
        }
    }

    private fun displayText(text: String, streaming: Boolean = false): String {
        val trimmed = text.trimStart()
        if (trimmed.isNotEmpty() && NO_RECORDS.startsWith(trimmed)) return ""
        val body = if (trimmed.startsWith(NO_RECORDS)) trimmed.removePrefix(NO_RECORDS).trimStart() else text
        val visible = body.substringBefore(NO_RECORDS).substringBefore("DSML")
        // 流式响应可能在标记的任意两个字之间断开。
        val tail = (1 until NO_RECORDS.length).lastOrNull { visible.endsWith(NO_RECORDS.take(it)) }
        val toolTail = if (!streaming) null else (1 until "DSML".length).lastOrNull { visible.endsWith("DSML".take(it)) }
        return visible.dropLast(maxOf(tail ?: 0,toolTail ?: 0))
    }
    private companion object {
        const val NO_RECORDS = "[无需记录]"
        const val MAX_ROUNDS = 8
        const val MAX_TOOLS = 6
    }

    private fun progress(name: String, args: JSONObject): String {
        val keyword = args.optJSONArray("keywords")?.optString(0)?.take(16)?.takeIf { it.isNotBlank() }
        return when {
            name == "apps_during" -> "正在查手机使用记录…"
            name == "get_day" -> "正在翻 ${args.optString("date").take(10)} 的记录…"
            keyword != null -> "正在找关于‘$keyword’的${if (name == "search_lines") "原话" else "事"}…"
            name == "search_lines" -> "正在翻${args.optString("from").take(16)}的原话…"
            name == "list_items" -> "正在查${args.optString("category").ifBlank { "待办和提取项" }.take(12)}…"
            else -> "正在查找相关事件…"
        }
    }
}

class AskServiceChanged : RuntimeException()
