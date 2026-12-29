package app.resound.transcribe

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import app.resound.ResoundApp
import app.resound.transcribe.local.LocalAsrConnection
import app.resound.transcribe.local.LocalBackend
import app.resound.transcribe.local.LocalModels
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/** 只在专用的离线模拟器中显式执行。升级两侧使用同一条随包语音。 */
class OfflineUpgradeDeviceTest {
    @Test fun retainAndTranscribe() = runBlocking {
        val phase = InstrumentationRegistry.getArguments().getString("offlineUpgrade")
        assumeTrue(phase in listOf("before", "after") && Build.HARDWARE.startsWith("ranchu"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ResoundApp
        check(app.packageName == "app.resound")
        val marker = File(app.noBackupFilesDir, "offline-upgrade-test")
        val sample = File(app.cacheDir, "upgrade-sample.wav")
        val dao = app.database.capture()
        fun digest(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
        suspend fun record(at: Long): File {
            app.assets.open("asr-test.wav").use { input -> sample.outputStream().use { input.copyTo(it) } }
            val pcm = try { AsrAudioReader(app.cacheDir).readPcm(sample) } finally { sample.delete() }
            check(pcm.size >= 16000)
            val files = app.segmentFiles
            files.awaitReady()
            val sink = files.sink(at)
            sink.begin(0)
            sink.write(pcm)
            sink.playback(0)
            sink.confirmed()
            sink.end(pcm.size.toLong(), true)
            val row = withTimeout(15_000) {
                dao.segments(at, at + 1).first { list -> list.any { it.startAt == at } }.single { it.startAt == at }
            }
            return File(row.path).also { check(it.length() > 0) }
        }
        if (phase == "before") {
            val at = System.currentTimeMillis() - 60000
            val file = record(at)
            marker.writeText("$at " + digest(file))
        } else {
            val (time, hash) = marker.readText().split(" ")
            val at = time.toLong()
            val old = dao.segments(at, at + 1).first().single { it.startAt == at }
            check(digest(File(old.path)) == hash)
            val fresh = record(System.currentTimeMillis() - 5000)
            withTimeout(90_000) {
                while (!LocalModels.ready(app, LocalModels.cpu)) delay(500)
                for (file in listOf(File(old.path), fresh)) {
                    val result = LocalAsrConnection.get(app).recognize(
                        AsrAudio(file, file.extension, 3000, separateSpeakers = false), LocalBackend.Cpu
                    ) {}
                    check("工作记录" in result.sentences.joinToString("") { it.text })
                }
            }
        }
        Unit
    }
}
