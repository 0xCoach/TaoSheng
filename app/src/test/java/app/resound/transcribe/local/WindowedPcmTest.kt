package app.resound.transcribe.local

import app.resound.transcribe.SharedPcmFiles
import app.resound.transcribe.SharedSpeech
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WindowedPcmTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun splitAndModelInputStayIdenticalAcrossPausesHardCutsAndTail() {
        for (length in listOf(1, PauseChunks.LIMIT, PauseChunks.LIMIT + 1, 300 * 16000 + 283)) {
            val pcm = ShortArray(length) { i ->
                if (i / 16000 in listOf(17, 38, 64, 147, 205)) 0 else (i * 179).toShort()
            }
            val file = tmp.newFile()
            val bytes = ByteBuffer.allocate(length * 2).order(ByteOrder.LITTLE_ENDIAN)
            bytes.asShortBuffer().put(pcm)
            file.writeBytes(bytes.array())
            WindowedPcm.open(file).use { audio ->
                // 共享文件的另一个使用者清理缓存，不影响当前已打开的描述符。
                assertTrue(file.delete())
                assertEquals(LocalResumeFiles.pcmHash(pcm), audio.fingerprint())
                val expected = PauseChunks.split(pcm)
                assertEquals(expected, audio.split())
                for (cut in expected) {
                    val input = audio.waveform(cut.start, cut.end)
                    assertEquals(cut.end - cut.start, input.size)
                    for (i in input.indices) check(input[i].toBits() == (pcm[cut.start + i] / 32768f).toBits())
                }
                var count = 0
                audio.forEachBlock { block ->
                    for (value in block) check(value == pcm[count++])
                }
                assertEquals(length, count)
                assertArrayEquals(pcm.copyOfRange(0, minOf(48000, length)), audio.samples(0, minOf(48000, length)))
            }
        }
    }

    @Test fun sharedSpeechRequiresExactPcmAndHonorsFinalPartialFrame() = runBlocking {
        val source = tmp.newFile()
        val samples = 16000 * 12 + 1
        val cache = SharedPcmFiles(tmp.root) { _, target -> target.writeBytes(ByteArray(samples * 2)) }
        cache.prepare(source) { _, _ -> error("不需要本机分人时不应额外计算指纹") }
        cache.requestSpeech(source)
        val pcm = cache.prepare(source) { file, fingerprint ->
            val flags = ByteArray(SharedSpeech.count(samples)) { 1 }
            flags[1] = 0
            cache.remember(source, file, SharedSpeech(fingerprint, flags))
        }
        val activity = requireNotNull(cache.speech(source))
        val hash = LocalResumeFiles.pcmHash(pcm)
        assertEquals(listOf(0 until 512, 1024 until samples), activity.ranges(samples, hash))
        assertNull(activity.ranges(samples, "changed"))
        assertNull(activity.ranges(samples - 512, hash))
        cache.release(source)
        assertNull(cache.speech(source))
    }
}
