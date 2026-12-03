package app.resound.capture

import androidx.room.PooledConnection
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import app.resound.data.CaptureDatabase
import app.resound.data.executeSql
import app.resound.transcribe.VoiceInputMetadata

/** 仅在查看输入应用时建立本机派生索引。旧记录解析一次，之后只解析有变更的行。 */
internal class VoiceInputApps(private val db: CaptureDatabase) {
    suspend fun read(): List<InputApp> = db.useWriterConnection { writer ->
        writer.immediateTransaction {
            if (!usePrepared("SELECT 1 FROM sqlite_master WHERE name='voice_app_insert'") { it.step() }) install(this)
            while (true) {
                val changed = usePrepared("""SELECT r.id,l.voiceInputJson FROM voice_app_rows r
                    JOIN transcript_lines l ON l.id=r.id WHERE r.pending=1 LIMIT 256""") { c ->
                    buildList { while (c.step()) add(c.getLong(0) to c.getText(1)) }
                }
                if (changed.isEmpty()) break
                for ((id, raw) in changed) {
                    val meta = VoiceInputMetadata.read(raw)
                    executeSql("UPDATE voice_app_rows SET pkg=?,label=?,pending=0 WHERE id=?",
                        arrayOf(meta?.packageName, meta?.app, id))
                }
            }
            // 每个包取一个最新标签。索引直接跳到下一个包，历史输入次数不参与枚举。
            usePrepared("""WITH RECURSIVE apps(pkg) AS (
                SELECT MIN(pkg) FROM voice_app_rows
                UNION ALL SELECT (SELECT MIN(pkg) FROM voice_app_rows WHERE pkg>apps.pkg) FROM apps WHERE pkg IS NOT NULL)
                SELECT r.pkg,r.label FROM apps JOIN voice_app_rows r ON r.id=(
                    SELECT id FROM voice_app_rows WHERE pkg=apps.pkg ORDER BY at DESC,id DESC LIMIT 1)
                ORDER BY r.at DESC,r.id DESC""") { c ->
                buildList { while (c.step()) add(InputApp(c.getText(0), c.getText(1))) }
            }
        }
    }

    private suspend fun install(c: PooledConnection) = with(c) {
        executeSql("CREATE TABLE IF NOT EXISTS voice_app_rows(id INTEGER PRIMARY KEY,at INTEGER NOT NULL,pending INTEGER NOT NULL,pkg TEXT,label TEXT)")
        executeSql("CREATE INDEX IF NOT EXISTS voice_app_pending ON voice_app_rows(pending)")
        executeSql("CREATE INDEX IF NOT EXISTS voice_app_package ON voice_app_rows(pkg,at,id)")
        executeSql("DELETE FROM voice_app_rows")
        executeSql("INSERT INTO voice_app_rows(id,at,pending) SELECT id,startAt,1 FROM transcript_lines WHERE voiceInputJson IS NOT NULL")
        for ((name, operation) in listOf("insert" to "INSERT", "update" to "UPDATE OF startAt,voiceInputJson,id")) {
            val remove = if (name == "update") "DELETE FROM voice_app_rows WHERE id=OLD.id;" else ""
            executeSql("""CREATE TRIGGER IF NOT EXISTS voice_app_$name AFTER $operation ON transcript_lines BEGIN
                $remove
                DELETE FROM voice_app_rows WHERE id=NEW.id;
                INSERT INTO voice_app_rows(id,at,pending) SELECT NEW.id,NEW.startAt,1 WHERE NEW.voiceInputJson IS NOT NULL;
                END""")
        }
        executeSql("""CREATE TRIGGER IF NOT EXISTS voice_app_delete AFTER DELETE ON transcript_lines
            WHEN OLD.voiceInputJson IS NOT NULL BEGIN DELETE FROM voice_app_rows WHERE id=OLD.id; END""")
    }
}
