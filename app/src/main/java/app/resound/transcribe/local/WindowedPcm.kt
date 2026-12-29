package app.resound.transcribe.local

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** 同一只读文件描述符贯穿校验、切块和推理。私有临时 PCM 打开后即可解除目录引用。 */
internal class WindowedPcm private constructor(private val input: RandomAccessFile, val size: Int) : AutoCloseable {
    private val bytes = ByteBuffer.allocate(16 * 1024).order(ByteOrder.LITTLE_ENDIAN)
    private val buffer = bytes.asShortBuffer()

    private inline fun read(start: Int, count: Int, consume: (Int, Int) -> Unit) {
        require(start >= 0 && count >= 0 && count <= size - start)
        input.seek(start * 2L)
        var offset = 0
        while (offset < count) {
            val n = minOf(buffer.capacity(), count - offset)
            input.readFully(bytes.array(), 0, n * 2)
            consume(offset, n)
            offset += n
        }
    }

    fun fingerprint(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        read(0, size) { _, n -> digest.update(bytes.array(), 0, n * 2) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun samples(start: Int, count: Int): ShortArray = ShortArray(count).also { fill(start, it) }
    private fun fill(start: Int, target: ShortArray) {
        read(start, target.size) { offset, n ->
            buffer.rewind()
            buffer.get(target, offset, n)
        }
    }

    /** 与流式 VAD 同步使用，调用者不得保留借用的数组。 */
    fun forEachBlock(consume: (ShortArray) -> Unit) {
        val block = ShortArray(buffer.capacity())
        read(0, size) { _, n ->
            val data = if (n == block.size) block else ShortArray(n)
            buffer.rewind()
            buffer.get(data)
            consume(data)
        }
    }

    // 并行识别共享文件游标和读缓冲区。只串行取样，推理在锁外执行。
    @Synchronized
    fun waveform(start: Int, end: Int): FloatArray {
        require(start in 0..size && end in start..size)
        val result = FloatArray(end - start)
        read(start, result.size) { offset, n ->
            for (i in 0 until n) result[offset + i] = buffer[i] / 32768f
        }
        return result
    }

    /** 切点只依赖 LIMIT 以内的样本及是否还有后续。多读一个样本保留硬切语义。 */
    fun split(): List<PauseChunks.Chunk> = buildList {
        val total = this@WindowedPcm.size
        var start = 0
        var overlap = 0
        val window = ShortArray(minOf(total, PauseChunks.LIMIT + 1))
        while (start < total) {
            val tail = total - start <= PauseChunks.LIMIT
            val data = if (window.size <= total - start) window else ShortArray(total - start)
            fill(start, data)
            val cuts = PauseChunks.split(data)
            for ((index, cut) in cuts.withIndex()) {
                add(cut.copy(start = start + cut.start, end = start + cut.end,
                    overlapSamples = if (index == 0) overlap else cut.overlapSamples, groupStart = 0))
                if (!tail) break
            }
            if (tail) break
            check(cuts[1].start > 0)
            start += cuts[1].start
            overlap = cuts[1].overlapSamples
        }
    }

    override fun close() = input.close()

    companion object {
        fun open(file: File): WindowedPcm {
            val input = RandomAccessFile(file, "r")
            try {
                val length = input.length()
                require(length in 2..(Int.MAX_VALUE * 2L) && length % 2 == 0L)
                return WindowedPcm(input, (length / 2).toInt())
            } catch (e: Throwable) {
                input.close()
                throw e
            }
        }
    }
}
