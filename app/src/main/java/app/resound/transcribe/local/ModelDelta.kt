package app.resound.transcribe.local

import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.zip.Inflater

/** 参数来自应用的可信清单，绝不接受补丁指定的路径、摘要或输出上限。 */
internal data class ModelDelta(
    val chip: Int, val revision: Int, val bits: Int, val baseFrames: Int, val frames: Int,
    val baseBytes: Long, val baseHash: String, val bytes: Long, val hash: String,
    val patchBytes: Int, val patchHash: String
) {
    private fun ByteBuffer.digest() = ByteArray(32).also { get(it) }.hex()

    // 只由串行安装任务调用。未通过校验时保留旧文件，进程被杀留下的临时文件下次覆盖。
    fun install(base: File, target: File, source: InputStream) {
        require(base != target && base.length() == baseBytes && bytes in 1..Int.MAX_VALUE.toLong())
        require(patchBytes in 121..(16 shl 20))
        val patch = ByteArray(patchBytes)
        DataInputStream(source).readFully(patch)
        require(source.read() == -1 && sha().digest(patch).hex() == patchHash)
        val header = ByteBuffer.wrap(patch).order(ByteOrder.LITTLE_ENDIAN)
        require(ByteArray(8).also { header.get(it) }.contentEquals("TSQDELTA".toByteArray()))
        require(header.int == 1 && header.int == chip && header.int == revision && header.int == bits)
        require(header.int == baseFrames && header.int == frames)
        require(header.int.toLong() == baseBytes && header.int.toLong() == bytes)
        val count = header.int
        val literalBytes = header.int
        val opsSize = header.int
        val literalSize = header.int
        require(count in 1..262144 && literalBytes in 0..(32 shl 20))
        require(opsSize > 0 && literalSize > 0 && opsSize.toLong() + literalSize == patch.size - 120L)
        require(header.digest() == baseHash && header.digest() == hash)
        val temp = File(target.parentFile, target.name + ".part")
        temp.delete()
        require(target.parentFile!!.usableSpace >= bytes + (32L shl 20))
        val buffer = ByteArray(128 * 1024)
        try {
            RandomAccessFile(base, "r").use { input ->
                val digest = sha()
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
                require(digest.digest().hex() == baseHash)
                val ops = ByteBuffer.wrap(ByteArray(count * 8)).order(ByteOrder.LITTLE_ENDIAN)
                inflate(patch, 120, opsSize) { read -> read(ops.array(), ops.capacity()) }
                FileOutputStream(temp).use { output ->
                    var written = 0L
                    var consumed = 0L
                    inflate(patch, 120 + opsSize, literalSize) { read ->
                        repeat(count) {
                            val offset = ops.int
                            var left = ops.int
                            require(left > 0 && left % 128 == 0 && left <= bytes - written)
                            if (offset == -1) {
                                consumed += left
                                require(consumed <= literalBytes)
                            } else {
                                require(offset >= 0 && offset % 128 == 0 && offset <= baseBytes - left)
                                if (input.filePointer != offset.toLong()) input.seek(offset.toLong())
                            }
                            while (left > 0) {
                                val n = minOf(left, buffer.size)
                                if (offset == -1) read(buffer, n) else input.readFully(buffer, 0, n)
                                digest.update(buffer, 0, n)
                                output.write(buffer, 0, n)
                                left -= n
                                written += n
                            }
                        }
                    }
                    require(consumed == literalBytes.toLong() && written == bytes && digest.digest().hex() == hash)
                    output.fd.sync()
                }
            }
            Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    private fun inflate(data: ByteArray, start: Int, size: Int, block: ((ByteArray, Int) -> Unit) -> Unit) {
        val inflater = Inflater()
        try {
            inflater.setInput(data, start, size)
            block { dst, n ->
                var at = 0
                while (at < n) {
                    val got = inflater.inflate(dst, at, n - at)
                    require(got > 0)
                    at += got
                }
            }
            require(inflater.inflate(ByteArray(1)) == 0 && inflater.finished() && inflater.remaining == 0)
        } finally { inflater.end() }
    }

    private fun sha() = MessageDigest.getInstance("SHA-256")
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}
