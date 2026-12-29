package app.resound.transcribe.local

import android.content.Context
import app.resound.BuildConfig
import kotlinx.coroutines.*
import java.io.File
import org.json.JSONObject

/** sherpa-onnx 1.13.8 SenseVoice：16 kHz、25 ms 窗、10 ms 步长、snip_edges、LFR 步长 6。 */
internal fun senseVoiceFrames(samples: Int): Int =
    if (samples < 400) 0 else (1 + (samples - 400) / 160 + 5) / 6

// 保留至少一秒上下文（每个 LFR 帧 60 ms），避免紧贴短图上限的语音丢字。
internal class ShortSpeech private constructor(
    private val bytes: Long, private val hash: String, val delta: ModelDelta? = null
) {
    fun fits(samples: Int) = senseVoiceFrames(samples) in 1..ShortPause.MAX_FRAMES
    fun spec(base: ModelSpec) = base.copy(
        id = "${base.id}-133", modelName = "short-133.bin", modelBytes = bytes, modelHash = hash
    )

    // 同目录共用原词表。基础模型重新安装、删除时短模型也会一起失效。
    fun ready(dir: File, base: ModelSpec): Boolean {
        val file = File(dir, spec(base).modelName)
        val mark = File(dir, file.name + ".verified")
        return file.length() == bytes && mark.length() in 1..256 &&
            mark.readText() == stamp(dir, file, base)
    }

    private fun stamp(dir: File, file: File, base: ModelSpec) =
        "$hash:${file.lastModified()}:${File(dir,base.modelName).lastModified()}:${File(dir,"tokens.txt").lastModified()}"

    fun install(context: Context, base: ModelSpec) {
        val dir = LocalModels.directory(context, base)
        val file = File(dir, spec(base).modelName)
        require(ModelVerification.ensure(dir, base))
        require(LocalModels.hash(File(dir, "tokens.txt")) == BundledAsr.TOKENS)
        if (LocalModels.bundled) {
            BundledAsr.graph(context, file, spec(base), 8, LocalModels.soc())
        } else {
            val patch = requireNotNull(delta)
            context.assets.open("sm${patch.chip}-8.qdelta").use { patch.install(File(dir, base.modelName), file, it) }
        }
        val temp = File(dir, file.name + ".stamp")
        temp.writeText(stamp(dir, file, base))
        check(temp.renameTo(File(dir, file.name + ".verified")))
    }

    companion object {
        fun forDevice(soc: String, base: ModelSpec): ShortSpeech? {
            val npu = NpuModels.forSoc(soc) ?: return null
            if (base.modelHash != npu.modelHash || base.modelBytes != npu.modelBytes) return null
            if (npu.soc != "SM8650") return null
            val delta = ModelDelta(8650, 20240717, 8, 500, 133, npu.modelBytes, npu.modelHash, 253992960,
                "8e84e94b4e4731f1293b2e5b79513fd1619062133de441456a7b6d6d8a14f30f",
                2861648, "902c0a10c433b2ed760f3a8409e4833a57c176bc86279a678935606a54cac6f5")
            return ShortSpeech(delta.bytes, delta.hash, delta)
        }

        /** 其余芯片仅在独立验证包中试用。清单来自签名 APK，复原时再核对固定的池摘要和目标。 */
        fun forTrial(context: Context, soc: String, base: ModelSpec): ShortSpeech? {
            forDevice(soc, base)?.let { return it }
            if (!BuildConfig.DEBUG || !LocalModels.bundled || context.packageName != "app.resound.validation") return null
            val npu = NpuModels.forSoc(soc) ?: return null
            if (base != npu.spec()) return null
            val manifest = context.assets.open("offline-asr/offline.json").bufferedReader().use { JSONObject(it.readText()) }
            require(manifest.getString("format") == "TSWPOOL2" && manifest.getInt("revision") == 20240717 &&
                manifest.getInt("bits") == 8 && manifest.getString("tokens.txt") == BundledAsr.TOKENS)
            val targets = manifest.getJSONObject("targets")
            val long = targets.getJSONObject("${npu.soc}-30")
            require(long.getString("sha256") == base.modelHash && long.getLong("bytes") == base.modelBytes)
            val short = targets.getJSONObject("${npu.soc}-8")
            require(short.getInt("frames") == 133)
            return ShortSpeech(short.getLong("bytes"), short.getString("sha256"))
        }
    }
}

/** 单消费者服务持有。首次缺少短模型时后台安装，本块直接交给原模型。 */
internal class ShortSpeechSession(private val context: Context, private val scope: CoroutineScope) {
    private var attempted = false
    private var installing: Job? = null
    var failed = false
    private val profile by lazy { ShortSpeech.forTrial(context, LocalModels.soc(), LocalModels.npu) }

    fun select(base: ModelSpec, samples: Int): ModelSpec? {
        if (failed || !BuildConfig.QNN_SHORT || installing?.isActive == true ||
            senseVoiceFrames(samples) !in 1..ShortPause.MAX_FRAMES) return null
        val short = profile ?: return null
        val dir = LocalModels.directory(context, base)
        if (short.ready(dir, base)) return short.spec(base)
        if (!attempted) {
            attempted = true
            installing = scope.launch(Dispatchers.IO) {
                try { short.install(context, base) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { android.util.Log.w("ShortSpeech", "install: ${e.javaClass.simpleName}") }
            }
        }
        return null
    }
}

internal suspend fun <T> tryShortOrBase(
    short: suspend () -> T, disable: (Throwable) -> Unit, base: suspend () -> T
): T {
    try { return short() }
    catch (e: CancellationException) { throw e }
    catch (e: Exception) { disable(e) }
    catch (e: LinkageError) { disable(e) }
    currentCoroutineContext().ensureActive()
    return base()
}
