package app.resound.ask

import android.content.Context
import app.resound.AppGraph
import app.resound.ask.core.AskDataSource
import app.resound.ask.core.AskPlanningStatus
import app.resound.capture.MicHolderGuess
import app.resound.data.CaptureDatabase
import app.resound.data.readSql
import app.resound.search.SearchModels
import app.resound.screentime.SCREEN_SOURCE
import java.time.Instant
import java.time.ZoneId

/** 规划请求只取日期、开关和权限，不加载原话、使用段或播放标题。 */
internal class AskPlanningStatusReader(private val context: Context, private val db: CaptureDatabase) {
    private fun date(at: Long?) = at?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate().toString() }

    suspend fun read(source: AskDataSource): AskPlanningStatus {
        if (source == AskDataSource.screen) {
            if (AppGraph.digestSettingsIfReady?.includeAppPlayback?.value != true) return AskPlanningStatus(false, "privacy_off")
            if (AppGraph.screenTimeSettingsIfReady?.enabled?.value != true) return AskPlanningStatus(false, "disabled")
            val reason = if (MicHolderGuess(context).permitted()) null else "no_permission"
            return AskPlanningStatus(reason == null, reason, date(db.screenTime().state(SCREEN_SOURCE)?.coveredUntil))
        }
        val events = "SELECT e.startAt AS at FROM memory_events e WHERE e.deleted=0"
        val items = """SELECT COALESCE(e.startAt,i.createdAt) AS at FROM memory_items i
            LEFT JOIN memory_events e ON e.id=i.eventId WHERE i.deleted=0 AND i.mergedInto IS NULL AND (e.id IS NULL OR e.deleted=0)"""
        val query = when (source) {
            AskDataSource.events -> events
            AskDataSource.items -> items
            AskDataSource.lines -> """SELECT l.startAt AS at FROM transcript_lines l LEFT JOIN memory_events e ON e.id=l.eventId
                WHERE e.id IS NULL OR e.deleted=0"""
            AskDataSource.semantic -> {
                if (!SearchModels.ready(context)) return AskPlanningStatus(false, "disabled")
                """$events AND EXISTS(SELECT 1 FROM embeddings WHERE kind='event' AND refId=e.id AND model=?)
                   UNION ALL $items AND EXISTS(SELECT 1 FROM embeddings WHERE kind='item' AND refId=i.id AND model=?)"""
            }
            AskDataSource.screen -> error("屏幕时间由采集状态提供")
        }
        val args = if (source == AskDataSource.semantic) arrayOf<Any?>(SearchModels.modelId, SearchModels.modelId) else emptyArray()
        val coverage = db.readSql("SELECT MAX(at) FROM ($query)", args) { c ->
            if (c.step() && !c.isNull(0)) date(c.getLong(0)) else null
        }
        return AskPlanningStatus(coverageUntil = coverage)
    }
}
