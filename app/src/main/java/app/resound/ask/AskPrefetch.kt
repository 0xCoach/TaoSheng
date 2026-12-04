package app.resound.ask

import app.resound.ask.core.AskDataSource
import app.resound.ask.core.AskPlanningStatus
import app.resound.ask.core.AskPrefetchCore
import org.json.JSONObject
import java.time.LocalDate
internal class AskPrefetch(
    search: suspend (String, JSONObject, MutableList<AskSource>) -> JSONObject,
    matchesScreenApp: suspend (String, Long, Long) -> Boolean = { _, _, _ -> false },
    footprintsEnabled: () -> Boolean = { true },
    status: suspend (AskDataSource) -> AskPlanningStatus = { AskPlanningStatus() },
    catalog: app.resound.ask.core.AskSourceCatalog? = null,
    today: () -> LocalDate = LocalDate::now,
) {
    val core = AskPrefetchCore({ name, args, sources -> search(name, JSONObject(args), sources).toString() },
        matchesScreenApp, kotlinx.datetime.TimeZone.of(java.time.ZoneId.systemDefault().id),
        footprintsEnabled, status, catalog, { kotlinx.datetime.LocalDate.parse(today().toString()) })
    suspend fun read(question: String, context: AskContext?) = core.read(question, context)
    companion object {
        internal fun timeRange(question: String, today: LocalDate): JSONObject = JSONObject(
            AskPrefetchCore.timeRange(question, kotlinx.datetime.LocalDate.parse(today.toString())))
    }
}
