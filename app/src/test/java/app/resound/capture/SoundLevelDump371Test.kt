package app.resound.capture

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class SoundLevelDump371Test {
    private val context get() = RuntimeEnvironment.getApplication()
    private val file get() = File(context.noBackupFilesDir, "thread-cpu.tsv")
    private fun at(day: Int, hour: Int, minute: Int) =
        LocalDateTime.of(2026, 12, day, hour, minute).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Test fun recordedSoundComesBackAndStaysOutOfTheCpuSection() = runBlocking {
        file.delete()
        assertEquals("暂无记录", ThreadCpuDiagnostics.dumpSound(context))
        ThreadCpuDiagnostics().record(context, false, "Listening", SoundLevel("Phone", -66, -40, 3, 2, 600))
        assertTrue(ThreadCpuDiagnostics.dumpSound(context).contains("=-66/-40/3%/2s"))
        assertFalse(ThreadCpuDiagnostics.dump(context).contains("Phone"))
    }

    @Test fun rowsFromOlderVersionsAndOlderThanTwoDaysAreSkipped() = runBlocking {
        val cpu = "false\ttrue\tListening\t600000\t主线程=1\tok\t"
        file.writeText(listOf("${at(20, 8, 4)}\t$cpu\tPhone,-20,-10,90,500,600", "${at(24, 8, 4)}\t$cpu",
            "${at(24, 8, 14)}\t$cpu\tPhone,-70,-50,0,0,600", "${at(24, 9, 4)}\t$cpu\t").joinToString("\n"))
        assertEquals(listOf(SoundLevelReport.HEADER, "12-24 08时 Phone 14=-70/-50/0%/0s", "12-24 09时 没有收音 04"),
            ThreadCpuDiagnostics.dumpSound(context, at(24, 16, 0)).lines())
        assertEquals(5, ThreadCpuDiagnostics.dump(context).lines().size)
    }

    @Test fun childCpuIsReportedAsAnIntervalWithoutMovingSoundColumn() = runBlocking {
        file.delete()
        val cpu = ThreadCpuDiagnostics()
        cpu.record(context, false, "Listening", asrCpuMs = 9100)
        cpu.record(context, false, "Listening", SoundLevel("Phone", -66, -40, 3, 2, 600), 9400)
        val rows = ThreadCpuDiagnostics.dump(context).lines()
        assertFalse(rows[1].contains("local_asr="))
        assertTrue(rows[2].split('\t')[5].contains("local_asr=300"))
        assertTrue(ThreadCpuDiagnostics.dumpSound(context).contains("=-66/-40/3%/2s"))
    }
}
