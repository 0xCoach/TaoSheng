package app.resound.push
import app.resound.AppGraph
import app.resound.night.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import org.json.JSONObject

/** 走每日文档的同一通道状态、路径及失败重试；不带任何音频或梦话全文。 */
internal suspend fun refreshPublishedWeeks() {
    if(AppGraph.isNightReady && AppGraph.night.settings.value.includeInPush)
        (AppGraph.night as? AndroidNight)?.insights?.repository?.refreshWeekPrivacy()
}

internal suspend fun currentNightWeeks(): List<WeeklyReport> {
    if(!AppGraph.isNightReady || !AppGraph.night.settings.value.includeInPush)return emptyList()
    return AppGraph.nightInsights.weeklyReports().first()
}
internal suspend fun changedNightWeeks(dates: Set<java.time.LocalDate>): List<WeeklyReport> {
    if(!AppGraph.isNightReady || !AppGraph.night.settings.value.includeInPush)return emptyList()
    val owner=AppGraph.night as? AndroidNight ?: return emptyList()
    return dates.filter { it.dayOfWeek == java.time.DayOfWeek.MONDAY }.sortedDescending().flatMap { day ->
        owner.store.dao.weeksBetween(day.toString(),day.toString()).map { owner.store.json.decodeFromString<WeeklyReport>(it.payload) }
    }
}
internal fun nightWeekPayload(report: WeeklyReport)=JSONObject(kotlinx.serialization.json.Json.encodeToString(report)).put("type","night_week")
