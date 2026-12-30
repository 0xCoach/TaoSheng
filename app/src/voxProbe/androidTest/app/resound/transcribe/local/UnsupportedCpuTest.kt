package app.resound.transcribe.local

import androidx.test.platform.app.InstrumentationRegistry
import app.resound.BuildConfig
import app.resound.transcribe.AndroidTranscribeSettings
import app.resound.transcribe.AsrAudio
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

class UnsupportedCpuTest {
    @Test fun automaticMandarinAndRecovery() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        check(ctx.packageName == "app.resound.validation.vox")
        assumeTrue(BuildConfig.VOX_CPU && !LocalModels.npuSupported() && !KirinRecognizer.candidate)
        BundledAsr.install(ctx, LocalModels.cpu)
        val settings = AndroidTranscribeSettings(ctx)
        val original = settings.language.value
        val connection = LocalAsrConnection.get(ctx)
        val provider = LocalAsrProvider(ctx, settings)
        val file = File.createTempFile("local-asr-", ".wav", ctx.cacheDir)
        val audio = AsrAudio(file, "wav", 3000, separateSpeakers = false)
        suspend fun run(language: LocalAsrLanguage): LocalAsrConnection.Metrics {
            settings.setLanguage(language)
            val result = provider.recognize(audio, "") {}
            check(result.sentences.joinToString("") { it.text }.contains("工作记录"))
            return checkNotNull(connection.lastMetrics).also {
                check(it.chunks > 0 && it.acceleratorRuns == 0 && it.resumedChunks == 0 && it.timedChunks > 0)
            }
        }
        val vocab = File(VoxFactory.install(ctx), "tokens.txt")
        try {
            ctx.assets.open("asr-test.wav").use { src -> file.outputStream().use { src.copyTo(it) } }
            val first = run(LocalAsrLanguage.Chinese)
            check(first.candidate == VoxFactory.FAST_CPU && first.candidateChunks == first.chunks)
            check(first.candidateFallbacks == 0 && first.cpuThreads == 1)
            check(connection.lastEngine.value == "VoxNexus 28M · CPU")
            val again = run(LocalAsrLanguage.Chinese)
            check(again.pid == first.pid && again.modelLoads == first.modelLoads && again.candidateFallbacks == 0)
            check(run(LocalAsrLanguage.Auto).candidate == null)
            check(connection.lastEngine.value == "SenseVoice · CPU")
            check(vocab.delete() && vocab.mkdir())
            val fallback = run(LocalAsrLanguage.Chinese)
            check(fallback.candidateFallbacks == fallback.chunks && fallback.candidateChunks == 0)
            check(connection.lastEngine.value == "SenseVoice · CPU")
            check(run(LocalAsrLanguage.Chinese).candidate == null)
        } finally {
            if (vocab.isDirectory) vocab.delete()
            VoxFactory.install(ctx)
            settings.setLanguage(original)
            file.delete()
        }
        Unit
    }
}
