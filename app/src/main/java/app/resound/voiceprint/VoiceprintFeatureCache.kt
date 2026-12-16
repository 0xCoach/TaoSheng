package app.resound.voiceprint

import app.resound.diagnostics.FailureNotes

import android.util.AtomicFile
import app.resound.data.SegmentEntity
import app.resound.data.TranscriptLineEntity
import java.io.*
import java.security.MessageDigest

/** 样本之外的可重建缓存；不增表。按文件同步读取，提交前由调用方核对快照。 */
internal class VoiceprintFeatureCache(private val directory: File?) {
    data class Feature(val vector: FloatArray?, val durationMillis: Long)
    private val memory = mutableMapOf<String, Feature>() // 仅供内存数据库使用。

    fun key(segment: SegmentEntity, lines: List<TranscriptLineEntity>): String {
        val identity = buildString {
            append("campplus-v1|").append(segment.id).append('|').append(segment.path)
            append('|').append(segment.startAt).append('|').append(segment.endAt)
            lines.forEach { append('|').append(it.id).append(':').append(it.startAt).append(':')
                .append(it.endAt).append(':').append(VoiceprintAudio.groupKey(it)) }
        }
        return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun windowKey(segment: SegmentEntity, lines: List<TranscriptLineEntity>, window: WindowedVoiceprint.Window): String =
        windowKey(key(segment, lines), window)

    fun windowKey(key: String, window: WindowedVoiceprint.Window) = "w2-$key-${window.start}-${window.end}"

    @Synchronized fun read(key: String): Feature? {
        if (directory == null) return memory[key]
        return try {
            DataInputStream(AtomicFile(File(directory, key)).openRead()).use { input ->
                require(input.readInt() == 1)
                val duration = input.readLong().also { require(it >= 0) }
                val vector = if (input.readBoolean()) FloatArray(192) { input.readFloat() } else null
                if (vector != null) VoiceprintMath.unit(vector)
                require(input.read() == -1)
                Feature(vector, duration)
            }
        } catch (_: java.io.FileNotFoundException) {
            // 卡 210：缓存里还没有是正常情况，不记成错误（原先每次都记，把 200 条失败记录占满）
            null
        } catch (caught: IOException) {
            FailureNotes.record("voiceprint/VoiceprintFeatureCache.kt:39", caught)
            null } catch (caught: IllegalArgumentException) {
            FailureNotes.record("voiceprint/VoiceprintFeatureCache.kt:39", caught)
            null }
    }

    @Synchronized fun write(key: String, feature: Feature) {
        if (directory == null) { memory[key] = feature; return }
        FeatureChanges.change(directory, key) { writeFile(directory, key, feature) }
    }
    private fun writeFile(directory: File, key: String, feature: Feature) {
        check(directory.isDirectory || directory.mkdirs())
        val file = AtomicFile(File(directory, key))
        val stream = file.startWrite()
        try {
            val output = DataOutputStream(stream)
            output.writeInt(1); output.writeLong(feature.durationMillis)
            output.writeBoolean(feature.vector != null)
            feature.vector?.forEach { output.writeFloat(it) }
            output.flush()
            file.finishWrite(stream)
        } catch (e: Exception) { file.failWrite(stream); throw e }
    }

    @Synchronized fun remove(key: String) {
        memory.remove(key)
        directory?.let { dir -> FeatureChanges.change(dir, key) {
            // AtomicFile 的正常文件与中断写入残留一起清掉。
            for (suffix in SUFFIXES) {
                val file = File(dir, key + suffix)
                check(file.delete() || !file.exists())
            }
        } }
    }

    /** 只列磁盘上存在的；中断写入的残留也算。 */
    fun files(keys: List<String>): List<String> = directory?.let { dir ->
        keys.filter { key -> SUFFIXES.any { File(dir, key + it).exists() } }.map { File(dir, it).path }
    }.orEmpty()

    @Synchronized fun clear() {
        memory.clear()
        directory?.let { dir -> FeatureChanges.change(dir, "clear") {
            dir.listFiles()?.forEach { check(it.delete() || !it.exists()) }
        } }
    }

    companion object {
        const val DIRECTORY = ".voiceprint-features"
        private val SUFFIXES = listOf("", ".bak", ".new")
        /** 清理队列里的特征文件要走 [remove]，让备份知道它已删除。不是特征文件返回 false。 */
        fun removeQueued(file: File): Boolean {
            val directory = file.parentFile?.takeIf { it.name.endsWith(DIRECTORY) } ?: return false
            VoiceprintFeatureCache(directory).remove(file.name)
            return true
        }
    }
}
