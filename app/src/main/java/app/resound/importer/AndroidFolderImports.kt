package app.resound.importer

import app.resound.MediaWorkBudget
import app.resound.diagnostics.FailureNotes

import android.content.Context
import android.net.Uri
import app.resound.data.writeTransaction
import app.resound.data.CaptureDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** 设置变更和扫描串行，暂停/删除不会与同一轮扫描交错；扫描只读 SAF。 */
internal class AndroidFolderImports(
    private val context: Context,
    private val db: CaptureDatabase,
    private val scope: CoroutineScope,
    private val importer: AndroidAudioImporter,
    private val documents: FolderDocuments = AndroidFolderDocuments(context),
    private val clock: () -> Long = System::currentTimeMillis,
    private val notify: (String, String, Int) -> Unit = { id, name, n -> FolderImportWork.notify(context, id, name, n) },
    private val schedule: (Boolean) -> Unit = { enabled -> FolderImportWork.schedule(context, enabled) },
    private val deferScan: () -> Boolean = { MediaWorkBudget.deferScan(context) },
    private val cacheConstrained: () -> Boolean = { MediaWorkBudget.constrained() },
) : FolderImports {
    internal val recordings by lazy { AndroidFolderRecordings(context,db,scope,importer,documents,clock,state,::requestScan,newFilesPending={ pendingNewFiles },
        resumeQueue=::resumeQueue) }
    private val historyStore = FolderHistoryStore(db.folderRecordings())
    private val previews = android.util.LruCache<String, FolderMediaSnapshot>(384)
    private val previewLock = Mutex()
    private var expiry: Job? = null
    private var previewAt = 0L
    private var previewTree: Uri? = null
    private enum class Scan { Automatic, Manual, Pending }
    private var scanQueued = false
    private var forceQueued = false
    private var resumeQueued = false
    private val prefs = context.getSharedPreferences("folder-imports", 0)
    // 只保留本进程已完整扫描过的待复查数量。文件地址和上次属性由观察表按页提供。
    private data class Setting(val folder: WatchedFolder, val baseline: Boolean, val waiting: Int = 0, val failed: Boolean = false) {
        val pending get() = waiting > 0 || failed
        val active get() = folder.enabled && folder.accessible
    }
    private val folders = mutableListOf<Setting>()
    private val mutex = Mutex()
    private val commands = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val _state = MutableStateFlow(FolderImportState(emptyList(), false))
    override val state = _state.asStateFlow()
    @Volatile private var pendingNewFiles = false
    private var scanning = false
    private var recheck: Job? = null
    private var rechecks = 0
    private var lastImported: Int? = if (prefs.contains("lastImported")) prefs.getInt("lastImported", 0) else null
    private var lastImportedAt: Long? = if (prefs.contains("lastImportedAt")) prefs.getLong("lastImportedAt", 0) else null
    private var lastHeartbeat = 0L
    init {
        val rows = JSONArray(prefs.getString("folders", "[]"))
        repeat(rows.length()) { i ->
            val row = rows.getJSONObject(i)
            val id = row.getString("id")
            val accessible = row.optBoolean("accessible", true) && runCatching { documents.granted(Uri.parse(id)) }.onFailure {
                FailureNotes.record("importer/AndroidFolderImports.kt:43", it)
            }.getOrDefault(false)
            folders += Setting(WatchedFolder(id, row.getString("name"), ImportKind.valueOf(row.getString("kind")),
                row.getBoolean("enabled"), accessible, if (row.isNull("lastScanAt")) null else row.getLong("lastScanAt"),
                row.optInt("imported"), if (!accessible) PERMISSION_ERROR else row.optString("error").takeIf { it.isNotBlank() },
                history = runCatching { FolderHistory.valueOf(row.optString("history", "OnlyNew")) }.getOrDefault(FolderHistory.OnlyNew)), row.optBoolean("baseline"))
        }
        publish()
        scope.launch(Dispatchers.IO) {
            for (command in commands) mutex.withLock {
                try { command() }
                catch (e: CancellationException) { throw e }
                catch (caught: Exception) {
                    FailureNotes.record("importer/AndroidFolderImports.kt:53", caught)

                    // 文件夹级错误由具体操作填写；这里只保护应用协程不因存储异常退出。
                    _state.value = _state.value.copy(folders = _state.value.folders.map { it.copy(lastError = "无法保存文件夹设置，请检查存储空间后重试") })
                }
            }
        }
        schedule(hasEnabled())
    }
    @Synchronized private fun resumeQueue() {
        if (resumeQueued) return
        resumeQueued = true
        commands.trySend {
            synchronized(this) { resumeQueued = false }
            if (pendingNewFiles && importer.progress.value.queued < MAX_QUEUED) scanLocked(Scan.Pending)
            else if (folders.isNotEmpty()) { recordings.pump(); updateListed() }
        }
    }
    private fun hasEnabled() = folders.any { it.active }
    private fun publish() {
        pendingNewFiles = folders.any { it.active && it.pending }
        val waiting = folders.sumOf { if (it.active) it.waiting else 0 }
        _state.value = FolderImportState(folders.map { it.folder }, scanning, lastImported, lastImportedAt, waiting)
    }
    private fun save() {
        val rows = JSONArray(folders.map { s -> JSONObject().apply {
            val f = s.folder
            put("id", f.id); put("name", f.name); put("kind", f.kind.name); put("enabled", f.enabled)
            put("accessible", f.accessible); put("lastScanAt", f.lastScanAt ?: JSONObject.NULL); put("imported", f.imported)
            put("error", f.lastError ?: ""); put("baseline", s.baseline); put("history", f.history.name)
        } })
        val edit = prefs.edit().putString("folders", rows.toString())
        lastImported?.let { edit.putInt("lastImported", it) }; lastImportedAt?.let { edit.putLong("lastImportedAt", it) }
        check(edit.commit()); publish()
    }
    override fun add(tree: Uri, kind: ImportKind, importExisting: Boolean) = add(tree,kind,if (importExisting) FolderHistory.Days30 else FolderHistory.OnlyNew)
    override fun add(tree: Uri, kind: ImportKind, history: FolderHistory) { commands.trySend { addHistory(tree,kind,history) } }
    internal suspend fun addHistory(tree: Uri, kind: ImportKind, history: FolderHistory) {
        val id = tree.toString()
        withSnapshot(tree) { index ->
            index.rebind(id, db.folderRecordings(), folders.filter { it.folder.accessible }.map { it.folder.id }.toSet())
            addFolder(tree, kind, false, index)
            val i = folders.indexOfFirst { it.folder.id == id }
            folders[i] = folders[i].copy(folder=folders[i].folder.copy(history=history))
            if (history != FolderHistory.OnlyNew) {
                val now = clock()
                metadataPages(index) { historyStore.history(id, kind, it, history, now) }
            }
            previews.evictAll()
        }
        save(); recordings.pump(); updateListed()
    }
    override fun setHistory(id: String, history: FolderHistory) { commands.trySend {
        val index = folders.indexOfFirst { it.folder.id == id }
        if (index >= 0) {
            val setting = folders[index]
            if (FolderHistoryPolicy.expands(setting.folder.history,history)) {
                val now = clock()
                withSnapshot(Uri.parse(id)) { snapshot ->
                    metadataPages(snapshot) { files ->
                        val ignored = db.folderImports().observed(id, files.map { it.uri }).filter { it.ignored }.map { it.documentId }.toSet()
                        historyStore.history(id,setting.folder.kind,files.filter { it.uri in ignored },history,now)
                    }
                }
            }
            folders[index] = setting.copy(folder=setting.folder.copy(history=history)); save()
            recordings.pump(); updateListed()
        }
    } }
    override suspend fun preview(tree: Uri): FolderPreview = withSnapshot(tree) { index ->
        val now = clock()
        var totals = FolderPreviewTotals(0,0,0,0,0,0,null,0)
        metadataPages(index) { page ->
            val part = FolderPreviewPolicy.count(page,now)
            totals = totals.run {
                FolderPreviewTotals(total+part.total,millis+part.millis,last7+part.last7,millis7+part.millis7,
                    last30+part.last30,millis30+part.millis30,listOfNotNull(oldest,part.oldest).minOrNull(),callLike+part.callLike)
            }
        }
        if (totals.total == 0) FolderImportProblems.recordFolder(context, tree, null)
        val name = documents.root(tree).name
        FolderPreview(name,totals.total,totals.millis,totals.last7,totals.millis7,totals.last30,totals.millis30,
            totals.oldest,totals.callLike,CallRecordingFolders.looksLikeCallFolder(Uri.decode(tree.toString())) || totals.callLike >= 1)
    }

    private suspend fun <T> withSnapshot(tree: Uri, action: suspend (FolderScanIndex) -> T): T = withContext(Dispatchers.IO) {
        previewLock.withLock {
            try {
                documents.acquire(tree)
                check(documents.granted(tree))
                if (tree != previewTree || clock()-previewAt !in 0..600_000 || cacheConstrained()) previews.evictAll()
                previewTree = tree
                previewAt = clock()
                FolderScanIndex.read(context, documents, tree, action)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { FolderImportProblems.recordFolder(context, tree, e); throw e }
            finally {
                expiry?.cancel()
                expiry = scope.launch { delay(600_000); previewLock.withLock { previews.evictAll() } }
            }
        }
    }

    private suspend fun metadataPages(index: FolderScanIndex, action: suspend (List<FolderMediaSnapshot>) -> Unit) {
        index.pages { page ->
            val files = mutableListOf<FolderMediaSnapshot>()
            for (file in page) {
                if (file.size <= 0) continue
                currentCoroutineContext().ensureActive()
                val key = file.uri.toString()
                val cached = previews.get(key)
                files += if (cached != null && cached.size == file.size && cached.modified == file.modified) cached
                    else MediaWorkBudget.heavy.withLock { inspect(file) }.also { previews.put(key, it) }
            }
            if (cacheConstrained()) previews.evictAll()
            if (files.isNotEmpty()) action(files)
        }
    }
    private fun inspect(file: FolderDocument): FolderMediaSnapshot {
        val audio = try { documents.metadata(file) } catch (e: CancellationException) { throw e } catch (_: Exception) { AudioMetadata(0,null) }
        val recorded = suggestedStart(audio.date, null, audio.duration, clock())
        val call = CallFileNames.forImport(file.name,file.modified.takeIf { it > 0 },recorded,audio.duration,kotlinx.datetime.TimeZone.currentSystemDefault())
        return FolderMediaSnapshot(file.uri.toString(),file.name,file.size,file.modified,audio.duration,recorded ?: fileStart(file.name),call)
    }
    private suspend fun updateListed() {
        val counts = db.folderRecordings().listedCounts().associate { it.folderId to it.total }
        folders.indices.forEach { i -> folders[i] = folders[i].copy(folder=folders[i].folder.copy(listed=counts[folders[i].folder.id] ?: 0)) }
        publish()
    }
    internal suspend fun addFolder(tree: Uri, kind: ImportKind, importExisting: Boolean, snapshot: FolderScanIndex? = null) {
        val id = tree.toString()
        val old = folders.firstOrNull { it.folder.id == id }
        var next = old?.copy(folder = old.folder.copy(kind = kind, enabled = true, accessible = true, lastError = null))
            ?: Setting(WatchedFolder(id, "所选文件夹", kind, true, true, null, 0), !importExisting)
        try {
            documents.acquire(tree)
            check(documents.granted(tree)) { PERMISSION_ERROR }
            next = next.copy(folder = next.folder.copy(name = documents.root(tree).name))
        } catch (e: Exception) {
            next = next.copy(folder = next.folder.copy(accessible = false, lastError = PERMISSION_ERROR))
        }
        folders.removeAll { it.folder.id == id }; folders += next
        save()
        if (next.folder.accessible) {
            scanning = true; publish()
            try { scanFolder(folders.lastIndex, snapshot) } finally { scanning = false; publish() }
        }
        schedule(hasEnabled())
    }
    override fun remove(id: String) { commands.trySend {
        db.folderRecordings().pendingIn(id).forEach(importer::cancel)
        prefs.edit().remove("scan-start-" + id).apply()
        previews.evictAll()
        folders.removeAll { it.folder.id == id }; save(); db.folderImports().clearObservations(id); db.folderRecordings().removeFolder(id); schedule(hasEnabled())
        // 不主动释放读授权：同一目录也可能被备份功能使用。
    } }
    override fun setKind(id: String, kind: ImportKind) { change(id) { it.copy(kind = kind) } }
    override fun setEnabled(id: String, enabled: Boolean) { change(id) { it.copy(enabled = enabled) } }
    private fun change(id: String, transform: (WatchedFolder) -> WatchedFolder) { commands.trySend {
        val index = folders.indexOfFirst { it.folder.id == id }
        if (index >= 0) {
            val previous = folders[index]
            val next = transform(previous.folder)
            if (next != previous.folder) {
                folders[index] = previous.copy(folder = next)
                save()
                schedule(hasEnabled())
                if (next.enabled && next.accessible) scanLocked()
            }
        }
    } }
    override fun scanNow() = enqueueScan(true)
    private val startupUntil = android.os.SystemClock.elapsedRealtime() + 5_000L
    private var startupScan: Job? = null
    @Synchronized private fun requestScan() {
        val remaining = startupUntil - android.os.SystemClock.elapsedRealtime()
        if (remaining <= 0L) enqueueScan(false)
        else if (startupScan?.isActive != true) startupScan = scope.launch {
            delay(remaining)
            enqueueScan(false)
        }
    }
    @Synchronized private fun enqueueScan(manual: Boolean) {
        if (manual) startupScan?.cancel()
        forceQueued = forceQueued || manual
        if (scanQueued) return
        scanQueued = true
        commands.trySend {
            val force = synchronized(this) {
                scanQueued = false
                forceQueued.also { forceQueued = false }
            }
            if (hasEnabled()) scanLocked(if (force) Scan.Manual else Scan.Automatic)
        }
    }
    internal fun background() {
        previews.evictAll()
    }
    internal fun foreground() {
        val due = state.value.folders.any { f -> f.enabled && f.accessible &&
            (f.lastScanAt == null || clock() - f.lastScanAt >= 15 * 60_000L) }
        if (due) requestScan() else if (pendingNewFiles) resumeQueue()
    }
    internal suspend fun scan() = withContext(Dispatchers.IO) { mutex.withLock { scanLocked() } }
    private suspend fun scanLocked(mode: Scan = Scan.Automatic) {
        val manual = mode == Scan.Manual
        if (!manual && deferScan()) {
            previews.evictAll()
            return
        }
        scanning = true; publish()
        try {
            importer.rememberQueued()
            val before = folders.sumOf { it.folder.imported }
            for (index in folders.indices) {
                val setting = folders[index]
                if (!setting.active) continue
                if (mode == Scan.Pending && (!setting.pending || importer.progress.value.queued >= MAX_QUEUED)) continue
                val folder = setting.folder
                // 进程在扫描期间消失时，给这个目录一个冷却窗口；手动查看仍可立即重试。
                val key = "scan-start-" + folder.id
                if (!manual && prefs.contains(key) && clock() - prefs.getLong(key, 0L) in 0 until 900_000L) {
                    MediaWorkBudget.cooldown()
                    continue
                }
                check(prefs.edit().putLong(key, clock()).commit())
                try { scanFolder(index, mode = mode) }
                catch (e: CancellationException) {
                    prefs.edit().remove(key).commit()
                    throw e
                }
                // 未捕获的进程错误保留标记，正常结束或可恢复的读盘失败才清除。
                prefs.edit().remove(key).commit()
            }
            val count = folders.sumOf { it.folder.imported } - before
            if (count > 0) { lastImported = count; lastImportedAt = clock(); save() }
            recordings.pump(); updateListed()
        } finally { scanning = false; publish(); schedule(hasEnabled()); recheckLater() }
    }
    /**
     * 新录音要等两分钟没变化才导入。用户多半正看着这一页，进程还在就到点再看一次，不必等下一个 15 分钟；
     * 不申请唤醒。连续 3 次仍没写完就交回平时的节奏。
     */
    private fun recheckLater() {
        if (state.value.waiting == 0) {
            recheck?.cancel()
            recheck = null
            rechecks = 0
            return
        }
        if (recheck?.isActive == true || rechecks >= 3) return
        rechecks++
        recheck = scope.launch { delay(RECHECK_MS); resumeQueue() }
    }
    private suspend fun scanFolder(
        index: Int, snapshot: FolderScanIndex? = null, mode: Scan = Scan.Manual,
    ) {
        var setting = folders[index]
        val f = setting.folder
        val tree = Uri.parse(f.id)
        val now = clock()
        val pendingOnly = mode == Scan.Pending
        val pass = FolderPass(f, tree, now, mode != Scan.Manual)
        try {
            if (!documents.granted(tree)) throw SecurityException(PERMISSION_ERROR)
            val dao = db.folderImports()
            suspend fun process(indexed: FolderScanIndex) {
                if (setting.baseline) {
                    // 空目录也写标记。第一轮完整基线一次提交，避免崩溃重启后扩大忽略范围。
                    if (dao.observed(f.id, listOf(BASELINE_MARKER)).isEmpty()) db.writeTransaction {
                        indexed.pages { page ->
                            dao.observe(page.map { FolderObservation(f.id,it.uri.toString(),it.size,it.modified,true) })
                        }
                        dao.observe(listOf(FolderObservation(f.id, BASELINE_MARKER, 0, 0, true)))
                    }
                    setting = setting.copy(baseline = false)
                    folders[index] = setting
                    save()
                }
                indexed.pages { files ->
                    pass.checkBudget()
                    val previous = dao.observed(f.id, files.map { it.uri.toString() }).associateBy { it.documentId }
                    val changes = mutableListOf<FolderObservation>()
                    for (file in files) {
                        val old = previous[file.uri.toString()]
                        val row = pass.observe(file, old)
                        if (old != row) changes += row
                    }
                    if (changes.isNotEmpty()) dao.observe(changes)
                }
                if (!documents.granted(tree)) throw SecurityException()
                indexed.reconcile(f.id, db.folderRecordings(), dao)
            }
            when {
                pendingOnly -> pass.retry()
                snapshot != null -> process(snapshot)
                else -> previewLock.withLock { FolderScanIndex.read(context, documents, tree, ::process) }
            }
            // 短复查没有枚举整个目录，不能推迟下一次完整扫描。
            setting = setting.copy(waiting = pass.waiting, failed = pass.failed, folder = f.copy(
                lastScanAt = if (pendingOnly) f.lastScanAt else now, lastError = pass.error))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            val lost = e is SecurityException || e is java.io.FileNotFoundException || !runCatching { documents.granted(tree) }.onFailure {
                FailureNotes.record("importer/AndroidFolderImports.kt:179", it)
            }.getOrDefault(false)
            setting = setting.copy(folder = f.copy(accessible = !lost, lastScanAt = if (pendingOnly) f.lastScanAt else now,
                lastError = if (lost) PERMISSION_ERROR else "扫描失败：${e.message ?: "请稍后重试"}"))
            if (!pendingOnly || lost) setting = setting.copy(waiting = 0, failed = false)
        } finally {
            val imported = pass.imported
            folders[index] = setting.copy(folder = setting.folder.copy(imported = f.imported + imported))
            if (imported > 0) { lastImported = imported; lastImportedAt = now }
            save()
            if (imported > 0) runCatching { notify(f.id, f.name, imported) }.onFailure {
                FailureNotes.record("importer/AndroidFolderImports.kt:186", it)
            }
        }
    }

    /** 完整扫描与短复查共用稳定性判断、去重、复制前后核验和入队逻辑。 */
    private inner class FolderPass(
        private val f: WatchedFolder, private val tree: Uri, private val now: Long, private val automatic: Boolean,
    ) {
        private val dao = db.folderImports()
        var imported = 0
        var waiting = 0
        var failed = false
        var error: String? = null

        fun checkBudget() {
            if (automatic && deferScan()) {
                previews.evictAll()
                throw java.io.IOException("内存紧张，稍后自动重试")
            }
        }

        suspend fun retry() {
            var after = ""
            while (true) {
                checkBudget()
                val rows = dao.pendingFiles(f.id, after)
                if (rows.isEmpty()) break
                val changes = mutableListOf<FolderObservation>()
                var checked = 0
                for (old in rows) {
                    currentCoroutineContext().ensureActive()
                    if (importer.progress.value.queued >= MAX_QUEUED) break
                    checked++
                    val uri = Uri.parse(old.documentId)
                    val file = try { documents.stat(uri) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        // 单个文件可能改名或移走，不能据此判定目录撤权或清理观察记录。
                        if (!documents.granted(tree)) throw SecurityException(PERMISSION_ERROR, e)
                        if (e !is java.io.FileNotFoundException) {
                            failed = true
                            error = "文件暂时无法读取，下次扫描重试"
                        }
                        continue
                    }
                    if (file.uri != uri || !file.importable) continue
                    val row = observe(file, old)
                    if (old != row) changes += row
                }
                if (changes.isNotEmpty()) dao.observe(changes)
                after = rows.last().documentId
                if (checked < rows.size || importer.progress.value.queued >= MAX_QUEUED) {
                    // 本页未处理的直接计数。还有后续页时只查数量，不再访问文件或加载详情。
                    waiting += rows.size - checked
                    if (rows.size == FolderScanIndex.PAGE) waiting += dao.pendingFileCount(f.id, after)
                    break
                }
                if (rows.size < FolderScanIndex.PAGE) break
            }
            if (!documents.granted(tree)) throw SecurityException()
        }

        suspend fun observe(file: FolderDocument, old: FolderObservation?): FolderObservation {
            currentCoroutineContext().ensureActive()
            val same = old != null && old.size == file.size && old.modified == file.modified
            if (same && old?.fingerprint != null) return old
            // 没有修改时间时用两次扫描的非零大小判断，复制前后仍会复查状态和指纹。
            val stable = same && file.size > 0 && (file.modified <= 0 || file.modified < now - 120_000)
            var row = FolderObservation(f.id, file.uri.toString(), file.size, file.modified,
                old?.ignored == true)
            try {
                if (row.ignored && file.size > 0) {
                    val key = documents.fingerprint(file)
                    dao.remember(ImportFingerprint(key, now)); row = row.copy(fingerprint = key)
                } else if (!row.ignored && stable && importer.progress.value.queued < MAX_QUEUED) {
                    val key = documents.fingerprint(file)
                    if (!documents.granted(tree)) throw SecurityException(PERMISSION_ERROR)
                    if (documents.stat(file.uri) != file) throw ImportFailure("文件仍在写入，稍后重试")
                    if (!dao.contains(key)) {
                        val media = MediaWorkBudget.heavy.withLock { inspect(file) }
                        val pending = java.util.UUID.randomUUID().toString()
                        val receivedAt = clock()
                        val recording = historyStore.row(f.id,f.kind,media,receivedAt)
                            .copy(fingerprint=key,pendingId=pending,state="Queued")
                        val rowId = queueRow(recording)
                        val original = if (file.modified > 0) recording.startAt else media.recordedAt
                        if (importer.receiveFolder(file, f.kind, key, original, pending, receivedAt = receivedAt) {
                                documents.stat(file.uri) == file && documents.granted(tree)
                            }) {
                            imported++
                            if (rowId > 0) db.folderRecordings().get(rowId)?.let { db.folderRecordings().update(it.copy(state="Imported", startAt=importer.entry(pending)?.startAt ?: it.startAt,
                                durationMillis=importer.entry(pending)?.pending?.info?.durationMillis ?: it.durationMillis)) }
                        }
                    }
                    row = row.copy(fingerprint = key)
                }
                if (!row.ignored && row.fingerprint == null && file.size > 0) waiting++
                return row
            } catch (e: CancellationException) { throw e }
            catch (e: SecurityException) { throw e }
            catch (e: Exception) {
                if (!row.ignored) failed = true
                error = "${file.name}：${e.message ?: "读取失败，下次扫描重试"}"
                return row.copy(fingerprint = null)
            }
        }
    }

    /** 上次没导成的录音已有一行；沿用它重新排队，否则导入成功后那一行仍显示“未转写”。 */
    private suspend fun queueRow(recording: FolderRecordingRow): Long {
        val dao = db.folderRecordings()
        val inserted = dao.insert(recording)
        if (inserted > 0) return inserted
        val old = dao.find(recording.folderId, recording.documentUri) ?: return -1
        if (old.state == "Imported" || old.importRecordId != null || old.pendingId?.let(importer::entry) != null) return -1
        dao.update(recording.copy(id = old.id))
        return old.id
    }
    /** 复用录音服务现有心跳，不创建计时器/闹钟/额外唤醒锁。 */
    internal fun heartbeat(now: Long) {
        if (state.value.folders.none { it.enabled && it.accessible }) return
        synchronized(this) {
            if (now - lastHeartbeat < 15 * 60_000) return
            lastHeartbeat = now
        }
        requestScan()
    }
    internal fun recordingChanged() { commands.trySend { schedule(hasEnabled()) } }
    companion object {
        const val MAX_QUEUED = 12
        private const val BASELINE_MARKER = "" // SAF document URI 不会为空。
        private const val RECHECK_MS = 130_000L
        const val PERMISSION_ERROR = "文件夹读取授权已失效或目录已删除，请重新选择文件夹" }
}
