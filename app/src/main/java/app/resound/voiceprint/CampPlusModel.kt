package app.resound.voiceprint

import app.resound.transcribe.local.LocalModels
import java.io.File
import java.io.IOException
import java.io.InputStream

/** 原生分人引擎需要文件路径。只缓存包内模型，缓存被回收或损坏时从资产重建。 */
internal object CampPlusModel {
    const val ASSET = "voiceprint/campplus.onnx"
    private const val SHA256 = "f682b514c05d947ee3fa91cd6ec6c5c7543479a128373fa29b1faedccd21fd11"

    fun file(cacheDir: File, open: () -> InputStream): File {
        val target = File(cacheDir, "speaker-campplus.onnx")
        try {
            if (target.isFile && LocalModels.hash(target) == SHA256) return target
        } catch (_: IOException) {
            // 系统可能在检查和打开缓存之间回收文件。
        }
        // 不同进程使用独立临时文件，校验完成后再原子替换，避免读取半份模型。
        val temp = File.createTempFile("speaker-campplus-", ".part", cacheDir)
        try {
            open().use { input -> temp.outputStream().use { input.copyTo(it, 128 * 1024) } }
            check(LocalModels.hash(temp) == SHA256) { "声纹模型校验失败" }
            if (!temp.renameTo(target)) throw IOException("声纹模型缓存失败")
            return target
        } finally {
            temp.delete()
        }
    }
}
