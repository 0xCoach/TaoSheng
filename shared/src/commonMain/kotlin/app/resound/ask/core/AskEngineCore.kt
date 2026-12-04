package app.resound.ask.core

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.diagnostics.FailureNotes
import app.resound.ask.*
import app.resound.net.*
import app.resound.official.OfficialAskPlan
import app.resound.net.Arr as JSONArray
import app.resound.net.Obj as JSONObject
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
    private val adaptivePrefetch: () -> AskPrefetchCore? = { null },
    private val resolveStrategy: () -> app.resound.official.ResolvedStrategy? = { null },
    private val planningChanged: (Boolean) -> Unit = {},
    private val observeOutcome: (String) -> Unit = {},
    private val catalogReader: AskPrefetchCore? = null,
    private val observeDroppedFilter: (String, String) -> Unit = { _, _ -> },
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
        var formatError = false
        fun report(outcome: String) {
            val label = if (formatError) "format_error" else outcome
            observeOutcome(label)
            try { strategy?.report(outcome = label) }
            catch (e: Exception) { FailureNotes.record("ask/report", e) }
        }
        val officialTools = strategy?.switches?.get("strategy")?.content == "tools"
        val toolLimit = if (officialTools) (strategy?.params?.get("maxToolCalls") ?: 3).coerceIn(1, MAX_TOOLS) else MAX_TOOLS
        var currentMode = if (officialTools) AskMode.Tools else mode()
        fun emit(value: Update) {
            value.error?.let { recordFailure(when (it) {
                AskFailure.Empty.human -> AskFailure.Empty
                AskFailure.AnswerFormat.human -> AskFailure.AnswerFormat
                else -> AskFailure.Citation
            }) }
            update(value.copy(mode = currentMode))
        }
        suspend fun run() {
            emit(Update("", emptyList(), if (currentMode == AskMode.Prefetch) "正在由程序查找相关记录…" else "正在查找相关记录…"))
            val adaptive = if (currentMode == AskMode.Prefetch) adaptivePrefetch() else null
            val planMode = adaptive != null && strategy?.switches?.get("strategy")?.content == "plan"
            val turns = strategy?.params?.get("historyTurns") ?: 12
            val recent = if (planMode || strategy?.overrides?.params?.containsKey("historyTurns") == true) {
                val first = history.indices.filter { history[it].role == AskRole.User }.takeLast(turns).firstOrNull()
                first?.let(history::drop).orEmpty()
            } else history.takeLast(12)
            val rounds = strategy?.params?.get("maxSupplementRounds") ?: 1
            if (planMode) {
                val outcome = withContext(OfficialAskPlan) {
                    val execution = AskPlanExecution(requireNotNull(adaptive), requireNotNull(strategy).merged, observeDroppedFilter) { messages ->
                        var prompt = 0L
                        var completion = 0L
                        planningChanged(true)
                        try { stream.call(messages, "[]", {}, { p, c -> prompt = p; completion = c }) }
                        finally {
                            planningChanged(false)
                            withContext(NonCancellable) { usage(prompt, completion) }
                        }
                    }
                    val plan = execution.plan(question, recent, includeStatus = adaptive.catalog == null) ?: return@withContext null
                    if (!plan.needsLookup) {
                        return@withContext answerOnce(system, emptyList(), question, null, currentMode, adaptive, ::emit,
                            rounds = 0, plannedNoLookup = true)
                    }
                    val evidence = execution.collect(plan, question, loadContext(plan.followUp))
                    try {
                        answerOnce(execution.answerPrompt, if (plan.followUp) recent else emptyList(),
                            question, evidence, currentMode, adaptive, ::emit, execution.answerPrompt, rounds) { request ->
                            val next = execution.plan(question, recent, request) ?: throw InvalidSupplementPlan()
                            if (next.needsLookup) execution.collect(next, question, evidence) else null
                        }
                    } catch (_: InvalidSupplementPlan) { null }
                }
                if (outcome != null) {
                    report(outcome)
                    return
                }
                formatError = true
            }
            val overrides = strategy?.overrides
            val limits = overrides?.params.orEmpty()
            // 兼容预查路径也先判定是否需要个人资料。只给问题、日历和目录，尚未读取记录。
            val decision = if (!planMode && currentMode == AskMode.Prefetch && catalogReader != null) {
                val classifier = AskPlanExecution(catalogReader, AskStrategyDefaults.values, observeDroppedFilter) { messages ->
                    var prompt = 0L
                    var completion = 0L
                    try { stream.call(messages, "[]", {}, { p, c -> prompt = p; completion = c }) }
                    finally { withContext(NonCancellable) { usage(prompt, completion) } }
                }
                classifier.plan(question, recent, includeStatus = false)
            } else null
            if (decision?.needsLookup == false) {
                report(answerOnce(system, emptyList(), question, null, currentMode, adaptive, ::emit, rounds = 0, plannedNoLookup = true))
                return
            }
            val context = loadContext(decision?.followUp)?.withinBudget(limits["evidenceChars"])
            val evidence = when {
                decision != null && decision.sources.isNotEmpty() && catalogReader != null ->
                    AskPlanExecution(catalogReader, AskStrategyDefaults.values.copy(params = AskStrategyDefaults.values.params + limits)) {
                        error("收集资料不调用模型")
                    }.collect(decision, question, context)
                decision?.followUp == true && catalogReader != null ->
                    catalogReader.readFollowing(question, recent.last { it.role == AskRole.User }.text, context, limits)
                adaptive != null -> adaptive.readCompact(question, context, limits)
                currentMode == AskMode.Prefetch -> prefetch(question, context)
                else -> context
            }
            report(answerOnce(system, if (decision?.followUp == false) emptyList() else recent, question, evidence, currentMode, adaptive, ::emit,
                answerPrompt = adaptive?.let { overrides?.prompts?.get("answer")?.replace("{{TODAY}}", it.today().toString()) },
                rounds = rounds, prefetchLimits = limits, toolLimit = toolLimit, officialTools = officialTools))
        }
        try {
            try { run() } catch (fallback: AskPrefetchRequired) {
                // 偶尔一次没查记录不代表不会查：只这次改用程序先查，不永久标记。
                if (officialTools) formatError = true
                else if (fallback.reason != AskFailure.NoLookup) markFallback(fallback.reason, fallback.actualFailure)
                currentMode = AskMode.Prefetch
                run() // 同一次问答只兜底一次，丢弃失败轮的文字和工具消息。
            }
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
    }

    private suspend fun answerOnce(system: String, history: List<AskMessage>, question: String,
        context: AskContext?, mode: AskMode, adaptive: AskPrefetchCore?, update: (Update) -> Unit,
        answerPrompt: String? = null, rounds: Int = 1, prefetchLimits: Map<String, Int> = emptyMap(),
        plannedNoLookup: Boolean = false, toolLimit: Int = MAX_TOOLS, officialTools: Boolean = false,
        plannedSupplement: (suspend (AskEvidenceRequest) -> AskContext?)? = null,
    ): String {
        var proposal: ChangeProposal? = null
        fun emit(value: Update) = update(value.copy(proposal = proposal))
        val firstSystem = if (adaptive == null) system else listOfNotNull(answerPrompt ?: adaptive.readOnlySystem(),
            AskEvidenceRequest.instruction.takeIf { rounds > 0 }).joinToString("\n\n")
        var messages = if (plannedNoLookup) JSONArray()
            .put(JSONObject().put("role", "system").put("content", BuiltinPromptTemplates.render("ask.plan_no_lookup")))
            .put(JSONObject().put("role", "user").put("content", question))
        else messages(firstSystem, history, question, context, mode)
        val initialSources = context?.sources.orEmpty()
        val currentSources = context?.currentSources.orEmpty().toMutableList()
        var evidence = context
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
            val missing = request?.missing?.let { "没找到能核实这部分的记录：${displayText(it)}" } ?: "没找到可核实的后续记录。"
            emit(Update(listOfNotNull(text, missing).joinToString("\n\n"), if (text == null) emptyList() else partial.sources, null))
            return if (partial.invalid && (plannedSupplement == null || initialSources.isNotEmpty())) "citation_failed"
                else if (text == null) "empty" else "ok"
        }
        var count = 0
        var repairing = false
        var formatRetry = false
        var overviewSent = false
        repeat(MAX_ROUNDS) {
            if (count >= toolLimit) messages.put(JSONObject().put("role", "system").put("content",
                BuiltinPromptTemplates.render("ask.tools_exhausted_system")))
            val sources = evidence?.sources ?: currentSources
            // 工具只给本轮结果编号。每轮重新附上旧资料，旧 ref 不会占用下一次检索的编号。
            val requestMessages = if (mode == AskMode.Tools && count > 0 && !evidence?.previousText.isNullOrEmpty()) {
                JSONArray(messages.toString()).put(JSONObject().put("role", "user")
                    .put("content", "${evidence?.previousText}\n\n$question"))
            } else messages
            val waitForCurrentCitation = !evidence?.previousText.isNullOrEmpty() &&
                (context?.followUp != true || (mode == AskMode.Tools && count == 0))
            var text = ""
            var prompt = 0L; var completion = 0L
            val raw = try {
                stream.call(requestMessages.toString(), if (mode == AskMode.Tools && count < toolLimit && !repairing) definitions else "[]", { delta ->
                    text += delta
                    val visible = if (adaptive == null) text else AskEvidenceRequest.visibleText(text)
                    if (visible.isNotBlank() && !visible.contains("DSML")) {
                        val parsed = AskCitations.parse(displayText(visible), sources)
                        if (!waitForCurrentCitation || parsed.sources.any { it in currentSources }) {
                            emit(Update(parsed.text, parsed.sources, null))
                        }
                    }
                }, { p, c -> prompt = p; completion = c })
            } catch (e: NetLlmException) {
                if (mode == AskMode.Tools && !e.truncated &&
                    ((e.type == NetLlmError.Format && !repairing) || e.status == 400)) throw AskPrefetchRequired(AskFailure.from(e))
                throw e
            } finally {
                // 取消也保留已收到的 usage；未返回 usage 时计一次调用、token 为 0，不捏造用量。
                withContext(NonCancellable) { usage(prompt, completion) }
            }
            // 模型把补查格式的示例原样抄回来时，按普通回答处理（去掉那一行，不补查、不显示缺口）
            val reply = if (adaptive != null && raw.calls.isEmpty() && AskEvidenceRequest.isTemplateEcho(raw.content))
                raw.copy(value = raw.value.copy(content = AskEvidenceRequest.visibleText(raw.content))) else raw
            if (reply.calls.isEmpty()) {
                val body = reply.content.trimStart().removePrefix(NO_RECORDS)
                if (body.isBlank() || NO_RECORDS in body || (plannedNoLookup && NO_RECORDS in reply.content)) {
                    reply.diagnostics?.parsed(0, body.isBlank(), NetLlmError.Format)
                    if (!formatRetry) {
                        formatRetry = true
                        emit(Update("", emptyList(), "正在重新获取回答…"))
                        return@repeat
                    }
                    emit(Update("这次没有收到可显示的回答，请重新提问。", emptyList(), null,
                        if (body.isBlank()) "没有收到回答，请重试" else AskFailure.AnswerFormat.human))
                    return "format_error"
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
                            currentSources.clear()
                            currentSources.addAll(expanded.currentSources)
                            messages = supplementMessages(question, expanded, request.missing, answerPrompt)
                            return@repeat
                        }
                    }
                    return finishPartial(supplemented ?: request, AskEvidenceRequest.visibleText(reply.content).take(500))
                }
                val casual = !reply.content.contains("[^") && (reply.content.trimStart().startsWith(NO_RECORDS) ||
                    plannedNoLookup)
                if (plannedSupplement != null && sources.isEmpty() && ("[^" in reply.content || context?.text?.contains("\"reason\"") != true)) {
                    emit(Update("没找到与本题相关的记录。", emptyList(), null))
                    return "empty"
                }
                val parsed = AskCitations.parse(displayText(reply.content), sources)
                reply.diagnostics?.parsed(items = parsed.sources.size, empty = parsed.text.isBlank(),
                    filtered = sources.isNotEmpty() && parsed.sources.isEmpty(),
                    error = if (parsed.invalid || reply.content.contains("DSML") || parsed.text.isBlank()) NetLlmError.Format else null)
                if (supplemented != null && (parsed.invalid || parsed.text.isBlank() || reply.content.contains("DSML") ||
                        (parsed.sources.none { it in currentSources && it !in context?.currentSources.orEmpty() } &&
                            !(supplementOnlyReportsMissing && parsed.text.contains("没找到"))))) {
                    return finishPartial(supplemented)
                }
                if (reply.content.contains("DSML")) {
                    if (mode == AskMode.Tools) throw AskPrefetchRequired(AskFailure.ToolFormat)
                    emit(Update("", emptyList(), null, AskFailure.AnswerFormat.human)); return "format_error"
                }
                if (mode == AskMode.Tools && !casual && count == 0 && context?.selected != true &&
                    parsed.text.isNotBlank()) throw AskPrefetchRequired(AskFailure.NoLookup)
                val previousOnly = onlyPrevious(parsed.sources, currentSources)
                if (previousOnly && (currentSources.isEmpty() || repairing)) {
                    emit(Update("没找到与本题相关的记录。", emptyList(), null))
                    return "empty"
                }
                val missing = !casual && proposal == null && sources.isNotEmpty() && parsed.sources.isEmpty() &&
                    parsed.text.isNotBlank() && !parsed.text.contains("没找到")
                if (!repairing && (parsed.invalid || missing || previousOnly)) {
                    repairing = true
                    emit(Update("", emptyList(), "正在核对回答出处…"))
                    messages.put(JSONObject().put("role", "assistant").put("content", reply.content.take(4000)))
                    val validRefs = if (sources.isEmpty()) "空（没有可引用记录）" else "1 至 ${sources.size}"
                    val repair = BuiltinPromptTemplates.render("ask.citation_repair_system", "VALID_REFS" to validRefs)
                    messages.put(JSONObject().put("role", "system").put("content", repair))
                    return@repeat
                }
                val error = when {
                    parsed.invalid -> "回答出处仍无法核实，已停止自动重试。请指定事件或补充关键词。"
                    parsed.text.isBlank() -> "没有收到回答，请重试"
                    // 程序查过也不能让没有出处的经历结论通过。
                    !casual && proposal == null && parsed.sources.isEmpty() && !parsed.text.contains("没找到") ->
                        if (mode == AskMode.Prefetch) "没找到可核实的记录，请补充关键词或缩小时间范围"
                        else "回答缺少出处，请重新提问；常出现可在设置里检测模型"
                    else -> null
                }
                reply.diagnostics?.parsed(items = parsed.sources.size, empty = parsed.text.isBlank(),
                    filtered = sources.isNotEmpty() && parsed.sources.isEmpty(), error = error?.let { NetLlmError.Format })
                emit(Update(parsed.text, parsed.sources, null, error))
                return when {
                    parsed.text.isBlank() -> "empty"
                    parsed.invalid || (error != null && sources.isNotEmpty()) -> "citation_failed"
                    casual -> "no_lookup"
                    parsed.sources.isEmpty() -> "empty"
                    else -> "ok"
                }
            }
            reply.diagnostics?.parsed(items = reply.calls.size, empty = false,
                error = if (repairing) NetLlmError.Format else null)
            if (mode == AskMode.Prefetch || repairing) {
                emit(Update("", emptyList(), null, "模型未完成出处核对，已停止自动重试")); return "citation_failed"
            }
            if (context?.previous?.isNotEmpty() == true) questionMessage.put("content", question)
            messages.put(reply.message())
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
                            val result = JSONObject(search(call.name, args.toString(), currentSources))
                            val catalog = catalogReader?.catalog
                            if (!overviewSent && catalog != null) {
                                overviewSent = true
                                val overview = catalog.overview(AskQuestionTime.parse(question, catalogReader.today()),
                                    (AskPrefetchCore.MATERIAL_BUDGET - result.toString().length).coerceAtLeast(0) / 2, currentSources)
                                if (overview.isNotEmpty()) JSONObject().put("overview", JSONArray(overview)).apply {
                                    for (key in result.keys()) put(key, result.get(key))
                                } else result
                            } else result
                        }
                    } catch (caught: AskArgumentFormatException) {
                        FailureNotes.record("ask/core/AskEngineCore.kt:150", caught)

                        reply.diagnostics?.parsed(items = reply.calls.size, empty = false, error = NetLlmError.Format)
                        if (officialTools) throw AskPrefetchRequired(AskFailure.ToolFormat)
                        JSONObject().put("error", BuiltinPromptTemplates.render("ask.invalid_tool_arguments"))
                    } catch (caught: IllegalArgumentException) {
                        FailureNotes.record("ask/core/AskEngineCore.kt:153", caught)
                        if (officialTools) throw AskPrefetchRequired(AskFailure.ToolFormat)

                        JSONObject().put("error", BuiltinPromptTemplates.render("ask.invalid_tool_arguments"))
                    }
                }
                messages.put(JSONObject().put("role", "tool").put("tool_call_id", call.id).put("content", result.toString()))
            }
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

    private fun messages(system: String, history: List<AskMessage>, question: String, context: AskContext?, mode: AskMode): JSONArray {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", system +
            (if (mode == AskMode.Prefetch) BuiltinPromptTemplates.render("ask.prefetch_suffix") else "") +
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
        messages.put(JSONObject().put("role", "user").put("content", listOfNotNull(context?.text, question).joinToString("\n\n")))
        return messages
    }

    private fun displayText(text: String): String {
        val trimmed = text.trimStart()
        if (trimmed.isNotEmpty() && NO_RECORDS.startsWith(trimmed)) return ""
        val body = if (trimmed.startsWith(NO_RECORDS)) trimmed.removePrefix(NO_RECORDS).trimStart() else text
        val visible = body.substringBefore(NO_RECORDS)
        // 流式响应可能在标记的任意两个字之间断开。
        val tail = (1 until NO_RECORDS.length).lastOrNull { visible.endsWith(NO_RECORDS.take(it)) }
        return if (tail == null) visible else visible.dropLast(tail)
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

private class InvalidSupplementPlan : RuntimeException()
class AskServiceChanged : RuntimeException()
