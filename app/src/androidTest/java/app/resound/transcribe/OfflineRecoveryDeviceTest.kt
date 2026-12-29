package app.resound.transcribe

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import app.resound.ResoundApp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream

/** 仅在专用模拟器中显式注入故障，不能在日常录音环境运行。 */
class OfflineRecoveryDeviceTest {
    @Test fun closeAndMetadataFailuresDoNotStopLaterAudio() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("offlineRecovery") == "isolated" && Build.HARDWARE.startsWith("ranchu"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ResoundApp
        val files = app.segmentFiles
        files.awaitReady()
        val reader = AsrAudioReader(app.cacheDir)
        val sample = File(app.cacheDir, "recovery-sample.wav")
        app.assets.open("asr-test.wav").use { input -> sample.outputStream().use { input.copyTo(it) } }
        val pcm = try { reader.readPcm(sample) } finally { sample.delete() }
        val start = System.currentTimeMillis() - 180_000
        val sink = files.sink(start)
        val spool = File(app.filesDir, "segment-spool")
        fun begin(index: Int): File {
            sink.begin(index * 160_000L)
            sink.write(pcm)
            sink.confirmed()
            return spool.listFiles()!!.single {
                it.extension == "recording" && it.name.startsWith("${start + index * 10000L}_")
            }
        }
        val first = begin(0)
        val obstacle = File(spool, first.nameWithoutExtension + ".playback.new")
        check(obstacle.mkdir())
        suspend fun rows() = app.database.capture().segments(start, start + 30_000).first()
        try {
            sink.playback(0)
            sink.end(pcm.size.toLong(), true)
            begin(1)
            val field = sink.javaClass.getDeclaredField("output").apply { isAccessible = true }
            field.set(sink, object : FilterOutputStream(field.get(sink) as OutputStream) {
                override fun close() {
                    super.close()
                    throw IOException("test close after flush")
                }
            })
            sink.end(160_000L + pcm.size, true)
            begin(2)
            sink.end(320_000L + pcm.size, true)
            withTimeout(15_000) { while (rows().size < 2) delay(100) }
            check(rows().map { it.startAt } == listOf(start + 10_000, start + 20_000))
        } finally {
            check(obstacle.delete())
        }
        withTimeout(20_000) { while (rows().size < 3) delay(100) }
        val restored = rows()
        check(restored.map { it.startAt } == List(3) { start + it * 10_000L })
        for (row in restored) check(reader.readPcm(File(row.path)).size >= pcm.size - 1600)
    }
}
