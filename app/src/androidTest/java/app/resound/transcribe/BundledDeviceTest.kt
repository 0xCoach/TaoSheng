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
        val short = requireNotNull(ShortSpeech.forDevice(LocalModels.soc(), base))
        for (spec in listOf(LocalModels.cpu, LocalModels.speakers, base)) {
            BundledAsr.install(ctx, spec)
            check(LocalModels.ready(ctx, spec))
            val model = File(LocalModels.directory(ctx, spec), spec.modelName)
            check(LocalModels.hash(model) == spec.modelHash)
            val modified = model.lastModified()
            BundledAsr.install(ctx, spec)
            check(model.lastModified() == modified)
        }
        short.install(ctx, base)
        check(short.ready(LocalModels.directory(ctx,base),base))
        val sample = File(ctx.cacheDir,"offline-test.wav")
        try {
            ctx.assets.open("asr-test.wav").use { src -> sample.outputStream().use { src.copyTo(it) } }
            val connection = LocalAsrConnection.get(ctx)
            for (mode in listOf(LocalBackend.Cpu, LocalBackend.Npu)) {
                val result = connection.recognize(AsrAudio(sample,"wav",3000,separateSpeakers=false),mode) {}
                check(result.sentences.joinToString("") { it.text }.contains("工作记录"))
                if (mode == LocalBackend.Npu) check(connection.lastMetrics?.shortChunks == 1)
            }
        } finally { sample.delete() }
        Unit
    }
}
