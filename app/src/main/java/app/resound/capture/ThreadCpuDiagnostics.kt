package app.resound.capture

import app.resound.diagnostics.FailureNotes

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.AtomicFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** 沿用 PipelineTimes 的最近 N 行滚动；文件与转写省电诊断一样放 noBackupFilesDir。 */
internal class ThreadCpuDiagnostics {
    private val mutex = Mutex()
    private var previous: List<ThreadCpuSample>? = null
    private var previousAt: Long? = null
    private var previousAsrMs: Long? = null

    suspend fun record(context: Context, charging: Boolean?, state: String, sound: SoundLevel? = null,
                       asrCpuMs: Long? = null) = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                val at = SystemClock.elapsedRealtime()
                val wall = System.currentTimeMillis()
                val interactive = runCatching { context.getSystemService(PowerManager::class.java).isInteractive }.onFailure {
                    FailureNotes.record("capture/ThreadCpuDiagnostics.kt:25", it)
                }.getOrNull()
                val current = ProcThreadCpu.read()
                val elapsed = previousAt?.let { at - it }?.takeIf { it > 0 }
                val previous0 = previous
                val delta = if (elapsed != null && current != null) previous?.let { ThreadCpuRules.delta(it, current) } else null
                // 失败后下一次重新建基线，避免将线程历史累计值误记为一个采样区间。
                previous = current
                previousAt = at
                val asrDelta = previousAsrMs?.let { before -> asrCpuMs?.minus(before) }?.takeIf { it >= 0 }
                previousAsrMs = asrCpuMs
                val others = if (delta != null && current != null) previous0?.let { ThreadCpuRules.topOthers(it, current) }.orEmpty() else emptyList()
                val status = when { current == null -> "unavailable"; delta == null -> "baseline"; else -> "ok" }
                val line = listOf(wall, charging ?: "", interactive ?: "", state, elapsed ?: "",
                    (delta?.map { "${it.key}=${it.value}" }.orEmpty() +
                        listOfNotNull(asrDelta?.let { "local_asr=$it" })).joinToString(";"), status,
                    others.joinToString(";") { "${it.first}=${it.second}" }, sound?.encode().orEmpty()).joinToString("\t")
                append(context, line)
            }.onFailure {
                FailureNotes.record("capture/ThreadCpuDiagnostics.kt:22", it)
            }.onFailure {
                previous = null
                previousAt = null
                previousAsrMs = null
                if (it is CancellationException) throw it
            }
        }
        Unit
    }

    companion object {
        private val fileMutex = Mutex()
        private const val SOUND_COLUMN = 8 // 收音情况与 CPU 同一次写入，不多写一次盘
        private const val SOUND_HOURS = 48L
        private const val MAX_LINES = 1008 // 10 分钟一次约 7 天；启停额外采样也占行。
        private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "thread-cpu.tsv"))
        private fun rows(file: AtomicFile): List<String> =
            if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) emptyList()
            else file.openRead().bufferedReader().use { it.readLines() }

        private suspend fun append(context: Context, line: String) = fileMutex.withLock {
            val file = file(context)
            val content = (rows(file).filter { it.isNotBlank() } + line).takeLast(MAX_LINES).joinToString("\n", postfix = "\n")
            val output = file.startWrite()
            try {
                output.write(content.toByteArray(Charsets.UTF_8))
                file.finishWrite(output)
            } catch (e: Throwable) { file.failWrite(output); throw e }
        }

        suspend fun dump(context: Context): String = withContext(Dispatchers.IO) { fileMutex.withLock { runCatching {
            "时间戳ms\t充电\t亮屏\t录音状态\t距上次ms\t各组CPU增量ms\t采样状态\t其他组前三\n" +
                rows(file(context)).takeLast(MAX_LINES).joinToString("\n") { it.split('\t').take(SOUND_COLUMN).joinToString("\t") }
        }.onFailure {
            FailureNotes.record("capture/ThreadCpuDiagnostics.kt:66", it)
        }.getOrDefault("线程CPU诊断读取失败") } }

        /** 最近 48 小时的收音情况；升级前的旧行没有这一列，跳过 */
        suspend fun dumpSound(context: Context, now: Long = System.currentTimeMillis()): String = withContext(Dispatchers.IO) { fileMutex.withLock { runCatching {
            val time = java.time.format.DateTimeFormatter.ofPattern("MM-dd HH|mm").withZone(java.time.ZoneId.systemDefault())
            val rows = rows(file(context)).mapNotNull { line ->
                val parts = line.split('\t')
                val at = parts[0].toLongOrNull() ?: return@mapNotNull null
                if (parts.size <= SOUND_COLUMN || at < now - SOUND_HOURS * 3_600_000) return@mapNotNull null
                val (hour, minute) = time.format(java.time.Instant.ofEpochMilli(at)).split('|')
                SoundLevelReport.Row(hour, minute, SoundLevel.decode(parts[SOUND_COLUMN]))
            }
            if (rows.isEmpty()) "暂无记录" else (listOf(SoundLevelReport.HEADER) + SoundLevelReport.lines(rows)).joinToString("\n")
        }.onFailure { FailureNotes.record("capture/ThreadCpuDiagnostics.kt:sound", it) }.getOrDefault("收音情况读取失败") } }
    }
}
