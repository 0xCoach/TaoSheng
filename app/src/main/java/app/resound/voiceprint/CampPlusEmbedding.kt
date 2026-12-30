package app.resound.voiceprint

import android.content.Context
import app.resound.diagnostics.FailureNotes
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

fun interface SpeakerEmbedding {
    fun compute(pcm: ShortArray): FloatArray
}

/** 复用项目的 ONNX Runtime，不新增原生 .so；每轮资源在 use/finally 中释放。 */
class CampPlusEmbedding(context: Context) : SpeakerEmbedding, AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val session = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(VoiceprintThreads.count)
        options.setInterOpNumThreads(1)
        options.addConfigEntry("session.intra_op.allow_spinning", "0")
        // 和分人共用已校验的文件，避免每次构造会话都在堆上展开整个模型。
        val file = try {
            CampPlusModel.file(context.cacheDir) { context.assets.open(CampPlusModel.ASSET) }
        } catch (e: IOException) {
            // 缓存空间不足时，声纹仍可按原来的资产加载方式运行。
            FailureNotes.record("voiceprint/模型缓存不可写", e)
            null
        }
        if (file != null) env.createSession(file.path, options)
        else env.createSession(context.assets.open(CampPlusModel.ASSET).use { it.readBytes() }, options)
    }
    private val fbank = KaldiFbank()
    override fun compute(pcm: ShortArray): FloatArray {
        require(pcm.size >= VoiceprintAudio.MIN_SAMPLES) { "有效人声不足 1.5 秒" }
        val frames = fbank.compute(pcm)
        val flat = ByteBuffer.allocateDirect(frames.size * 80 * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (frame in frames) flat.put(frame)
        flat.rewind()
        OnnxTensor.createTensor(env, flat, longArrayOf(1, frames.size.toLong(), 80)).use { input ->
            session.run(mapOf("x" to input)).use { outputs ->
                val buffer = (outputs[0] as OnnxTensor).floatBuffer
                check(buffer.remaining() == 192)
                return VoiceprintMath.unit(FloatArray(192).also { buffer.get(it) })
            }
        }
    }
    override fun close() = session.close()
}

/** 独立声纹提取和多窗分人采用相同的线程上限。 */
internal object VoiceprintThreads {
    val count = DiarizationPolicy.threads(Runtime.getRuntime().availableProcessors())
}
