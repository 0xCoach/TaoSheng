package app.resound.digest

import android.content.Context
import app.resound.diagnostics.FailureNotes
import app.resound.digest.core.DigestHealthTotals
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/** 整理体检的本机记录：按天、按模型累加，只留最近 14 天，只有计数，不含任何原话。 */
object DigestHealthLog {
    private const val PREFS = "digest-health"
    private const val KEY = "days"
    private const val KEEP_DAYS = 14L

    data class Row(val day: String, val model: String, val totals: DigestHealthTotals)

    private val json = Json { ignoreUnknownKeys = true }
    private val state = MutableStateFlow<List<Row>>(emptyList())
    @Volatile private var loaded = false

    fun rows(context: Context): StateFlow<List<Row>> {
        load(context)
        return state.asStateFlow()
    }

    @Synchronized
    fun record(context: Context, model: String, sample: DigestHealthTotals, today: LocalDate = LocalDate.now()) {
        load(context)
        val day = today.toString()
        val oldest = today.minusDays(KEEP_DAYS - 1).toString()
        val rows = state.value.filter { it.day >= oldest }.toMutableList()
        val index = rows.indexOfFirst { it.day == day && it.model == model }
        if (index >= 0) rows[index] = rows[index].copy(totals = rows[index].totals + sample) else rows += Row(day, model, sample)
        state.value = rows
        runCatching {
            val array = JSONArray(rows.map { row ->
                JSONObject().put("day", row.day).put("model", row.model)
                    .put("totals", JSONObject(json.encodeToString(DigestHealthTotals.serializer(), row.totals)))
            })
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, array.toString()).apply()
        }.onFailure { FailureNotes.record("digest/DigestHealthLog.kt:record", it) }
    }

    /** 最近 [days] 天按模型汇总，批次多的在前 */
    fun summary(rows: List<Row>, days: Long = 7, today: LocalDate = LocalDate.now()): List<Pair<String, DigestHealthTotals>> {
        val from = today.minusDays(days - 1).toString()
        return rows.filter { it.day >= from }.groupBy { it.model }
            .map { (model, list) -> model to list.fold(DigestHealthTotals()) { acc, row -> acc + row.totals } }
            .sortedByDescending { it.second.batches }
    }

    @Synchronized
    private fun load(context: Context) {
        if (loaded) return
        loaded = true
        state.value = runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
                ?.let { text ->
                    val array = JSONArray(text)
                    (0 until array.length()).map { i ->
                        val o = array.getJSONObject(i)
                        Row(o.getString("day"), o.getString("model"),
                            json.decodeFromString(DigestHealthTotals.serializer(), o.getJSONObject("totals").toString()))
                    }
                }
        }.onFailure { FailureNotes.record("digest/DigestHealthLog.kt:load", it) }.getOrNull().orEmpty()
    }

    /** 问题记录用：最近 7 天按模型汇总的结构计数，不含任何内容。 */
    fun dump(context: Context): String = summary(rows(context).value).joinToString("\n") { (model, t) ->
        "$model 批=${t.batches} 漏行=${"%.2f".format(t.uncoveredRate)} 碎片=${"%.2f".format(t.fragmentRate)} 没标题=${t.untitled} " +
            "场景不规范=${t.invented} 格式失败=${t.formatFailures} 待办每小时=${"%.1f".format(t.todosPerHour)}"
    }.ifEmpty { "暂无" }
}
