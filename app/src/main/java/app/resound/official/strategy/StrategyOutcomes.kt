package app.resound.official.strategy

import app.resound.official.ResolvedStrategy
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal class StrategyOutcomes(
    private val load: () -> String?,
    private val save: (String) -> Unit,
    private val post: suspend (ByteArray) -> Unit,
    private val elapsedMillis: () -> Long,
) {
    private data class Label(val module: String, val version: String, val group: String, val outcome: String) {
        fun valid() = module in strategyModules && versionPattern.matches(version) &&
            group in setOf("rollout", "fallback") && outcome in ResolvedStrategy.outcomes

        fun row(count: Int) = buildJsonObject {
            put("module", module)
            put("version", version)
            put("group", group)
            put("outcome", outcome)
            put("count", count)
        }
    }

    private val lock = Any()
    private val sender = Mutex()
    private var lastAttempt: Long? = null
    private var pending = runCatching {
        Json.parseToJsonElement(load() ?: "[]").jsonArray.take(MAX_LABELS).associate { row ->
            val obj = row.jsonObject
            val key = Label(obj.string("module"), obj.string("version"), obj.string("group"), obj.string("outcome"))
            val count = obj.getValue("count").jsonPrimitive.int
            require(key.valid() && count in 1..MAX_COUNT)
            key to count
        }
    }.getOrDefault(emptyMap())

    private fun persist(next: Map<Label, Int>) {
        save(JsonArray(next.map { (label, count) -> label.row(count) }).toString())
        pending = next
    }

    fun report(module: String, version: String, group: String, outcome: String) = synchronized(lock) {
        val label = Label(module, version, group, outcome)
        require(label.valid())
        val count = pending[label] ?: 0
        if (count < MAX_COUNT && (count > 0 || pending.size < MAX_LABELS)) {
            persist(pending + (label to count + 1))
        }
    }

    suspend fun flush() = sender.withLock {
        val now = elapsedMillis()
        if (lastAttempt?.let { now - it < 6100 } == true) return@withLock
        // 每个标签都是受限 ASCII，最多 48 行即使最长版本号也低于 16 KiB。
        val batch = synchronized(lock) { pending.entries.take(48).associate { it.key to minOf(100, it.value) } }
        if (batch.isEmpty()) return@withLock
        lastAttempt = now
        post(JsonArray(batch.map { (label, count) -> label.row(count) }).toString().encodeToByteArray())
        synchronized(lock) {
            val remaining = pending.toMutableMap()
            for ((label, count) in batch) {
                val rest = remaining.getValue(label) - count
                if (rest == 0) remaining.remove(label) else remaining[label] = rest
            }
            persist(remaining)
        }
    }

    companion object {
        const val MAX_LABELS = 100
        const val MAX_COUNT = 1000
    }
}
