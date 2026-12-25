package app.resound.storage

import android.content.Context
import app.resound.platform.LeftoverFiles
import app.resound.transcribe.local.LocalBackend
import app.resound.transcribe.local.LocalModels
import app.resound.update.PreUpdateBackup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** 存储空间页的分类。Other = 其余所有文件，保证各类相加等于总数。 */
enum class StorageKind { Audio, Models, Records, Safety, Cache, Other }

data class StorageReport(val sizes: Map<StorageKind, Long>, val free: Long) {
    val total: Long get() = sizes.values.sum()
    operator fun get(kind: StorageKind) = sizes[kind] ?: 0L
}

/** 应用私有目录的几个根；测试用临时目录代替。 */
class StorageRoots(val files: File, val private: File, val cache: File, val databases: File) {
    constructor(context: Context) : this(context.filesDir, context.noBackupFilesDir, context.cacheDir,
        requireNotNull(context.getDatabasePath("capture.db").parentFile))
}

/**
 * 统计占用、清理可重新生成的文件（卡 376）。
 * 清理只认白名单：缓存目录里也放着续传、同步、转写正在用的文件，不能整个清空。
 */
class StorageUsage(private val roots: StorageRoots, private val processStartedAt: Long, private val now: () -> Long = System::currentTimeMillis) {

    suspend fun measure(): StorageReport = withContext(Dispatchers.IO) {
        val check = { coroutineContext.ensureActive() }
        fun sum(root: File, names: Collection<String>) = names.sumOf { size(File(root, it), check) }
        val sizes = linkedMapOf(
            StorageKind.Audio to sum(roots.files, AUDIO) + sum(roots.private, listOf("import", "recording-bundles")),
            StorageKind.Models to sum(roots.private, MODELS),
            StorageKind.Records to size(roots.databases, check),
            StorageKind.Safety to sum(roots.files, PreUpdateBackup.DIRECTORIES) + sum(roots.private, listOf(BEFORE_RESTORE)),
            StorageKind.Cache to clearable().sumOf { size(it, check) },
        )
        // 各根目录互不包含，先算全部，剩下的归到“其他”；统计期间文件会变，不让差值变成负数。
        val all = listOf(roots.files, roots.private, roots.cache, roots.databases).sumOf { size(it, check) }
        sizes[StorageKind.Other] = (all - sizes.values.sum()).coerceAtLeast(0)
        StorageReport(sizes, roots.files.usableSpace)
    }

    /** 返回实际腾出的字节数。 */
    suspend fun clearCache(): Long = withContext(Dispatchers.IO) { clearable().sumOf { remove(it) } }

    /** 更新前、恢复前留下的副本。一小时内的可能正要用，先留着。 */
    suspend fun clearSafety(): Long = withContext(Dispatchers.IO) {
        val before = now() - RECENT
        PreUpdateBackup.deleteCopies(roots.files, before) +
            File(roots.private, BEFORE_RESTORE).listFiles().orEmpty()
                .filter { it.name.endsWith(".zip") && !it.name.startsWith(".") && it.lastModified() < before }.sumOf { remove(it) }
    }

    private fun clearable(): List<File> {
        val before = now() - RECENT
        // 分享出去的文件对方可能还在读，留一小时。
        val shared = SHARED.flatMap { File(roots.cache, it).listFiles().orEmpty().toList() }
            .plus(roots.cache.listFiles().orEmpty().filter { it.name.startsWith("resound-diagnostics-") })
            .filter { it.lastModified() < before }
        return (LeftoverFiles.leftovers(roots.cache, roots.private, processStartedAt) + shared +
            File(roots.cache, "official-assets").listFiles().orEmpty()).distinct()
    }

    private fun remove(file: File): Long {
        val bytes = size(file) {}
        return if (file.deleteRecursively()) bytes else (bytes - size(file) {}).coerceAtLeast(0)
    }

    companion object {
        private const val RECENT = 3_600_000L
        private const val BEFORE_RESTORE = "before-restore"
        private val AUDIO = listOf("segments", "segment-spool", "import-segments", "import-segments-pending", "night",
            "recording-uploads", "device-archives", "device-sync")
        private val MODELS = listOf("asr-models", "env-sound", "search-models")
        private val SHARED = listOf("night-share", "problem-reports", "diary")

        /** 不跟随符号链接；边扫边删时消失的文件跳过。 */
        internal fun size(file: File, check: () -> Unit): Long {
            var bytes = 0L
            if (!file.exists()) return 0L
            Files.walkFileTree(file.toPath(), object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult { check(); return FileVisitResult.CONTINUE }
                override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isRegularFile) bytes += attrs.size()
                    return FileVisitResult.CONTINUE
                }
                override fun visitFileFailed(path: Path, e: IOException) = FileVisitResult.CONTINUE
                override fun postVisitDirectory(dir: Path, e: IOException?) = FileVisitResult.CONTINUE
            })
            return bytes
        }
    }
}

/** 本机转写模型能不能删、删了会怎样。 */
enum class ModelRemoval {
    /** 没在用，也不是唯一的一个 */
    Spare,
    /** 正在用，删后改用另一个 */
    Switches,
    /** 只剩这一个；平时用云端，删后云端失败时没有本机兜底 */
    LastBackup,
    /** 平时就用本机转写，只剩这一个：不给删 */
    Blocked,
}

object LocalModelStorage {
    /** [chosen]：现在实际会用的本机模型；[ready]：已下载的 */
    fun removal(backend: LocalBackend, ready: Set<LocalBackend>, chosen: LocalBackend?, localSource: Boolean): ModelRemoval = when {
        ready.size > 1 -> if (backend == chosen) ModelRemoval.Switches else ModelRemoval.Spare
        localSource -> ModelRemoval.Blocked
        else -> ModelRemoval.LastBackup
    }

    fun size(context: Context, backend: LocalBackend) =
        StorageUsage.size(LocalModels.directory(context, LocalModels.spec(backend))) {}

    /** 已加载的模型还能用到进程释放它为止；下次加载时会按“没下载”处理。 */
    suspend fun delete(context: Context, backend: LocalBackend): Boolean = withContext(Dispatchers.IO) {
        val done = LocalModels.directory(context, LocalModels.spec(backend)).deleteRecursively()
        // 设置页靠这份进度文字的变化刷新“已下载”。
        context.getSharedPreferences("local-asr", Context.MODE_PRIVATE).edit().putString("download-${backend.name}", "未下载").commit()
        done
    }
}
