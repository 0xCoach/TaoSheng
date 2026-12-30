package app.resound.envsound

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CompletableFuture

fun main() {
    val dir = File("../../app/src/main/assets")
    val context = Context { File(dir, it).inputStream() }
    check(TinyEngine.verify(context))
    for (size in listOf(10, 1889775, 1889776)) {
        check(!TinyEngine.verify(Context { ByteArrayInputStream(ByteArray(size)) }))
    }
    val pcm = ShortArray(288009) { ((it * 393 + (it ushr 5)) % 65027 - 32513).toShort() }
    val engine = TinyEngine(context)
    engine.use {
        for (n in listOf(1, 2, 15999, 16000, 16001, 32000, 47999, 48000, 48001, 95999, 96000, 287999, 288000)) {
            val rows = (n + 47999) / 48000
            val a = engine.infer(pcm, 9, n, true)
            val b = engine.infer(pcm.copyOfRange(9, 9 + n), 0, n, false)
            check(a.size == 18 + 63 * rows && b.size == a.size)
            check(a[0] == 1f && a[1].toInt() == n && a[2].toInt() == rows)
            check(a[3].toInt() == (if (n >= 96000) n / 48000 * 48000 else 0))
            check(b[3] == 0f && b[5] == 0f && (listOf(6, 7, 8, 15, 16, 17).all { i -> b[i] == -1f }))
            check(a.indices.all { i -> a[i].isFinite() && (i in 3..8 || i in 15..17 || a[i] == b[i]) })
            for (i in 0 until rows) {
                val start = 48000 * i
                val len = minOf(48000, n - start)
                val row = engine.infer(pcm, 9 + start, len, false)
                check((0 until 63).all { j -> row[18 + j] == a[18 + i * 63 + j] })
                check(row[9] == a[9 + i])
                if (len == 1) check((18 until row.size).all { j -> row[j] == 0f })
            }
        }
        check(engine.infer(ShortArray(288000) { Short.MIN_VALUE }, 0, 288000, true).drop(18).all { it == 0f })
        check(runCatching { engine.infer(pcm, Int.MAX_VALUE, 2, false) }.exceptionOrNull() is IllegalArgumentException)
        check(runCatching { engine.infer(pcm, 0, 288001, true) }.exceptionOrNull() is IllegalArgumentException)
        val other = CompletableFuture.supplyAsync { engine.infer(pcm, 0, 96000, true) }
        check(engine.infer(pcm, 0, 96000, true).contentEquals(other.join()))
    }
    engine.close()
    check(runCatching { engine.infer(pcm, 0, 1, false) }.exceptionOrNull() is IllegalStateException)
    println("PASS asset digest, JNI lifetime, offsets, full/labels, 13 lengths, constant rows and concurrent callers")
}
