package app.resound.transcribe

import android.os.BatteryManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import app.resound.transcribe.local.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Test

/** 独立验证包。同一上下文顺序交替，记录每轮实际执行图数和整机电量计读数。 */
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
        val power = InstrumentationRegistry.getArguments().getString("power") == "true"
        val battery = ctx.getSystemService(BatteryManager::class.java)
        fun reading() = listOf(SystemClock.elapsedRealtime(), battery.isCharging,
            battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)).joinToString("\t")
        val original = connection.allowPause
        val log = File(ctx.filesDir, "pause-energy.tsv")
        val inputs = files.mapIndexed { i, source -> File(ctx.cacheDir, "asr-shared-bench-$i.pcm") }
        var pid: Int? = null
        var pairs = 0
        try {
            for ((i, source) in files.withIndex()) {
                check(source.length() > 0 && source.length() % 2L == 0L)
                source.copyTo(inputs[i], overwrite = true)
            }
            val order = if (power) listOf(false, true, true, false) else listOf(false, true)
            if (power) {
                check(!battery.isCharging)
                // 单独预热，首轮不承担模型加载开销。
                val pcm = inputs.first()
                connection.allowPause = false
                connection.recognize(AsrAudio(pcm, "pcm", pcm.length() / 32, separateSpeakers = false, pcmFile = pcm),
                    LocalBackend.Npu) {}
                pid = requireNotNull(connection.lastMetrics).pid
            }
            log.writeText("")
            File(ctx.filesDir, "pause.tsv").bufferedWriter().use { out ->
                for ((round, flag) in order.withIndex()) {
                    log.appendText("$round\tstart\t${reading()}\n")
                    for ((index, pcm) in inputs.withIndex()) {
                        val enabled = if (power || index % 2 == 0) flag else !flag
                        connection.allowPause = enabled
                        val audio = AsrAudio(pcm, "pcm", pcm.length() / 32, separateSpeakers = false, pcmFile = pcm)
                        val start = SystemClock.elapsedRealtimeNanos()
                        val result = connection.recognize(audio, LocalBackend.Npu) {}
                        val us = (SystemClock.elapsedRealtimeNanos() - start) / 1000
                        val m = requireNotNull(connection.lastMetrics)
                        check(m.samples * 2 == files[index].length() && m.chunks > 0)
                        check(m.htpLong + m.htpShort >= m.chunks)
                        if (m.chunks == 1 && m.shortChunks == 2) {
                            check(enabled && m.htpShort == 2 && m.htpLong == 0)
                            pairs++
                        }
                        if (pid == null) pid = m.pid
                        check(m.pid == pid && m.modelLoads == 1)
                        val text = result.sentences.joinToString("") { it.text }.replace(Regex("\\s"), "")
                        out.appendLine(listOf(files[index].name, enabled, m.samples, m.pid, m.shortChunks,
                            m.shortRetries, m.modelLoads, m.loadMs, m.inferMs, us, m.cpuMs, m.chunks,
                            m.htpShort, m.htpLong, round, text).joinToString("\t"))
                    }
                    out.flush()
                    log.appendText("$round\tend\t${reading()}\n")
                    if (power) check(!battery.isCharging)
                }
            }
            check(pairs > 0) { "请包含至少一段可安全拆成两次短图的语音" }
        } finally {
            inputs.forEach { it.delete() }
            connection.allowPause = original
        }
    }
}
