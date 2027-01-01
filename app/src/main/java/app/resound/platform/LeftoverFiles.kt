package app.resound.platform

import java.io.File
import java.nio.file.Files

/**
 * 临时文件只在正常走完时由各自的 finally 删除；进程中途被结束，或恢复数据后主动重启，都轮不到那一步。
 * 这些名字每次随机、不会被下一个进程接着用，所以本次进程启动之前留下的一律可以删。
 * 续传、排队导入、等待恢复的数据不在这里，它们跨进程有效。
 */
internal object LeftoverFiles {
    private const val SHARED_KEEP_MILLIS = 86_400_000L
    private val workPrefixes = listOf("backup-", "resound-volumes-", "resound-bundle-", "resound-import-", "resound-restore-",
        "device-archive-backup-", "device-import-", "volume-copy-", "downloads-copy-")

    // 已提交或已回滚的目录不再参与恢复。同步摘除路径，旧库、声纹等由启动后的 IO 任务回收。
    private const val DISCARD = "restore-discard-"
    fun discardRestore(dir: File, trashRoot: File = dir.parentFile!!) {
        if (!dir.exists()) return
        val trash = File(trashRoot, DISCARD + java.util.UUID.randomUUID())
        if (!dir.renameTo(trash)) check(dir.deleteRecursively())
    }

    fun clean(cache: File, private: File, processStartedAt: Long) =
        leftovers(cache, private, processStartedAt).forEach { it.deleteRecursively() }

    fun leftovers(cache: File, private: File, processStartedAt: Long): List<File> {
        fun File.modified() = runCatching { Files.getLastModifiedTime(toPath()).toMillis() }.getOrDefault(Long.MAX_VALUE)
        fun File.sweep(match: (File) -> Boolean) = listFiles().orEmpty().filter { it.modified() < processStartedAt && match(it) }
        return cache.sweep { file ->
            val name = file.name
            workPrefixes.any(name::startsWith) ||
                name.startsWith("asr-") && file.extension in setOf("pcm", "ogg") ||
                name.startsWith("todo-voice-") && file.extension == "wav" ||
                // 另一进程可能正在校验和发布模型，只清理一天前遗留的临时副本。
                name.startsWith("speaker-campplus-") && file.extension == "part" && file.isFile &&
                    file.modified() < processStartedAt - SHARED_KEEP_MILLIS ||
                // 导出的运行记录可能还在被分享目标读取，留一天。
                name.startsWith("resound-diagnostics-") && file.modified() < processStartedAt - SHARED_KEEP_MILLIS
        } + private.listFiles().orEmpty().filter {
            it.name.startsWith(DISCARD) || it.name.startsWith("resound-restore-") && it.modified() < processStartedAt
        } +
            // 恢复前的回滚副本是成品 zip，要留；只清没写完的半份。
            File(private, "before-restore").sweep { it.name.startsWith(".") && (it.name.endsWith("-content") || it.name.endsWith(".part")) }
    }
}
