package app.resound.transcribe

import android.os.BatteryManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import app.resound.transcribe.local.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Test

/** 验证包直连 :local_asr，禁止 CPU 兜底掩盖失败。仅使用本地公开评测集。 */
class QnnShortDeviceTest {
    @Test fun compare() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.resound.validation" && app.resound.BuildConfig.QNN_SHORT)
        val base = LocalModels.npu
        val short = requireNotNull(ShortSpeech.forTrial(context, LocalModels.soc(), base))
        val dir = LocalModels.directory(context, base)
        val mode = InstrumentationRegistry.getArguments().getString("mode") ?: "auto"
        if (mode == "install") {
            check(LocalModels.hash(File(dir, base.modelName)) == base.modelHash)
            ModelVerification.record(dir, base)
            val at = SystemClock.elapsedRealtime()
            short.install(context, base)
            val ms = SystemClock.elapsedRealtime() - at
            check(short.ready(dir, base))
            check(LocalModels.hash(File(dir,short.spec(base).modelName)) == short.spec(base).modelHash)
            File(context.filesDir,"installed").writeText(ms.toString())
            return@runBlocking
        }
        check(short.ready(dir, base))
        val root = if (mode.startsWith("pcmHold")) File(context.filesDir,"holdout") else context.filesDir
        val corpus = File(root,"corpus")
        val all = requireNotNull(corpus.listFiles()).filter { it.extension == "ogg" }.sortedBy { it.name }
        check(all.isNotEmpty())
        val mixed = all.take(8).zip(all.takeLast(8)).flatMap { listOf(it.first,it.second) }
        val inputs = when (mode) {
            "pcm", "pcm30" -> all.take(100)
            "mixed", "mixed30" -> mixed
            "cold", "cold30", "recover" -> all.take(1)
            else -> all
        }
        val connection = LocalAsrConnection.get(context)
        connection.baselineOnly = mode.endsWith("30")
        val report = File(context.filesDir,"bench.tsv")
        val battery = context.getSystemService(BatteryManager::class.java)
        val energy = File(context.filesDir,"battery.tsv")
        fun batteryLine() = listOf(SystemClock.elapsedRealtime(),battery.isCharging,
            battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER),
            battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)).joinToString("\t")
        if (mode.startsWith("pcm")) for (file in inputs) {
            val name = "asr-shared-${file.name}.pcm"
            File(root,"pcm/$name").copyTo(File(context.cacheDir,name), overwrite=true)
        }
        val measurements = mutableListOf(batteryLine())
        report.bufferedWriter().use { out ->
            for (file in inputs) {
                val pcm = if (mode.startsWith("pcm")) File(context.cacheDir,"asr-shared-${file.name}.pcm") else null
                val start = SystemClock.elapsedRealtimeNanos()
                val result = connection.recognize(AsrAudio(file,"ogg",30000,separateSpeakers=false,pcmFile=pcm),LocalBackend.Npu) {}
                val us = (SystemClock.elapsedRealtimeNanos() - start) / 1000
                val m = requireNotNull(connection.lastMetrics)
                check(m.chunks == 1 && m.shortRetries == 0)
                check(m.shortChunks == if (mode != "recover" && !connection.baselineOnly && short.fits(m.samples.toInt())) 1 else 0)
                val text = result.sentences.joinToString("") { it.text }.replace(Regex("\\s"),"")
                out.appendLine(listOf(file.name,m.samples,m.pid,m.shortChunks,m.modelLoads,m.loadMs,m.inferMs,us,m.cpuMs,text).joinToString("\t"))
                out.flush()
                measurements.add(batteryLine())
            }
        }
        energy.writeText(measurements.joinToString("\n"))
        Unit
    }
}
