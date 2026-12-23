package app.resound.recordings

import app.resound.diagnostics.FailureNotes

import app.resound.scheduling.BackgroundRefreshPolicy
import app.resound.scheduling.refreshWhileNeeded
import android.content.Context
import androidx.work.*
import app.resound.AppGraph
import app.resound.data.CaptureDatabase
import app.resound.platform.HistoricalZones
import app.resound.platform.ZoneHistory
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
    private val source: suspend (Set<Long>) -> List<RecordingSource>,
    private val remoteFactory: ((PushChannel, Map<String, String>) -> RecordingRemote)? = null,
    private val enqueueDeletes: (() -> Unit)? = null,
    private val changes: RecordingSourceChanges? = null,
    private val byIds: suspend (Set<Long>) -> List<RecordingSource> = source,
    private val pendingSource: suspend (Set<Long>) -> List<RecordingSource> = source,
    private val daySource: suspend (Set<Long>) -> List<RecordingSource> = source,
    private val continueUpload: (PushChannel) -> Unit = { channel ->
        WorkManager.getInstance(context).enqueueUniqueWork("recording-upload-${channel.id}", ExistingWorkPolicy.APPEND_OR_REPLACE, request(channel))
    },
    private val titles: suspend (Set<Long>) -> Map<Long, String> = { emptyMap() },
    private val zones: () -> ZoneHistory = { HistoricalZones.history() },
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
    /** 用户在等隐私删除时，正在传的大文件也要停下来 */
    private val forgetting = MutableStateFlow(0)
    private val configured = mutableMapOf<Long, PushChannel>()
    private val revision = MutableStateFlow(0L)
    private val deletionRevision = MutableStateFlow(0L)
    private var refreshCursor: String? = null
    private var refreshDate: Pair<ZoneId, LocalDate>? = null
    private var sweepEnabled: Boolean? = null
    private val directory = File(context.filesDir, "recording-uploads")
    private fun state(id: Long) = RecordingUploadState(File(directory, "$id.json"), scoped = true)
    private fun journal() = RecordingUploadState(File(directory,"pending-deletes.json"), scoped = true)
    private fun visible(rows: List<RecordingSource>): List<RecordingSource> {
        if(rows.isEmpty())return rows
        val j=journal()
        j.loadTombstones(rows.map { it.id })
        return rows.filterNot { j.tombstones.has(it.id.toString()) }
    }
    private fun date(at: Long, zone: ZoneId = ZoneId.systemDefault()) = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
    private fun segmentConfig(zone: ZoneId, channel: PushChannel) = "paged/$zone/${channel.subscription}"

    /** 同一份磁盘队列供状态页和 Worker 使用。只重算封口后的变更和跨日新增的范围。 */
    private suspend fun reconcile(channel: PushChannel, state: RecordingUploadState, today: LocalDate): RecordingQueue {
        val zone = ZoneId.systemDefault()
        val s = channel.subscription
        val daily = RecordingKeepRules.daily(s)
        val bundled = RecordingKeepRules.bundled(s)
        val history = if (bundled) zones() else null
        val config = segmentConfig(zone, channel)
        val meta = state.json
        val last = meta.optString("audioSegmentDate").takeIf(String::isNotEmpty)?.let(LocalDate::parse)
        val cursor = meta.optString("audioSegmentCursor").takeIf {
            meta.optString("audioSegmentConfig") == config && last != null && last <= today
        }
        val window = changes?.seal(cursor)
        val queue = state.queue
        val since = state.since(s, today)
        fun start(date: LocalDate) = date.atStartOfDay(zone).toInstant().toEpochMilli()
        suspend fun index(ids: Set<Long>, rows: List<RecordingSource>, delta: Boolean) {
            state.loadIds(ids.toList())
            val candidates = state.candidates(visible(rows), s, today)
            val days = mutableSetOf<LocalDate>()
            if (daily) {
                if (delta) ids.mapNotNullTo(days, state::recordedDay)
                candidates.mapTo(days) { it.day }
                rows.filter { state.uploaded(it.id) }.mapTo(days) { it.day }
                days.removeAll { it > today }
            }
            val pending = candidates.filter { state.pending(it, s) }
            queue.update(ids, pending, days)
            // 要合成的，以及内容变了、要改写文字的时段
            if (history != null) queue.mark((pending.map { it.row.segment.startAt } + ids.mapNotNull(state::bundledAt))
                .mapTo(mutableSetOf()) { RecordingSlot.of(it, history) })
            state.releasePage()
        }
        val after = window?.after
        if (after == null) {
            // 重建期间进程退出，不能把半份队列当成旧配置的完整结果。
            meta.remove("audioSegmentCursor")
            meta.remove("audioSegmentPending")
            meta.remove("statusSegmentPending")
            state.save()
            queue.reset()
            if (changes == null) {
                val rows = source(emptySet())
                index(rows.mapTo(mutableSetOf()) { it.id }, rows, false)
            } else {
                val from = since?.let(::start) ?: Long.MIN_VALUE
                changes.range(from, start(today.plusDays(1)) - 1) { index(it, source(it), false) }
                // 窗口外只复核已发段，避免新通道为了日文件扫描范围外的全部历史。
                if (daily && since != null) queue.earlier(since) { ids ->
                    index(ids, source(ids), false)
                }
            }
        } else {
            val log = requireNotNull(changes)
            log.changed(after, window.through) { index(it, byIds(it), true) }
            val previous = requireNotNull(last)
            if (previous < today) {
                log.range(start(previous.plusDays(1)), start(today.plusDays(1)) - 1) { index(it, source(it), false) }
            }
        }
        if (daily) queue.includeDays(today, after == null)
        meta.put("audioSegmentConfig", config).put("audioSegmentCursor", window?.token)
            .put("audioSegmentDate", today.toString())
        state.save()
        return queue
    }

    /** 日文件只包含已核验的段。逐页释放 Room 行与凭据，仅保留正在生成的一份正文。 */
    private suspend fun dailyText(day: LocalDate, today: LocalDate, state: RecordingUploadState, s: PushSubscription): String {
        val zone = ZoneId.systemDefault()
        val sections = mutableListOf<Pair<String, String>>()
        fun append(rows: List<RecordingSource>) {
            state.loadIds(rows.map { it.id })
            for (row in visible(rows)) {
                if (row.day != day || !state.uploaded(row.id) || !row.completed ||
                    !RecordingKeepRules.eligible(row.keep(), s, null, today.toString())) continue
                val filename = state.records.getJSONObject(row.id.toString()).getString("path").substringAfterLast('/')
                sections += filename to row.dailyLines
            }
            state.releasePage()
        }
        if (changes == null) append(source(emptySet()))
        else changes.range(day.atStartOfDay(zone).toInstant().toEpochMilli(),
            day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1) { ids ->
            val verified = state.verifiedIds(ids)
            if (verified.isNotEmpty()) append(daySource(verified))
        }
        val key = day.toString()
        state.loadKeys("dailyHash", listOf(key))
        state.loadKeys("dirtyDays", listOf(key))
        return RecordingKeepRules.dailyText(key, sections)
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

    // 保留与清理共用同一个判定。按页统计，状态页只需要本通道的计数。
    private suspend fun heldPage(ids: Set<Long>, countFor: Long? = null, exclusive: Boolean = false): Pair<Set<Long>, Int> {
        val targets = protectionChannels(ids)
        val unconfirmed = ids - targets.flatMap { it.uploaded }.toSet()
        if (unconfirmed.isEmpty()) return emptySet<Long>() to 0
        suspend fun read(keys: Set<Long>) = byIds(keys).map { it.keep() }
        val rows = changes?.keep(unconfirmed, ZoneId.systemDefault().id, ::read) ?: read(unconfirmed)
        val journal = journal()
        journal.loadTombstones(rows.map { it.id })
        val visible = rows.filterNot { journal.tombstones.has(it.id.toString()) }
        val today = date(now()).toString()
        val held = RecordingKeepRules.held(visible, targets, today)
        val count = when {
            countFor == null -> 0
            exclusive -> (held - RecordingKeepRules.held(visible, targets.filterNot { it.id == countFor }, today)).size
            else -> held.intersect(RecordingKeepRules.held(visible, targets.filter { it.id == countFor }, today)).size
        }
        return held to count
    }

    suspend fun protectedIds(ids: Set<Long>? = null): Set<Long> {
        if (!anyActive() || ids?.isEmpty() == true) return emptySet()
        return urgent {
            val held = mutableSetOf<Long>()
            if (ids == null && changes != null) {
                changes.range(Long.MIN_VALUE, Long.MAX_VALUE) { held.addAll(heldPage(it).first) }
            } else {
                val keys = ids ?: source(emptySet()).mapTo(mutableSetOf()) { it.id }
                for (page in keys.asSequence().chunked(RecordingSourceChanges.PAGE)) held.addAll(heldPage(page.toSet()).first)
            }
            held
        }
    }

    private suspend fun heldCount(id: Long, exclusive: Boolean): Int {
        var count = 0
        (AppGraph.originalAudio as? app.resound.transcribe.LocalOriginalAudio)?.refreshHeld { ids ->
            val (held, n) = gate.withLock { heldPage(ids, id, exclusive) }
            count += n
            held
        }
        return count
    }
    suspend fun offPreview(id: Long) = heldCount(id, exclusive = true)

    fun status(id: Long): Flow<AudioPushStatus> = combine(
        channels.channels.map { list -> list.find { it.id == id } }.distinctUntilChanged(), revision,
    ) { channel, _ -> channel }.conflate()
        .map { c ->
            val held = if (c != null && active(c)) heldCount(id, exclusive = false) else 0
            gate.withLock {
                if (c == null || !active(c)) AudioPushStatus(0, 0, 0, null, null, null)
                else {
                    val state = state(id)
                    destination(c)?.let { prepare(c, state, it) }
                    val todayDate = date(now())
                    val queue = reconcile(c, state, todayDate)
                    val current = state.status(c.subscription, todayDate, queue.count())
                    val today = todayDate.toString()
                    current.copy(held = held,
                        quotaHint = state.json.optString("quotaHint").takeIf { it.isNotBlank() && state.json.optString("quotaMonth") == today.take(7) })
                }
            }
        }.distinctUntilChanged().flowOn(Dispatchers.IO)

    val pendingDeletes: Flow<List<PendingRemoteDelete>> = deletionRevision.map { gate.withLock { if(File(directory,"pending-deletes.json").exists()) pending(journal().apply { loadDeleteList() }) else emptyList() } }.flowOn(Dispatchers.IO)
    private fun pending(j: RecordingUploadState) = j.records.keys().asSequence().map { key -> j.records.getJSONObject(key).let {
        PendingRemoteDelete(it.getString("channelName"), it.getString("path"), it.getLong("channelId"), it.optBoolean("manual"))
    } }.toList().distinct()
    suspend fun dismiss(channelId: Long, path: String) = gate.withLock {
        val j = journal().apply { loadDeletePath(path) }
        j.records.keys().asSequence().toList().filter { key -> j.records.getJSONObject(key).let { it.getLong("channelId") == channelId && it.getString("path") == path } }
            .forEach { j.records.remove(it) }
        j.save(); deletionRevision.value++
    }
    /**
     * 推到远端（网盘、手机文件夹）的文件，涛声一律不自动删：隐私删除只把远端相关文件列进“需要你自己删”的清单。
     * 本地删除失败时撤回这次写入的删除标记和清单，录音照旧受保护、照旧可推。
     */
    suspend fun withPrivacy(ids: List<Long>, block: suspend () -> app.resound.privacy.ForgetResult): app.resound.privacy.ForgetResult {
        forgetting.update { it + 1 }
        return try { forget(ids, block) } finally { forgetting.update { it - 1 } }
    }
    private suspend fun forget(ids: List<Long>, block: suspend () -> app.resound.privacy.ForgetResult): app.resound.privacy.ForgetResult = urgent {
        val files = directory.listFiles().orEmpty().filter { it.extension == "json" }
        val journalFile = File(directory,"pending-deletes.json")
        val existed = journalFile.exists()
        val j = journal()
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
                        // 拼在一起推的没有“每天一份逐字稿”，它的文字跟着那个文件重写
                        if (records.optJSONObject(plan.segment.toString())?.has("slot") != true) set(state,state.dirtyDays,plan.day,true)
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
        val j = journal()
        while (j.pendingDeleteRecords().length() > 0) {
            currentCoroutineContext().ensureActive()
            for (key in j.records.keys()) {
                val row = j.records.getJSONObject(key)
                check(!row.optBoolean("manual"))
                row.put("manual", true)
            }
            j.save()
            j.releasePage()
            deletionRevision.update { it + 1 }
        }
        false
    }
    private fun scheduleDeletes() {
        if (!journal().hasAutomaticDeletes()) return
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
                    (if (RecordingKeepRules.bundled(c.subscription)) state.queue.slots(now()).isEmpty() else state.queue.count() == 0) &&
                    state.queue.days(today).isEmpty() &&
                    (!RecordingKeepRules.daily(c.subscription) || !state.hasDirtyBefore(today))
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
        val previousHeld = original?.heldSummary?.value
        original?.refreshHeld()
        RecordingKeepNotice(context).show(AppGraph.originalAudio.heldSummary.value)
        if (changed || previousHeld != original?.heldSummary?.value) revision.update { it + 1 }
    }
    /** 逐个处理已经结束的时段：合成、上传、改写文字。每轮最多 4 个，剩下的接着排下一轮。 */
    private suspend fun bundle(channel: PushChannel, values: Map<String, String>, state: RecordingUploadState, at: Long, allowed: () -> Boolean) {
        val queue = state.queue
        val history = zones()
        val today = date(at)
        val bundler = RecordingBundler(state, { remote(channel, values) }, File(context.noBackupFilesDir, "recording-bundles"), titles, forgetting)
        for (slot in queue.slots(at)) {
            if (!allowed()) return
            val rows = mutableListOf<RecordingSource>()
            fun accept(page: List<RecordingSource>) = page.filterTo(rows) { RecordingSlot.of(it.row.segment.startAt, history) == slot }
            if (changes == null) accept(source(emptySet()))
            else changes.range(slot.start, slot.end - 1) { accept(source(it)) }
            val journal = journal()
            val known = state.bundleMembers(slot) + rows.map { it.id }
            journal.loadTombstones(known.toList())
            val deleted = known.filterTo(mutableSetOf()) { journal.tombstones.has(it.toString()) }
            val result = bundler.run(slot, rows.filterNot { it.id in deleted }, deleted, channel.subscription, at, today, { queue.ready(slot, at) }, allowed)
            if (result.uploaded > 0) channels.recordAudio(channel, result.uploaded)
            if (result.replaced.isNotEmpty()) {
                // 已经用去掉这几段的新文件覆盖，不用再请用户自己删
                val j = journal()
                result.replaced.forEach(j::loadDeletePath)
                j.records.keys().asSequence().toList().filter { key -> j.records.getJSONObject(key).let {
                    it.getLong("channelId") == channel.id && it.optString("destination") == state.json.optString("destination") && it.getString("path") in result.replaced } }
                    .forEach { j.records.remove(it) }
                j.save(); deletionRevision.update { it + 1 }
            }
            state.loadIds(rows.map { it.id })
            queue.update(rows.map { it.id }, state.candidates(rows.filterNot { it.id in deleted }, channel.subscription, today).filter { state.pending(it, channel.subscription) }, emptySet())
            if (!result.interrupted) queue.finish(slot, result.retryAt)
            state.releasePage()
        }
    }

    suspend fun run(id: Long): Boolean = withContext(Dispatchers.IO) { gate.withLock {
        val state = state(id)
        try {
            val (channel, values) = channels.resolveAudio(id) ?: return@withLock false
            if (!active(channel)) return@withLock false
            prepare(channel, state, folderIdentity(values))
            // 清单处理完成前不重建日文件，避免先重建再被迟到的删除任务删掉。
            if (journal().hasAutomaticDeletes(id, folderIdentity(values))) {
                scheduleDeletes()
                return@withLock true
            }
            val at = now()
            val today = date(at)
            val s = channel.subscription
            val queue = reconcile(channel, state, today)
            val uploader = RecordingUploader(state, remote(channel, values))
            fun allowed() = channels.channels.value.find { it.id == id } == channel && waiting.get() == 0
            val bundled = RecordingKeepRules.bundled(s)
            if (bundled) bundle(channel, values, state, at, ::allowed)
            val ids = if (bundled) emptySet() else queue.next()
            if (ids.isNotEmpty()) {
                val rows = visible(pendingSource(ids)).filter { it.id in ids }
                state.loadIds(ids.toList())
                val count = uploader.run(rows, s, at, includeDaily = false, allowed = ::allowed)
                if (count > 0) channels.recordAudio(channel, count)
                val days = if (RecordingKeepRules.daily(s)) rows.mapNotNullTo(mutableSetOf()) {
                    it.day.takeIf { day -> day <= today }
                } else emptySet()
                queue.update(ids, state.candidates(rows, s, today).filter { state.pending(it, s) }, days)
                state.releasePage()
            }
            for (day in queue.days(today)) {
                if (!allowed()) break
                val content = dailyText(day, today, state, s)
                if (!allowed()) break
                uploader.writeDaily(day.toString(), content, at)
                queue.done(day)
                state.releasePage()
            }
            if (allowed()) state.json.remove("error")
            val status = state.status(s, today, queue.count())
            val month = today.toString().take(7)
            if (state.json.optString("quotaMonth") != month) { state.json.remove("quotaHint") }
            val hint = RecordingKeepRules.quotaHint(channel.kind == PushKind.MarkdownFolder && values["cloudKind"] != "S3" &&
                values["url"].orEmpty().ifBlank { "https://dav.jianguoyun.com/dav/" }.contains("jianguoyun", true), status.bytesThisMonth)
            if (hint != null && state.json.optString("quotaMonth") != month) state.json.put("quotaMonth", month).put("quotaHint", hint)
            state.save()
            if ((if (bundled) queue.slots(at).isNotEmpty() else status.pending > 0 || queue.days(today).isNotEmpty()) && channels.channels.value.any { it == channel }) continueUpload(channel)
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
private const val DATA_REFRESH_GAP_MILLIS = 60_000L
@OptIn(FlowPreview::class)
internal fun attachRecordingArchive(context: Context, database: CaptureDatabase, channels: AndroidPushChannels, scope: CoroutineScope) {
    val nightFiles = app.resound.night.NightFiles(context)
    val sources = RecordingSources(database, File(context.filesDir, "segments"), nightFile = nightFiles::resolve)
    AppGraph.recordingPacker = AndroidRecordingPacker(context, sources::load, scope, metadata = sources::metadata, listDays = sources::days,
        night = sources::nightClips)
    val pushSources = RecordingSources(database, File(context.filesDir, "segments"), includeImports = true)
    val audio = RecordingAudioPush(context, channels, pushSources::loadIds, changes = RecordingSourceChanges(database), titles = pushSources::titles)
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
