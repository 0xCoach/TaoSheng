package app.resound.transcribe.local

import android.content.Context
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import kotlin.coroutines.coroutineContext

/** 完整版只从已签名的 APK 安装。CPU 和 NPU 工作可能同时排队。 */
internal object BundledAsr {
    const val TOKENS = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"
    private val lock = Mutex()
    private fun copy(context: Context, target: File, hash: String) {
        val temp = File(target.parentFile, target.name + ".part")
        try {
            context.assets.open("offline-asr/" + target.name).use { input ->
                temp.outputStream().use { out -> input.copyTo(out, 131072); out.fd.sync() }
            }
            check(LocalModels.hash(temp) == hash)
            Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    suspend fun install(context: Context, spec: ModelSpec) = lock.withLock {
        if (spec == LocalModels.npu || spec == LocalModels.singleNpu) {
            check(LocalModels.npuSupported())
            prepare(context, LocalModels.cpu)
        }
        prepare(context, spec)
    }

    private suspend fun prepare(context: Context, spec: ModelSpec) {
        val dir = LocalModels.directory(context, spec)
        if (ModelVerification.ensure(dir, spec)) return
        coroutineContext.ensureActive()
        check(dir.isDirectory || dir.mkdirs())
        val npu = spec == LocalModels.npu || spec == LocalModels.singleNpu
        check(dir.usableSpace >= spec.modelBytes + if (npu) 100000000L else 2000000L) { "space" }
        val target = File(dir, spec.modelName)
        if (npu) {
            graph(context, target, spec, if (spec.modelHash == QnnPool.DUAL_HASH) 0 else 30, LocalModels.soc())
        } else {
            check(spec == LocalModels.cpu || spec == LocalModels.speakers)
            copy(context, target, spec.modelHash)
        }
        if (spec.needsTokens) copy(context, File(dir,"tokens.txt"), TOKENS)
        check(target.length() == spec.modelBytes)
        ModelVerification.record(dir, spec)
    }

    fun graph(context: Context, target: File, spec: ModelSpec, seconds: Int, soc: String) {
        val chip = requireNotNull(NpuModels.forSoc(soc)).soc.drop(2).toInt()
        val base = LocalModels.cpu
        val cpu = File(LocalModels.directory(context, base), base.modelName)
        check(LocalModels.hash(cpu) == base.modelHash)
        val tmp = File(target.parentFile, target.name + ".pool-part")
        try {
            if (tmp.exists()) check(tmp.delete())
            context.assets.open("offline-asr/pool.tsw").use {
                QnnPool.restore(it, cpu, tmp, chip, seconds, spec.modelBytes, spec.modelHash)
            }
            check(tmp.length() == spec.modelBytes && LocalModels.hash(tmp) == spec.modelHash)
            Files.move(tmp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { tmp.delete() }
    }
}
