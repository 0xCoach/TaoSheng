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
        val embedding = source == AskDataSource.semantic
        if (embedding && !SearchModels.ready(context)) return AskPlanningStatus(false, "disabled")
        val linked = "i.deleted=0 AND i.mergedInto IS NULL"
        val eventFilter = if (embedding) "AND EXISTS(SELECT 1 FROM embeddings v WHERE v.kind='event' AND v.refId=e.id AND v.model=?)" else ""
        val itemFilter = if (embedding) "AND EXISTS(SELECT 1 FROM embeddings v WHERE v.kind='item' AND v.refId=i.id AND v.model=?)" else ""
        val events = "SELECT e.startAt FROM memory_events e WHERE e.deleted=0 $eventFilter ORDER BY e.startAt DESC LIMIT 1"
        val items = listOf("SELECT i.createdAt FROM memory_items i INDEXED BY index_memory_items_createdAt WHERE i.eventId IS NULL AND $linked $itemFilter ORDER BY i.createdAt DESC LIMIT 1",
            "SELECT e.startAt FROM memory_events e WHERE e.deleted=0 AND EXISTS(SELECT 1 FROM memory_items i WHERE i.eventId=e.id AND $linked $itemFilter) ORDER BY e.startAt DESC LIMIT 1")
        val queries = when (source) {
            AskDataSource.events -> listOf(events)
            AskDataSource.lines -> listOf("SELECT l.startAt FROM transcript_lines l WHERE l.eventId IS NULL OR EXISTS(SELECT 1 FROM memory_events e WHERE e.id=l.eventId AND e.deleted=0) ORDER BY l.startAt DESC LIMIT 1")
            AskDataSource.items -> items
            AskDataSource.semantic -> items + events
            else -> error("未知的旧数据源")
        }
        val args = if (embedding) arrayOf<Any?>(SearchModels.modelId) else emptyArray()
        val coverage = queries.mapNotNull { sql ->
            db.readSql(sql, args) { c -> if (c.step()) date(c.getLong(0)) else null }
        }.maxOrNull()
        return AskPlanningStatus(coverageUntil = coverage)
    }
}
