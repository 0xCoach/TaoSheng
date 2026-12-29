package app.resound.transcribe

import androidx.test.platform.app.InstrumentationRegistry
import app.resound.BuildConfig
import app.resound.transcribe.local.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File

class BundledDeviceTest {
    @Test fun offlineInstallAndRecognize() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        check(ctx.packageName == "app.resound.validation" && BuildConfig.BUNDLED_ASR)
        val base = LocalModels.npu
        val dual = base.modelHash == QnnPool.DUAL_HASH
        check(dual == (BuildConfig.QNN_DUAL && NpuModels.normalize(LocalModels.soc()) == "SM8650"))
        for (spec in listOf(LocalModels.cpu, LocalModels.speakers, base)) {
            BundledAsr.install(ctx, spec)
            check(LocalModels.ready(ctx, spec))
            val model = File(LocalModels.directory(ctx, spec), spec.modelName)
            check(LocalModels.hash(model) == spec.modelHash)
            val modified = model.lastModified()
            BundledAsr.install(ctx, spec)
            check(model.lastModified() == modified)
        }
        if (!dual) {
            val short = requireNotNull(ShortSpeech.forTrial(ctx, LocalModels.soc(), base))
            short.install(ctx, base)
            check(short.ready(LocalModels.directory(ctx,base),base))
        }
        val sample = File(ctx.cacheDir,"offline-test.wav")
        try {
            ctx.assets.open("asr-test.wav").use { src -> sample.outputStream().use { src.copyTo(it) } }
            val connection = LocalAsrConnection.get(ctx)
            for (mode in listOf(LocalBackend.Cpu, LocalBackend.Npu)) {
                val result = connection.recognize(AsrAudio(sample,"wav",3000,separateSpeakers=false),mode) {}
                check(result.sentences.joinToString("") { it.text }.contains("工作记录"))
                if (mode == LocalBackend.Npu) check(connection.lastMetrics?.shortChunks == 1)
            }
            if (dual) {
                val first = requireNotNull(connection.lastMetrics)
                val pcm = File(ctx.cacheDir, "asr-shared-dual-test.pcm")
                try {
                    val audio = AsrAudioReader(ctx.cacheDir).readPcm(sample)
                    pcm.outputStream().buffered().use { out ->
                        repeat(160000) { val v = audio[it % audio.size].toInt(); out.write(v); out.write(v shr 8) }
                    }
                    val long = AsrAudio(sample, "wav", 10000, separateSpeakers=false, pcmFile=pcm)
                    connection.recognize(long, LocalBackend.Npu) {}
                    val second = requireNotNull(connection.lastMetrics)
                    check(second.pid == first.pid && second.modelLoads == first.modelLoads)
                    check(second.shortChunks == 0 && second.shortRetries == 0 && second.samples == 160000L)
                } finally { pcm.delete() }
            }
        } finally { sample.delete() }
        Unit
    }
}
