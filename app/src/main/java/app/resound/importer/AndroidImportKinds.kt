package app.resound.importer

import app.resound.diagnostics.FailureNotes

import app.resound.R
import app.resound.usage.UsagePurpose

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.*
import app.resound.AppGraph
import app.resound.topic.TopicCheckpointFiles
import app.resound.data.CaptureDatabase
import app.resound.digest.*
import app.resound.skills.*
import app.resound.transcribe.TranscribeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.time.LocalDate
import kotlinx.datetime.toJavaLocalDate
import java.util.concurrent.TimeUnit

/** 退避期间手动重做也从已有进度继续。两个入口按文件互斥，成功后删除进度。 */
internal class ImportCheckpoints(context: Context, db: CaptureDatabase) {
    companion object {
        private const val DIRECTORY = "import-checkpoints"
        fun clearAfterRestore(context: Context) {
            app.resound.platform.LeftoverFiles.discardRestore(java.io.File(context.noBackupFilesDir, DIRECTORY))
        }
    }
    val files = TopicCheckpointFiles(context, DIRECTORY) { id -> db.imports().get(id)?.revision }
}

class AndroidImportKinds internal constructor(
    private val context: Context,
    private val db: CaptureDatabase,
    private val importer: AndroidAudioImporter,
    private val scope: CoroutineScope,
    internal val engine: ImportKindEngine,
    private val transcribe: () -> Unit,
) : ImportKinds {
    private val prefs = context.getSharedPreferences("import-kinds", Context.MODE_PRIVATE)
    private val last = MutableStateFlow(prefs.getString("last", null)?.let { runCatching { ImportKind.valueOf(it) }.onFailure {
        FailureNotes.record("importer/AndroidImportKinds.kt:32", it)
    }.getOrNull() })
    override val lastKind = last.asStateFlow()
    init {
        scope.launch(Dispatchers.IO) {
            // 查询关系表会同时观察转写/认人状态；进程重启也恢复 Summarizing。
            enqueue(context)
            db.imports().observeSummaryReady().collect { if (it.isNotEmpty()) enqueue(context) }
        }
    }
    override suspend fun suggest(pendingId: String): KindSuggestion = withContext(Dispatchers.IO) {
        val row = importer.entry(pendingId) ?: throw ImportFailure("导入文件已不存在")
        val clue = ImportKindPolicy.suggest(row.pending.info.displayName, row.source, false, last.value)
        if (clue.reason == KindReason.CallFolder) clue else ImportKindPolicy.suggest(row.pending.info.displayName, row.source, importer.dual(pendingId), last.value)
    }
    override fun start(pendingId: String, startAt: Long, asr: TranscribeSource?, kind: ImportKind) {
        if (importer.entry(pendingId)?.startAt != null || importer.entry(pendingId) == null) return
        check(prefs.edit().putString("last", kind.name).commit())
        last.value = kind
        importer.startKind(pendingId, startAt, asr, kind)
    }
    override fun startBatch(pendingIds: List<String>, startAts: List<Long>, asr: TranscribeSource?, kind: ImportKind, merge: Boolean) {
        require(pendingIds.size == startAts.size && pendingIds.distinct().size == pendingIds.size)
        val confirmed = mutableMapOf<String, ImportInfo>()
        val files = pendingIds.mapIndexed { index, id ->
            val entry = requireNotNull(importer.entry(id)) { "导入文件已不存在" }
            require(entry.startAt == null) { "文件已经开始导入" }
            val info = entry.confirmed(kind, startAts[index])
            confirmed[id] = info
            ImportKindPolicy.BatchFile(id, requireNotNull(info.suggestedStartAt), info.durationMillis, !info.importTime)
        }
        check(prefs.edit().putString("last", kind.name).commit()); last.value = kind
        importer.startBatch(ImportKindPolicy.batch(files, merge), asr, kind, confirmed)
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun presented(source: Flow<List<ImportRecordWithSegments>>) = source.flatMapLatest { records ->
        if (records.isEmpty()) return@flatMapLatest flowOf(emptyList())
        val pages = records.map { it.row.id }.chunked(400).map { db.folderRecordings().linked(it) }
        combine(pages) { groups ->
            val names = mutableMapOf<Long, String?>()
            for (files in groups) for (file in files) {
                val id = file.importRecordId ?: continue
                if (id !in names) names[id] = file.partyName ?: file.number
            }
            records.map { record ->
                val display = names[record.row.id]
                record.record().copy(defaultTitle=if (record.row.kind == "Call" && display != null) "和 $display 通话" else null)
            }
        }
    }
    override fun records(date: kotlinx.datetime.LocalDate): Flow<List<ImportRecord>> = presented(db.imports().day(
        date.toJavaLocalDate().atStartOfDay(SKILL_ZONE(date.toJavaLocalDate())).toInstant().toEpochMilli(), date.toJavaLocalDate().plusDays(1).atStartOfDay(SKILL_ZONE(date.toJavaLocalDate())).toInstant().toEpochMilli()
    ))
    override fun record(id: Long): Flow<ImportRecord?> = presented(db.imports().observe(id).map { listOfNotNull(it) }).map { it.firstOrNull() }
    internal fun observeEventIds(id: Long) = db.imports().observeEventIds(id).distinctUntilChanged()

    internal suspend fun moveStart(id: Long, start: Long): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            engine.changeStart(id, start)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { return@withContext Result.failure(e) }
        // 新时间已提交，唤醒失败由启动巡检续做，不能误报为时间修改失败。
        try { transcribe() } catch (e: Exception) { FailureNotes.record("importer/改时间后调度", e) }
        Result.success(Unit)
    }
    override fun changeKind(recordId: Long, kind: ImportKind) {
        scope.launch(Dispatchers.IO) { engine.change(recordId, kind); transcribe(); enqueue(context) }
    }
    override fun regenerate(recordId: Long) {
        scope.launch(Dispatchers.IO) { engine.regenerate(recordId); enqueue(context) }
    }
    companion object {
        internal fun enqueue(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork("import-summaries", ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<ImportSummaryWork>().build())
        }
        private const val RETRY = "import-summaries-retry"
        private const val ATTEMPT = "attempt"
        internal fun retryMinutes(attempt: Int) = minOf(30L, 1L shl attempt.coerceIn(0, 5))

        /**
         * 暂时没整理成的另排一条重试，不占正常队列：否则后来导入的、用户点的“重新整理”都要陪着等退避。
         * [attempt] 为空表示由正常队列发起：已有重试在等就不再排；重试自己发起的接在自己后面，间隔逐次加长。
         */
        internal fun retryLater(context: Context, attempt: Int?) {
            val next = (attempt ?: -1) + 1
            WorkManager.getInstance(context).enqueueUniqueWork(RETRY, if (attempt == null) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<ImportSummaryWork>().setInitialDelay(retryMinutes(next), TimeUnit.MINUTES)
                    .setInputData(workDataOf(ATTEMPT to next))
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
        }
        internal fun attempt(data: Data): Int? = data.getInt(ATTEMPT, -1).takeIf { it >= 0 }
        internal fun create(context: Context, db: CaptureDatabase, importer: AndroidAudioImporter, scope: CoroutineScope,
            settings: AndroidDigestSettings, llm: LlmClient, speakers: ImportSpeakers,
            idle: suspend (suspend () -> Unit) -> Unit, transcribe: () -> Unit, ready: suspend () -> Unit,
            stable: suspend (suspend () -> Unit) -> Unit, hotwords: () -> List<String>,
            checkpoints: ImportCheckpoints): AndroidImportKinds {
            val summary = generator(context, db, settings, llm, hotwords, checkpoints.files)
            return AndroidImportKinds(context, db, importer, scope,
                ImportKindEngine(db, summary, speakers::prepare, idle, ready, stable), transcribe)
        }

        internal fun generator(context: Context, db: CaptureDatabase, settings: AndroidDigestSettings, llm: LlmClient,
            hotwords: () -> List<String>, checkpoints: TopicCheckpointFiles, presetId: String? = null): ImportSummary {
            return ImportSummary(template = { kind ->
                val id = "import_${kind.name.lowercase()}"
                SkillJson.parse(context.assets.open("skills/$id/skill.json").bufferedReader().use { it.readText() }, SkillOrigin.Builtin).skill to
                    context.assets.open("skills/$id/prompt.md").bufferedReader().use { it.readText() }
            }, callName = { id -> callPromptName(db,id) }, checkpoints = checkpoints, hotwords = hotwords,
                userRules = { settings.userRules.value }, marks = db.marks()::overlapping, request = { system, user ->
                val (preset, key) = settings.skillCredentials(presetId)
                if (key.isBlank() && !settings.canUseWithoutKey(preset) && !settings.failover.hasBackup(preset, LlmUse.ImportMinutes.official)) throw LlmException(LlmError.Auth)
                val reply = settings.failover.request(LlmUse.ImportMinutes, db.memory(), settings.digestRequest(llm))(preset, key, system, user)
                withContext(NonCancellable) { db.memory().addUsage(LocalDate.now().toString(), reply.promptTokens, reply.completionTokens, LlmUse.ImportMinutes.usage, reply.cachedTokens) }
                reply
            })
        }
    }
}

class ImportSummaryWork(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun getForegroundInfo(): ForegroundInfo {
        applicationContext.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("import", "导入录音", NotificationManager.IMPORTANCE_LOW))
        return ForegroundInfo(3077, NotificationCompat.Builder(applicationContext, "import")
            .setSmallIcon(R.drawable.ic_notify).setContentTitle("正在整理导入录音").setOngoing(true).build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            try { setForeground(getForegroundInfo()) } catch (e: CancellationException) { throw e } catch (caught: Exception) {
                FailureNotes.record("importer/AndroidImportKinds.kt:107", caught)
                /* 前台受限时仍可用普通 Worker。 */ }
            if ((AppGraph.importKinds as AndroidImportKinds).engine.run()) AndroidImportKinds.retryLater(applicationContext, AndroidImportKinds.attempt(inputData))
            Result.success()
        } catch (e: CancellationException) { throw e }
        catch (caught: Exception) {
            FailureNotes.record("importer/AndroidImportKinds.kt:111", caught)
            AndroidImportKinds.retryLater(applicationContext, AndroidImportKinds.attempt(inputData))
            Result.success() }
    }
}
