package app.resound.envsound

import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.random.Random

/** 手动在空闲验证包上跑实际 JNI，仅读内置模型，用合成 PCM 分开看批内增长和批后残留。 */
@RunWith(AndroidJUnit4::class)
class EnvSoundMemory306DeviceTest {
    @Test fun syntheticWindows() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("envBatch"))
        val batch = args.getString("envBatch")!!.toInt()
        val count = args.getString("envCount", "500").toInt()
        require(batch >= 0 && count > 0)
        val model = EnvSoundModel(InstrumentationRegistry.getInstrumentation().targetContext)
        assertTrue("内置环境音模型校验失败", model.checkReady())
        val random = Random(306)
        val input = ShortArray(480256) { random.nextInt(-2048, 2048).toShort() }
        fun sample(i: Int, phase: String) {
            Log.i("EnvSound306", "calls=$i phase=$phase nativeKiB=${Debug.getNativeHeapAllocatedSize() / 1024}")
        }
        sample(0, "start")
        var i = 0
        while (i < count) {
            val end = minOf(count, i + maxOf(1, batch))
            if (batch > 0) model.beginBatch()
            try {
                while (i < end) {
                    i++
                    val size = when (i % 50) {
                        2 -> 479744
                        3 -> 480000
                        4 -> 480256
                        5 -> 16000 + i * 12347 % 464001
                        else -> 16000 + (i - 1) % 2901 * 160
                    }
                    check(model.classify(input.copyOf(size), TinyPurpose.Whole).scene != null)
                    if (batch > 0 && (i % 25 == 0 || i == end)) sample(i, "active")
                }
            } finally {
                if (batch > 0) model.endBatch()
            }
            sample(i, "released")
        }
    }
}
