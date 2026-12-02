package app.resound.official

import kotlinx.serialization.json.JsonPrimitive

/** switches 保留布尔值与字符串的区别。 */
data class StrategyValues(
    val prompts: Map<String, String> = emptyMap(),
    val params: Map<String, Int> = emptyMap(),
    val switches: Map<String, JsonPrimitive> = emptyMap(),
) {
    fun overlay(other: StrategyValues) = StrategyValues(
        prompts + other.prompts, params + other.params, switches + other.switches,
    )
}

data class StrategyVersion(val version: String, val group: String, val overrides: StrategyValues)

class ResolvedStrategy internal constructor(
    val module: String, val version: String, val group: String,
    val overrides: StrategyValues, val merged: StrategyValues,
    private val record: (String, String, String, String) -> Unit,
) {
    val prompts get() = merged.prompts
    val params get() = merged.params
    val switches get() = merged.switches

    /** 回报绑定本次实际服务与版本，切换服务时需重新 resolve。 */
    fun report(module: String = this.module, version: String = this.version, group: String = this.group, outcome: String) {
        require(module == this.module && version == this.version && group == this.group)
        require(outcome in outcomes)
        record(module, version, group, outcome)
    }

    companion object {
        val outcomes = setOf("ok", "format_error", "empty", "citation_failed", "no_lookup", "timeout", "upstream_error")
    }
}

class StrategyProvider(
    private val builtin: (String) -> StrategyValues,
    private val active: () -> Map<String, StrategyVersion>,
    private val record: (String, String, String, String) -> Unit,
) {
    fun pin() = PinnedStrategy(active().toMap(), builtin, record)

    fun resolve(module: String, isOfficial: Boolean, userCustomized: Boolean): ResolvedStrategy =
        pin().resolve(module, isOfficial, userCustomized)
}

class PinnedStrategy internal constructor(
    private val versions: Map<String, StrategyVersion>,
    private val builtin: (String) -> StrategyValues,
    private val record: (String, String, String, String) -> Unit,
) {
    fun resolve(module: String, isOfficial: Boolean, userCustomized: Boolean): ResolvedStrategy {
        val chosen = versions[module]?.takeIf { isOfficial && !userCustomized }
        // 官方问问也统计内置策略的结果，其他模块仍只统计实验分组。
        return resolve(module, chosen, chosen != null || (module == "ask" && isOfficial))
    }

    /** 功能任务允许官方参数与本地自定义提示词同时生效。 */
    fun resolveFeature(module: String, isOfficial: Boolean, userCustomized: Boolean): ResolvedStrategy {
        val chosen = versions[module]?.takeIf { isOfficial }?.let { version ->
            if (!userCustomized) version else version.copy(overrides = version.overrides.copy(prompts = emptyMap()))
                .takeIf { it.overrides.params.isNotEmpty() || it.overrides.switches.isNotEmpty() }
        }
        return resolve(module, chosen, isOfficial)
    }

    private fun resolve(module: String, chosen: StrategyVersion?, report: Boolean): ResolvedStrategy {
        val values = chosen?.overrides ?: StrategyValues()
        return ResolvedStrategy(module, chosen?.version ?: "builtin", chosen?.group ?: "fallback",
            values, builtin(module).overlay(values),
            if (report) record else { _, _, _, _ -> })
    }
}
