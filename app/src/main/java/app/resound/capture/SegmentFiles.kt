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
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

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
    private fun deleteFile(file: File) {
        try { check(file.delete() || !file.exists()) }
        catch (caught: Exception) {
            FailureNotes.record("capture/SegmentFiles.kt:38", caught)
            android.util.Log.w("Privacy", "录音暂存文件删除失败") }
    }
    private fun removeDiscarded(base: String) {
        spool.listFiles().orEmpty().filter { it.name.substringBefore('.') == base }.forEach(::deleteFile)
        // 编码成功但数据库写入失败时，可能同时留下压缩录音与 PCM。
        val start = base.substringBefore('_').toLongOrNull() ?: return
        val local = Instant.ofEpochMilli(start).atZone(ZoneId.systemDefault())
        val path = File(context.filesDir, "segments/${local.toLocalDate()}/${local.format(DateTimeFormatter.ofPattern("HH-mm-ss-SSS"))}_$base")
        val encoded = listOf(".ogg", ".m4a").map { File(path.path + it) }
        encoded.forEach(::deleteFile)
        // 已清干净时不保留标记，避免全天录音的短片段让偏好文件无限增长。
        if (spool.listFiles().orEmpty().none { it.name.substringBefore('.') == base } && encoded.none { it.exists() }) {
            synchronized(discardLock) {
                val remaining = discardedPrefs.getStringSet("discarded", emptySet())!!.toSet() - base
                discardedPrefs.edit().putStringSet("discarded", remaining).commit()
            }
        }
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
            try {
                // confirmed 保存本段已达到的人声样本门槛，兼容旧版固定一秒的标记。
                Files.newDirectoryStream(spool.toPath(), "*.recording").use { files ->
                    for (path in files) recoverPartial(path.toFile())
                }
                ready.complete(Unit)
            } catch (e: Exception) {
                ready.completeExceptionally(e)
                return@launch
            }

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
            suspend fun encode(file: File, rechecking: Boolean = false) {
                currentCoroutineContext().ensureActive()
                if (saveNeedsRetry(file, rechecking)) retryLater()
            }
            wake.trySend(Unit)
            for (signal in wake) {
                val rechecking = retryDue.getAndSet(false)
                if (rescan.getAndSet(false) || rechecking) {
                    if (rechecking) retrying = false
                    var after = ""
                    try {
                        while (true) {
                            val batch = page(after)
                            for (old in batch) {
                                // 穿插处理新片段，避免旧积压挡住当天录音。
                                queue.tryReceive().getOrNull()?.let { encode(it) }
                                encode(old, rechecking)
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

    private fun recoverPartial(partial: File) {
        if (isDiscarded(partial.nameWithoutExtension)) {
            removeDiscarded(partial.nameWithoutExtension)
            return
        }
        val confirmed = File(partial.path + ".confirmed")
        val minimum = confirmed.takeIf { it.isFile }?.readText()?.toIntOrNull()
            ?.takeIf { it > 0 } ?: CaptureTuning.MIN_SPEECH_SAMPLES
        if (confirmed.exists() && partial.length() >= minimum.toLong() * 2) {
            if (partial.renameTo(File(spool, partial.nameWithoutExtension + ".pcm"))) confirmed.delete()
        } else { partial.delete(); confirmed.delete(); File(spool, partial.nameWithoutExtension + ".source").delete() }
    }

    private class InvalidPlayback : Exception("外放信息不完整，已保留录音暂存")

    private suspend fun saveNeedsRetry(pcm: File, rechecking: Boolean): Boolean = encoding.withLock {
        try { save(pcm); false } catch (e: Exception) {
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

    private fun readPlayback(metadata: AtomicFile): String {
        val path = metadata.baseFile
        // 与写入端配对。旧系统中断写入后，已提交的外放选择可能只在备份里。
        if (!path.exists() && !File(path.path + ".bak").exists()) {
            if (File(path.path + ".new").exists()) throw InvalidPlayback()
            return "" // 兼容没有外放信息的旧录音
        }
        return metadata.openRead().bufferedReader().use { it.readText() }
    }

    private suspend fun save(pcm: File) {
        if (isDiscarded(pcm.nameWithoutExtension)) { removeDiscarded(pcm.nameWithoutExtension); return }
        if (!pcm.exists()) return
        val start = pcm.nameWithoutExtension.substringBefore('_').toLong()
        val end = start + pcm.length() / 2 * 1000 / CaptureTuning.SAMPLE_RATE
        val metadata = AtomicFile(File(spool, pcm.nameWithoutExtension + ".playback"))
        val text = readPlayback(metadata)
        // 先核对外放选择。损坏的快照不能按普通人声转写，也不必反复编码。
        val snapshot = if (text.startsWith("{")) {
            try { Json.decodeFromString<PlaybackSnapshot>(text) }
            catch (_: IllegalArgumentException) { throw InvalidPlayback() }
        } else null
        val local = Instant.ofEpochMilli(start).atZone(ZoneId.systemDefault())
        val folder = File(context.filesDir, "segments/${local.toLocalDate()}").apply { check(mkdirs() || isDirectory) }
        val base = File(folder, "${local.format(DateTimeFormatter.ofPattern("HH-mm-ss-SSS"))}_${pcm.nameWithoutExtension}")
        val file = listOf(File(base.path + ".ogg"), File(base.path + ".m4a")).firstOrNull { it.exists() && it.length() > 0 }
            ?: SegmentEncoder.encode(pcm, base)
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
            val result = block()
            val pending = spool.listFiles().orEmpty().filter {
                it.name.substringBefore('_').toLongOrNull()?.let { start -> start in from..until } == true &&
                    it.extension != "recording" && !it.name.endsWith(".recording.confirmed")
            }
            val bases = pending.map { it.name.substringBefore('.') }.toSet()
            // 文件删不掉也不能在队列/下次启动时重新入库。
            markDiscarded(bases)
            bases.forEach(::removeDiscarded)
            result
        }
    }

    fun sink(epoch: Long, sourceId: String = "mic", minSpeechSamples: Int = CaptureTuning.MIN_SPEECH_SAMPLES): SpeechSegmenter.Sink = object : SpeechSegmenter.Sink {
        private var file: File? = null
        private var output: OutputStream? = null
        private val pcmBytes = ByteBuffer.allocate(CaptureTuning.PRE_ROLL_SAMPLES * 2).order(ByteOrder.LITTLE_ENDIAN)
        private val pcmShorts = pcmBytes.asShortBuffer()
        private var playbackSamples = 0L
        private var savedMillis = -1000L
        private fun savePlayback() {
            val current = file ?: return
            val ms = playbackSamples * 1000 / CaptureTuning.SAMPLE_RATE
            val snapshot = PlaybackSnapshot(spans, settings.preferences.value)
            val target = AtomicFile(File(spool, current.nameWithoutExtension + ".playback"))
            val stream = target.startWrite()
            try { stream.write(Json.encodeToString(snapshot).toByteArray()); target.finishWrite(stream) }
            catch (e: Exception) { target.failWrite(stream); throw e }
            savedMillis = ms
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
            file = File(spool, "${start}_${java.util.UUID.randomUUID()}.recording")
            // 与暂存音频同寿命；进程重启后编码仍能恢复真实 sourceId。
            File(spool, file!!.nameWithoutExtension + ".source").writeText(sourceId)
            output = file!!.outputStream().buffered()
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
            output?.close(); output = null
            val current = file ?: return
            savePlayback()
            file = null
            if (!keep) {
                markDiscarded(setOf(current.nameWithoutExtension))
                removeDiscarded(current.nameWithoutExtension)
                return
            }
            val complete = File(spool, current.nameWithoutExtension + ".pcm")
            check(current.renameTo(complete))
            File(current.path + ".confirmed").delete()
            lastQueued = System.currentTimeMillis()
            if (queue.trySend(complete).isFailure) rescan.set(true)
            wake.trySend(Unit)
        }
    }
}
