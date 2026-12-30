package app.resound.envsound

import android.content.Context
import androidx.annotation.Keep
import java.io.DataInputStream
import java.security.DigestInputStream
import java.security.MessageDigest

/** 一个批次持有一个会话。锁覆盖整个 JNI 调用，关闭不与推理交错。 */
@Keep
internal class TinyEngine(context: Context) : TinySession {
    private var handle: Long

    init {
        System.loadLibrary("taosheng_tiny")
        check(modelDigest() == SHA256) { "环境音模型与校准参数版本不符" }
        val bytes = ByteArray(SIZE)
        check(readVerified(context, bytes)) { "环境音模型损坏" }
        handle = openNative(bytes)
        check(handle != 0L) { "环境音模型初始化失败" }
    }

    @Synchronized
    override fun infer(pcm: ShortArray, offset: Int, count: Int, full: Boolean): FloatArray {
        require(count in 1..288000 && offset >= 0 && offset <= pcm.size - count)
        check(handle != 0L) { "环境音会话已关闭" }
        return inferNative(handle, pcm, offset, count, full)
    }

    @Synchronized
    override fun close() {
        if (handle != 0L) {
            closeNative(handle)
            handle = 0L
        }
    }

    private external fun modelDigest(): String
    private external fun openNative(model: ByteArray): Long
    private external fun inferNative(handle: Long, pcm: ShortArray, offset: Int, count: Int, full: Boolean): FloatArray
    private external fun closeNative(handle: Long)

    companion object {
        private const val PATH = "taosheng-tiny/taosheng-scene.onnx"
        private const val SIZE = 1_889_775
        private const val SHA256 = "258d37ee3e371110a624babffc1daceaba40a8f79dc923b18eac52331e42dea1"

        /** 只读资产，既不初始化原生库，也不持有模型副本。 */
        fun verify(context: Context): Boolean = try {
            readVerified(context, null)
        } catch (_: java.io.IOException) {
            false
        }

        private fun readVerified(context: Context, target: ByteArray?): Boolean {
            val digest = MessageDigest.getInstance("SHA-256")
            DataInputStream(DigestInputStream(context.assets.open(PATH), digest)).use { input ->
                if (target != null) {
                    input.readFully(target)
                } else {
                    val scratch = ByteArray(32768)
                    var left = SIZE
                    while (left > 0) {
                        val count = minOf(left, scratch.size)
                        input.readFully(scratch, 0, count)
                        left -= count
                    }
                }
                if (input.read() != -1) return false
            }
            return digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') } == SHA256
        }
    }
}
