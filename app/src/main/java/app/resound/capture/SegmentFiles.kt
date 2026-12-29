package app.resound.capture

import app.resound.diagnostics.FailureNotes

import app.resound.AppGraph
import app.resound.transcribe.*
import kotlinx.serialization.json.Json

import android.content.Context
import android.util.AtomicFile
import app.resound.audio.SegmentEncoder
import app.resound.audio.PlaybackSource
import app.resound.data.CaptureDao
import app.resound.data.SegmentEntity
import app.resound.privacy.FileCleanupPending
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/** 先持久化完整 PCM 到队列，再串行编码；进程死亡后重试已经完成的片段。 */
class SegmentFiles(private val context: Context, private val dao: CaptureDao, scope: CoroutineScope,
    private val settings: PlaybackSettings = playbackSettings(context),
    private val rows: suspend (Long, Long) -> List<app.resound.screentime.DevicePlayback> = { _, _ -> emptyList() },
    private val remembered: (Long) -> Boolean = { false },
) {
    /** 存好一段待转写录音后调用（录完就转）；由 ResoundApp 装配，失败不影响保存 */
    private val callback = MutableStateFlow<(suspend () -> Unit)?>(null)
    var onSaved: (suspend () -> Unit)?
        get() = callback.value
        set(value) { callback.value = value }
    // 调度器读库核对全部待转写和专题。合并信号，不合并录音。
    private val saved = Channel<Unit>(Channel.CONFLATED)
    private val spool = File(context.filesDir, "segment-spool").apply { mkdirs() }
    private val paths = SegmentPaths(File(context.filesDir, "segments"))
    private val writing = ConcurrentHashMap.newKeySet<String>()
    private val recoveryPending = AtomicBoolean(true)
    private val encoding = Mutex()
    private val discardedPrefs = context.getSharedPreferences("privacy-spool", Context.MODE_PRIVATE)
    private val discardLock = Any()
    private fun isDiscarded(base: String) = discardedPrefs.getStringSet("discarded", emptySet())!!.contains(base)
    private fun markDiscarded(bases: Set<String>) = synchronized(discardLock) {
        if (bases.isNotEmpty()) {
            val all = discardedPrefs.getStringSet("discarded", emptySet())!!.toSet() + bases
            check(discardedPrefs.edit().putStringSet("discarded", all).commit()) { "无法保存隐私暂存删除标记" }
        }
    }
    // 删除标记独立于音频文件存在。即使只剩压缩文件，也能在重启后继续清理。
    private fun removeDiscarded(bases: Set<String>, neverEncoded: Boolean = false): Boolean {
        if (bases.isEmpty()) return true
        val outputs = if (neverEncoded) null else paths.batch(bases.asSequence())
        val removed = mutableSetOf<String>()
        var complete = true
        for (base in bases) {
            if (base in writing) continue // 由正在写入的片段在关闭时清理
            try {
                require('/' !in base && '.' !in base && base.substringBefore('_').toLongOrNull() != null)
                outputs?.deleteEncoded(base)
                for (suffix in spoolSuffixes) Files.deleteIfExists(File(spool, base + suffix).toPath())
                removed += base
            } catch (e: Exception) {
                complete = false
                FailureNotes.record("capture/discard", e)
            }
        }
        if (removed.isNotEmpty()) synchronized(discardLock) {
            val remaining = discardedPrefs.getStringSet("discarded", emptySet())!!.toSet() - removed
            if (!discardedPrefs.edit().putStringSet("discarded", remaining).commit()) complete = false
        }
        return complete
    }
    private val spoolSuffixes = listOf(".recording", ".recording.confirmed", ".pcm", ".source",
        ".playback", ".playback.bak", ".playback.new", ".playback.retry")

    private fun requestRecovery() {
        recoveryPending.set(true)
        rescan.set(true)
        wake.trySend(Unit)
    }

    private val ready = CompletableDeferred<Unit>()
    suspend fun awaitReady() = ready.await()
    private val queue = Channel<File>(32)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val rescan = AtomicBoolean(true)
    @Volatile private var lastQueued = 0L
    @Volatile private var lastSaved = 0L
    @Volatile private var failures = 0L
    @Volatile private var retrying = false
    internal fun diagnostics() = "最近暂存时间=$lastQueued 最近入库时间=$lastSaved 保存失败次数=$failures 等待重试=$retrying"

    // 暂存目录是最终依据。只在启动、溢出和失败重试时扫描，按文件名分页以免大量积压占满内存。
    private fun page(after: String): List<File> {
        val oldest = java.util.PriorityQueue<File>(compareByDescending { it.name })
        Files.newDirectoryStream(spool.toPath(), "*.pcm").use { files ->
            for (path in files) {
                val name = path.fileName.toString()
                if (name <= after || oldest.size == 256 && name >= checkNotNull(oldest.peek()).name) continue
                if (oldest.size == 256) oldest.remove()
                oldest.add(path.toFile())
            }
        }
        return oldest.sortedBy { it.name }
    }

    init {
        scope.launch(Dispatchers.IO) {
            for (signal in saved) {
                val notify = callback.value ?: callback.filterNotNull().first()
                try { notify() }
                catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    FailureNotes.record("capture/schedule", e)
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            var backoff = 2_000L
            // 计时器只发到期信号。消费者接手前仍算已安排，避免长扫描跨过到期点又安排一次。
            val retryDue = AtomicBoolean(false)
            fun retryLater() {
                if (retrying) return
                val wait = backoff
                backoff = (backoff * 5).coerceAtMost(300_000L)
                retrying = true
                launch { delay(wait); retryDue.set(true); wake.trySend(Unit) }
            }
            suspend fun encode(file: File, rechecking: Boolean = false, outputs: SegmentPaths = paths) {
                currentCoroutineContext().ensureActive()
                if (saveNeedsRetry(file, rechecking, outputs)) retryLater()
            }
            wake.trySend(Unit)
            for (signal in wake) {
                val rechecking = retryDue.getAndSet(false)
                if (rescan.getAndSet(false) || rechecking) {
                    if (rechecking) retrying = false
                    if (recoveryPending.getAndSet(false)) {
                        if (!recoverSpool()) {
                            recoveryPending.set(true)
                            retryLater()
                        }
                        ready.complete(Unit)
                    }
                    var after = ""
                    try {
                        while (true) {
                            val batch = page(after)
                            val outputs = paths.batch(batch.asSequence().map { it.nameWithoutExtension })
                            for (old in batch) {
                                // 穿插处理新片段，避免旧积压挡住当天录音。
                                queue.tryReceive().getOrNull()?.let { encode(it) }
                                encode(old, rechecking, outputs)
                            }
                            if (batch.size < 256) break
                            after = batch.last().name
                        }
                        if (!retrying) backoff = 2_000L
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        FailureNotes.record("capture/spool", e)
                        retryLater()
                    }
                }
                while (!rescan.get() && !retryDue.get()) encode(queue.tryReceive().getOrNull() ?: break)
            }
        }
    }

    /** 首次检查结束就允许收音。异常文件留在原地，和入库失败共用退避计时器。 */
    private suspend fun recoverSpool(): Boolean = encoding.withLock {
        var complete = true
        try {
            check(spool.isDirectory || spool.mkdirs())
            complete = removeDiscarded(discardedPrefs.getStringSet("discarded", emptySet())!!.toSet())
            Files.newDirectoryStream(spool.toPath(), "*.recording").use { files ->
                for (path in files) {
                    currentCoroutineContext().ensureActive()
                    try {
                        recoverPartial(path.toFile())
                    } catch (e: Exception) {
                        complete = false
                        FailureNotes.record("capture/recover-partial", e)
                    }
                }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            complete = false
            FailureNotes.record("capture/recover-spool", e)
        }
        complete
    }

    private fun recoverPartial(partial: File) {
        val base = partial.nameWithoutExtension
        if (base in writing || isDiscarded(base) || Files.notExists(partial.toPath())) return
        val confirmed = File(partial.path + ".confirmed")
        if (!Files.notExists(confirmed.toPath())) {
            // 无法读取和从未确认是两种情况。旧版空标记仍按一秒处理。
            check(Files.size(confirmed.toPath()) <= 64) // 标记只存一个样本数，损坏的大文件不能整份读入
            val minimum = confirmed.readText().toIntOrNull()?.takeIf { it > 0 } ?: CaptureTuning.MIN_SPEECH_SAMPLES
            if (Files.size(partial.toPath()) >= minimum.toLong() * 2) {
                // 收尾时外放清单写失败，旧快照可能尚未包含最后的跳过区间。
                // 先补写同一份决策，再允许编码，不能按后来的设置重新计算。
                val retry = File(spool, "$base.playback.retry")
                if (!Files.notExists(retry.toPath())) {
                    val bytes = retry.readBytes()
                    Json.decodeFromString<PlaybackSnapshot>(bytes.decodeToString())
                    writePlayback(base, bytes)
                    Files.delete(retry.toPath())
                }
                Files.move(partial.toPath(), File(spool, "$base.pcm").toPath())
                confirmed.delete()
                return
            }
        }
        Files.deleteIfExists(partial.toPath())
        confirmed.delete()
        File(spool, "$base.playback.retry").delete()
        File(spool, "$base.source").delete()
    }

    private class InvalidPlayback : Exception("外放信息不完整，已保留录音暂存")

    private suspend fun saveNeedsRetry(pcm: File, rechecking: Boolean, outputs: SegmentPaths): Boolean = encoding.withLock {
        try { save(pcm, outputs); false } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            failures++
            // 外放决策损坏时只主动复查一次。保留原件，后续启动或其他原因触发的扫描仍可补存。
            // 读写、编码和数据库故障继续退避重试，不受同批损坏片段影响。
            if (rechecking && e is InvalidPlayback) return@withLock false
            val detail = "${System.currentTimeMillis()} 片段保存失败，${pcm.name}: ${e.javaClass.simpleName}: ${e.message}"
            context.getSharedPreferences("capture", Context.MODE_PRIVATE).edit().putString("lastSegmentError", detail).commit()
            android.util.Log.e("SegmentFiles", detail)
            true
        }
    }

    private fun writePlayback(base: String, bytes: ByteArray) {
        val target = AtomicFile(File(spool, "$base.playback"))
        val stream = target.startWrite()
        try {
            stream.write(bytes)
            target.finishWrite(stream)
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
        // AtomicFile 在部分系统上只记录改名失败，不向调用者抛异常。
        check(target.baseFile.isFile && !File(spool, "$base.playback.new").exists()) { "外放信息未提交" }
    }

    private fun readPlayback(metadata: AtomicFile): String {
        val path = metadata.baseFile
        // 与写入端配对。旧系统中断写入后，已提交的外放选择可能只在备份里。
        if (!path.exists() && !File(path.path + ".bak").exists()) {
            if (File(path.path + ".new").exists()) throw InvalidPlayback()
            return "" // 兼容没有外放信息的旧录音
        }
        return metadata.openRead().bufferedReader().use { it.readText() }
    }

    private suspend fun save(pcm: File, outputs: SegmentPaths) {
        if (isDiscarded(pcm.nameWithoutExtension)) return
        if (!pcm.exists()) return
        check(pcm.isFile) { "暂存路径不是音频文件" }
        val start = pcm.nameWithoutExtension.substringBefore('_').toLong()
        val end = start + pcm.length() / 2 * 1000 / CaptureTuning.SAMPLE_RATE
        val metadata = AtomicFile(File(spool, pcm.nameWithoutExtension + ".playback"))
        val text = readPlayback(metadata)
        // 先核对外放选择。损坏的快照不能按普通人声转写，也不必反复编码。
        val snapshot = if (text.startsWith("{")) {
            try { Json.decodeFromString<PlaybackSnapshot>(text) }
            catch (_: IllegalArgumentException) { throw InvalidPlayback() }
        } else null
        val base = outputs.target(pcm.nameWithoutExtension)
        val file = outputs.existing(pcm.nameWithoutExtension, base) ?: run {
            val folder = checkNotNull(base.parentFile)
            check(folder.isDirectory || folder.mkdirs())
            SegmentEncoder.encode(pcm, base)
        }
        val decision = snapshot?.let {
            it.decide(start, end, if (it.spans.any { span -> span.source == null }) rows(start, end) else emptyList())
        } ?: LegacyPlaybackFile.recover(text, end - start)
        dao.segment(SegmentEntity(startAt = start, endAt = end, sourceId = readSourceId(pcm), path = file.absolutePath, sizeBytes = file.length(), localAudio = 1,
            speakerIntervals = snapshot?.let { Json.encodeToString(decision.intervals) },
            playbackMillis = decision.millis, status = if (decision.skip) "SkippedPlayback" else "Pending",
            completedAt = if (decision.skip) end else null, playbackDigest = decision.digest,
            separateSpeakers = if (AppGraph.isAsrSpeedReady) AppGraph.asrSpeed.effectiveSeparateSpeakers(start) else null))
        check(pcm.delete())
        metadata.delete()
        File(spool, pcm.nameWithoutExtension + ".source").delete()
        lastSaved = System.currentTimeMillis()
        if (!decision.skip) saved.trySend(Unit)
    }
    internal fun pendingInRange(from: Long, until: Long): Boolean = spool.listFiles().orEmpty().any { file ->
        if (file.extension !in setOf("recording", "pcm")) false else {
            val start = file.name.substringBefore('_').toLongOrNull()
            start != null && start < until && start + file.length() / 2 * 1000 / CaptureTuning.SAMPLE_RATE > from
        }
    }
    internal fun readSourceId(pcm: File): String = File(spool, pcm.nameWithoutExtension + ".source")
        .takeIf { it.isFile }?.readText()?.takeIf { it.isNotBlank() } ?: "mic"

    /** 先等当前编码提交，再持锁删除数据库和暂存，队列旧引用之后只会跳过。 */
    suspend fun <T> withRecentDeletion(from: Long, until: Long, block: suspend () -> T): T {
        awaitReady()
        return encoding.withLock {
            val bases = mutableSetOf<String>()
            Files.newDirectoryStream(spool.toPath()).use { files ->
                for (path in files) {
                    val name = path.fileName.toString()
                    val start = name.substringBefore('_').toLongOrNull() ?: continue
                    if (start in from..until) bases += name.substringBefore('.')
                }
            }
            // 数据库已提交但已入库文件尚待清理时，同一范围的暂存也必须阻止补存。
            val result = try { block() } catch (e: FileCleanupPending) {
                discardPending(bases)
                throw e
            }
            if (!discardPending(bases)) throw FileCleanupPending()
            result
        }
    }

    private fun discardPending(bases: Set<String>): Boolean {
        markDiscarded(bases)
        val complete = removeDiscarded(bases)
        if (!complete) requestRecovery()
        return complete
    }

    fun sink(epoch: Long, sourceId: String = "mic", minSpeechSamples: Int = CaptureTuning.MIN_SPEECH_SAMPLES): SpeechSegmenter.Sink = object : SpeechSegmenter.Sink {
        private var file: File? = null
        private var output: OutputStream? = null
        private val pcmBytes = ByteBuffer.allocate(CaptureTuning.PRE_ROLL_SAMPLES * 2).order(ByteOrder.LITTLE_ENDIAN)
        private val pcmShorts = pcmBytes.asShortBuffer()
        private var playbackSamples = 0L
        private var savedMillis = -1000L
        private fun savePlayback(final: Boolean = false): Boolean {
            val base = file?.nameWithoutExtension ?: return true
            val snapshot = PlaybackSnapshot(spans, settings.preferences.value)
            val bytes = Json.encodeToString(snapshot).toByteArray()
            // 不因临时故障改成逐帧重试。正常收尾仍会无条件写最终快照。
            savedMillis = playbackSamples * 1000 / CaptureTuning.SAMPLE_RATE
            try {
                writePlayback(base, bytes)
                return true
            } catch (e: Exception) {
                FailureNotes.record("capture/playback-write", e)
                if (final) {
                    // 仅异常路径写备用快照。写了一半也必须阻止旧决策被采用。
                    File(spool, "$base.playback.retry").outputStream().use { it.write(bytes); it.fd.sync() }
                }
                return false
            }
        }
        private val spans = mutableListOf<SpeakerInterval>()
        override fun speakerRange(fromSample: Long, untilSample: Long) = addSpeakerRange(fromSample, untilSample, null)

        override fun speakerRange(fromSample: Long, untilSample: Long, source: PlaybackSource) =
            addSpeakerRange(fromSample, untilSample, source)

        private fun addSpeakerRange(fromSample: Long, untilSample: Long, source: PlaybackSource?) {
            val from = epoch + fromSample * 1000 / CaptureTuning.SAMPLE_RATE
            val until = epoch + untilSample * 1000 / CaptureTuning.SAMPLE_RATE
            val keep = remembered(from)
            val last = spans.lastOrNull()
            if (last?.until == from && last.remembered == keep && last.source == source) {
                spans[spans.lastIndex] = last.copy(until = until)
            } else spans += SpeakerInterval(from, until, keep, source)
        }
        override fun playback(samples: Long) {
            playbackSamples = samples
            if (samples * 1000 / CaptureTuning.SAMPLE_RATE - savedMillis >= 1000) savePlayback()
        }
        override fun begin(startSample: Long) {
            val start = epoch + startSample * 1000 / CaptureTuning.SAMPLE_RATE
            val base = paths.newName(start)
            val current = File(spool, "$base.recording")
            writing.add(base)
            try {
                // 与暂存音频同寿命；进程重启后编码仍能恢复真实 sourceId。
                File(spool, "$base.source").writeText(sourceId)
                output = current.outputStream().buffered()
                file = current
            } catch (e: Exception) {
                writing.remove(base)
                throw e
            }
            spans.clear()
            playbackSamples = 0; savedMillis = -1000
        }
        override fun write(samples: ShortArray) = write(samples, 0, samples.size)
        override fun write(samples: ShortArray, offset: Int, count: Int) {
            var start = offset
            val end = offset + count
            while (start < end) {
                val length = minOf(end - start, pcmShorts.capacity())
                pcmShorts.clear()
                pcmShorts.put(samples, start, length)
                output!!.write(pcmBytes.array(), 0, length * 2)
                start += length
            }
        }
        override fun confirmed() {
            output!!.flush()
            File(file!!.path + ".confirmed").writeText(minSpeechSamples.toString())
        }
        override fun end(endSample: Long, keep: Boolean) {
            val current = file ?: return
            val base = current.nameWithoutExtension
            val complete = File(spool, "$base.pcm")
            var discarded = !keep
            var retry = false
            try {
                if (!keep) {
                    output.use { markDiscarded(setOf(base)) }
                } else {
                    try { output?.close() } catch (e: java.io.IOException) {
                        FailureNotes.record("capture/close", e)
                        retry = true
                    }
                    if (!savePlayback(final = true)) retry = true
                    if (!retry) retry = !current.renameTo(complete)
                    if (!retry) File(current.path + ".confirmed").delete()
                }
            } catch (e: java.io.IOException) {
                if (!keep) throw e
                FailureNotes.record("capture/finish", e)
                retry = true
            } finally {
                output = null
                file = null
                writing.remove(base)
                discarded = discarded || isDiscarded(base)
                if (discarded && !removeDiscarded(setOf(base), neverEncoded = !keep)) requestRecovery()
            }
            if (discarded) return
            if (retry) {
                requestRecovery()
                return
            }
            lastQueued = System.currentTimeMillis()
            if (queue.trySend(complete).isFailure) rescan.set(true)
            wake.trySend(Unit)
        }
    }
}
