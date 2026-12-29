package app.resound.transcribe

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import app.resound.AppGraph
import app.resound.transcribe.local.*
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test

/** 不具备受支持加速后端的独立验证包。通过应用实际入口检查离线自动选路。 */
class CpuRouteDeviceTest {
    @Test fun offlineAutoSelectsCpu() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        check(ctx.packageName == "app.resound.validation" && LocalModels.bundled)
        check(!LocalModels.npuSupported() && !KirinRecognizer.candidate)
        val settings = AppGraph.transcribeSettings as AndroidTranscribeSettings
        val initialSource = settings.source.value
        val initialBackend = settings.backend.value
        val onChanged = settings.onChanged
        val provider = LocalAsrProvider(ctx, settings)
        val sample = File(ctx.cacheDir, "cpu-check.wav")
        val connection = LocalAsrConnection.get(ctx)
        try {
            settings.onChanged = {}
            val prepare = SystemClock.elapsedRealtime()
            settings.setBackend(LocalBackend.Npu)
            settings.setSource(TranscribeSource.Local)
            withTimeout(60_000) {
                while (!settings.modelReady(LocalBackend.Cpu)) delay(100)
            }
            val readyMs = SystemClock.elapsedRealtime() - prepare
            val facts = settings.localFacts()
            check(facts.wish == LocalBackend.Npu && !facts.npuSupported && !facts.npuReady)
            check(LocalEngine.choose(facts) == LocalBackend.Cpu)
            val spec = LocalModels.cpu
            val dir = LocalModels.directory(ctx, spec)
            check(LocalModels.hash(File(dir, spec.modelName)) == spec.modelHash)
            check(LocalModels.hash(File(dir, "tokens.txt")) == BundledAsr.TOKENS)
            ctx.assets.open("asr-test.wav").use { input -> sample.outputStream().use { input.copyTo(it) } }
            val files = File(ctx.filesDir, "cpu-eval").listFiles().orEmpty()
                .filter { it.extension == "pcm" }.sortedBy { it.name }
            var pid: Int? = null
            File(ctx.filesDir, "cpu-eval.tsv").bufferedWriter().use { out ->
                for ((index, source) in (listOf(sample, sample) + files).withIndex()) {
                    val pcm = if (source == sample) null else File(ctx.cacheDir, "asr-shared-cpu-$index.pcm")
                    try {
                        if (pcm != null) source.copyTo(pcm, overwrite = true)
                        val audio = if (pcm == null) AsrAudio(sample, "wav", 3000, separateSpeakers = false)
                            else AsrAudio(pcm, "pcm", pcm.length()/32, separateSpeakers = false, pcmFile = pcm)
                        val start = SystemClock.elapsedRealtimeNanos()
                        val result = provider.recognize(audio, "local-model") { error("不能上传音频") }
                        val elapsedUs = (SystemClock.elapsedRealtimeNanos() - start) / 1000
                        val m = requireNotNull(connection.lastMetrics)
                        check(m.htpShort == 0 && m.htpLong == 0 && m.shortChunks == 0)
                        if (pid == null) pid = m.pid
                        check(m.modelLoads == 1 && m.pid == pid && m.chunks > 0)
                        if (pcm != null) check(m.samples * 2 == source.length())
                        val text = result.sentences.joinToString("") { it.text }.replace(Regex("\\s"), "")
                        if (pcm == null) check(text.contains("工作记录"))
                        check(result.sentences.all { it.startMillis >= 0 && it.endMillis >= it.startMillis &&
                            it.endMillis <= result.durationMillis })
                        out.appendLine(listOf(source.name, m.samples, m.pid, m.chunks, m.modelLoads, m.loadMs,
                            m.inferMs, elapsedUs, m.cpuMs, readyMs, text).joinToString("\t"))
                        out.flush()
                    } finally { pcm?.delete() }
                }
            }
            check(!LocalModels.ready(ctx, LocalModels.npu))
        } finally {
            sample.delete()
            settings.setBackend(initialBackend)
            settings.setSource(initialSource)
            settings.onChanged = onChanged
        }
    }
}
