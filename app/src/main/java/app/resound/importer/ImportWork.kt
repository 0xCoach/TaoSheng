package app.resound.importer

import app.resound.diagnostics.FailureNotes

import app.resound.R

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.*
import app.resound.AppGraph
import app.resound.ResoundApp
import app.resound.audio.SileroVad
import app.resound.capture.SpeechSegmenter
import app.resound.update.UpdateDiagnostics
import kotlinx.coroutines.*
import java.io.File

class ImportWork(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    // Android 10/11 starts the foreground service before doWork for expedited work.
    override suspend fun getForegroundInfo(): ForegroundInfo = foreground(null)

    private fun foreground(entry: ImportEntry?): ForegroundInfo {
        applicationContext.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("import", "导入录音", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext, "import")
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(if (entry == null) "正在准备导入录音" else "正在导入 ${entry.pending.info.displayName}")
            .setOngoing(true)
        if (entry != null) {
            val cancel = PendingIntent.getBroadcast(applicationContext, 0,
                Intent(applicationContext, CancelImportReceiver::class.java).setAction(entry.pending.id),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            notification.addAction(0, "取消", cancel)
        }
        return ForegroundInfo(3028, notification.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val importer = AppGraph.importer as AndroidAudioImporter
        val app = applicationContext as ResoundApp
        try {
            UpdateDiagnostics.record(applicationContext,"audio_import start attempt=$runAttemptCount")
            android.util.Log.i("ResoundImport","phase=Started attempt=$runAttemptCount")
            importer.rememberQueued()
            while (true) {
                val entry = importer.next() ?: break
                importer.remember(entry)
                val id = entry.pending.id
                val recordKey = entry.recordKey ?: id
                val temporary = File(applicationContext.cacheDir, "import-pcm/$id")
                var record: ImportRecordRow? = app.database.imports().byPending(recordKey)
                var segments = 0
                var error: String? = null
                try {
                    if (record == null) {
                        val row = ImportRecordRow(importedAt = System.currentTimeMillis(), pendingId = recordKey, fileName = entry.recordName ?: entry.pending.info.displayName,
                            kind = (entry.kind ?: ImportKind.Normal).name, startAt = entry.recordStart ?: requireNotNull(entry.startAt),
                            endAt = entry.recordEnd ?: (requireNotNull(entry.startAt) + entry.pending.info.durationMillis), byChannel = false)
                        app.database.imports().insert(row)
                        record = requireNotNull(app.database.imports().byPending(recordKey))
                    }
                    app.database.folderRecordings().attached(id, requireNotNull(record).id)
                    if (importer.isCancelled(id)) throw ImportFailure("已取消导入")
                    setForeground(foreground(entry))
                    importer.update(id, 0, 0)
                    if (!importer.file(id).isFile) throw ImportFailure("临时录音已被系统清理，请重新分享")
                    // 进程中断可能留下半段，重放原缓存时从头生成。
                    temporary.deleteRecursively()
                    if (app.database.imports().segments(record!!.id).isEmpty()) {
                        val byChannel = record!!.kind == ImportKind.Call.name && importer.groupEntries(recordKey).all { it.channels == 2 && importer.dual(it.pending.id) }
                        record = record!!.copy(byChannel = byChannel)
                        app.database.imports().update(record!!)
                    }
                    val channels = if (record!!.byChannel) listOf(0, 1) else listOf(null)
                    for ((channelIndex, channel) in channels.withIndex()) {
                        val pieceId = if (channel == null) id else "$id-ch$channel"
                        ImportSegments(temporary, pieceId, requireNotNull(entry.startAt), record, channel).use { sink ->
                            val segmenter = SpeechSegmenter(sink)
                            var samples = 0L
                            SileroVad(applicationContext).use { vad ->
                                ImportDecoder().decode(importer.file(id), channel = channel) { pcm ->
                                    currentCoroutineContext().ensureActive()
                                    if (importer.isCancelled(id)) throw ImportFailure("已取消导入")
                                    if (pcm.isNotEmpty()) {
                                        vad.accept(pcm) { frame, speech, _ -> segmenter.accept(frame, speech) }
                                        samples += pcm.size
                                        segments += sink.save(app.database, File(applicationContext.filesDir, "import-segments"), entry.asr)
                                        importer.update(id, ((channelIndex * 100 + samples * 100 / 16 / entry.pending.info.durationMillis) / channels.size).toInt().coerceIn(0, 99), segments)
                                    }
                                }
                                vad.finish { frame, speech, _ -> segmenter.accept(frame, speech) }
                            }
                            segmenter.finish()
                            segments += sink.save(app.database, File(applicationContext.filesDir, "import-segments"), entry.asr)
                        }
                    }
                    importer.update(id, 100, segments)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = (e as? ImportFailure)?.message ?: "导入失败，请检查空间或换个音频格式重试" }
                finally { temporary.deleteRecursively() }
                record?.let { old -> app.database.imports().get(old.id)?.let { current ->
                    val failure = error ?: current.error
                    app.database.imports().update(current.copy(ingestComplete = !importer.groupRemaining(recordKey, id),
                        status = if (failure == null) "Transcribing" else "Failed", error = failure,
                        summaryRequested = failure == null))
                } }
                importer.finish(id, error)
                app.runTranscriptionNow() // 部分成功后失败或取消的片段也进入正常队列。
            }
            UpdateDiagnostics.record(applicationContext,"audio_import completed")
            android.util.Log.i("ResoundImport","phase=Completed")
            Result.success()
        } catch (e: CancellationException) { importer.interrupted(); throw e }
        catch (caught: Exception) {
            FailureNotes.record("importer/ImportWork.kt:100", caught)
            importer.interrupted(); Result.retry() }
    }
}

/** 只取消通知对应的文件，后面的导入继续；不取消整个 WorkManager 链。 */
class CancelImportReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val token = goAsync()
        (context.applicationContext as ResoundApp).scope.launch {
            try { (AppGraph.importer as AndroidAudioImporter).cancel(intent.action ?: return@launch) }
            finally { token.finish() }
        }
    }
}
