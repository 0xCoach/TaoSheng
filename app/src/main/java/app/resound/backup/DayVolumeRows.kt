package app.resound.backup

import app.resound.search.SearchIndex

import android.content.Context
import androidx.sqlite.*
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.room.PooledConnection
import androidx.room.useWriterConnection
import androidx.room.immediateTransaction
import kotlinx.coroutines.runBlocking
import app.resound.data.*
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId

/** 分卷只保存数据，不执行备份中的 SQL；列名、表名始终由当前 App 决定。 */
internal object DayVolumeRows {
    val dated = linkedMapOf(
        "folder_recordings" to "startAt", "marks" to "at", "topics" to "createdAt", "topic_spans" to "startAt", "topic_marks" to "at",
        "import_records" to "startAt", "segments" to "startAt", "transcript_lines" to "startAt", "memory_events" to "startAt",
        "thing_records" to "at", "memory_items" to "createdAt", "skill_cards" to "at", "reviews" to "generatedAt",
        "ask_conversations" to "createdAt", "ask_messages" to "at",
        "asr_attempts" to "at", "asr_usage" to "day", "llm_usage_v2" to "day", "skill_runs" to "at",
        "app_power" to "at", "battery" to "at", "heartbeats" to "at", "watchdog" to "at", "env_sounds" to "startAt",
        // 足迹（PR #19）：定位点按天分卷
        "location_points" to "at",
        // 屏幕时间原始事件按天分卷
        "screen_events" to "at",
        // 设备播放记录按开始时刻分卷
        "playback_rows" to "fromAt",
        // 夜间睡眠（卡 202/203/208）：夜晚与其事件、片段、声音包络、反馈、记梦按开始时刻分卷
        "nights" to "start", "night_events" to "start", "night_clips" to "start", "night_envelope" to "start",
        "night_feedback" to "at", "night_dreams" to "at",
    )
    val global = setOf("import_fingerprints", "folder_observations", "device_transfers", "things", "thing_watch_state", "voiceprint_people", "voiceprint_samples",
        "voiceprint_exclusions", "voiceprint_others", "location_places", "screen_app_names", "screen_pull_state", "screen_coverage_gaps",
        "night_tags", "night_tag_links", "night_personal", "night_weeks", "night_notice")
    fun exported(table: String, column: String) = table != "segments" || column != "localAudio"
    fun inRowValues(table: String, column: String) = exported(table, column) &&
        !(table == "import_records" && column in setOf("importedAt", "startEstimated", "deviceRecording")) &&
        !(table == "topics" && column == "sources") &&
        !(table == "import_fingerprints" && column == "importRecordId") &&
        !(table == "memory_items" && column == "attributionUncertain") &&
        !(table == "memory_events" && column == "strategy")
    val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    fun day(at: Long): String = Instant.ofEpochMilli(at).atZone(zone).toLocalDate().toString()
    private val dayFields = listOf("date", "fingerprint", "path", "schema", "sha256", "size")
    private val keyLabels = (dayFields + listOf("name","modified","bytes","files")).associateWith { JSONObject.quote(it) }
    fun canonical(value: Any?): String = buildString { appendCanonical(value) }
    private fun StringBuilder.appendCanonical(value: Any?) {
        when (value) {
            null, JSONObject.NULL -> append("null")
            is JSONObject -> {
                append('{')
                val keys = if (value.length()==dayFields.size && dayFields.all(value::has)) dayFields.asSequence()
                    else value.keys().asSequence().sorted()
                keys.forEachIndexed { i, key ->
                    if (i>0) append(',')
                    append(keyLabels[key] ?: JSONObject.quote(key)).append(':')
                    appendCanonical(value.get(key))
                }
                append('}')
            }
            is org.json.JSONArray -> {
                append('[')
                for (i in 0 until value.length()) {
                    if (i>0) append(',')
                    appendCanonical(value.get(i))
                }
                append(']')
            }
            is String -> append(JSONObject.quote(value))
            is Number, is Boolean -> append(value.toString())
            else -> error("不支持的数据类型")
        }
    }
    fun write(source: File, directory: File): Pair<Int, Map<String, File>> {
        return AndroidSQLiteDriver().open(source.path).use { db ->
            val files = runBlocking { write(directory, null, true) { sql, args, read ->
                db.prepare(sql).use { it.bindArguments(args); read(it) }
            } }
            db.userVersion to files
        }
    }

