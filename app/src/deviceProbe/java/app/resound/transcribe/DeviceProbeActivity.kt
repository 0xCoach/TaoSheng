package app.resound.transcribe

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.resound.AppGraph
import app.resound.transcribe.local.*
import app.resound.ui.theme.ResoundTheme
import java.io.File
import kotlinx.coroutines.*

/** 自测包只装配本机转写设置，跳过与离线测试无关的启动任务。 */
class DeviceProbeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (getProcessName() == packageName) AppGraph.transcribeSettings = AndroidTranscribeSettings(this)
    }
}

/** 独立验证包。只响应用户点击，固定使用内置样本，不读取 Intent 或个人录音。 */
class DeviceProbeActivity : ComponentActivity() {
    private val probe by viewModels<DeviceProbe>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            ResoundTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("涛声转写自测", style = MaterialTheme.typography.headlineSmall)
                        Text("${Build.BRAND}  ${Build.MODEL}\n${LocalModels.soc().ifBlank { "芯片未知" }}  ·  Android ${Build.VERSION.RELEASE}")
                        Text("用内置语音测试短句和长句。无需联网或麦克风，首次运行会在本机准备模型。")
                        Button(onClick = { probe.start(applicationContext) }, enabled = !probe.busy,
                            modifier = Modifier.fillMaxWidth()) {
                            Text(if (probe.busy) "正在测试…" else if (probe.rows.isEmpty()) "开始离线自测" else "重新测试")
                        }
                        Text(probe.status, style = MaterialTheme.typography.titleMedium)
                        for (row in probe.rows) {
                            HorizontalDivider()
                            Text(row, style = MaterialTheme.typography.bodyMedium)
                        }
                        Text("用时包含应用内处理。12 秒样本由短句重复组成，只检查选路。QNN 和 HiAI 接口记录还需结合驱动日志确认。",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

internal class DeviceProbe : ViewModel() {
    var busy by mutableStateOf(false)
        private set
    var status by mutableStateOf("等待测试")
        private set
    val rows = mutableStateListOf<String>()

    fun start(ctx: Context) {
        if (busy) return
        busy = true
        rows.clear()
        status = "正在准备内置模型"
        viewModelScope.launch {
            try {
                val conn = LocalAsrConnection.get(ctx)
                withContext(Dispatchers.IO) { probe(ctx, conn) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status = "测试未完成 · " + e.javaClass.simpleName
            } finally {
                busy = false
            }
        }
    }

    private suspend fun probe(ctx: Context, conn: LocalAsrConnection) {
        check(ctx.packageName == "app.resound.validation" && LocalModels.bundled)
        val wav = ctx.assets.open("asr-test.wav").use { it.readBytes() }
        check(wav.size == 96044 && String(wav, 36, 4, Charsets.US_ASCII) == "data")
        val before = SystemClock.elapsedRealtime()
        BundledAsr.install(ctx, LocalModels.cpu)
        if (LocalModels.npuSupported()) {
            val spec = LocalModels.npu
            BundledAsr.install(ctx, spec)
            if (spec == LocalModels.singleNpu) {
                val short = requireNotNull(ShortSpeech.forTrial(ctx, LocalModels.soc(), spec))
                if (!short.ready(LocalModels.directory(ctx, spec), spec)) short.install(ctx, spec)
            }
        }
        val prepare = SystemClock.elapsedRealtime() - before
        val settings = AppGraph.transcribeSettings as AndroidTranscribeSettings
        val original = settings.backend.value
        val callback = settings.onChanged
        val provider = LocalAsrProvider(ctx, settings)
        val tmp = File.createTempFile("asr-shared-probe-", ".pcm", ctx.cacheDir)
        var passed = 0
        try {
            settings.onChanged = {}
            settings.setBackend(LocalBackend.Npu)
            for ((index, repeatCount) in listOf(1, 1, 4, 4).withIndex()) {
                withContext(Dispatchers.Main) { status = "正在识别 · ${index + 1} / 4" }
                tmp.outputStream().use { out -> repeat(repeatCount) { out.write(wav, 44, 96000) } }
                val audio = AsrAudio(tmp, "pcm", tmp.length()/32, separateSpeakers = false, pcmFile = tmp)
                val start = SystemClock.elapsedRealtime()
                val result = provider.recognize(audio, "local-model") { error("仅允许离线识别") }
                val ms = SystemClock.elapsedRealtime() - start
                val m = requireNotNull(conn.lastMetrics)
                check(m.samples * 2 == tmp.length() && m.chunks > 0)
                val path = when {
                    m.resumedChunks > 0 -> "断点恢复"
                    m.htpShort == m.chunks -> "HTP 短图"
                    m.htpLong == m.chunks -> "HTP 长图"
                    m.qnnSingle == m.chunks -> if (m.shortChunks > 0) "QNN 短图" else "QNN 长图"
                    m.kirinChunks == m.chunks -> if (m.shortChunks > 0) "HiAI 短图" else "HiAI 长图"
                    m.htpShort + m.htpLong + m.qnnSingle + m.kirinChunks == 0 && m.cpuThreads > 0 -> "CPU · ${m.cpuThreads} 线程"
                    else -> "混合后端"
                }
                val ok = result.sentences.joinToString("") { it.text }.contains("工作记录")
                if (ok) passed++
                val label = if (ok) "关键词命中" else "未命中"
                val row = "${repeatCount * 3} 秒  ·  $path  ·  $ms 毫秒\n$label  ·  推理 ${m.inferMs} 毫秒  ·  重试 ${m.shortRetries}"
                withContext(Dispatchers.Main) { rows.add(row) }
            }
            withContext(Dispatchers.Main) { status = "命中 $passed / 4  ·  准备模型 $prepare 毫秒" }
        } finally {
            tmp.delete()
            try { settings.setBackend(original) } finally { settings.onChanged = callback }
        }
    }
}
