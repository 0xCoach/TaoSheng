package app.resound.transcribe

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import app.resound.transcribe.local.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Test

/** 同一个双图上下文交替运行基线和分段。录音及结果只保存在独立验证包目录。 */
class ShortPauseDeviceTest {
    @Test fun compare() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        check(ctx.packageName == "app.resound.validation" && app.resound.BuildConfig.QNN_DUAL)
        val spec = LocalModels.npu
        check(spec.modelHash == QnnPool.DUAL_HASH)
        if (!LocalModels.ready(ctx, spec)) BundledAsr.install(ctx, spec)
        val connection = LocalAsrConnection.get(ctx)
        val files = File(ctx.filesDir, "pause").listFiles().orEmpty()
            .filter { it.extension == "pcm" }.sortedBy { it.name }
        check(files.isNotEmpty())
        val original = connection.allowPause
        var pairs = 0
        try {
            File(ctx.filesDir, "pause.tsv").bufferedWriter().use { out ->
                for ((index, source) in files.withIndex()) {
                    for (enabled in listOf(index % 2 != 0, index % 2 == 0)) {
                        connection.allowPause = enabled
                        val pcm = File(ctx.cacheDir, "asr-shared-${source.nameWithoutExtension}-$enabled.pcm")
                        source.copyTo(pcm, overwrite = true)
                        try {
                            val audio = AsrAudio(pcm, "pcm", pcm.length() / 32, separateSpeakers = false, pcmFile = pcm)
                            val start = SystemClock.elapsedRealtimeNanos()
                            val result = connection.recognize(audio, LocalBackend.Npu) {}
                            val us = (SystemClock.elapsedRealtimeNanos() - start) / 1000
                            val m = requireNotNull(connection.lastMetrics)
                            check(m.chunks == 1 && m.samples.toLong() * 2 == source.length())
                            if (m.shortChunks == 2) {
                                check(enabled)
                                pairs++
                            }
                            val text = result.sentences.joinToString("") { it.text }.replace(Regex("\\s"), "")
                            out.appendLine(listOf(source.name, enabled, m.samples, m.pid, m.shortChunks,
                                m.shortRetries, m.modelLoads, m.loadMs, m.inferMs, us, m.cpuMs, text).joinToString("\t"))
                            out.flush()
                        } finally { pcm.delete() }
                    }
                }
            }
            check(pairs > 0)
        } finally { connection.allowPause = original }
    }
}