    suspend fun write(directory: File, dates: Set<String>?, state: Boolean, checkActive: ()->Unit = {},
        query: suspend (String, Array<out Any?>, (SQLiteStatement) -> Unit) -> Unit): Map<String, File> {
        check(directory.mkdirs())
        val files = sortedMapOf<String, File>()
        val writers = java.util.LinkedHashMap<String, java.io.BufferedWriter>(16, 0.75f, true)
        try {
            for (table in (dated.keys + global).sorted()) {
                val dateColumn = dated[table]
                if ((dateColumn == null && !state) || (dateColumn != null && dates?.isEmpty() == true)) continue
                val keys = mutableListOf<Pair<Int, String>>()
                query("PRAGMA table_info(`$table`)", emptyArray()) { c ->
                    while (c.step()) if (c.getLong(5) > 0) keys += c.getLong(5).toInt() to c.getText(1)
                }
                require(keys.isNotEmpty())
                val order = keys.sortedBy { it.first }.joinToString { "`${it.second}`" }
                val prefix = "{\"table\":" + JSONObject.quote(table) + ",\"values\":{"
                val windows = if (dateColumn == null || dates == null) listOf(null) else dates.sorted()
                for (window in windows) {
                    val args: Array<out Any?>
                    val filter = when {
                        window == null -> { args = emptyArray(); "" }
                        dateColumn == "day" -> { args = arrayOf(window); " WHERE day=?" }
                        else -> {
                            val date = java.time.LocalDate.parse(window)
                            args = arrayOf(date.atStartOfDay(zone).toInstant().toEpochMilli(),
                                date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
                            " WHERE `$dateColumn` >= ? AND `$dateColumn` < ?"
                        }
                    }
                    // 全量导出用复合主键续页；所有页共用调用方的读事务。
                    val paged = dates == null
                    var after: List<Any> = emptyList()
                    do {
                        checkActive()
                        val predicate = if (after.isEmpty()) filter else " WHERE ($order) > (${after.joinToString { "?" }})"
                        val limit = if(paged) " LIMIT 1024" else ""
                        val arguments = if(after.isEmpty()) args else after.toTypedArray()
                        after = emptyList()
                        query("SELECT * FROM `$table`$predicate ORDER BY $order$limit", arguments) { c ->
                            val names = c.columnNames
                            val importedAt = if (table == "import_records") names.indexOf("importedAt") else -1
                            val estimated = if (table == "import_records") names.indexOf("startEstimated") else -1
                            val device = if (table == "import_records") names.indexOf("deviceRecording") else -1
                            val sources = if (table == "topics") names.indexOf("sources") else -1
                            val recordId = if (table == "import_fingerprints") names.indexOf("importRecordId") else -1
                            val uncertain = if (table == "memory_items") names.indexOf("attributionUncertain") else -1
                            val strategy = if (table == "memory_events") names.indexOf("strategy") else -1
                            val indices = names.indices.filter { inRowValues(table, names[it]) }.sortedBy { names[it] }
                            val labels = indices.mapIndexed { n, i -> (if (n == 0) "" else ",") + JSONObject.quote(names[i]) + ":" }
                            val dateIndex = names.indexOf(dateColumn)
                            var priorAt = Long.MIN_VALUE
                            var nextDay = Long.MIN_VALUE
                            var priorDay = ""
                            val primary = keys.sortedBy { it.first }.map { names.indexOf(it.second) }
                            var count = 0
                            while (c.step()) {
                                count++
                                if(count % 256 == 0) checkActive()
                                if(paged && count==1024) after = primary.map { i ->
                                    if(c.getColumnType(i)==SQLITE_DATA_INTEGER) c.getLong(i) else c.getText(i)
                                }
                                val date = window ?: when (dateColumn) {
                                    null -> "state"
                                    "day" -> java.time.LocalDate.parse(c.getText(dateIndex)).toString()
                                    else -> {
                                        val at = c.getLong(dateIndex)
                                        if (at < priorAt || at >= nextDay) {
                                            val local = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
                                            priorDay = local.toString()
                                            priorAt = local.atStartOfDay(zone).toInstant().toEpochMilli()
                                            nextDay = local.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                                        }
                                        priorDay
                                    }
                                }
                                val file = files.getOrPut(date) { File(directory, "$date.jsonl") }
                                val writer = writers.getOrPut(date) { java.io.FileOutputStream(file, true).bufferedWriter() }
                                writer.write(prefix)
                                indices.forEachIndexed { n, i ->
                                    writer.write(labels[n])
                                    writer.write(when (c.getColumnType(i)) {
                                        SQLITE_DATA_NULL -> "null"
                                        SQLITE_DATA_INTEGER -> c.getLong(i).toString()
                                        SQLITE_DATA_FLOAT -> c.getDouble(i).toString()
                                        SQLITE_DATA_TEXT -> JSONObject.quote(c.getText(i))
                                        else -> "{\"blob\":" + JSONObject.quote(android.util.Base64.encodeToString(c.getBlob(i), android.util.Base64.NO_WRAP)) + "}"
                                    })
                                }
                                writer.write("}")
                                // 46 版按 values 插行，忽略行外元数据。旧记录继续逐字采用原有格式。
                                if (importedAt >= 0 && !c.isNull(importedAt)) writer.write(",\"importedAt\":${c.getLong(importedAt)}")
                                if (estimated >= 0 && c.getLong(estimated) != 0L) writer.write(",\"startEstimated\":1")
                                if (device >= 0) writer.write(",\"sessionFormat\":1")
                                if (device >= 0 && c.getLong(device) != 0L) writer.write(",\"deviceRecording\":1")
                                if (sources >= 0) writer.write(",\"sources\":" + JSONObject.quote(c.getText(sources)))
                                if (recordId >= 0 && !c.isNull(recordId)) writer.write(",\"importRecordId\":${c.getLong(recordId)}")
                                if (uncertain >= 0 && c.getLong(uncertain) != 0L) writer.write(",\"attributionUncertain\":1")
                                if (strategy >= 0 && !c.isNull(strategy)) writer.write(",\"strategy\":" + JSONObject.quote(c.getText(strategy)))
                                writer.write("}\n")
                                if (writers.size > 16) writers.entries.iterator().let { iter -> iter.next().value.close(); iter.remove() }
                            }
                        }
                    } while (after.isNotEmpty())
                }
            }
            if (state) files.getOrPut("state") { File(directory, "state.jsonl").apply { writeText("") } }
            return files
        } finally { writers.values.forEach { it.close() } }
    }
    suspend fun insert(db: PooledConnection, rows: File, state: Boolean, legacy: MutableList<Long>? = null) {
        rows.bufferedReader().useLines { lines -> lines.forEach { line ->
            val row = JSONObject(line)
            val originalTable = row.getString("table")
            val table = if (originalTable == "llm_usage") "llm_usage_v2" else originalTable
            require(table in if (state) global else dated.keys)
            val values = row.getJSONObject("values")
            if (table == "import_records" && !row.has("sessionFormat"))
                legacy?.add(values.getLong("id"))
            if (table == "import_records" && !row.isNull("importedAt")) values.put("importedAt",row.getLong("importedAt"))
            if (table == "import_records" && row.has("startEstimated")) values.put("startEstimated",row.getInt("startEstimated"))
            if (table == "import_records" && row.has("deviceRecording")) values.put("deviceRecording",row.getInt("deviceRecording"))
            if (table == "topics") values.put("sources",row.optString("sources", ""))
            if (table == "import_fingerprints" && !row.isNull("importRecordId")) values.put("importRecordId",row.getLong("importRecordId"))
            if (table == "memory_items" && row.has("attributionUncertain")) values.put("attributionUncertain", row.getInt("attributionUncertain"))
            if (table == "memory_events" && !row.isNull("strategy")) values.put("strategy", row.getString("strategy"))
            if (originalTable == "llm_usage") values.put("purpose", "Other")
            val columns = mutableListOf<String>()
            val args = mutableListOf<Any?>()
            db.usePrepared("PRAGMA table_info(`$table`)") { c ->
                while (c.step()) {
                    val name = c.getText(1)
                    if (values.has(name)) {
                        columns += name
                        val value = values.get(name)
                        args += when (value) {
                            JSONObject.NULL -> null
                            is JSONObject -> android.util.Base64.decode(value.getString("blob"), android.util.Base64.NO_WRAP)
                            else -> value
                        }
                    } else if (c.getLong(3).toInt() != 0 && c.isNull(4)) {
                        // 老分卷没有的新必填列：Room 未声明 SQL 默认值时使用类型零值。
                        columns += name
                        args += if (c.getText(2).contains("INT", true) || c.getText(2).contains("REAL", true)) 0 else ""
                    }
                }
            }
            require(values.keys().asSequence().all { key -> key in columns })
            db.executeSql("INSERT INTO `$table` (${columns.joinToString { "`$it`" }}) VALUES (${columns.joinToString { "?" }})", args.toTypedArray())
        } }
    }
    fun rebuild(context: Context, destination: File, version: Int, state: File, days: List<File>,
                onProgress: (String) -> Unit = {}) {
        destination.parentFile!!.mkdirs()
        val room = CaptureDatabase.open(context, destination.absolutePath)
        try {
            runBlocking { room.useWriterConnection { db ->
                val current = db.usePrepared("PRAGMA user_version") { check(it.step()); it.getLong(0).toInt() }
                if (version > current) throw BackupFailure("备份数据库版本比 App 新，请先升级 App")
                require(version > 0)
                // 跨天父子记录先全部插入，最后检查外键；开关与事务始终使用同一 writer。
                db.executeSql("PRAGMA foreign_keys=OFF")
                try {
                    onProgress("正在整理记录…")
                    db.immediateTransaction {
                        insert(this, state, true)
                        val legacy = mutableListOf<Long>()
                        days.forEach { insert(this, it, false, legacy) }
                        // 增量备份可以同时包含新旧日卷。等状态卷和所有日期就位，再恢复设备切片的来源。
                        val deviceIds = usePrepared(RecordingOrigin.LEGACY_KEYS) { keys ->
                            buildList { while (keys.step()) add(RecordingOrigin.pendingId(keys.getText(0))) }
                        }
                        for (pending in deviceIds) executeSql(RecordingOrigin.MARK_DEVICE, arrayOf(pending))
                        executeSql(app.resound.topic.TopicSources.KEEP_EXISTING)
                        for (id in legacy) {
                            executeSql(RecordingOrigin.PAUSE_LEGACY + " AND id=?", arrayOf(id))
                            executeSql(RecordingOrigin.RESUME_UNREAD + " AND id=?", arrayOf(id))
                        }
                        executeSql(app.resound.marks.MarkSchema.BACKFILL)
                        executeSql(app.resound.marks.MarkSchema.CLEAN_EMPTY_SEQUENCE)
                        // 恢复收尾：覆盖指针以表内实际事件为准；状态卷比事件卷新时避免假覆盖。
                        executeSql("UPDATE screen_pull_state SET coveredUntil = COALESCE((SELECT MAX(at) FROM screen_events), coveredUntil) WHERE source = 'screen'")
                        listOf("lines_fts", "events_fts", "items_fts").forEach { executeSql("DELETE FROM $it") }
                        val statements = mutableListOf<String>()
                        SearchIndex.install({ statements += it }, backfill = true)
                        statements.forEach { executeSql(it) }
                        onProgress(BackupRestore.CHECKING)
                        usePrepared("PRAGMA foreign_key_check") { require(!it.step()) }
                        usePrepared("PRAGMA integrity_check") { require(it.step() && it.getText(0) == "ok" && !it.step()) }
                    }
                } finally { db.executeSql("PRAGMA foreign_keys=ON") }
                db.usePrepared("PRAGMA wal_checkpoint(TRUNCATE)") { require(it.step() && it.getLong(0) == 0L) }
            } }
        } finally { room.close() }
        listOf("-wal", "-shm", "-journal", ".lck").forEach { File(destination.path + it).delete() }
    }
}
