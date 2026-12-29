package app.resound.importer

import app.resound.diagnostics.FailureNotes

import app.resound.transcribe.TranscribeSource

import app.resound.appDisplayName
import android.content.Context
import android.net.Uri
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal data class ImportEntry(val pending: PendingImport, val startAt: Long? = null, val cancelled: Boolean = false, val asr: TranscribeSource? = null,
    val kind: ImportKind? = null, val source: String = "", val dual: Boolean? = null, val channels: Int = 1, val recordKey: String? = null,
    val recordName: String? = null, val recordStart: Long? = null, val recordEnd: Long? = null, val fingerprint: String? = null, val backfill: Boolean = false,
    val recorded: Long? = null, val modified: Long? = null) {
    /** 已固定的建议和手选值直接沿用。旧队列没有可用建议时，优先用缓存副本的接收时间。 */
    fun restored(receivedAt: () -> Long): ImportEntry {
        val info = pending.info
        val row = if (recordStart == 0L) copy(recordStart = null, recordEnd = null) else this
        if (startAt != null && startAt != 0L) return row
        if (info.suggestedStartAt != null && info.suggestedStartAt != 0L &&
            (info.importTime || recorded == null || validRecordingTime(recorded) != null))
            return if (startAt == 0L) row.copy(startAt = info.suggestedStartAt) else row
        val call = kind == ImportKind.Call || (kind == null &&
            ImportKindPolicy.suggest(info.displayName, source, false, null).kind == ImportKind.Call)
        val parsed = importInfo(info.displayName, info.durationMillis, recorded, modified, call)
        val fixed = if (parsed.suggestedStartAt != null) parsed else parsed.atReception(receivedAt())
        return row.copy(pending = pending.copy(info = fixed), startAt = if (startAt == 0L) fixed.suggestedStartAt else null)
    }

    /** 0 不能作为手选时间。按接收时间估算的建议一旦确定，切换类型也不重算。 */
    fun confirmed(kind: ImportKind, start: Long): ImportInfo {
        val info = pending.info
        if (start != 0L && info.suggestedStartAt != start)
            return info.copy(suggestedStartAt = start, startEstimated = false, importTime = false)
        if (info.importTime) return info
        return importInfo(info.displayName, info.durationMillis, recorded, modified, kind == ImportKind.Call)
            .takeIf { it.suggestedStartAt != null } ?: info
    }

    fun record(now: Long) = ImportRecordRow(importedAt = now, pendingId = recordKey ?: pending.id,
        fileName = recordName ?: pending.info.displayName, kind = (kind ?: ImportKind.Normal).name,
        startAt = recordStart ?: requireNotNull(startAt), endAt = recordEnd ?: (requireNotNull(startAt) + pending.info.durationMillis),
        byChannel = false, startEstimated = pending.info.startEstimated,
        deviceRecording = fingerprint?.startsWith(app.resound.data.RecordingOrigin.DEVICE_PREFIX) == true)
}

