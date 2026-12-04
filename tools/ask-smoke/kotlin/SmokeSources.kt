package app.resound.smoke

import android.content.Context
import app.resound.ask.*
import app.resound.ask.core.*
import app.resound.ask.sources.androidSourceCatalog
import app.resound.net.Obj
import app.resound.context.LocalSituationLookup
import app.resound.data.*
import app.resound.location.LocationSettings
import app.resound.location.PlaceResolver
import app.resound.screentime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.TimeZone
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId

internal class SmokeSources(
    context: Context, val db: CaptureDatabase, assets: File, snapshot: JSONObject,
) {
    val zone = ZoneId.of(snapshot.getString("zone"))
    val at = snapshot.getLong("at")
    val date = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
    private val flags = snapshot.getJSONObject("flags")
    private val prefs = flags.getJSONObject("screen-time")
    private val settings = ScreenTimeSettings(
        { key, default -> prefs.optJSONObject(key)?.optBoolean("value", default) ?: default },
        { _, _, _ -> error("快照只读") },
        { key, default -> if (key == ScreenTimeSettings.LAST_PULL_KEY) at else prefs.optJSONObject(key)?.optLong("value", default) ?: default },
        { at }, { key, default -> prefs.optJSONObject(key)?.optString("value", default) ?: default },
    )
    // 固定时钟使拉取器沿用现有采集进度。若意外触发采集，立即结束。
    private val source = object : ScreenEventSource {
        override fun permitted() = true
        override suspend fun since(from: Long, until: Long): List<RawScreenEvent> = error("禁止采集")
        override suspend fun appNames(pkgs: Set<String>): Map<String, String> = error("禁止采集")
    }
    private val dao = db.screenTime()
    private val titles = flags.getJSONObject("playback-title").optJSONObject(PlaybackTitleSettings.KEY)?.getBoolean("value") ?: true
    val screen = ScreenTimeQueries(dao, ScreenTimePuller(settings, source, dao, { at }, { false }),
        settings, { true }, { true }, setOf("com.android.systemui", "com.miui.home"), { at }, PlaybackQueries(dao), { titles })
    private val usage = AskScreenToolsCore({ screen }, TimeZone.of(zone.id),
        { flags.getBoolean("includeAppPlayback") }, { settings.enabled.value }, { titles })
    private val location = { flags.getJSONObject("location").optJSONObject("enabled")?.getBoolean("value") == true }
    private val resolver = PlaceResolver(context, db.places(), LocationSettings(context))
    private val situation = LocalSituationLookup(location, db.location()::betweenNow, resolver::cached, db.envSound()::between,
        zone = { zone }, io = Dispatchers.IO, pointBounds = {
            db.readSql("SELECT (SELECT MIN(at) FROM location_points),(SELECT MAX(at) FROM location_points)") {
                if (it.step() && !it.isNull(0)) it.getLong(0) to it.getLong(1) else null
            }
        })
    private val tools = AskPlaceTools(AskTools(db, JSONObject(File(assets, "ask-sql.json").readText()), zone),
        location, situation::staysAt, situation::dayStays, zone)
    private val status = AskPlanningStatusReader(context, db)
    val queries = JSONArray()
    suspend fun search(name: String, args: JSONObject, sources: MutableList<AskSource>): JSONObject {
        val before = sources.size
        val result = JSONObject(catalog.executeTool(name,Obj(args.toString()),sources).toString())
        val count = listOf("results", "totals", "sessions", "devicePlayback").sumOf { result.optJSONArray(it)?.length() ?: 0 }
        queries.put(JSONObject().put("tool", name).put("count", count).put("args", args)
            .put("sources", JSONArray(AskCitations.encode(sources.drop(before)))))
        return result
    }
    private suspend fun planningStatus(type: AskDataSource): AskPlanningStatus {
        return if (type != AskDataSource.screen) status.read(type) else {
            val reason = when {
                !flags.getBoolean("includeAppPlayback") -> "privacy_off"
                !settings.enabled.value -> "disabled"
                else -> null
            }
            AskPlanningStatus(reason == null, reason, dao.state(SCREEN_SOURCE)?.coveredUntil?.let {
                Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toString()
            })
        }
    }
    val catalog = androidSourceCatalog(db, TimeZone.of(zone.id),
        { name, args, refs ->
            if (name == AskDataSource.screen.tool) Obj(usage.execute(args.toString(),refs))
            else Obj(tools.execute(name,JSONObject(args.toString()),refs).toString())
        }, ::planningStatus, usage,
        situation::dayStays, { if (location()) null else MissingReason.disabled }, {
            val stored = flags.optJSONObject("night")?.optJSONObject("settings")?.optString("value")
            val night = stored?.let(::JSONObject)
            when {
                night?.optBoolean("enabled") != true -> MissingReason.disabled
                !night.optBoolean("includeInPush",true) -> MissingReason.privacy_off
                else -> null
            }
        }, { if (flags.optJSONObject("env-sound")?.optJSONObject("enabled")?.optBoolean("value") == true) null else MissingReason.disabled },
        { flags.optJSONObject("env-sound")?.optJSONObject("showInSummaries")?.optBoolean("value", true) ?: true })
    val prefetch = AskPrefetch(::search, { question, from, until -> usage.matchesApp(question, from, until) {
        '.' in question || dao.names().any { it.name.isNotBlank() && question.contains(it.name, true) }
    } }, location, ::planningStatus, catalog, { date })
}
