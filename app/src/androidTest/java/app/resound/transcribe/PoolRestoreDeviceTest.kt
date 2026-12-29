package app.resound.transcribe

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import app.resound.transcribe.local.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test

/** 在 Android 上逐个复原并校验，始终只保留一个临时文件。此检查不代表硬件能执行。 */
class PoolRestoreDeviceTest {
    @Test fun allTargetsMatchOfflineManifest() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.resound.validation" && LocalModels.bundled)
        val manifest = context.assets.open("offline-asr/offline.json").bufferedReader().use {
            JSONObject(it.readText())
        }
        val targets = manifest.getJSONObject("targets")
        check(targets.length() == 13 && manifest.getInt("revision") == 20240717)
        BundledAsr.install(context, LocalModels.cpu)
        val tmp = File.createTempFile("pool-restore", ".bin", context.cacheDir)
        try {
            File(context.filesDir, "pool-restore.tsv").bufferedWriter().use { report ->
                for (model in NpuModels.all) {
                    val base = model.spec()
                    val graphs = if (model.soc == "SM8650") listOf(0, 8, 30) else listOf(8, 30)
                    for (seconds in graphs) {
                        val key = "${model.soc}-$seconds"
                        val entry = targets.getJSONObject(key)
                        val spec = base.copy(modelBytes = entry.getLong("bytes"), modelHash = entry.getString("sha256"))
                        if (seconds == 8) {
                            val short = requireNotNull(ShortSpeech.forTrial(context, model.soc, base))
                            val expected = short.spec(base)
                            check(expected.modelHash == spec.modelHash && expected.modelBytes == spec.modelBytes)
                            check(short.fits(111759) && !short.fits(111760))
                        }
                        if (seconds == 30) check(spec == base)
                        if (seconds == 0) check(spec.modelHash == QnnPool.DUAL_HASH)
                        val start = SystemClock.elapsedRealtime()
                        BundledAsr.graph(context, tmp, spec, seconds, model.soc)
                        val ms = SystemClock.elapsedRealtime() - start
                        check(tmp.length() == spec.modelBytes && LocalModels.hash(tmp) == spec.modelHash)
                        report.appendLine("$key\t${tmp.length()}\t$ms")
                        report.flush()
                        check(tmp.delete())
                    }
                }
                val kirin = manifest.getJSONObject("kirin")
                context.assets.open("offline-asr/sensevoice.q8").use { src ->
                    tmp.outputStream().use { src.copyTo(it) }
                }
                check(tmp.length() == kirin.getLong("bytes") && LocalModels.hash(tmp) == kirin.getString("sha256"))
                report.appendLine("kirin\t${tmp.length()}\t-")
                Unit
            }
        } finally { tmp.delete() }
    }
}
