package app.resound.importer

import app.resound.diagnostics.FailureNotes

import app.resound.data.writeTransaction
import app.resound.data.*
import app.resound.digest.LlmException
import app.resound.topic.topicFailure
import app.resound.topic.core.TopicFailureKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Summarizing 也包含退避和进程中断。只在本进程实际处理时占用文件，自动和手动入口互斥。 */
internal object ImportRuns {
    private val running = mutableSetOf<Pair<CaptureDatabase, Long>>()

    @Synchronized fun acquire(db: CaptureDatabase, ids: Collection<Long>): Boolean {
        if (ids.any { db to it in running }) return false
        ids.forEach { running.add(db to it) }
        return true
    }

    @Synchronized fun release(db: CaptureDatabase, ids: Collection<Long>) {
        ids.forEach { running.remove(db to it) }
    }
}

internal class ImportKindEngine(
    private val db: CaptureDatabase,
    private val summary: ImportSummary,
    private val prepareSpeakers: suspend (ImportRecordRow) -> String? = { null },
    private val audioIdle: suspend (suspend () -> Unit) -> Unit = { it() },
    private val afterReady: suspend () -> Unit = {},
    private val stable: suspend (suspend () -> Unit) -> Unit = { it() },
) {
    private val gate = Mutex()
    // 整理可在等网络。此时允许用户改类型、时间或重做，旧任务靠版本号失效。
    private val edits = Mutex()
    private val dao = db.imports()

    suspend fun run(): Boolean = gate.withLock {
        var retry = false
        for (original in dao.pending()) {
            var row = dao.get(original.id) ?: continue
            if (!row.summaryRequested || !row.ingestComplete) continue
            val segments = dao.segments(row.id)
            if (segments.any { it.status in setOf("Pending", "Running") }) continue
            val failures = segments.filter { it.status !in setOf("Done", "Empty", "SkippedPlayback", "SkippedEnv") }
            if (failures.isNotEmpty()) {
                if (row.status != "Failed") db.writeTransaction {
                    if (dao.get(row.id)?.revision == row.revision)
                        dao.update(row.copy(status = "Failed", error =
                            if (failures.any { it.error == app.resound.data.IMPORT_STOPPED }) "已停止，还有 ${failures.size} 段没转写，可在原话里重试"
                            else "还有 ${failures.size} 段未转写成功，请先重试失败段"))
                }
                continue
            }
            if (segments.any { it.status == "Done" && it.voiceprintProcessedAt == null }) continue
            val files = listOf(row.id)
            if (!ImportRuns.acquire(db, files)) {
                retry = true
                continue
            }
            try {
                audioIdle {
                    if (dao.get(row.id)?.revision != row.revision) return@audioIdle
                    if (!row.speakersReady) {
                        val warning = prepareSpeakers(row)
                        db.writeTransaction {
                            if (dao.get(row.id)?.revision == row.revision)
                                dao.update(row.copy(speakersReady = true, error = warning))
                        }
                    }
                }
                row = dao.get(row.id)?.takeIf { it.revision == row.revision } ?: continue
                if (!row.speakersReady || !row.summaryRequested) continue
                if (row.deviceRecording) {
                    db.writeTransaction {
                        val current = dao.get(row.id) ?: return@writeTransaction
                        if (current.revision == row.revision)
                            dao.update(current.copy(status = "Done", summaryRequested = false))
                    }
                    notifyReady()
                    continue
                }
                val lines = db.writeTransaction {
                    val current = dao.get(row.id)
                    if (current?.revision != row.revision || !current.summaryRequested || dao.segments(row.id) != segments)
                        return@writeTransaction null
                    dao.update(current.copy(status = "Summarizing",
                        error = current.error?.takeUnless { current.status == "Failed" || it.startsWith("整理未完成") }))
                    dao.availableLines(row.id)
                } ?: continue
                val hidden = lines.map { it.segmentId }.distinct().chunked(400).flatMap { db.transcribe().unseparated(it) }.toSet()
                val result = summary.generate(row, lines, hidden)
                val saved = db.writeTransaction {
                    val current = dao.get(row.id) ?: return@writeTransaction false
                    if (current.revision != row.revision || current.status != "Summarizing") return@writeTransaction false
                    if (dao.availableLines(row.id) != lines || dao.segments(row.id) != segments) {
                        dao.update(current.copy(status = "Transcribing", revision = current.revision + 1))
                        return@writeTransaction false
                    }
                    db.replaceImport(current, lines, result)
                    true
                }
                if (saved) {
                    summary.checkpoints.remove(row.id)
                    notifyReady()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val failure = topicFailure(e)
                val temporary = failure.kind == TopicFailureKind.Temporary || failure.timeout
                val message = (e as? LlmException)?.detail ?: failure.message
                db.writeTransaction {
                    val current = dao.get(row.id)
                    if (current?.revision == row.revision && current.summaryRequested) {
                        // 暂时故障由当前 Worker 退避续做，避免订阅把自己反复排进队列。
                        dao.update(current.copy(status = if (temporary) "Summarizing" else "Failed",
                            summaryRequested = temporary, error = "整理未完成，$message"))
                        retry = retry || temporary
                    }
                }
            } finally {
                ImportRuns.release(db, files)
            }
        }
        retry
    }

    private suspend fun notifyReady() {
        try { afterReady() } catch (e: CancellationException) { throw e } catch (caught: Exception) {
            FailureNotes.record("importer/ImportKindEngine.notifyReady", caught)
        }
    }

    suspend fun changeStart(id: Long, startAt: Long) = edits.withLock {
        audioIdle { stable { db.moveImport(id, startAt) } }
    }

    suspend fun change(id: Long, kind: ImportKind) = edits.withLock {
        audioIdle { stable {
            db.writeTransaction {
                val old = dao.get(id) ?: return@writeTransaction
                if (old.deviceRecording) return@writeTransaction
                val segments = dao.segments(id)
                summary.checkpoints.remove(id)
                old.cardId?.let { dao.deleteCard(it) }
                val byChannel = kind == ImportKind.Call && segments.any { it.importChannel != null }
                val separate = ImportKindPolicy.separate(kind, byChannel)
                val count = ImportKindPolicy.speakers(kind, byChannel)
                val needsAudio = segments.filter { (separate && (it.separateSpeakers != true || it.speakerCount != count)) ||
                    (byChannel && !old.byChannel) }
                val missing = needsAudio.any { !File(it.path).isFile }
                if (!missing) for (s in segments) {
                    val redo = s in needsAudio && s.status in setOf("Done", "Empty")
                    db.transcribe().update(s.copy(separateSpeakers = separate, speakerCount = count,
                        status = if (redo) "Pending" else s.status, redoPending = redo || s.redoPending,
                        attempts = if (redo) 0 else s.attempts, completedAt = if (redo) null else s.completedAt,
                        voiceprintProcessedAt = if (redo) null else if (!separate && !byChannel) System.currentTimeMillis() else s.voiceprintProcessedAt))
                    if (!separate && !byChannel) db.voiceprint().lines(s.id).forEach {
                        if (!it.speakerManual) dao.line(it.copy(speakerTag = null, speakerName = null, speakerScore = null, speakerPersonId = null, speakerManual = false))
                    }
                }
                dao.update(old.copy(kind = kind.name, byChannel = byChannel, cardId = null, revision = old.revision + 1,
                    speakersReady = !missing && !byChannel && kind != ImportKind.Call,
                    status = if (missing) "Failed" else "Transcribing", summaryRequested = !missing,
                    error = if (missing) "原声已清理，无法按新类型重新分人；请重新导入录音" else null))
            }
        } }
    }

    suspend fun regenerate(id: Long) = edits.withLock {
        db.writeTransaction {
            val row = dao.get(id) ?: return@writeTransaction
            if (row.deviceRecording) return@writeTransaction
            // 无原声的改类型必须显式重新导入，不能把旧分人结果冒充新类型。
            if (row.error?.startsWith("原声已清理") == true) return@writeTransaction
            if (row.status == "Done") summary.checkpoints.remove(id)
            dao.update(row.copy(revision = row.revision + 1, status = "Transcribing", error = null, summaryRequested = true))
        }
    }
}

internal object ImportTodoMerge {
    private fun normalize(text: String) = text.filter { it.isLetterOrDigit() }.removePrefix("我要").removePrefix("我")
    fun same(a: String, b: String) = normalize(a).isNotEmpty() && normalize(a) == normalize(b)
    suspend fun merge(db: CaptureDatabase, id: Long) {
        db.imports().attachTodoEvents(id)
        val rows = db.imports().todos(id).filter { !it.deleted && it.mergedInto == null && it.status != "Ignored" }
        val roots = mutableListOf<MemoryItemEntity>()
        for (row in rows.sortedWith(compareBy<MemoryItemEntity> { if (it.status == "Pending") 1 else 0 }.thenBy { it.id })) {
            val match = roots.firstOrNull { same(it.content, row.content) && it.who == row.who }
            if (match != null && row.status == "Pending" && !row.noMerge && row.editedAt == null && row.dueAt == match.dueAt && row.dueText == match.dueText) db.memory().mergeInto(row.id, match.id)
            else roots += row
        }
    }
    suspend fun all(db: CaptureDatabase) = db.writeTransaction {
        db.imports().ids().forEach { merge(db, it) }
    }
}
