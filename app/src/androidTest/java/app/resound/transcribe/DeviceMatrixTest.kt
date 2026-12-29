package app.resound.transcribe

import android.app.ActivityManager
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import app.resound.AppGraph
import app.resound.transcribe.local.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test

/** 仅验证包。用一致的 PCM 和原始分块对照单图或串行 CPU，按实际完成的后端记录。 */
class DeviceMatrixTest {
    @Test fun offline() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(ctx.packageName == "app.resound.validation" && LocalModels.bundled)
        val args = InstrumentationRegistry.getArguments()
        val mode = args.getString("mode", "auto")
        require(mode in listOf("base", "auto", "cpu"))
        val run = args.getString("run", "sample")
        require(run.matches(Regex("[a-zA-Z0-9_-]{1,40}")))
        val dir = File(ctx.filesDir, "matrix-$run")
        val inputs = dir.listFiles().orEmpty().filter { it.extension == "pcm" }.sortedBy { it.name }
        check(inputs.isNotEmpty() || run == "sample")
        val sample = ctx.assets.open("asr-test.wav").use { it.readBytes() }
        check(sample.size == 96044 && String(sample, 36, 4, Charsets.US_ASCII) == "data")
        val settings = AppGraph.transcribeSettings as AndroidTranscribeSettings
        val initialBackend = settings.backend.value
        val initialChanged = settings.onChanged
        val provider = LocalAsrProvider(ctx, settings)
        val conn = LocalAsrConnection.get(ctx)
        val savedBase = conn.baselineOnly
        val battery = ctx.getSystemService(BatteryManager::class.java)
        val power = ctx.getSystemService(PowerManager::class.java)
        val manager = ctx.getSystemService(ActivityManager::class.java)
        val powerTest = args.getString("power") == "true"
        fun powerReading(): JSONObject {
            val state = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val plugged = state?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1
            val uah = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
            return JSONObject().put("ms", SystemClock.elapsedRealtime()).put("plugged", plugged)
                .put("charging", battery.isCharging).put("uah", uah)
                .put("tempTenths", state?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1))
        }
        val begin = SystemClock.elapsedRealtime()
        val qnn = LocalModels.npuSupported() && mode != "cpu"
        BundledAsr.install(ctx, LocalModels.cpu)
        if (qnn) BundledAsr.install(ctx, if (mode == "base") LocalModels.singleNpu else LocalModels.npu)
        // 基准与自动模式都要能走正常的提供方入口。
        if (mode == "base" && qnn && LocalModels.npu != LocalModels.singleNpu)
            BundledAsr.install(ctx, LocalModels.npu)
        if (mode == "auto" && qnn && LocalModels.npu == LocalModels.singleNpu) {
            val base = LocalModels.npu
            val short = requireNotNull(ShortSpeech.forTrial(ctx, LocalModels.soc(), base))
            val folder = LocalModels.directory(ctx, base)
            if (!short.ready(folder, base)) short.install(ctx, base)
            check(LocalModels.hash(File(folder, short.spec(base).modelName)) == short.spec(base).modelHash)
        }
        val prepare = SystemClock.elapsedRealtime() - begin
        val tmp = File.createTempFile("asr-shared-matrix-", ".pcm", ctx.cacheDir)
        try {
            settings.onChanged = {}
            settings.setBackend(if (mode == "cpu") LocalBackend.Cpu else LocalBackend.Npu)
            conn.baselineOnly = mode != "auto"
            val report = File(ctx.filesDir, "matrix-$run-$mode.jsonl")
            report.bufferedWriter().use { out ->
                val meta = JSONObject().put("brand", Build.BRAND).put("model", Build.MODEL)
                    .put("api", Build.VERSION.SDK_INT).put("soc", LocalModels.soc())
                    .put("cores", Runtime.getRuntime().availableProcessors()).put("mode", mode)
                    .put("prepareMs", prepare).put("supportedQnn", LocalModels.npuSupported())
                    .put("kirinCandidate", KirinRecognizer.candidate)
                if (powerTest) meta.put("start", powerReading())
                out.appendLine(meta.toString())
                inst.sendStatus(0, Bundle().apply { putString("device", meta.toString()) })
                for (i in 0 until (if (inputs.isEmpty()) 3 else inputs.size)) {
                    if (inputs.isEmpty()) tmp.outputStream().use { stream ->
                        repeat(if (i == 2) 4 else 1) { stream.write(sample, 44, 96000) }
                    } else inputs[i].copyTo(tmp, overwrite = true)
                    check(tmp.length() > 0 && tmp.length() % 2L == 0L)
                    val audio = AsrAudio(tmp, "pcm", tmp.length()/32, separateSpeakers = false, pcmFile = tmp)
                    val start = SystemClock.elapsedRealtimeNanos()
                    val result = provider.recognize(audio, "local-model") { error("不能上传音频") }
                    val us = (SystemClock.elapsedRealtimeNanos() - start) / 1000
                    val m = requireNotNull(conn.lastMetrics)
                    check(m.samples * 2 == tmp.length() && m.chunks > 0 && m.finalLanes in 1..m.cpuLanes)
                    val text = result.sentences.joinToString("") { it.text }.replace(Regex("\\s"), "")
                    if (inputs.isEmpty()) check(text.contains("工作记录"))
                    val backend = when {
                        m.htpShort + m.htpLong >= m.chunks && m.qnnSingle == 0 -> "QNN-HTP"
                        m.qnnSingle == m.chunks -> "sherpa-qnn"
                        m.kirinChunks == m.chunks -> "HiAI"
                        m.cpuThreads > 0 && m.kirinChunks + m.qnnSingle + m.htpLong + m.htpShort == 0 -> "CPU"
                        else -> "mixed-or-resumed"
                    }
                    val identity = listOf(result.durationMillis, result.sentences, m.detectedLanguages).toString()
                    val row = JSONObject().put("id", inputs.getOrNull(i)?.name ?: "sample$i")
                        .put("samples", m.samples).put("chunks", m.chunks).put("backend", backend)
                        .put("short", m.shortChunks).put("htpShort", m.htpShort).put("htpLong", m.htpLong).put("single", m.qnnSingle)
                        .put("kirin", m.kirinChunks).put("retries", m.shortRetries).put("resumed", m.resumedChunks)
                        .put("lanes", m.cpuLanes).put("finalLanes", m.finalLanes).put("threads", m.cpuThreads)
                        .put("pid", m.pid).put("loads", m.modelLoads).put("loadMs", m.loadMs)
                        .put("inferMs", m.inferMs).put("us", us).put("cpuMs", m.cpuMs)
                        .put("charging", battery.isCharging).put("thermal", power.currentThermalStatus)
                        .put("digest", LocalResumeFiles.hash(identity.toByteArray()))
                    if (powerTest) row.put("power", powerReading())
                    if (i == 0 || i == inputs.lastIndex) {
                        val pss = manager.getProcessMemoryInfo(intArrayOf(m.pid)).firstOrNull()?.totalPss
                        row.put("pssKiB", pss)
                    }
                    // 状态流只输出无原文的抽样信息，公开评测语料的转写仅写在验证包私有目录。
                    if (inputs.isEmpty()) inst.sendStatus(0, Bundle().apply { putString("measurement", row.toString()) })
                    out.appendLine(row.put("text", text).toString())
                    out.flush()
                }
            }
        } finally {
            tmp.delete()
            conn.baselineOnly = savedBase
            settings.setBackend(initialBackend)
            settings.onChanged = initialChanged
        }
    }
}
