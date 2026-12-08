package app.resound.audio

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 官方 v6.2 流式协议：512 新样本 + 64 上下文，state=[2,1,128]。 */
class SileroVad(context: Context, sensitivity: VadSensitivity = VadSensitivity.DEFAULT) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val session = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(1); options.setInterOpNumThreads(1)
        env.createSession(context.assets.open("silero_vad.onnx").use { it.readBytes() }, options)
    }
    private fun floats(size: Int) = ByteBuffer.allocateDirect(size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val inputBuffer = floats(576)
    private val stateBuffer = floats(256)
    private val probabilityBuffer = floats(1)
    private val nextStateBuffer = floats(256)
    private val rateBuffer = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).asLongBuffer().apply { put(0, 16000L) }
    private val tensors = mutableListOf<OnnxTensor>()
    private val inputs: Map<String, OnnxTensor>
    private val outputs: Map<String, OnnxTensor>
    init {
        try {
            fun tensor(buffer: java.nio.FloatBuffer, shape: LongArray) =
                OnnxTensor.createTensor(env, buffer, shape).also { tensors += it }
            val x = tensor(inputBuffer, longArrayOf(1, 576))
            val h = tensor(stateBuffer, longArrayOf(2, 1, 128))
            val sr = OnnxTensor.createTensor(env, rateBuffer, longArrayOf()).also { tensors += it }
            inputs = mapOf("input" to x, "state" to h, "sr" to sr)
            outputs = mapOf(
                "output" to tensor(probabilityBuffer, longArrayOf(1, 1)),
                "stateN" to tensor(nextStateBuffer, longArrayOf(2, 1, 128)),
            )
        } catch (e: Throwable) {
            tensors.forEach { runCatching {
                // 仅释放/清除临时资源；失败不改变已确定的业务结果，可忽略。
                 it.close() } }
            session.close()
            throw e
        }
    }
    private val stream = StreamingVad(sensitivity, ::infer)

    fun reset() = stream.reset()
    /** PCM 为同步借用；当前切段/导入消费者均在返回前完成读取，不保留数组引用。 */
    fun accept(frame: ShortArray, consume: StreamingVad.FrameConsumer) = stream.accept(frame, consume)
    fun finish(consume: StreamingVad.FrameConsumer) = stream.finish(consume)

    private fun infer(input: FloatArray, state: FloatArray): Float {
        inputBuffer.clear(); inputBuffer.put(input); inputBuffer.rewind()
        stateBuffer.clear(); stateBuffer.put(state); stateBuffer.rewind()
        // 显式提供输出张量；Result 不拥有这些张量，输入状态与输出状态也互不别名。
        session.run(inputs, outputs).use {
            nextStateBuffer.clear()
            nextStateBuffer.get(state)
            return probabilityBuffer.get(0)
        }
    }
    override fun close() {
        try { tensors.forEach { it.close() } } finally { session.close() }
    }
}
