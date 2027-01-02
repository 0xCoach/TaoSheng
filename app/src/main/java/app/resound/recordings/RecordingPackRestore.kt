package app.resound.recordings

import android.content.Context
import android.net.Uri
import app.resound.data.CaptureDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipException
import java.util.zip.ZipFile

internal sealed interface PackRestoreState {
    data object Idle : PackRestoreState
    data class Scanning(val bytes: Long) : PackRestoreState
    data class Preview(val total: Int, val matched: Int, val existing: Int, val skipped: Int,
                       val bytes: Long, val legacy: Boolean, val enoughSpace: Boolean) : PackRestoreState
    data class Restoring(val done: Int, val total: Int) : PackRestoreState
    data class Finished(val restored: Int, val existing: Int, val skipped: Int, val cancelled: Boolean) : PackRestoreState
    data class Failed(val message: String) : PackRestoreState
}

internal const val RESTORED_RECORDINGS = "restored-recordings"
internal fun isRestoredRecording(path: String) = File(path).parentFile?.name == RESTORED_RECORDINGS
private const val RESERVE = 64L * 1024 * 1024
private const val MAX_ARCHIVE = 32L * 1024 * 1024 * 1024
private class PackFailure(val reason: String) : Exception()

/** 两个入口共用一次选包。只读一次文档提供方，确认前后始终读取同一个私有副本。 */
internal class RecordingPackRestore(
    private val context: Context, database: CaptureDatabase, private val scope: CoroutineScope,
    guard: suspend (suspend (Set<Long>) -> Unit) -> Unit,
) {
    private val files = RestoredFiles(File(context.filesDir, RESTORED_RECORDINGS), database, guard)
    private val mutableState = MutableStateFlow<PackRestoreState>(PackRestoreState.Idle)
    val state = mutableState.asStateFlow()
    private val changes = MutableStateFlow(0)
    val revision = changes.asStateFlow()
    private var confirm = CompletableDeferred<Unit>()
    private var work: Job? = null

    init {
        scope.launch(Dispatchers.IO) { files.reconcile() }
    }

    @Synchronized fun scan(uri: Uri) {
        if (mutableState.value != PackRestoreState.Idle) return
        confirm = CompletableDeferred()
        mutableState.value = PackRestoreState.Scanning(0)
        val task = scope.launch(Dispatchers.IO) { run(uri) }
        work = task
        // 用户可在 IO 协程开始运行之前取消，此时不会进入 run 的 finally。
        task.invokeOnCompletion {
            synchronized(this) {
                if (work === task) {
                    work = null
                    mutableState.value = PackRestoreState.Idle
                }
            }
        }
    }

    @Synchronized fun restore() {
        val preview = mutableState.value as? PackRestoreState.Preview ?: return
        if (preview.enoughSpace && preview.matched > 0) confirm.complete(Unit)
    }

    @Synchronized fun cancel() { work?.cancel() }

    @Synchronized fun reset() {
        if (mutableState.value is PackRestoreState.Finished || mutableState.value is PackRestoreState.Failed)
            mutableState.value = PackRestoreState.Idle
    }

    private suspend fun run(uri: Uri) {
        val directory = File(context.cacheDir, "resound-restore-" + UUID.randomUUID())
        var restored = 0
        var preview: PackRestoreState.Preview? = null
        var applying = false
        fun finished(cancelled: Boolean): PackRestoreState {
            val plan = preview ?: return PackRestoreState.Idle
            if (!applying) return PackRestoreState.Idle
            return PackRestoreState.Finished(restored, plan.existing, plan.total - plan.existing - restored, cancelled)
        }
        var end: PackRestoreState = PackRestoreState.Idle
        try {
            if (!directory.mkdir()) throw IOException()
            val archive = File(directory, "pack.zip")
            copy(uri, archive)
            val plan = ZipFile(archive).use { zip ->
                validate(zip, archive.length())
                files.plan(RecordingPackIndex.read(zip))
            }
            val p = PackRestoreState.Preview(plan.total, plan.tracks.size, plan.existing,
                plan.total - plan.tracks.size - plan.existing, plan.bytes, plan.legacy, enough(plan.bytes))
            preview = p
            mutableState.value = p
            // 用户收起面板后未确认的副本最多保留半小时。
            if (withTimeoutOrNull(30 * 60_000L) { confirm.await() } == null) return
            currentCoroutineContext().ensureActive()
            if (!enough(plan.bytes)) throw PackFailure("可用空间不足，请清理空间后再选择录音包。")
            applying = true
            mutableState.value = PackRestoreState.Restoring(0, p.matched)
            ZipFile(archive).use { zip ->
                files.apply(zip, directory, plan) { done, written ->
                    restored += written
                    mutableState.value = PackRestoreState.Restoring(done, p.matched)
                }
            }
            end = finished(false)
        } catch (_: CancellationException) {
            end = finished(true)
        } catch (e: Exception) {
            val reason = when (e) {
                is PackFailure -> e.reason
                is SecurityException -> "无法读取文件，请通过系统文件管理器重新选择录音包。"
                is ZipException, is IllegalArgumentException, is IllegalStateException, is NoSuchElementException ->
                    "录音包不完整或格式不支持，请选择涛声导出的原始录音包。"
                else -> "读写未完成，请检查文件和剩余空间后重新选择录音包。"
            }
            end = PackRestoreState.Failed(if (restored > 0) "已保留恢复的 ${restored} 段。$reason" else reason)
        } finally {
            directory.deleteRecursively()
            synchronized(this) {
                work = null
                if (restored > 0) changes.value++
                mutableState.value = end
            }
        }
    }

    private fun enough(bytes: Long) = context.cacheDir.usableSpace >= bytes + RESERVE

    private suspend fun copy(uri: Uri, archive: File) {
        if (uri.scheme != "content") throw PackFailure("请使用系统文件管理器选择录音包。")
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException()
        input.use {
            archive.outputStream().use { out ->
                val buffer = ByteArray(128 * 1024)
                var size = 0L
                var available = 0L
                var nextUpdate = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = it.read(buffer)
                    if (n < 0) break
                    size += n
                    if (size > MAX_ARCHIVE) throw PackFailure("录音包超过 32 GiB，请按较短的日期范围分包导出。")
                    if (available < n) {
                        available = context.cacheDir.usableSpace - RESERVE
                        if (available < n) throw PackFailure("没有足够空间暂存录音包，请清理空间后重试。")
                    }
                    available -= n
                    out.write(buffer, 0, n)
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now >= nextUpdate) {
                        mutableState.value = PackRestoreState.Scanning(size)
                        nextUpdate = now + 250
                    }
                }
            }
        }
    }

    private suspend fun validate(zip: ZipFile, size: Long) {
        if (zip.size() > 100_000) throw PackFailure("文件数量过多，请按较短的日期范围分包导出。")
        val names = hashSetOf<String>()
        var bytes = 0L
        for (entry in zip.entries().asSequence()) {
            currentCoroutineContext().ensureActive()
            val name = entry.name
            require(name.length in 1..512 && !name.startsWith('/') && '\\' !in name &&
                name.split('/').none { it == ".." || it == "." } && names.add(name))
            require(entry.size in 0..(size - bytes))
            bytes += entry.size
        }
        if (names.none { it.endsWith(".ogg") && !it.startsWith("睡眠声音/") })
            throw PackFailure("没有找到普通录音。请选择涛声导出的录音包，数据备份请从备份页恢复。")
    }
}
