package app.resound.envsound

import android.app.Application
import com.k2fsa.sherpa.onnx.*
import java.io.File
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers

/** 只替换 JNI 入口，分窗、聚合、配置和 release 都走实际代码。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class,
    instrumentedPackages = ["com.k2fsa.sherpa.onnx"],
    shadows = [EnvSound306Test.Tagger::class, EnvSound306Test.Stream::class])
class EnvSound306Test {
    private val model = EnvSoundModel(RuntimeEnvironment.getApplication()).also {
        ReflectionHelpers.getField<File>(it, "dir").mkdirs()
        ReflectionHelpers.setField(it, "verified", true)
    }

    @Before fun resetNativeState() {
        configs.clear()
        sizes.clear()
        openModels = 0
        openStreams = 0
        cancel = false
    }

    @Test fun variedWindowsNeverAccumulatePlansInTheActiveSession() {
        model.threads = { 1 }
        model.beginBatch()
        try {
            repeat(12) { model.infer(ShortArray(16000 + it * 512)) }
            assertEquals(1, configs.size)
            assertEquals(1, configs.single().model.numThreads)
            assertEquals(0, openStreams)
            val provider = configs.single().model.provider
            assertTrue("变长推理仍使用默认缓存 $provider", provider.startsWith("cpu:"))
            assertTrue("EnableMemPattern=0" in File(provider.removePrefix("cpu:")).readLines())
        } finally { model.endBatch() }
        assertEquals(0, openModels)
    }

    @Test fun cancelAndNestedOwnersReleaseExactlyOnce() {
        model.infer(ShortArray(16000))
        assertEquals(0, openModels)
        model.beginBatch()
        model.beginBatch()
        try {
            model.infer(ShortArray(480256))
            assertEquals(listOf(16000, 160000, 160000, 160000), sizes)
            cancel = true
            assertThrows(CancellationException::class.java) { model.infer(ShortArray(32000)) }
        } finally { model.endBatch() }
        assertEquals(0, openStreams)
        assertEquals(1, openModels)
        model.endBatch()
        assertEquals(0, openModels)
        assertEquals(2, configs.size)
    }

    @Test fun speechThenMusicKeepsTheWhole29984msRecording() {
        val settings = EnvSoundSettings(enabled = true, media = MediaMode.SkipTranscribe)
        val decision = EnvSoundRules.decide(model.infer(ShortArray(479744)), settings, me = false)
        assertTrue("单窗超过 10 秒，临时内存会成倍增长", sizes.all { it <= 160000 })
        assertEquals(479744, sizes.sum())
        assertEquals(SegmentVerdict.Keep, decision.verdict)
        assertFalse(decision.skip)
    }

    companion object {
        private val configs = mutableListOf<AudioTaggingConfig>()
        private val sizes = mutableListOf<Int>()
        private var openModels = 0
        private var openStreams = 0
        private var cancel = false
    }

    @Implements(AudioTagging::class, isInAndroidSdk = false)
    class Tagger {
        companion object { @JvmStatic @Implementation fun __staticInitializer__() {} }
        @Implementation fun newFromFile(config: AudioTaggingConfig): Long {
            configs += config
            return (++openModels).toLong()
        }
        @Implementation fun delete(ptr: Long) { openModels-- }
        @Implementation fun createStream(ptr: Long) = (++openStreams).toLong()
        @Implementation fun compute(ptr: Long, streamPtr: Long, topK: Int): Array<AudioEvent> {
            if (cancel) throw CancellationException()
            // #103 的试拆三窗。跨窗取最大值会把中窗人声和尾窗配乐拼成影视声。
            val (speech, music) = when (sizes.size) {
                1 -> .963f to .0002f
                2 -> .964f to .0002f
                else -> .0003f to .942f
            }
            val scores = EnvSoundRules.storedNames.associateWith { 0f } + mapOf("Speech" to speech, "Music" to music)
            val names = scores.keys.toList()
            return Array(topK) { i ->
                val name = names.getOrNull(i) ?: "other$i"
                AudioEvent(name, i, scores[name] ?: 0f)
            }
        }
    }

    @Implements(OfflineStream::class, isInAndroidSdk = false)
    class Stream {
        companion object { @JvmStatic @Implementation fun __staticInitializer__() {} }
        @Implementation fun acceptWaveform(ptr: Long, samples: FloatArray, sampleRate: Int) { sizes += samples.size }
        @Implementation fun delete(ptr: Long) { openStreams-- }
    }
}
