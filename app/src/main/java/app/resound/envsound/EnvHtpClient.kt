package app.resound.envsound

import android.content.*
import android.os.*
import android.system.OsConstants
import java.nio.ByteOrder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** EnvSoundModel 串行调用。每次请求单独的回信地址，超时回复不会串到下一个窗口。 */
internal class EnvHtpClient(private val context: Context) : ServiceConnection {
    private val ready = CompletableFuture<Messenger>()
    @Volatile private var pending: CompletableFuture<FloatArray>? = null
    private var bound = false
    private var cold = true

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        ready.complete(Messenger(binder))
    }
    override fun onServiceDisconnected(name: ComponentName) = fail()
    override fun onNullBinding(name: ComponentName) = fail()
    override fun onBindingDied(name: ComponentName) = fail()

    private fun fail() {
        ready.cancel(false)
        pending?.cancel(false)
    }

    fun run(pcm: ShortArray): FloatArray {
        check(Looper.myLooper() != Looper.getMainLooper())
        require(pcm.size == EnvHtpPolicy.SAMPLES)
        if (!bound) {
            // 绑定返回 false 时也要清理系统登记的 ServiceConnection。
            bound = true
            check(context.bindService(Intent(context, EnvHtpService::class.java), this, Context.BIND_AUTO_CREATE))
        }
        val remote = ready.get(4, TimeUnit.SECONDS)
        val response = CompletableFuture<FloatArray>()
        pending = response
        try {
            val callback = Messenger(Handler(Looper.getMainLooper()) { reply ->
                val scores = reply.data.getFloatArray("scores")
                if (scores == null) response.cancel(false) else response.complete(scores)
                true
            })
            // Parcel 将 short[] 按 32 位写入，10 秒音频会超出异步 Binder 预算。
            // 只发送只读共享内存的描述符，接收端持有自己的副本。
            SharedMemory.create("env-pcm", pcm.size * 2).use { memory ->
                val buffer = memory.mapReadWrite()
                try {
                    buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm)
                } finally {
                    SharedMemory.unmap(buffer)
                }
                check(memory.setProtect(OsConstants.PROT_READ))
                remote.send(Message.obtain().apply {
                    replyTo = callback
                    data = Bundle().apply { putParcelable("pcm", memory) }
                })
            }
            return response.get(if (cold) 10L else 3L, TimeUnit.SECONDS).also { cold = false }
        } finally {
            pending = null
        }
    }

    fun close() {
        if (bound) {
            bound = false
            try {
                context.unbindService(this)
            } catch (_: IllegalArgumentException) { /* 绑定失败且系统未登记 */ }
        }
    }
}
