package app.resound.digest

import app.resound.platform.NowMillis

/** 存储由平台实现；方法提供单次快照/原子更新，配置代次防止旧请求污染新配置。 */
interface FailoverStore {
    fun cooling(id: String): FailoverCooling?
    fun coolingSnapshot(ids: List<String>): Map<String, FailoverCooling>
    fun coolIfCurrent(id: String, generation: Long, cooling: FailoverCooling)
}
data class FailoverCooling(val until: Long, val reason: String, val error: Exception)
data class FailoverCandidate(val preset: LlmPreset, val key: String, val generation: Long)
data class FailoverFailure(val reason: String, val capacity: Boolean = false, val format: Boolean = false,
    val rejected: Boolean = false, val longCooling: Boolean = false, val cool: Boolean = true,
    val needsUser: Boolean = false, val continueAfterNeedsUser: Boolean = false)

/** 选择、容量递增、冷却、最多三次与错误优先级；I/O、凭据及异常类型映射均由安卓插口提供。 */
class FailoverRules(private val store: FailoverStore, private val now: NowMillis,
    private val capacity: (LlmPreset) -> Int,
    private val classify: (Exception) -> FailoverFailure?,
    private val safeCoolingError: (Exception) -> Exception,
    private val exhausted: (Exception, String) -> Exception) {
    suspend fun <T> execute(primary: LlmPreset, candidates: List<FailoverCandidate>, enabled: Boolean,
        canSwitch: () -> Boolean, switched: (LlmPreset, String) -> Unit,
        classifyHere: ((Exception) -> FailoverFailure?)? = null,
        eligible: (FailoverCandidate) -> Boolean = { true },
        unavailable: (() -> Exception)? = null,
        prepare: suspend (FailoverCandidate) -> (suspend () -> T)): Pair<T, LlmPreset> {
        val classify = classifyHere ?: this.classify
        val attemptLimit = 3
        fun ordered(list: List<FailoverCandidate>): List<FailoverCandidate> {
            if (!enabled) return list
            val cooling = store.coolingSnapshot(list.map { it.preset.id })
            return list.sortedBy { (cooling[it.preset.id]?.until ?: 0) > now.now() }
        }
        val available = candidates.filter(eligible)
        // 先按原有顺序检查前三个候选，准备阶段被跳过的名额再由后续候选补入。
        var remaining = (ordered(available.take(attemptLimit)) + ordered(available.drop(attemptLimit))).toMutableList()
        var attempts = 0
        val errors = linkedMapOf<String, Exception>()
        var minimumCapacity = -1
        val initialReason = store.cooling(primary.id)?.reason
        while (remaining.isNotEmpty() && attempts < attemptLimit) {
            val candidate = remaining.removeAt(0)
            val preset = candidate.preset
            if (!eligible(candidate) || capacity(preset) <= minimumCapacity) continue
            try {
                val request = prepare(candidate)
                attempts++
                val result = request()
                if (preset.id != primary.id) switched(preset, errors.values.firstOrNull()?.let { classify(it)?.reason } ?: initialReason ?: "主模型暂不可用")
                return result to preset
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                val failure = classify(e) ?: throw e
                if (!enabled || !canSwitch() || failure.format || (failure.needsUser && !failure.continueAfterNeedsUser)) throw e
                errors[preset.id] = e
                if (failure.capacity) {
                    minimumCapacity = maxOf(minimumCapacity, capacity(preset))
                    remaining = ordered(candidates.filter { eligible(it) && it.preset.id !in errors && capacity(it.preset) > minimumCapacity }).toMutableList()
                } else if (!failure.rejected && failure.cool && !failure.needsUser) {
                    store.coolIfCurrent(preset.id, candidate.generation, FailoverCooling(
                        now.now() + (if (failure.longCooling) 30 else 5) * 60_000L, failure.reason, safeCoolingError(e)))
                }
            }
        }
        errors.values.firstOrNull { classify(it)?.needsUser == true }?.let { throw it }
        if (errors.isEmpty() && unavailable != null) throw unavailable()
        // 主模型这一轮没真正试过时，报错来自之前的冷却记录：要说清楚，不能当成刚发生的错误。
        val primaryCooling = candidates.firstOrNull { it.preset.id == primary.id }?.takeIf(eligible)?.let { store.cooling(primary.id) }
        val stale = errors[primary.id] == null && primaryCooling != null
        val error = errors[primary.id] ?: primaryCooling?.error ?: errors.values.first()
        throw exhausted(error, (if (stale) "（主模型刚失败过，这次没重试；改了设置后点“测试连接”可立即恢复）" else "") +
            if (candidates.size > 1) "；备用模型也没成功" else "")
    }
}
