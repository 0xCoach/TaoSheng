package app.resound.recordings

import app.resound.diagnostics.FailureNotes

import app.resound.scheduling.BackgroundRefreshPolicy
import app.resound.scheduling.refreshWhileNeeded
import android.content.Context
import androidx.work.*
import app.resound.AppGraph
import app.resound.data.CaptureDatabase
import app.resound.push.*
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class RecordingAudioPush(
    private val context: Context,
    private val channels: AndroidPushChannels,
    private val source: suspend (Pair<Long, Set<Long>>) -> List<RecordingSource>,
    private val remoteFactory: ((PushChannel, Map<String, String>) -> RecordingRemote)? = null,
    private val enqueueDeletes: (() -> Unit)? = null,
    private val changes: PublicationChanges? = null,
    private val daySource: (suspend (Long,Long)->List<RecordingSource>)? = null,
) {
    // 同一把协程锁覆盖上传、核对凭据、隐私删除日志和保留快照。
    private val gate = Mutex()
    /** 隐私删除、原声清理在等锁时置位：上传传完手上这个文件就先让出，不让它们等整轮上传（可能几十分钟）。 */
    private val waiting = java.util.concurrent.atomic.AtomicInteger(0)
    private suspend fun <T> urgent(block: suspend () -> T): T {
        waiting.incrementAndGet()
        try { return gate.withLock { block() } } finally { waiting.decrementAndGet() }
    }
    private val configured = mutableMapOf<Long, PushChannel>()
    private val revision = MutableStateFlow(0L)
    private val directory = File(context.filesDir, "recording-uploads")
    private fun state(id: Long) = RecordingUploadState(File(directory, "$id.json"), scoped = true)
    private fun journal(scoped: Boolean=false) = RecordingUploadState(File(directory,"pending-deletes.json"),scoped)
    private fun visible(rows: List<RecordingSource>): List<RecordingSource> {
        if(rows.isEmpty())return rows
        val j=journal(scoped=true)
        j.loadTombstones(rows.map { it.id })
        return rows.filterNot { j.tombstones.has(it.id.toString()) }
    }
    private suspend fun load(forChannel: PushChannel? = null, includeDailyHistory: Boolean = false): List<RecordingSource> {
        val today = java.time.LocalDate.now()
        val targets = forChannel?.let(::listOf) ?: channels.channels.value.filter(::active)
        if (targets.isEmpty()) return emptyList()
        val extra = mutableSetOf<Long>()
        val lower = targets.minOf { channel ->
            val receipts = state(channel.id)
            destination(channel)?.let { prepare(channel, receipts, it) }
            if (includeDailyHistory && RecordingKeepRules.daily(channel.subscription)) {
                receipts.loadAll()
                receipts.records.keys().asSequence().mapNotNull(String::toLongOrNull).forEach(extra::add)
            }
            receipts.since(channel.subscription, today)?.atStartOfDay(java.time.ZoneId.systemDefault())
                ?.toInstant()?.toEpochMilli() ?: Long.MIN_VALUE
        }
        return visible(source(lower to extra))
    }
    private data class Batch(val rows:List<RecordingSource>,val token:String?,val today:java.time.LocalDate)
    private suspend fun loadWindow(channel:PushChannel,state:RecordingUploadState,prefix:String):Batch {
        val zone = java.time.ZoneId.systemDefault()
        val today = java.time.LocalDate.now(zone)
        val config = channel.subscription.toString()
        val cursor = state.json.optString(prefix+"Cursor").takeIf { state.json.optString(prefix+"Config")==config }
        val window = changes?.seal(cursor, zone)
        val dates = window?.days
        val pendingDays = state.json.optJSONArray(prefix+"Pending")
        val rows = if(dates==null || daySource==null) {
            if(prefix=="audio")state.loadAll()
            load(channel,includeDailyHistory=prefix=="audio")
        } else {
            val days = dates + today + today.minusDays(1) + (if(prefix=="audio")state.outstandingDays().map(java.time.LocalDate::parse) else emptyList()) +
                (0 until (pendingDays?.length() ?: 0)).map { java.time.LocalDate.parse(pendingDays!!.getString(it)) }
            state.loadDates(days.mapTo(mutableSetOf()) { it.toString() })
            visible(days.sorted().flatMap { date -> daySource(date.atStartOfDay(zone).toInstant().toEpochMilli(),
                date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()-1) })
        }
        state.loadRows(rows)
        return Batch(rows,window?.token,today)
    }

    private fun rememberWindow(state:RecordingUploadState,channel:PushChannel,batch:Batch,prefix:String) {
        val token=batch.token ?: return
        val pending=state.candidates(batch.rows,channel.subscription,batch.today)
            .filter { state.pending(it,channel.subscription) }.map { it.day.toString() }.distinct()
        state.json.put(prefix+"Pending",org.json.JSONArray(pending))
            .put(prefix+"Config",channel.subscription.toString()).put(prefix+"Cursor",token)
        state.save()
    }
    private fun active(c: PushChannel) = c.enabled && channels.capabilities(c.kind).audio && c.subscription.audio != AudioPush.Off
    fun channelNames() = channels.channels.value.filter(::active).map { it.name }
    fun anyActive() = channels.channels.value.any(::active)
    private fun destination(c: PushChannel): String? = try { channels.resolveAudio(c.id)?.second?.let(::folderIdentity) }
        catch (_: Exception) { null }
    /** 切换目的地后不复用凭据；旧路径留在历史里供以后隐私删除使用。 */
    private fun prepare(c: PushChannel, state: RecordingUploadState, identity: String) {
        val previous = state.json.optString("destination")
        val legacyS3 = previous.isBlank() && channels.resolveAudio(c.id)?.second?.get("cloudKind") == "S3"
        if ((previous.isNotBlank() && previous != identity) || legacyS3) {
            state.archive(previous,identity)
        }
        if (legacyS3 || previous != identity || state.json.optString("channelName") != c.name) {
            state.json.put("destination", identity).put("channelName", c.name)
            state.save()
        }
    }
    private suspend fun protection(rows: List<RecordingSource>, without: Long? = null): Set<Long> {
        val today = java.time.LocalDate.now()
        val configured = channels.channels.value.filter { active(it) && it.id != without }.map { c ->
            val state = state(c.id)
            val identity = destination(c)
            if (identity != null) prepare(c, state, identity)
            state.loadIds(rows.map { it.id })
            RecordingChannel(c.id, c.subscription, state.since(c.subscription, today)?.toString(),
                if (identity == null) emptySet() else state.successful())
        }
        return RecordingKeepRules.held(rows.map { it.keep() }, configured, today.toString())
    }
    // 没有开启推录音的渠道时不需要逐段读取全部录音和原话。
    suspend fun protectedIds(ids: Set<Long>?=null): Set<Long> = if (ids?.isEmpty()==true || channels.channels.value.none(::active)) emptySet() else urgent {
        val rows=if(ids==null)load() else {
            visible(source(Long.MAX_VALUE to ids))
        }
        protection(rows)
    }
    suspend fun offPreview(id: Long): Int {
        (AppGraph.originalAudio as? app.resound.transcribe.LocalOriginalAudio)?.refreshHeld()
        return gate.withLock {
        val held=(AppGraph.originalAudio as? app.resound.transcribe.LocalOriginalAudio)?.heldIds.orEmpty()
        val rows=if(held.isEmpty())emptyList() else visible(source(Long.MAX_VALUE to held))
        val lost = protection(rows) - protection(rows, id)
        // 只计当前已到期且满足原声清理条件的失保护段。
        rows.count { it.id in lost && it.id in (AppGraph.originalAudio as? app.resound.transcribe.LocalOriginalAudio)?.heldIds.orEmpty() }
    } }
    fun status(id: Long): Flow<AudioPushStatus> = combine(channels.channels, revision) { list, _ -> list.find { it.id == id } }
        .map { c -> gate.withLock {
            if (c == null || !active(c)) AudioPushStatus(0, 0, 0, null, null, null)
            else {
                val state = state(id)
                destination(c)?.let { prepare(c, state, it) }
                val batch=loadWindow(c,state,"status")
                val expired = (AppGraph.originalAudio as? app.resound.transcribe.LocalOriginalAudio)?.heldIds.orEmpty()
                val missing = expired - batch.rows.mapTo(hashSetOf()) { it.id }
                val rows = batch.rows + if (missing.isEmpty()) emptyList() else visible(source(Long.MAX_VALUE to missing))
                state.loadRows(rows)
                rememberWindow(state,c,batch,"status")
                val current = state.status(rows, c.subscription, System.currentTimeMillis())
                val held = protection(rows)
                current.copy(held = state.candidates(rows, c.subscription, java.time.LocalDate.now()).count { it.id in held && it.id in expired },
                    quotaHint = state.json.optString("quotaHint").takeIf { it.isNotBlank() && state.json.optString("quotaMonth") == java.time.LocalDate.now().toString().take(7) })
            }
        } }.flowOn(Dispatchers.IO)

    val pendingDeletes: Flow<List<PendingRemoteDelete>> = revision.map { gate.withLock { if(File(directory,"pending-deletes.json").exists()) pending(journal(scoped=true).apply { loadDeleteList() }) else emptyList() } }.flowOn(Dispatchers.IO)
    private fun pending(j: RecordingUploadState) = j.records.keys().asSequence().map { key -> j.records.getJSONObject(key).let {
        PendingRemoteDelete(it.getString("channelName"), it.getString("path"), it.getLong("channelId"), it.optBoolean("manual"))
    } }.toList().distinct()
    suspend fun dismiss(channelId: Long, path: String) = gate.withLock {
        val j = journal(scoped=true).apply { loadDeletePath(path) }
        j.records.keys().asSequence().toList().filter { key -> j.records.getJSONObject(key).let { it.getLong("channelId") == channelId && it.getString("path") == path } }
            .forEach { j.records.remove(it) }
        j.save(); revision.value++
    }
    /**
     * 推到远端（网盘、手机文件夹）的文件，涛声一律不自动删：隐私删除只把远端相关文件列进“需要你自己删”的清单。
     * 本地删除失败时撤回这次写入的删除标记和清单，录音照旧受保护、照旧可推。
     */
    suspend fun withPrivacy(ids: List<Long>, block: suspend () -> app.resound.privacy.ForgetResult): app.resound.privacy.ForgetResult = urgent {
        val files = directory.listFiles().orEmpty().filter { it.extension == "json" }
        val journalFile = File(directory,"pending-deletes.json")
        val existed = journalFile.exists()
        val j = journal(scoped=true)
        j.loadTombstones(ids)
        // 只记录本次修改的键。失败时事务恢复原值，原有凭据和同日其他段均保留。
        val undo = mutableListOf<() -> Unit>()
        val touched = mutableSetOf<RecordingUploadState>()
        fun set(state: RecordingUploadState,group: org.json.JSONObject,key: String,value: Any) {
            val before=group.opt(key)
            undo += { if(before==null) group.remove(key) else group.put(key,before) }
            group.put(key,value)
            touched += state
        }
        try {
            ids.forEach { set(j,j.tombstones,it.toString(),true) }
            files.filter { it.nameWithoutExtension.toLongOrNull() != null }.forEach { file ->
                val id = file.nameWithoutExtension.toLong()
                val state = state(id)
                state.loadIds(ids)
                val c = channels.channels.value.find { it.id == id }
                val current = state.json.optString("destination").ifBlank { c?.let(::destination).orEmpty() }
                val archived = state.hasArchive()
                val destinations=listOf(current to state.records)+state.archived(ids)
                for ((destination,records) in destinations) {
                    val rows=records.keys().asSequence().map { key ->
                        val record=records.getJSONObject(key)
                        PublishedRecording(key.toLong(),record.getString("path"),record.optString("temporary").takeIf(String::isNotEmpty))
                    }.toList()
                    val days=rows.mapNotNull { it.path.split('/').getOrNull(1) }.toSet()
                    state.loadKeys("dailyHash",days)
                    state.loadKeys("dirtyDays",days)
                    val dirty=days.filterTo(mutableSetOf(),state.dirtyDays::has)
                    val daily=if(archived) days else dirty + days.filter(state.dailyHash::has)
                    val plans=RecordingPrivacyPlan.create(ids.toSet(),rows,daily,if(c?.kind==PushKind.LocalFolder) dirty else emptySet())
                    val keys=plans.map { sha256("$id|$destination|${it.path}") }
                    j.loadKeys("records",keys)
                    for ((plan,key) in plans.zip(keys)) {
                        set(j,j.records,key,org.json.JSONObject().put("channelId",id)
                            .put("channelName",c?.name ?: state.json.optString("channelName","已删除通道"))
                            .put("path",plan.path).put("destination",destination).put("segment",plan.segment).put("manual",true))
                        set(state,state.dirtyDays,plan.day,true)
                    }
                }
            }
            touched.forEach { it.save() }
            block()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            undo.asReversed().forEach { it() }
            touched.forEach { it.save() }
            if(!existed) {
                android.database.sqlite.SQLiteDatabase.deleteDatabase(File(directory,"pending-deletes.receipts"))
                journalFile.delete()
            }
            throw e
        } finally { revision.value++ }
    }
    private suspend fun remote(c: PushChannel, values: Map<String, String>): RecordingRemote {
        remoteFactory?.let { return it(c, values) }
        if (c.kind == PushKind.LocalFolder) {
            val store = LocalFolderStorage(context, values.getValue("treeUri"))
            return object : RecordingRemote {
                override suspend fun audio(path: String, file: File) { val coroutine = currentCoroutineContext(); store.audio(path, file) { coroutine.ensureActive() } }
                override suspend fun text(path: String, content: String) = store.text(path, content)
                override suspend fun size(path: String): Long? = store.size(path)
                override suspend fun delete(path: String) = store.delete(path)
            }
        }
        return linkedS3(values, cancellation = currentCoroutineContext().job)?.let { s3 ->
            val store = S3FolderRemote(s3, values.getValue("folder"))
            object : RecordingRemote {
                override suspend fun audio(path: String, file: File) { currentCoroutineContext().ensureActive(); store.audio(path, file); currentCoroutineContext().ensureActive() }
                override suspend fun text(path: String, content: String) = store.text(path, content)
                override suspend fun size(path: String): Long? = store.size(path)
                override suspend fun delete(path: String) = store.delete(path)
            }
        } ?: RecordingDav(values)
    }
    /** 远端文件不再自动删：旧版本留下的“正在删”条目一律转成“需要你自己删”。 */
    suspend fun retryDeletes(): Boolean = gate.withLock {
        val j=journal(scoped=true);j.pendingDeleteRecords(); var changed = false
        for (key in j.records.keys().asSequence().toList()) {
            val item = j.records.optJSONObject(key) ?: continue
            if (!item.optBoolean("manual")) { item.put("manual", true); changed = true }
        }
        if (changed) j.save()
        revision.value++; false
    }
    private fun scheduleDeletes() {
        val records = journal(scoped=true).pendingDeleteRecords()
        if (records.keys().asSequence().none { !records.getJSONObject(it).optBoolean("manual") }) return
        enqueueDeletes?.let { it(); return }
        WorkManager.getInstance(context).enqueueUniqueWork("recording-privacy-deletes", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<RecordingRemoteDeleteWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build())
    }
    suspend fun refresh() {
        gate.withLock {
            val list = channels.channels.value
            RecordingAudioSweepWorker.schedule(context, list)
            (configured.keys - list.filter(::active).map { it.id }.toSet()).forEach { id ->
                WorkManager.getInstance(context).cancelUniqueWork("recording-upload-$id"); configured.remove(id)
            }
            list.filter(::active).forEach { c ->
                val state = state(c.id); destination(c)?.let { prepare(c, state, it) }
                state.since(c.subscription, java.time.LocalDate.now())
                WorkManager.getInstance(context).enqueueUniqueWork("recording-upload-${c.id}",
                    if (configured.put(c.id, c)?.let { it != c } == true) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request(c))
            }
            scheduleDeletes(); revision.value++
        }
        (AppGraph.originalAudio as? app.resound.transcribe.LocalOriginalAudio)?.refreshHeld()
        RecordingKeepNotice(context).show(AppGraph.originalAudio.heldSummary.value)
    }
    suspend fun run(id: Long): Boolean = withContext(Dispatchers.IO) { gate.withLock {
        val state = state(id)
        try {
            val (channel, values) = channels.resolveAudio(id) ?: return@withLock false
            if (!active(channel)) return@withLock false
            prepare(channel, state, folderIdentity(values))
            // 清单处理完成前不重建日文件，避免先重建再被迟到的删除任务删掉。
            val pending = journal(scoped=true).pendingDeleteRecords()
            if (pending.keys().asSequence().any { pending.getJSONObject(it).let { row -> !row.optBoolean("manual") && row.getLong("channelId") == id && row.optString("destination") == folderIdentity(values) } }) { scheduleDeletes(); return@withLock true }
            val batch=loadWindow(channel,state,"audio")
            val rows=batch.rows
            val count = RecordingUploader(state, remote(channel, values)).run(rows, channel.subscription, System.currentTimeMillis()) {
                channels.channels.value.find { it.id == id } == channel && waiting.get() == 0
            }
            if (count > 0) channels.recordAudio(channel, count)
            if(waiting.get()==0) rememberWindow(state,channel,batch,"audio")
            val status = state.status(rows, channel.subscription, System.currentTimeMillis())
            val month = java.time.LocalDate.now().toString().take(7)
            if (state.json.optString("quotaMonth") != month) { state.json.remove("quotaHint") }
            val hint = RecordingKeepRules.quotaHint(channel.kind == PushKind.MarkdownFolder && values["cloudKind"] != "S3" &&
                values["url"].orEmpty().ifBlank { "https://dav.jianguoyun.com/dav/" }.contains("jianguoyun", true), status.bytesThisMonth)
            if (hint != null && state.json.optString("quotaMonth") != month) state.json.put("quotaMonth", month).put("quotaHint", hint)
            state.save()
            if (status.pending > 0) WorkManager.getInstance(context).enqueueUniqueWork("recording-upload-$id", ExistingWorkPolicy.APPEND_OR_REPLACE, request(channel))
            false
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            state.json.put("error", if (e is PushFailure) e.message else "录音推送失败，请检查文件夹或网络后重试"); state.save(); true
        } finally { revision.value++ }
    } }
    companion object {
        fun request(c: PushChannel) = request(c.id, c.subscription.audioWifiOnly, c.subscription.audioChargingOnly, c.kind == PushKind.LocalFolder)
        fun request(id: Long, wifi: Boolean, charging: Boolean = false, local: Boolean = false) = OneTimeWorkRequestBuilder<RecordingAudioPushWorker>()
            .setInputData(workDataOf("id" to id, "wifi" to wifi, "charging" to charging, "local" to local))
            .setConstraints(Constraints.Builder().setRequiresCharging(charging)
                .setRequiredNetworkType(if (local) NetworkType.NOT_REQUIRED else if (wifi) NetworkType.UNMETERED else NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
    }
}
internal fun recordingPath(path: String, text: Boolean = false) = RecordingPrivacyRules.owned(path, text)
class RecordingRemoteDeleteWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val audio = (AppGraph.push as? AndroidPushChannels)?.audioPush ?: return@withContext Result.retry()
        if (audio.retryDeletes()) Result.retry() else { audio.refresh(); Result.success() }
    }
}
class RecordingAudioPushWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val push = (AppGraph.push as? AndroidPushChannels)?.audioPush ?: return Result.retry()
        // 配置从任意网络改成 Wi-Fi 时，旧任务不可继续使用旧约束。
        val channel = (AppGraph.push as AndroidPushChannels).channels.value.find { it.id == inputData.getLong("id", -1) }
            ?: return Result.success()
        if (channel.subscription.audioWifiOnly && !inputData.getBoolean("wifi", true)) return Result.success()
        if (channel.subscription.audioChargingOnly && !inputData.getBoolean("charging", false)) return Result.success()
        if (channel.kind != PushKind.LocalFolder && inputData.getBoolean("local", false)) return Result.success()
        return if (push.run(channel.id)) Result.retry() else Result.success()
    }
}

