package app.resound.transcribe.local

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import app.resound.BuildConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

internal object KirinNative {
    init { System.loadLibrary("taosheng_kirin") }
    fun sha(buffer: ByteBuffer): ByteArray = MessageDigest.getInstance("SHA-256").run {
        update(buffer)
        digest()
    }
    external fun open(cpu: String, pack: String, graph: Int): Long
    external fun decode(handle: Long, pcm: FloatArray): IntArray
    external fun close(handle: Long)
}

// 只在 :local_asr 的单消费者中调用。每张图分别验证，保留 CPU 作为最终回退。
internal class KirinRecognizer(private val context: Context) {
    companion object {
        private const val HASH = "64b8243d28980e05bc57c5da0ae07f323289d2695610e760ea804955494bd36f"
        val candidate by lazy {
            BuildConfig.KIRIN_HIAI && KirinPolicy.candidate(LocalModels.npuSupported(),
                listOf(Build.MANUFACTURER, Build.BRAND, Build.HARDWARE, Build.BOARD, Build.FINGERPRINT,
                    LocalModels.soc()).joinToString(" "),
                runCatching { android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) }.getOrDefault(-1L))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences("hiai-graphs", Context.MODE_PRIVATE)
    private val key = "${Build.FINGERPRINT}:${File(context.applicationInfo.sourceDir).lastModified()}:$HASH"
    private val handles = mutableMapOf<Int,Long>()
    private val disabled = mutableSetOf<Int>()
    private val dir = LocalModels.directory(context, LocalModels.cpu)
    private val base = File(dir, LocalModels.cpu.modelName)
    private val vocab by lazy {
        val tokens = File(dir,"tokens.txt")
        check(LocalModels.hash(tokens) == BundledAsr.TOKENS)
        tokens.readLines().mapIndexed { i, row ->
            check(row.substringAfterLast(' ').toInt() == i)
            row.substringBeforeLast(' ')
        }.also { check(it.size == 25055) }
    }
    private val pack by lazy {
        require(LocalModels.hash(base) == LocalModels.cpu.modelHash)
        File(context.cacheDir,"kirin-$HASH.q8").also { target ->
            if (!target.exists() || LocalModels.hash(target) != HASH) {
                val tmp = File.createTempFile("kirin-", ".part", context.cacheDir)
                try {
                    context.assets.open("offline-asr/sensevoice.q8").use { input ->
                        tmp.outputStream().use { input.copyTo(it); it.fd.sync() }
                    }
                    check(tmp.length() == 10125872L && LocalModels.hash(tmp) == HASH)
                    check(tmp.renameTo(target))
                } finally { tmp.delete() }
            }
        }
    }

    private fun sample(): FloatArray {
        val wav = context.assets.open("asr-test.wav").use { it.readBytes() }
        check(wav.size == 96044 && String(wav, 36, 4, Charsets.US_ASCII) == "data")
        val view = ByteBuffer.wrap(wav,44,96000).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(48000) { view.short / 32768f }
    }

    fun decode(graph: Int, pcm: FloatArray): OfflineRecognizerResult? {
        val slot = "graph-$graph"
        if (graph in disabled || prefs.getString(slot, null) == "blocked:$key") return null
        // JNI 无法被协程取消。超时时仅终止独立服务，主进程按已有进度重试 CPU。
        val active = AtomicBoolean(true)
        val alarm = Runnable {
            if (active.compareAndSet(true,false) && android.app.Application.getProcessName() == context.packageName + ":local_asr") {
                prefs.edit().putString(slot, "blocked:$key").commit()
                Process.killProcess(Process.myPid())
            }
        }
        handler.postDelayed(alarm, if (graph in handles) 15000L else 45000L)
        try {
            val handle = handles.getOrPut(graph) {
                val tested = prefs.getString(slot, null) == "ok:$key"
                check(prefs.edit().putString(slot, "blocked:$key").commit())
                val path = pack.absolutePath
                val h = KirinNative.open(base.absolutePath, path, graph)
                check(h != 0L)
                try {
                    if (!tested) {
                        val result = dualResult(KirinNative.decode(h,sample()),vocab)
                        check("工作记录" in result.text)
                        Log.i("TaoKirin","self-test passed graph=$graph")
                    }
                    check(prefs.edit().putString(slot, "ok:$key").commit())
                    h
                } catch (t: Throwable) { KirinNative.close(h); throw t }
            }
            val decoded = dualResult(KirinNative.decode(handle,pcm),vocab)
            Log.i("TaoKirin","HiAI requested=NPU graph=$graph frames=${senseVoiceFrames(pcm.size)}")
            return decoded
        } catch (t: Throwable) {
            if (t !is Exception && t !is LinkageError) throw t
            disabled.add(graph)
            prefs.edit().putString(slot,"blocked:$key").commit()
            handles.remove(graph)?.let { KirinNative.close(it) }
            Log.w("TaoKirin","graph=$graph unavailable",t)
            return null
        } finally {
            active.set(false)
            handler.removeCallbacks(alarm)
        }
    }
}
