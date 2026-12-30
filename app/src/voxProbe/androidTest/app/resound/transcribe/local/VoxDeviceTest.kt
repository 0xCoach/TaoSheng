package app.resound.transcribe.local

import androidx.test.platform.app.InstrumentationRegistry
import app.resound.BuildConfig
import app.resound.transcribe.AsrAudio
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Test

/** 仅读取包内公开样本，校验服务返回的实际执行路径。 */
class VoxDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext.also {
        check(it.packageName == "app.resound.validation.vox" && BuildConfig.BUNDLED_ASR)
    }

    @Test fun damagedCopyIsRepairedBeforeOpening() {
        val ctx = context
        val vocab = File(VoxFactory.install(ctx),"tokens.txt")
        val sha = LocalModels.hash(vocab)
        vocab.writeText("damaged")
        check(LocalModels.hash(File(VoxFactory.install(ctx),"tokens.txt")) == sha)
    }

    @Test fun isolatedRecognitionAndFallback() = runBlocking {
        org.junit.Assume.assumeFalse(BuildConfig.VOX_CPU)
        val ctx = context
        BundledAsr.install(ctx, LocalModels.cpu)
        val connection = LocalAsrConnection.get(ctx)
        val file = File.createTempFile("vox-test-", ".wav", ctx.cacheDir)
        try {
            ctx.assets.open("asr-test.wav").use { src -> file.outputStream().use { src.copyTo(it) } }
            val audio = AsrAudio(file,"wav",3000,separateSpeakers=false)
            suspend fun run(mode: String): LocalAsrConnection.Metrics {
                val result = withContext(CandidateRequest(mode)) {
                    connection.recognize(audio,LocalBackend.Cpu) {}
                }
                check(result.sentences.joinToString("") { it.text }.contains("工作记录"))
                val m = checkNotNull(connection.lastMetrics)
                check(m.chunks > 0 && m.resumedChunks == 0 && m.timedChunks > 0)
                return m
            }
            val first = run(VoxFactory.CPU)
            check(first.candidate == VoxFactory.CPU && first.candidateFallbacks == 0)
            check(first.candidateChunks == first.chunks && first.acceleratorRuns == 0)
            val next = run(VoxFactory.CPU)
            check(next.pid == first.pid && next.modelLoads == first.modelLoads)
            val htp = run(VoxFactory.HTP)
            check(htp.candidate == VoxFactory.HTP)
            if (NpuModels.normalize(LocalModels.soc()) == "SM8650" &&
                ctx.assets.list("vox-asr")?.contains("encoder-v75.bin") == true) {
                check(htp.candidateChunks == htp.chunks && htp.candidateFallbacks == 0)
                check(htp.acceleratorRuns >= htp.chunks)
            } else {
                check(htp.candidateFallbacks == htp.chunks && htp.candidateChunks == 0)
                check(htp.acceleratorRuns == 0)
            }
            val base = run("baseline")
            check(base.candidate == null && base.candidateChunks == 0 && base.acceleratorRuns == 0)
        } finally { file.delete() }
    }
}