/** 装配入口仅在 ResoundApp 调用一次。Room 通知 + 周期校对覆盖落盘、转写、重转和原声过期。 */
@OptIn(FlowPreview::class)
private const val DATA_REFRESH_GAP_MILLIS = 60_000L
internal fun attachRecordingArchive(context: Context, database: CaptureDatabase, channels: AndroidPushChannels, scope: CoroutineScope) {
    val sources = RecordingSources(database, File(context.filesDir, "segments"))
    AppGraph.recordingPacker = AndroidRecordingPacker(context, sources::load, scope, metadata = sources::metadata, listDays = sources::days)
    val pushSources = RecordingSources(database, File(context.filesDir, "segments"), includeImports = true)
    val audio = RecordingAudioPush(context, channels, { (start, ids) -> pushSources.loadSince(start, extraIds = ids) }, changes=PublicationChanges(database),
        daySource={ start,end -> pushSources.loadSince(start,end) })
    channels.audioPush = audio
    // 设置变化立即生效；录音、转写带来的数据变动很频繁，合并成最多每分钟一次。
    scope.launch(Dispatchers.IO) { channels.channels.debounce(1000).collect { audio.refresh() } }
    scope.launch(Dispatchers.IO) {
        merge(database.invalidationTracker.createFlow("segments", "transcript_lines", "memory_events", "env_sounds", "import_records").map { Unit },
            channelFlow { channels.channels.map { list -> BackgroundRefreshPolicy.audioNeedsTick(list) }
                .refreshWhileNeeded(60_000) { send(Unit) } })
            // 没开推录音时，录音/转写变动不影响保留核算（设置变化那一路已经清过状态），不必每分钟逐个检查全部录音文件。
            .conflate().collect { if (audio.anyActive()) { audio.refresh(); delay(DATA_REFRESH_GAP_MILLIS) } }
    }
    RecordingAudioSweepWorker.schedule(context, channels.channels.value)
}
class RecordingAudioSweepWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        internal fun schedule(context: Context, channels: List<PushChannel>) {
            val work = WorkManager.getInstance(context)
            if (BackgroundRefreshPolicy.audioNeedsTick(channels))
                work.enqueueUniquePeriodicWork("recording-audio-sweep", ExistingPeriodicWorkPolicy.KEEP,
                    PeriodicWorkRequestBuilder<RecordingAudioSweepWorker>(15, TimeUnit.MINUTES).build())
            else work.cancelUniqueWork("recording-audio-sweep")
        }
    }
    override suspend fun doWork(): Result {
        (AppGraph.push as? AndroidPushChannels)?.audioPush?.refresh() ?: return Result.retry()
        return Result.success()
    }
}
