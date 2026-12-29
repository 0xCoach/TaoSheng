package app.resound.envsound

import android.app.Service
import android.content.Intent
import android.os.*
import app.resound.BuildConfig
import app.resound.transcribe.local.LocalModels
import app.resound.transcribe.local.NpuModels
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import java.io.File
import java.nio.ByteOrder

internal object EnvHtpNative {
    init { System.loadLibrary("taosheng_dual") }
    external fun open(path: String): Long
    external fun infer(handle: Long, samples: ShortArray): FloatArray?
    external fun close(handle: Long)
}

/** 独立进程只处理本应用发来的完整窗口，不持有录音设备或数据库。 */
class EnvHtpService : Service() {
    private val thread = HandlerThread("env-htp", Process.THREAD_PRIORITY_BACKGROUND)
    private lateinit var worker: Handler
    private var handle = 0L

    override fun onCreate() {
        super.onCreate()
        thread.start()
        worker = Handler(thread.looper) { msg ->
            val reply = msg.replyTo ?: return@Handler true
            val result = try {
                @Suppress("DEPRECATION")
                val pcm = requireNotNull(msg.data.getParcelable<SharedMemory>("pcm")).use { memory ->
                    require(memory.size == EnvHtpPolicy.SAMPLES * 2)
                    val buffer = memory.mapReadOnly()
                    try {
                        ShortArray(EnvHtpPolicy.SAMPLES).also {
                            buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it)
                        }
                    } finally {
                        SharedMemory.unmap(buffer)
                    }
                }
                if (handle == 0L) handle = load()
                check(handle != 0L)
                EnvHtpNative.infer(handle, pcm)
            } catch (_: Exception) { null } catch (_: LinkageError) { null }
            try {
                reply.send(Message.obtain().apply {
                    data = Bundle().apply { putFloatArray("scores", result) }
                })
            } catch (_: RemoteException) { /* 请求方已退出 */ }
            true
        }
    }

    override fun onBind(intent: Intent): IBinder = Messenger(worker).binder

    override fun onDestroy() {
        worker.post {
            if (handle != 0L) EnvHtpNative.close(handle)
            handle = 0L
        }
        thread.quitSafely()
        super.onDestroy()
    }

    private fun load(): Long {
        check(BuildConfig.ENV_HTP && NpuModels.normalize(LocalModels.soc()) == "SM8650")
        val dir = File(noBackupFilesDir, "env-htp/v1").apply { check(isDirectory || mkdirs()) }
        val graph = File(dir, "SM8650.bin")
        if (graph.length() != 67_952_640L || LocalModels.hash(graph) != MODEL) {
            val pool = File(dir, "env.pool")
            val part = File(dir, "SM8650.part")
            try {
                for (file in listOf(pool, part)) {
                    assets.open("env-htp/" + file.name).use { input ->
                        file.outputStream().use { input.copyTo(it, 65536) }
                    }
                }
                EnvRestore.restore(8650, pool, part, EnvRestore.hash(POOL), EnvRestore.hash(PART), graph)
                check(LocalModels.hash(graph) == MODEL)
            } finally {
                pool.delete()
                part.delete()
            }
        }
        OfflineRecognizer.prependAdspLibraryPath(applicationInfo.nativeLibraryDir)
        return EnvHtpNative.open(graph.absolutePath)
    }

    private companion object {
        const val POOL = "f90794a2031cccec1f69f6e15d12e403e87cb1f13a67bfd490b723c9026812de"
        const val PART = "6e9b259e96ca0ab8a33ea7d70d201411364603f6e3553b0b36df326e192c8084"
        const val MODEL = "853773fc9d6c21d3b5afd37a77dee4b844be2f3c4b1984ecc46fdb346cb6a971"
    }
}
