package app.resound.voiceprint

import java.io.File

/** 修改特征前先记文件名。备份将标记并入数据库水位后才清除，进程中断最多重复核验。 */
internal object FeatureChanges {
    private val namePattern = Regex("[a-f0-9]{64}")
    private fun directory(root: File) = File(root.parentFile, root.name + ".changes")
    @Synchronized fun <T> change(root: File, key: String, block: () -> T): T {
        if (key == "clear" || namePattern.matches(key)) {
            val dir = directory(root)
            check(dir.isDirectory || dir.mkdirs())
            val marker = File(dir, key)
            check(marker.exists() || marker.createNewFile())
        }
        return block()
    }
    @Synchronized fun <T> snapshot(root: File, name: String, copy: (Boolean) -> T): T {
        val dir = directory(root)
        return copy(File(dir, name).exists() || File(dir, "clear").exists())
    }
    @Synchronized fun <T> drain(root: File, record: (List<String>) -> T): T {
        val dir = directory(root)
        val pending = if (dir.exists()) checkNotNull(dir.listFiles()).toList() else emptyList()
        val result = record(pending.map { it.name })
        pending.forEach { check(it.delete()) }
        return result
    }
}