/** 文件先落盘，再提交确认信息；队列与确认列表同一次 commit，避免进程死亡丢掉授权内容。 */
class AndroidAudioImporter internal constructor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val inspect: (File) -> AudioMetadata = ImportMedia(context)::inspect,
    private val describe: (Uri) -> SharedAudio = ImportMedia(context)::shared,
    private val enqueue: () -> Unit = { enqueue(context) },
    private val fingerprints: FolderImportDao? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    imported: Flow<Int> = flowOf(0),
    /** 卡 345：落库停止。参数是被停掉的排队编号和它们所属的导入记录 */
    private val stopStored: suspend (ids: Set<String>, records: Set<String>) -> Unit = { _, _ -> },
) : AudioImporter {
    // 排队的副本可能是唯一一份（分享授权是一次性的），不能放系统随时会清的缓存目录。
    private val root = directory(context).apply { mkdirs() }
    private val prefs = context.getSharedPreferences("imports", Context.MODE_PRIVATE)
    private val entries = runCatching {
        val json = JSONArray(prefs.getString("entries", "[]"))
        (0 until json.length()).map { i ->
            val item = json.getJSONObject(i)
            // 更早的队列用 unknownTime 标记接收时间估算，手选后可能仍保留旧标记。
            val importTime = item.optBoolean("importTime", item.optBoolean("unknownTime") && item.optBoolean("estimated"))
            ImportEntry(PendingImport(item.getString("id"), ImportInfo(item.getString("name"), item.getLong("duration"),
                if (item.isNull("suggested")) null else item.getLong("suggested"), item.optBoolean("estimated") || importTime, importTime),
                if (item.isNull("existingRecordId")) null else item.getLong("existingRecordId"), item.optBoolean("alreadyImported")),
                if (item.isNull("start")) null else item.getLong("start"), item.optBoolean("cancelled"), item.optString("asr").takeIf { it.isNotBlank() }?.let { TranscribeSource.valueOf(it) },
                item.optString("kind").takeIf { it.isNotBlank() }?.let(ImportKind::valueOf), item.optString("source"),
                if (item.isNull("dual")) null else item.getBoolean("dual"), item.optInt("channels", 1), item.optString("recordKey").takeIf { it.isNotBlank() },
                item.optString("recordName").takeIf { it.isNotBlank() }, if (item.isNull("recordStart")) null else item.getLong("recordStart"),
                if (item.isNull("recordEnd")) null else item.getLong("recordEnd"), item.optString("fingerprint").takeIf { it.isNotBlank() }, item.optBoolean("backfill"),
                if (item.isNull("recorded")) null else item.getLong("recorded"),
                if (item.isNull("modified")) null else item.getLong("modified"))
        }.filter { runCatching { UUID.fromString(it.pending.id) }.onFailure {
            FailureNotes.record("importer/AndroidAudioImporter.kt:44", it)
        }.isSuccess }.toMutableList()
    }.onFailure {
        FailureNotes.record("importer/AndroidAudioImporter.kt:33", it)
    }.getOrDefault(mutableListOf())
    private val _pending = MutableStateFlow(entries.filter { it.startAt == null }.map { it.pending })
    override val pending = _pending.asStateFlow()
    private val _progress = MutableStateFlow(ImportProgress(false, null, 0, entries.count { it.startAt != null }, 0, null))
    override val progress = _progress.asStateFlow()
    private var active: String? = null
    override val transcribing = imported.stateIn(scope, SharingStarted.Eagerly, 0)
    /** 已要求停止、还没从队列移走的 */
    private val stopping = mutableSetOf<String>()
    private val admission = Mutex()
    private val commands = kotlinx.coroutines.channels.Channel<suspend () -> Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    init {
        adoptCached()
        var repaired = false
        for ((index, entry) in entries.withIndex()) {
            val fixed = entry.restored { file(entry.pending.id).lastModified().takeIf { it > 0 } ?: clock() }
            if (fixed != entry) {
                entries[index] = fixed
                repaired = true
            }
        }
        if (repaired) save()
        scope.launch(Dispatchers.IO) {
            for (command in commands) try { command() }
            catch (caught: Exception) {
                FailureNotes.record("importer/AndroidAudioImporter.kt:56", caught)
                reportError("导入队列保存失败，请重新打开${appDisplayName}重试") }
        }
        File(context.cacheDir, "import-pcm").deleteRecursively()
        // 仅清理未被登记的半份复制；已排队缓存若被系统回收，由 worker 给出明确错误。
        root.listFiles()?.filter { file -> entries.none { it.pending.id == file.name } }?.forEach { it.deleteRecursively() }
        if (entries.any { it.startAt != null }) enqueue()
    }
    internal fun file(id: String) = File(root, id)
    /** 旧版把排队的录音放在缓存目录；升级后搬过来，没搬成的由 worker 报错。 */
    private fun adoptCached() {
        val old = File(context.cacheDir, "import")
        old.listFiles()?.forEach { source ->
            if (entries.any { it.pending.id == source.name } && !file(source.name).exists()) {
                val time = source.lastModified()
                if (source.renameTo(file(source.name))) file(source.name).setLastModified(time)
                else FailureNotes.note("importer/AndroidAudioImporter.kt:adoptCached")
            }
        }
        old.deleteRecursively()
    }
    /** 读原录音和写副本分开报错：写不进去不能说成原文件不在了。 */
    private suspend fun copy(uri: Uri, target: File) {
        val input = context.contentResolver.openInputStream(uri) ?: throw ImportFailure("无法读取录音，请重新分享")
        input.use {
            val output = storing { root.mkdirs(); target.outputStream() }
            try {
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    storing { output.write(buffer, 0, count) }
                }
            } finally { storing { output.close() } }
        }
    }
    private inline fun <T> storing(block: () -> T): T = try { block() } catch (e: java.io.IOException) {
        FailureNotes.record("importer/AndroidAudioImporter.kt:storing", e)
        throw ImportFailure(FolderImportProblems.storage(e), e)
    }
    @Synchronized private fun save() {
        val array = JSONArray(entries.map { row -> JSONObject().apply {
            put("id", row.pending.id); put("name", row.pending.info.displayName); put("duration", row.pending.info.durationMillis)
            put("suggested", row.pending.info.suggestedStartAt ?: JSONObject.NULL)
            put("estimated", row.pending.info.startEstimated); put("importTime", row.pending.info.importTime)
            put("recorded", row.recorded); put("modified", row.modified)
            put("existingRecordId", row.pending.existingRecordId); put("alreadyImported", row.pending.alreadyImported)
            put("fingerprint", row.fingerprint ?: ""); put("backfill",row.backfill)
            put("recordKey", row.recordKey ?: ""); put("recordName", row.recordName ?: ""); put("recordStart", row.recordStart ?: JSONObject.NULL); put("recordEnd", row.recordEnd ?: JSONObject.NULL)
            put("kind", row.kind?.name ?: ""); put("source", row.source); put("dual", row.dual ?: JSONObject.NULL); put("channels", row.channels)
            put("start", row.startAt ?: JSONObject.NULL); put("cancelled", row.cancelled); put("asr", row.asr?.name ?: "")
        } })
        check(prefs.edit().putString("entries", array.toString()).commit()) { "无法保存导入队列" }
        _pending.value = entries.filter { it.startAt == null }.map { it.pending }
        _progress.value = _progress.value.copy(queued = entries.count { it.startAt != null && it.pending.id != active })
    }
    override suspend fun receive(uris: List<Uri>): List<Result<PendingImport>> = withContext(Dispatchers.IO) {
        uris.map { uri ->
            val receivedAt = clock()
            val id = UUID.randomUUID().toString()
            val target = file(id)
            try {
                if (uri.scheme != "content") throw ImportFailure("请从录音机或文件应用分享音频")
                copy(uri, target)
                val source = describe(uri)
                val audio = inspect(target)
                val recorded = suggestedStart(audio.date, null, audio.duration)
                val call = ImportKindPolicy.suggest(source.name, source.source, false, null).kind == ImportKind.Call
                val info = importInfo(source.name, audio.duration, recorded, source.modified, call).atReception(receivedAt)
                val fingerprint = audioFingerprint(target)
                admission.withLock {
                    val existing = fingerprints?.existingRecord(fingerprint)
                    val known = existing != null || fingerprints?.previouslyImported(fingerprint) == true
                    synchronized(this@AndroidAudioImporter) {
                        val duplicate = known || entries.any { !it.cancelled && it.fingerprint == fingerprint }
                        val item = PendingImport(id, info, existing, duplicate)
                        entries += ImportEntry(item, source = source.source, channels = audio.channels, fingerprint = fingerprint,
                            recorded = recorded, modified = source.modified)
                        try { save() } catch (e: Exception) { entries.removeAll { it.pending.id == id }; throw e }
                        Result.success(item)
                    }
                }
            } catch (e: Exception) {
                target.delete()
                if (e is CancellationException) throw e
                if (e !is ImportFailure) FailureNotes.record("importer/AndroidAudioImporter.kt:receive", e)
                Result.failure(ImportFailure(when (e) {
                    is ImportFailure -> e.message!!
                    is SecurityException -> "读取权限已失效，请重新分享"
                    is java.io.FileNotFoundException -> FolderImportProblems.reason(e)
                    else -> "读取录音失败，请重试"
                }, e))
            }
        }
    }
    /** 自动导入只提交已确认条目，不经过 pending，和分享共用一个持久队列。 */
    internal suspend fun receiveFolder(document: FolderDocument, kind: ImportKind, expected: String, startOverride: Long? = null, pendingId: String? = null, allowSeen: Boolean = false, backfill: Boolean = false,
                                       receivedAt: Long = clock(), unchanged: () -> Boolean = { true }): Boolean =
        withContext(Dispatchers.IO) { admission.withLock {
            if ((!allowSeen && fingerprints?.contains(expected) == true) || queuedFingerprint(expected)) return@withLock false
            val id = pendingId ?: UUID.randomUUID().toString()
            val target = file(id)
            var saved = false
            try {
                copy(document.uri, target)
                if (target.length() != document.size || audioFingerprint(target) != expected || !unchanged())
                    throw ImportFailure("文件仍在写入，稍后重试")
                val metadata = app.resound.MediaWorkBudget.heavy.withLock { inspect(target) }
                // 有些提供方只在读取原件时能取到录制时间。无修改时间时，调用方只传原件时间。
                val recorded = suggestedStart(metadata.date, null, metadata.duration)
                    ?: startOverride.takeIf { document.modified <= 0 }
                val fallback = document.modified.takeIf { it > 0 }?.let { startOverride ?: it }
                val info = importInfo(document.name, metadata.duration, recorded, document.modified, kind == ImportKind.Call,
                    fallback).atReception(receivedAt)
                val start = requireNotNull(info.suggestedStartAt)
                val item = PendingImport(id, info)
                synchronized(this@AndroidAudioImporter) {
                    if (queuedFingerprint(expected)) return@withLock false
                    entries += ImportEntry(item, startAt = start, kind = kind, source = document.uri.toString(),
                        channels = metadata.channels, fingerprint = expected, backfill = backfill)
                    try { save(); saved = true } catch (e: Exception) { entries.removeAll { it.pending.id == id }; throw e }
                }
                rememberQueued()
                enqueue()
                true
            } finally { if (!saved) target.delete() }
        } }

    internal suspend fun receiveDevice(source: File, id: String, name: String, start: Long, duration: Long, key: String) = admission.withLock {
        if (entry(id) != null) return@withLock
        storing { root.mkdirs(); source.copyTo(file(id), overwrite = true) }
        synchronized(this) {
            entries += ImportEntry(PendingImport(id, ImportInfo(name, duration, start)), startAt = start,
                kind = ImportKind.Normal, fingerprint = key)
            try { save() } catch (e: Exception) { entries.removeAll { it.pending.id == id }; throw e }
        }
        enqueue()
    }

    @Synchronized private fun queuedFingerprint(key: String) = entries.any { it.startAt != null && it.fingerprint == key }
    /** 启动时/解码前补记，覆盖队列 commit 与数据库写入之间的进程中断。 */
    internal suspend fun rememberQueued() {
        val queued = synchronized(this) { entries.filter { it.startAt != null }.toList() }
        for (entry in queued) remember(entry)
    }
    internal suspend fun remember(entry: ImportEntry) {
        val key = entry.fingerprint ?: file(entry.pending.id).takeIf { it.isFile }?.let(::audioFingerprint) ?: return
        fingerprints?.remember(ImportFingerprint(key, System.currentTimeMillis()))
    }

    override fun start(id: String, startAt: Long) = start(id, startAt, null)
    override fun start(id: String, startAt: Long, asr: TranscribeSource?) = startKind(id, startAt, asr, ImportKind.Normal)

    internal fun startKind(id: String, startAt: Long, asr: TranscribeSource?, kind: ImportKind) {
        commands.trySend command@{
            try {
                synchronized(this@AndroidAudioImporter) {
                    val index = entries.indexOfFirst { it.pending.id == id && it.startAt == null }
                    if (index < 0) return@command
                    val entry = entries.removeAt(index)
                    val confirmed = entry.confirmed(kind, startAt)
                    entries.add(entry.copy(pending = entry.pending.copy(info = confirmed),
                        startAt = confirmed.suggestedStartAt, asr = asr, kind = kind))
                    save()
                }
                rememberQueued()
                enqueue()
            } catch (caught: Exception) {
                FailureNotes.record("importer/AndroidAudioImporter.kt:184", caught)
                reportError("导入排队失败，请重新打开${appDisplayName}重试") }
        }
    }
    internal fun startBatch(groups: List<List<ImportKindPolicy.BatchFile>>, asr: TranscribeSource?, kind: ImportKind,
                            confirmed: Map<String, ImportInfo> = emptyMap()) {
        commands.trySend command@{
            synchronized(this@AndroidAudioImporter) {
                if (groups.flatten().any { f -> entries.none { it.pending.id == f.id && it.startAt == null } }) return@command
                for (batch in groups) {
                    val group = batch.map { file ->
                        if (file.start != 0L) file else {
                            val entry = entries.first { it.pending.id == file.id }
                            file.copy(start = requireNotNull(entry.pending.info.suggestedStartAt))
                        }
                    }
                    val key = group.first().id
                    val name = group.joinToString("、") { f -> entries.first { it.pending.id == f.id }.pending.info.displayName }
                    val first = entries.first { it.pending.id == key }
                    val estimated = (confirmed[key] ?: first.confirmed(kind, group.first().start)).startEstimated
                    for (file in group) {
                        val entry = entries.first { it.pending.id == file.id }; entries.remove(entry)
                        val info = confirmed[file.id] ?: entry.confirmed(kind, file.start)
                        entries += entry.copy(startAt = file.start, asr = asr, kind = kind, recordKey = key, recordName = name,
                            pending = entry.pending.copy(info = info.copy(startEstimated = estimated, importTime = estimated && info.importTime)),
                            recordStart = group.minOf { it.start }, recordEnd = group.maxOf { it.start + it.duration })
                    }
                }
                save()
            }
            rememberQueued()
            enqueue()
        }
    }
    @Synchronized internal fun groupRemaining(key: String, except: String) = entries.any {
        it.pending.id != except && it.startAt != null && (it.recordKey ?: it.pending.id) == key
    }
    @Synchronized internal fun groupEntries(key: String) = entries.filter { (it.recordKey ?: it.pending.id) == key }
    override fun discard(id: String) {
        commands.trySend command@{
            synchronized(this@AndroidAudioImporter) {
                if (entries.none { it.pending.id == id && it.startAt == null }) return@command
                check(file(id).delete() || !file(id).exists()) { "临时录音删除失败" }; entries.removeAll { it.pending.id == id }; save()
            }
        }
    }
    /**
     * 先标记取消并落盘，再改数据库，最后才移走条目：中途被杀，重启后条目仍是已取消，不会接着导入；
     * 数据库改完之前条目还在，文件夹补转不会以为它丢了而重新排队。
     */
    override fun stopAll() {
        commands.trySend {
            val targets = synchronized(this) {
                val rows = entries.filter { it.startAt != null }
                stopping += rows.map { it.pending.id }
                for (row in rows) entries[entries.indexOf(row)] = row.copy(cancelled = true)
                if (rows.isNotEmpty()) save()
                rows
            }
            stopStored(targets.map { it.pending.id }.toSet(), targets.map { it.recordKey ?: it.pending.id }.toSet())
            synchronized(this) {
                for (row in targets) {
                    val id = row.pending.id
                    if (id == active) continue // 正在解码的由 worker 自己收尾
                    file(id).delete(); entries.removeAll { it.pending.id == id }; stopping -= id
                }
                _progress.value = _progress.value.copy(error = null)
                save()
            }
        }
    }
    @Synchronized internal fun isStopping(id: String) = id in stopping
    @Synchronized internal fun entry(id: String): ImportEntry? = entries.firstOrNull { it.pending.id == id }
    internal suspend fun dual(id: String): Boolean {
        val entry = entry(id) ?: throw ImportFailure("导入文件已不存在")
        entry.dual?.let { return it }
        val evidence = StereoEvidence()
        if (entry.channels == 2) ImportDecoder().decode(file(id), maxMillis = 90_000,
            observe = evidence::accept) { }
        val result = evidence.distinct()
        synchronized(this) {
            val index = entries.indexOfFirst { it.pending.id == id }
            if (index >= 0) { entries[index] = entries[index].copy(dual = result); save() }
        }
        return result
    }
    @Synchronized internal fun next(): ImportEntry? {
        val waiting = entries.filter { it.startAt != null && it.pending.id !in stopping }
        return waiting.firstOrNull { !it.backfill } ?: waiting.firstOrNull()
    }
    @Synchronized internal fun cancel(id: String) {
        val index = entries.indexOfFirst { it.pending.id == id }
        if (index >= 0) { entries[index] = entries[index].copy(cancelled = true); save() }
    }
    @Synchronized internal fun isCancelled(id: String) = entries.firstOrNull { it.pending.id == id }?.cancelled != false
    @Synchronized internal fun update(id: String, percent: Int, segments: Int) {
        active = id
        _progress.value = ImportProgress(true, entries.firstOrNull { it.pending.id == id }?.pending?.info?.displayName,
            percent, entries.count { it.startAt != null && it.pending.id != id }, segments, null)
    }
    @Synchronized internal fun finish(id: String, error: String?) {
        check(file(id).delete() || !file(id).exists()) { "临时录音删除失败" }
        entries.removeAll { it.pending.id == id }; active = null; stopping -= id
        _progress.value = _progress.value.copy(running = false, percent = if (error == null) 100 else _progress.value.percent, error = error)
        save()
    }
    @Synchronized internal fun interrupted() {
        active = null; _progress.value = _progress.value.copy(running = false, error = "导入已中断，系统将恢复任务")
    }
    @Synchronized private fun reportError(error: String) { _progress.value = _progress.value.copy(error = error) }
    companion object {
        internal fun directory(context: Context) = File(context.noBackupFilesDir, "import")
        internal fun enqueue(context: Context) {
            // 每次确认追加一个唤醒任务，避免 drain 即将结束时 KEEP 吞掉新文件；实际文件顺序以持久化列表为准。
            WorkManager.getInstance(context).enqueueUniqueWork("audio-import", ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<ImportWork>()
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, java.util.concurrent.TimeUnit.SECONDS).build())
            app.resound.update.UpdateDiagnostics.record(context,"audio_import queued expedited=true")
            android.util.Log.i("ResoundImport","phase=Queued expedited=true")
        }
    }
}
