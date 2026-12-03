package app.resound.data

import androidx.room.PooledConnection
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** 状态面板只读有限个分类计数。首次订阅时建索引，后续变更随业务事务一并提交。 */
private class HistoryCounts(
    val table: String, private val columns: String, private val unique: String,
    private val bucket: (String) -> String,
) {
    private val rows = "counts_${table}_rows"
    private val totals = "counts_${table}_totals"
    fun observe(db: CaptureDatabase): Flow<Map<String,Int>> = db.invalidationTracker.createFlow(table).map {
        db.useWriterConnection { writer -> writer.immediateTransaction {
            if (!usePrepared("SELECT 1 FROM sqlite_master WHERE name=?") { it.bindText(1,totals); it.step() }) install(this)
            usePrepared("SELECT bucket,n FROM $totals") { r ->
                buildMap { while (r.step()) put(r.getText(0),r.getLong(1).toInt()) }
            }
        } }
    }

    private suspend fun install(c: PooledConnection) = with(c) {
        executeSql("CREATE TABLE $rows(id INTEGER PRIMARY KEY,origin BLOB UNIQUE,bucket TEXT NOT NULL)")
        executeSql("CREATE TABLE $totals(bucket TEXT PRIMARY KEY,n INTEGER NOT NULL)")
        val initial = bucket("s")
        executeSql("INSERT INTO $rows SELECT s.id,s.$unique,$initial FROM $table s WHERE ($initial) IS NOT NULL")
        executeSql("INSERT INTO $totals SELECT bucket,count(*) FROM $rows GROUP BY bucket")
        executeSql("""CREATE TRIGGER ${rows}_add AFTER INSERT ON $rows BEGIN
            INSERT INTO $totals SELECT NEW.bucket,0 WHERE NOT EXISTS(SELECT 1 FROM $totals WHERE bucket=NEW.bucket);
            UPDATE $totals SET n=n+1 WHERE bucket=NEW.bucket; END""")
        executeSql("""CREATE TRIGGER ${rows}_sub AFTER DELETE ON $rows BEGIN
            UPDATE $totals SET n=n-1 WHERE bucket=OLD.bucket; END""")
        val value = bucket("NEW")
        for (op in listOf("INSERT","UPDATE","DELETE")) {
            val fields = if (op=="UPDATE") " OF id,$unique,$columns" else ""
            val actions = buildString {
                if (op!="INSERT") appendLine("DELETE FROM $rows WHERE id=OLD.id;")
                if (op!="DELETE") {
                    // 成功写入后才调整计数。IGNORE 没有 AFTER，REPLACE 则同时核对主键和唯一键。
                    appendLine("DELETE FROM $rows WHERE id=NEW.id OR origin=NEW.$unique;")
                    appendLine("INSERT INTO $rows SELECT NEW.id,NEW.$unique,$value WHERE ($value) IS NOT NULL;")
                }
            }
            executeSql("CREATE TRIGGER ${rows}_after_$op AFTER $op$fields ON $table BEGIN $actions END")
        }
    }
}

private val voiceCounts = HistoryCounts("segments","status,voiceprintProcessedAt","path") { row ->
    "CASE WHEN $row.status='Done' THEN CASE WHEN $row.voiceprintProcessedAt IS NULL THEN 'pending' ELSE 'done' END END"
}
private val feedbackCounts = HistoryCounts("night_feedback","kind,yes","eventId") { row -> "$row.kind || ':' || $row.yes" }

fun CaptureDatabase.observeVoiceprintCounts() = voiceCounts.observe(this).map {
    VoiceprintCounts(it["done"] ?: 0,it["pending"] ?: 0)
}
fun CaptureDatabase.observeNightFeedbackCounts() = feedbackCounts.observe(this)
