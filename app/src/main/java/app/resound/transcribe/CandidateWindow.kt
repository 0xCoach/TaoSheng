package app.resound.transcribe

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/** 固定本轮的候选顺序。小队列只用一页，超出后临时保存编号，避免翻页时因前页完成而跳过记录。 */
internal class CandidateWindow(private val directory: File? = null) : Closeable {
    companion object { const val PAGE = 128 }
    private val buffer = ByteBuffer.allocate(PAGE * Long.SIZE_BYTES)
    private var spill: RandomAccessFile? = null
    private var read = 0
    var size = 0
        private set
    val remaining get() = size - read

    fun add(id: Long) {
        if (!buffer.hasRemaining()) {
            val out = spill ?: run {
                val path = File.createTempFile("asr-queue-", ".tmp", directory)
                // 文件随描述符关闭或进程退出释放，无需恢复；持久队列仍由数据库维护。
                RandomAccessFile(path, "rw").also {
                    spill = it
                    check(path.delete())
                }
            }
            out.write(buffer.array())
            buffer.clear()
        }
        buffer.putLong(id)
        size++
    }

    fun next(): List<Long> {
        if (remaining == 0) return emptyList()
        val count = minOf(PAGE, remaining)
        val file = spill
        if (file != null) {
            if (read == 0) {
                file.write(buffer.array(), 0, buffer.position())
                file.seek(0)
            }
            file.readFully(buffer.array(), 0, count * Long.SIZE_BYTES)
        }
        buffer.rewind()
        read += count
        return List(count) { buffer.long }
    }

    override fun close() { spill?.close() }
}
