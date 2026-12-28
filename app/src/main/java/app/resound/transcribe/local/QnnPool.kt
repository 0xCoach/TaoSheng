package app.resound.transcribe.local

import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.zip.Inflater

/** TSWPOOL2。0 表示 SM8650 共享上下文。共享双图不能送给仅取第一张图的旧版 sherpa。 */
internal object QnnPool {
    const val DUAL_HASH = "a93aae7525679a6e9cdc5e83ea8d2921ac90acf8894c105b743a6aa35bd38db9"
    const val DUAL_BYTES = 280879104L
    private const val POOL = "800278d0ce9755b3b736d124b00b7dc052e8014cd4c21f393ce621284fff21fb"
    private const val BASE = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    private fun ByteBuffer.hash() = ByteArray(32).also { get(it) }.hex()
    private fun ByteArray.le() = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)

    private fun inflate(bytes: ByteArray, size: Int, dst: OutputStream) {
        val z = Inflater()
        try {
            z.setInput(bytes)
            val buf = ByteArray(131072)
            var left = size
            while (!z.finished()) {
                val n = z.inflate(buf)
                require(n in 1..left)
                dst.write(buf, 0, n)
                left -= n
            }
            require(left == 0 && z.remaining == 0)
        } finally { z.end() }
    }

    fun restore(source: InputStream, cpu: File, output: File, chip: Int, seconds: Int, bytes: Long, sha: String) {
        if (seconds == 0) require(chip == 8650 && bytes == DUAL_BYTES && sha == DUAL_HASH)
        else require((seconds == 8 || seconds == 30) && bytes in 240000000L..260000000L)
        require(cpu.length() == 239233841L && !output.exists())
        val raw = ByteArray(32350856)
        DataInputStream(source).readFully(raw)
        require(source.read() == -1 && MessageDigest.getInstance("SHA-256").digest(raw).hex() == POOL)
        val h = raw.le()
        require(ByteArray(8).also { h.get(it) }.contentEquals("TSWPOOL2".toByteArray()))
        require(h.int == 2 && h.int == 20240717 && h.int == 8 && h.int == cpu.length().toInt() && h.int == 128)
        val blocks = h.int
        val packed = h.int
        require(blocks in 1..800000 && packed in 1..raw.size && h.int == 13 && h.hash() == BASE)
        val start = 72 + 13 * 16
        var offset = start + packed
        var meta: ByteBuffer? = null
        repeat(13) {
            val soc = h.int
            val sec = h.int
            val plain = h.int
            val size = h.int
            require(size in 1..(raw.size - offset) && plain in 56..8388608)
            if (chip == soc && seconds == sec) {
                require(meta == null)
                val out = ByteArrayOutputStream(plain)
                inflate(raw.copyOfRange(offset, offset + size), plain, out)
                meta = out.toByteArray().le()
            }
            offset += size
        }
        require(offset == raw.size)
        val m = requireNotNull(meta)
        val frames = when (seconds) { 0 -> (500 shl 16) or 133; 30 -> 500; else -> 133 }
        require(m.int == chip && m.int == frames && m.int.toLong() == bytes)
        val count = m.int
        val used = m.int
        val bits = m.int
        require(count in 1..(if (seconds == 0) 5286 else 2000) && used in 1..(bytes.toInt()/128) && bits == (bytes.toInt()/128+7)/8)
        require(m.hash() == sha && m.remaining() == count*28 + bits + used*4)
        val scratch = File(output.parentFile, output.name + ".dictionary")
        try {
            scratch.outputStream().buffered().use { inflate(raw.copyOfRange(start, start+packed), blocks*128, it) }
            fun map(f: File) = f.inputStream().use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, f.length()) }
            output.outputStream().use { file ->
                val dst = file.buffered(131072)
                expand(m, count, bits, map(cpu), map(scratch), dst, bytes.toInt(), seconds == 0)
                dst.flush()
                file.fd.sync()
            }
        } finally { scratch.delete() }
    }

    internal fun expand(m: ByteBuffer, count: Int, bits: Int, cpu: ByteBuffer, table: ByteBuffer,
                       dst: OutputStream, size: Int, dual: Boolean = false) {
        val mask = 56 + count*28
        var index = mask + bits
        var block = 0
        var pos = 0
        val buf = ByteArray(524288)
        val matrix = ByteArray(13000000)
        var prev = -1
        var prevSize = 0
        fun flush(n: Int) {
            require(n in 1..(size-pos) && n % 128 == 0)
            for (i in 0 until n step 128) {
                val k = (pos+i)/128
                if (m.get(mask+k/8).toInt() and (1 shl (k%8)) == 0) continue
                block += m.getInt(index)
                index += 4
                require(block in 1 until table.capacity()/128)
                for (j in 0 until 128) buf[i+j] = (buf[i+j]+table.get(block*128+j)).toByte()
            }
            dst.write(buf, 0, n)
            pos += n
        }
        fun gap(end: Int) {
            require(end in pos..size && end % 128 == 0)
            while (pos < end) {
                val n = minOf(end-pos, buf.size)
                buf.fill(0, 0, n)
                flush(n)
            }
        }
        repeat(count) {
            gap(m.int)
            val offset = m.int
            val rows = m.int
            val stride = m.int
            val col = m.int
            val width = m.int
            val zero = m.int
            require(rows in 1..2048 && stride in 1..25055 && col in 0 until stride)
            require((if (dual) width == 64 else width == 128 || width == 256) && zero in 0..255)
            val length = rows*stride
            require(length <= matrix.size && offset in 0..(cpu.capacity()-length))
            if (offset != prev || length != prevSize) {
                cpu.position(offset)
                cpu.get(matrix, 0, length)
                prev = offset
                prevSize = length
            }
            var p = 0
            for (r in 0 until rows step 32) for (c in col until col+width step 32)
                for (a in r until r+32 step 4) for (b in c until c+32) for (l in a until a+4)
                    buf[p++] = if (l < rows && b < stride) (matrix[l*stride+b]-zero).toByte() else 0
            flush(p)
        }
        gap(size)
        require(index == m.limit())
    }
}
