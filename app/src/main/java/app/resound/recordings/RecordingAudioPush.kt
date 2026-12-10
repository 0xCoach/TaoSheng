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
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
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
    private val changes: RecordingSourceChanges? = null,
    private val byIds: suspend (Set<Long>) -> List<RecordingSource> = { source(Long.MAX_VALUE to it) },
    private val daySource: (suspend (Long, Long) -> List<RecordingSource>)? = null,
    private val now: () -> Long = System::currentTimeMillis,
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
    private val deletionRevision = MutableStateFlow(0L)
    private var refreshCursor: String? = null
    private var refreshDate: Pair<ZoneId, LocalDate>? = null
    private var sweepEnabled: Boolean? = null
    private var protectionCursor: String? = null
    private var protectionZone: ZoneId? = null
    private val protectionRows = mutableMapOf<Long, KeepRecording?>()
    private val directory = File(context.filesDir, "recording-uploads")
    private fun state(id: Long) = RecordingUploadState(File(directory, "$id.json"), scoped = true)
    private fun journal(scoped: Boolean=false) = RecordingUploadState(File(directory,"pending-deletes.json"),scoped)
    private fun visible(rows: List<RecordingSource>): List<RecordingSource> {
        if(rows.isEmpty())return rows
        val j=journal(scoped=true)
        j.loadTombstones(rows.map { it.id })
        return rows.filterNot { j.tombstones.has(it.id.toString()) }
    }
    private fun date(at: Long, zone: ZoneId = ZoneId.systemDefault()) = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
    private fun segmentConfig(zone: ZoneId, channel: PushChannel) = "$zone/${channel.subscription}"

    private suspend fun load(forChannel: PushChannel? = null, includeDailyHistory: Boolean = false,
        today: LocalDate = date(now())): List<RecordingSource> {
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
    private data class Batch(val rows: List<RecordingSource>, val token: String?, val today: java.time.LocalDate, val config: String)
    private suspend fun loadWindow(channel: PushChannel, state: RecordingUploadState, prefix: String, at: Long): Batch {
        val zone = ZoneId.systemDefault()
        val today = date(at, zone)
        val config = segmentConfig(zone, channel)
        val lastDay = state.json.optString(prefix + "SegmentDate").takeIf { it.isNotEmpty() }?.let(java.time.LocalDate::parse)
        val cursor = state.json.optString(prefix + "SegmentCursor").takeIf {
            state.json.optString(prefix + "SegmentConfig") == config && lastDay != null && lastDay <= today
        }
        val window = changes?.seal(cursor)
        val ids = window?.ids
        val rows = if (ids == null || daySource == null) {
            if (prefix == "audio") state.loadAll()
            load(channel, includeDailyHistory = prefix == "audio", today = today)
        } else {
            val pending = state.json.optJSONArray(prefix + "SegmentPending")
            val requested = ids + (0 until (pending?.length() ?: 0)).map { pending!!.getLong(it) }
            val delta = if (requested.isEmpty()) emptyList() else byIds(requested)
            suspend fun dates(from: java.time.LocalDate, through: java.time.LocalDate) = daySource(
                from.atStartOfDay(zone).toInstant().toEpochMilli(), through.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1)
            val previousDay = requireNotNull(lastDay)
            val rolled = if (previousDay < today) {
                val from = if (prefix == "audio" && RecordingKeepRules.daily(channel.subscription)) previousDay else previousDay.plusDays(1)
                dates(from, today)
            } else emptyList()
            val daily = if (prefix == "audio" && RecordingKeepRules.daily(channel.subscription)) {
                // 日文件仍由当日完整内容生成。上传凭据提供段被移走或删除前的日期。
                state.loadIds(ids.toList())
                val old = ids.mapNotNull { id -> state.recordedDay(id) }
                val dirty = state.outstandingDays().map(java.time.LocalDate::parse)
                val affected = (old + dirty + delta.map { it.day }).filterTo(sortedSetOf()) { it < today }
                state.loadDates(affected.mapTo(mutableSetOf()) { it.toString() })
                affected.filter { previousDay == today || it < previousDay }.flatMap { dates(it, it) }
            } else emptyList()
            visible((delta + rolled + daily).distinctBy { it.id }
                .sortedWith(compareBy({ it.row.segment.startAt }, { it.id })))
        }
        if (prefix == "audio" && RecordingKeepRules.daily(channel.subscription)) state.loadRows(rows)
        else state.loadIds(rows.map { it.id })
        return Batch(rows, window?.token, today, config)
    }

    private fun rememberWindow(state: RecordingUploadState, batch: Batch, prefix: String, pending: List<Long>) {
        val token = batch.token ?: return
        state.json.put(prefix + "SegmentPending", org.json.JSONArray(pending))
            .put(prefix + "SegmentConfig", batch.config).put(prefix + "SegmentCursor", token)
            .put(prefix + "SegmentDate", batch.today.toString())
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
    private fun protectionChannels(ids: Set<Long>): List<RecordingChannel> {
        val today = date(now())
        return channels.channels.value.filter(::active).map { c ->
            val state = state(c.id)
            val identity = destination(c)
            if (identity != null) prepare(c, state, identity)
            RecordingChannel(c.id, c.subscription, state.since(c.subscription, today)?.toString(),
                if (identity == null) emptySet() else state.verifiedIds(ids))
        }
    }

    private suspend fun keepRows(ids: Set<Long>): List<KeepRecording> {
        if (ids.isEmpty()) return emptyList()
        val zone = ZoneId.systemDefault()
        val window = changes?.seal(protectionCursor)
        if (window?.ids == null || zone != protectionZone) protectionRows.clear()
        else window.ids.forEach(protectionRows::remove)
        val missing = ids - protectionRows.keys
        if (missing.isNotEmpty()) {
            val found = visible(byIds(missing)).associate { it.id to it.keep() }
            missing.forEach { protectionRows[it] = found[it] }
        }
        protectionCursor = window?.token
        protectionZone = zone
        return ids.mapNotNull(protectionRows::get)
    }
    // 没有开启推录音的渠道时不需要逐段读取全部录音和原话。
    suspend fun protectedIds(ids: Set<Long>?=null): Set<Long> = if (ids?.isEmpty()==true || channels.channels.value.none(::active)) emptySet() else urgent {
        val today = date(now()).toString()
        if (ids == null) {
            val rows = load().map { it.keep() }
            RecordingKeepRules.held(rows, protectionChannels(rows.mapTo(mutableSetOf()) { it.id }), today)
        } else {
            val channels = protectionChannels(ids)
            val unconfirmed = ids - channels.flatMap { it.uploaded }.toSet()
            protectionRows.keys.retainAll(unconfirmed)
            RecordingKeepRules.held(keepRows(unconfirmed), channels, today)
        }
    }
    suspend fun offPreview(id: Long): Int {
        (AppGraph.originalAudio as? app.resound.transcribe.LocalOriginalAudio)?.refreshHeld()
        return urgent {
            val expired = (AppGraph.originalAudio as? app.resound.transcribe.LocalOriginalAudio)?.heldIds.orEmpty()
            val rows = keepRows(expired)
            val channels = protectionChannels(expired)
            val today = date(now()).toString()
            val lost = RecordingKeepRules.held(rows, channels, today) -
                RecordingKeepRules.held(rows, channels.filterNot { it.id == id }, today)
            lost.size
        }
    }
    fun status(id: Long): Flow<AudioPushStatus> = combine(
        channels.channels.map { list -> list.find { it.id == id } }.distinctUntilChanged(), revision,
    ) { channel, _ -> channel }.conflate()
        .map { c -> gate.withLock {
            if (c == null || !active(c)) AudioPushStatus(0, 0, 0, null, null, null)
            else {
                val state = state(id)
                destination(c)?.let { prepare(c, state, it) }
                val batch = loadWindow(c, state, "status", now())
                val expired = (AppGraph.originalAudio as? app.resound.transcribe.LocalOriginalAudio)?.heldIds.orEmpty()
                val pending = state.pendingIds(batch.rows, c.subscription, batch.today)
                rememberWindow(state, batch, "status", pending)
                val current = state.status(c.subscription, batch.today, pending.size)
                val today = batch.today.toString()
                val held = keepRows(expired)
                val stillHeld = RecordingKeepRules.held(held, protectionChannels(expired), today)
                val since = state.since(c.subscription, batch.today)?.toString()
                current.copy(held = held.count { it.id in stillHeld && RecordingKeepRules.eligible(it, c.subscription, since, today) },
                    quotaHint = state.json.optString("quotaHint").takeIf { it.isNotBlank() && state.json.optString("quotaMonth") == today.take(7) })
            }
        } }.distinctUntilChanged().flowOn(Dispatchers.IO)

    val pendingDeletes: Flow<List<PendingRemoteDelete>> = deletionRevision.map { gate.withLock { if(File(directory,"pending-deletes.json").exists()) pending(journal(scoped=true).apply { loadDeleteList() }) else emptyList() } }.flowOn(Dispatchers.IO)
    private fun pending(j: RecordingUploadState) = j.records.keys().asSequence().map { key -> j.records.getJSONObject(key).let {
        PendingRemoteDelete(it.getString("channelName"), it.getString("path"), it.getLong("channelId"), it.optBoolean("manual"))
    } }.toList().distinct()
    suspend fun dismiss(channelId: Long, path: String) = gate.withLock {
        val j = journal(scoped=true).apply { loadDeletePath(path) }
        j.records.keys().asSequence().toList().filter { key -> j.records.getJSONObject(key).let { it.getLong("channelId") == channelId && it.getString("path") == path } }
            .forEach { j.records.remove(it) }
        j.save(); deletionRevision.value++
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
        } finally {
            ids.forEach(protectionRows::remove)
            revision.update { it + 1 }
            deletionRevision.update { it + 1 }
        }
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
        if (changed) {
            j.save()
            deletionRevision.update { it + 1 }
        }
        false
    }
    private fun scheduleDeletes() {
        val records = journal(scoped=true).pendingDeleteRecords()
        if (records.keys().asSequence().none { !records.getJSONObject(it).optBoolean("manual") }) return
        enqueueDeletes?.let { it(); return }
        WorkManager.getInstance(context).enqueueUniqueWork("recording-privacy-deletes", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<RecordingRemoteDeleteWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build())
    }
    suspend fun refresh(): Boolean = try {
        refreshOnce()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        FailureNotes.record("recordings/audio-refresh", e)
        false
    }

    private suspend fun refreshOnce() {
        val changed = gate.withLock {
            val list = channels.channels.value
            val active = list.filter(::active)
            val sweep = BackgroundRefreshPolicy.audioNeedsTick(list)
            if (sweepEnabled != sweep) {
                RecordingAudioSweepWorker.schedule(context, list)
                sweepEnabled = sweep
            }
            val removed = configured.keys - active.map { it.id }.toSet()
            removed.forEach { id ->
                WorkManager.getInstance(context).cancelUniqueWork("recording-upload-$id"); configured.remove(id)
            }
            val zone = ZoneId.systemDefault()
            val today = date(now(), zone)
            val window = if (active.isEmpty()) null else changes?.seal(refreshCursor)
            val date = zone to today
            var statusChanged = removed.isNotEmpty() || refreshCursor != window?.token || refreshDate != date
            for (c in active) {
                val state = state(c.id); destination(c)?.let { prepare(c, state, it) }
                state.since(c.subscription, today)
                val changed = configured[c.id] != c
                val ready = window != null && state.json.optString("audioSegmentCursor") == window.token &&
                    state.json.optString("audioSegmentDate") == today.toString() &&
                    state.json.optString("audioSegmentConfig") == segmentConfig(zone, c) &&
                    state.json.optJSONArray("audioSegmentPending")?.length() == 0
                if (!changed && ready) continue
                // 只认 Worker 的成功水位。KEEP 可能命中正收尾的旧 Worker，下次刷新仍能补排。
                WorkManager.getInstance(context).enqueueUniqueWork("recording-upload-${c.id}",
                    if (configured[c.id]?.let { it != c } == true) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request(c)).result.get()
                configured[c.id] = c
                statusChanged = statusChanged || changed
            }
            refreshCursor = window?.token
            refreshDate = date
            scheduleDeletes()
            statusChanged
        }
        val original = AppGraph.originalAudio as? app.resound.transcribe.LocalOriginalAudio
        val previousHeld = original?.heldIds
        original?.refreshHeld()
        RecordingKeepNotice(context).show(AppGraph.originalAudio.heldSummary.value)
        if (changed || previousHeld != original?.heldIds) revision.update { it + 1 }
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
            val at = now()
            val batch = loadWindow(channel, state, "audio", at)
            val rows=batch.rows
            val count = RecordingUploader(state, remote(channel, values)).run(rows, channel.subscription, at) {
                channels.channels.value.find { it.id == id } == channel && waiting.get() == 0
            }
            if (count > 0) channels.recordAudio(channel, count)
            val pendingIds = state.pendingIds(rows, channel.subscription, batch.today)
            if (waiting.get() == 0) rememberWindow(state, batch, "audio", pendingIds)
            val status = state.status(channel.subscription, batch.today, pendingIds.size)
            val month = batch.today.toString().take(7)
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
        } finally { revision.update { it + 1 } }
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
    val nightFiles = app.resound.night.NightFiles(context)
    val sources = RecordingSources(database, File(context.filesDir, "segments"), nightFile = nightFiles::resolve)
    AppGraph.recordingPacker = AndroidRecordingPacker(context, sources::load, scope, metadata = sources::metadata, listDays = sources::days,
        night = sources::nightClips)
    val pushSources = RecordingSources(database, File(context.filesDir, "segments"), includeImports = true)
    val audio = RecordingAudioPush(context, channels, { (start, ids) -> pushSources.loadSince(start, extraIds = ids) },
        changes = RecordingSourceChanges(database), byIds = pushSources::loadIds,
        daySource = { start, end -> pushSources.loadSince(start, end) })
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
        return if ((AppGraph.push as? AndroidPushChannels)?.audioPush?.refresh() == true) Result.success() else Result.retry()
    }
}
