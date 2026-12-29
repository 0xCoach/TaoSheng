package app.resound.transcribe.local

import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.io.File
import java.security.MessageDigest

/** 服务进程写进度；主进程只在轮次开始清理。状态文件仅由主进程写。 */
internal class LocalResumeFiles(private val directory: File, private val note: (String) -> Unit) {
    private fun file(segment: String, suffix: String) = File(directory, "${hash(segment.toByteArray())}.$suffix")
    private fun owner(segment: String) {
        val id=segment.removePrefix("segment:").toLongOrNull() ?: return
        val marker=file(segment,"id-$id")
        directory.mkdirs()
        if (!marker.exists()) marker.createNewFile()
    }

    /** 旧版不可逆哈希文件首次回落到队列核对；后续根据在途文件的段编号直接查主键。 */
    fun segmentIds(): Set<Long>? {
        val entries=directory.listFiles().orEmpty()
        val active=entries.mapNotNullTo(hashSetOf()) { entry ->
            val name=entry.name.removeSuffix(".tmp")
            name.substringBeforeLast('.').takeIf { name.endsWith(".progress") || name.endsWith(".state") }
        }
        val owners=entries.mapNotNull { f ->
            val id=f.extension.removePrefix("id-").toLongOrNull() ?: return@mapNotNull null
            val digest=f.nameWithoutExtension
            if (digest in active && hash("segment:$id".toByteArray())==digest) digest to id else null
        }.toMap()
        return if (owners.size==active.size) owners.values.toSet() else null
    }
    fun load(segment: String): LocalResumeProgress? = read(file(segment, "progress"))?.let {
        try { LocalResumeCodec.decode(it) }
        catch (_: Exception) { note("progress-corrupt"); deleteProgress(segment); null }
    }
    fun restore(key: LocalResumeKey): LocalResumeProgress? {
        val previous = load(key.segment) ?: return null
        if (previous.matches(key)) return previous
        note("progress-invalidated"); deleteProgress(key.segment); return null
    }
    suspend fun prepare(key: LocalResumeKey, create: suspend () -> LocalResumeProgress): LocalResumeProgress =
        restore(key) ?: create().also { save(it) }
    fun hasDeferred(): Boolean = directory.listFiles()?.filter { it.extension == "state" }?.any {
        read(it)?.let { text -> runCatching { LocalInterruptionCodec.decode(text).count >= 2 }.getOrDefault(false) } == true
    } == true
    fun save(value: LocalResumeProgress) {
        owner(value.key.segment)
        write(file(value.key.segment,"progress"), LocalResumeCodec.encode(value))
    }
    fun deleteProgress(segment: String) { file(segment, "progress").delete(); File(file(segment, "progress").path + ".tmp").delete() }
    fun state(segment: String): LocalInterruptionState = read(file(segment, "state"))?.let {
        try { LocalInterruptionCodec.decode(it) } catch (_: Exception) { note("state-corrupt"); null }
    } ?: LocalInterruptionState()
    fun state(segment: String, value: LocalInterruptionState) {
        owner(segment)
        write(file(segment,"state"), LocalInterruptionCodec.encode(value))
    }
    fun clear(segment: String) { deleteProgress(segment); file(segment, "state").delete(); file(segment,"id-"+segment.removePrefix("segment:")).delete() }
    fun sweep(live: Set<String>, now: Long) {
        val names = live.associateBy { hash(it.toByteArray()) }
        directory.listFiles()?.forEach { f ->
            val segment=names[f.name.substringBefore('.')]
            if (segment==null || !f.extension.startsWith("id-") && now-f.lastModified()>3*86_400_000L) f.delete()
            else if (f.extension=="state" || f.extension=="progress") owner(segment)
        }
    }
    private fun read(file: File): String? {
        if (!file.exists()) return null
        return try { file.bufferedReader().use { reader ->
            val checksum = reader.readLine()
            val text = reader.readText()
            check(hash(text.toByteArray()) == checksum)
            text
        } } catch (_: Exception) { note("progress-read-failed"); file.delete(); null }
    }
    private fun write(file: File, text: String) {
        check(directory.isDirectory || directory.mkdirs())
        val temporary = File(file.path + ".tmp")
        try {
            FileOutputStream(temporary).use { stream ->
                stream.write((hash(text.toByteArray()) + "\n" + text).toByteArray()); stream.fd.sync()
            }
            Files.move(temporary.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        } finally { temporary.delete() }
    }
    companion object {
        fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        fun pcmHash(pcm: ShortArray): String {
            val digest = MessageDigest.getInstance("SHA-256")
            // 保持旧版 PCM16 小端字节序，按块提交，避免每个采样点跨两次 JNI。
            val bytes = ByteArray(minOf(pcm.size, 8192) * 2)
            val samples = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var offset = 0
            while (offset < pcm.size) {
                val count = minOf(samples.capacity(), pcm.size - offset)
                samples.clear()
                samples.put(pcm, offset, count)
                digest.update(bytes, 0, count * 2)
                offset += count
            }
            return digest.digest().toHexString()
        }
    }
}
