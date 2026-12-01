package app.resound.digest

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 存取只保存模型能力和计数，不含密钥、原话、响应；平台负责本机持久化。 */
interface LlmAdaptiveStore {
    fun read(key: String): String?
    fun write(key: String, value: String)
}
fun llmModelKey(preset: LlmPreset): String = "${preset.id.length}:${preset.id}${preset.model}"

class LlmBatchBudget(private val store: LlmAdaptiveStore) {
    @Serializable private data class State(val maxChars: Int = DEFAULT, val thinking: Boolean = false, val successes: Int = 0,
        val thinkingBudgetApplied: Boolean = false, val rev: Int = 0)
    private val mutex = Mutex()
    private fun read(p: LlmPreset): State = runCatching { Json.decodeFromString<State>(store.read(llmModelKey(p)) ?: "{}") }
        .getOrDefault(State(rev = REV)).let { it.copy(maxChars = it.maxChars.coerceIn(MINIMUM, DEFAULT), successes = it.successes.coerceIn(0, 1)) }
        .let { s ->
            // 0.7.2 前截断也会永久减半，很多人被缩到最小、一轮切成好几批：升级时恢复一次
            if (s.rev >= REV) s else s.copy(maxChars = if (s.thinking) THINKING else DEFAULT, successes = 0, rev = REV).also { write(p, it) }
        }
    private fun write(p: LlmPreset, s: State) = store.write(llmModelKey(p), Json.encodeToString(State.serializer(), s))
    private fun thinkingBudget(s: State, userThinking: Boolean): State =
        if (s.thinking && !userThinking && !s.thinkingBudgetApplied)
            s.copy(maxChars = minOf(s.maxChars, THINKING), thinkingBudgetApplied = true) else s
    suspend fun current(p: LlmPreset, userThinking: Boolean = false): Int = mutex.withLock {
        val s = read(p); val next = thinkingBudget(s, userThinking)
        if (next != s) write(p, next)
        next.maxChars
    }
    suspend fun observedThinking(p: LlmPreset, userThinking: Boolean) = mutex.withLock {
        val s = read(p)
        val next = thinkingBudget(s.copy(thinking = true), userThinking)
        if (next != s) write(p, next)
    }
    /** shrink 只用于“太慢”：慢模型需要小批次。截断只拆当前这一批重试，不动以后的上限 */
    suspend fun failed(p: LlmPreset, shrink: Boolean) = mutex.withLock {
        val s = read(p)
        write(p, s.copy(maxChars = if (shrink) maxOf(MINIMUM, s.maxChars / 2) else s.maxChars, successes = 0))
    }
    suspend fun succeeded(p: LlmPreset) = mutex.withLock {
        val s = read(p)
        // 连续成功两次就翻倍，几轮内回到默认，不再长期切碎
        write(p, if (s.successes == 1) s.copy(maxChars = minOf(DEFAULT, s.maxChars * 2), successes = 0)
            else s.copy(successes = s.successes + 1))
    }
    companion object { const val DEFAULT = 40_000; const val MINIMUM = 4_000; const val THINKING = 20_000; private const val REV = 1 }
}

/** 连续超时按服务商统计，不把正常成功、其他错误夹在中间也算连续。 */
class LlmSlowStreak(private val store: LlmAdaptiveStore) {
    private val mutex = Mutex()
    suspend fun result(p: LlmPreset, tooSlow: Boolean): String? = mutex.withLock {
        val count = if (tooSlow) ((store.read(p.id)?.toIntOrNull() ?: 0) + 1).coerceAtMost(2) else 0
        store.write(p.id, count.toString())
        if (count >= 2) SLOW_MODEL_TEXT else null
    }
}
const val SLOW_MODEL_TEXT = "这个模型较慢，已自动把每批改小，整理会久一点"
