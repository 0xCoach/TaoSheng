package app.resound.transcribe.local

import android.content.Context
import app.resound.BuildConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult
import java.io.File

internal val candidateFactory: CandidateFactory = VoxFactory

internal object VoxFactory : CandidateFactory {
    const val CPU = "zh28-w8-cpu-v1"
    const val FAST_CPU = "zh28-w8-dot-v1"
    const val HTP = "zh28-fp16-v75-v3"
    private const val GRAPH = "encoder-v75.bin"
    private const val GRAPH_HASH = "f98210d44822a60c177c3b4fd96c2fba3a48221eb557606066c4530d496284fc"
    private val files = mapOf(
        "encoder.mnn" to "00b52ca53cb936316bc7ae6f962f6f894383b3d7979df007ad25b5fc4c575479",
        "decoder.mnn" to "c7cea366ab231d99e1f0803cecaee563496b75114f5d35ef564d943131671678",
        "joiner.mnn" to "0dd6906c8be083148683a46ad07930a0ae55910d04c072358627c739509f19b1",
        "tokens.txt" to "f1bb5cff96ac160fbe823b2d55875d8c4f412103a5213ea8731546a2e95724a3"
    )

    // 已支持 NPU 的机型即使本次临时退回 CPU，也保留原识别器。
    fun automatic(language: LocalAsrLanguage, npuSupported: Boolean, kirin: Boolean): String? =
        FAST_CPU.takeIf { language == LocalAsrLanguage.Chinese && !npuSupported && !kirin }

    override fun select(language: LocalAsrLanguage, requested: String?): String? = when {
        BuildConfig.VOX_CPU -> automatic(language, LocalModels.npuSupported(), KirinRecognizer.candidate)
        !BuildConfig.DEBUG -> null
        language != LocalAsrLanguage.Chinese && language != LocalAsrLanguage.Auto -> null
        requested == CPU || requested == HTP -> requested
        else -> null
    }

    fun install(context: Context, useHtp: Boolean = false): File {
        check(BuildConfig.VOX_CPU || (BuildConfig.DEBUG && context.packageName == "app.resound.validation.vox"))
        check(!useHtp || !BuildConfig.VOX_CPU)
        if (useHtp) check(NpuModels.normalize(LocalModels.soc()) == "SM8650")
        val dir = File(context.noBackupFilesDir,"vox-w8-v1")
        check(dir.isDirectory || dir.mkdirs())
        val assets = if (useHtp) files + (GRAPH to GRAPH_HASH) else files
        for ((name, digest) in assets) {
            val target = File(dir,name)
            if (target.isFile && LocalModels.hash(target) == digest) continue
            val temp = File.createTempFile("new-", ".part", dir)
            try {
                context.assets.open("vox-asr/$name").use { src ->
                    temp.outputStream().use { dst -> src.copyTo(dst, 65536) }
                }
                check(LocalModels.hash(temp) == digest && temp.renameTo(target))
            } finally { temp.delete() }
        }
        return dir
    }

    override fun open(context: Context, key: String): AsrCandidate {
        if (BuildConfig.VOX_CPU) {
            require(key == FAST_CPU)
            // 在独立识别进程中判断 CPU 能力。旧芯片不解包、不运行点积指令。
            check(VoxNative.supportsFastCpu())
        } else require(BuildConfig.DEBUG && (key == CPU || key == HTP))
        val useHtp = key == HTP
        val dir = install(context, useHtp)
        if (useHtp) OfflineRecognizer.prependAdspLibraryPath(context.applicationInfo.nativeLibraryDir)
        return VoxRecognizer(dir, useHtp)
    }
}

internal object VoxNative {
    init { System.loadLibrary("taosheng_vox") }
    external fun supportsFastCpu(): Boolean
    external fun open(path: String, useHtp: Boolean): Long
    external fun decode(handle: Long, samples: FloatArray): ByteArray
    external fun close(handle: Long)
}

private class VoxRecognizer(dir: File, private val useHtp: Boolean) : AsrCandidate {
    private var handle = VoxNative.open(dir.absolutePath, useHtp).also { check(it != 0L) }
    override var acceleratorRuns = 0
        private set
    override fun decode(samples: FloatArray): OfflineRecognizerResult {
        check(handle != 0L)
        val value = VoxTokens.unpack(VoxNative.decode(handle,samples),samples.size)
        check((value.acceleratorRuns > 0) == useHtp)
        acceleratorRuns = value.acceleratorRuns
        return OfflineRecognizerResult(value.text,value.tokens,value.times,"<|zh|>","","",floatArrayOf())
    }
    override fun close() {
        if (handle != 0L) VoxNative.close(handle)
        handle = 0L
    }
}
