package app.resound.backup

import android.content.Context
import app.resound.official.recoveryStore
import app.resound.voiceprint.SampleAudioStore
import app.resound.platform.LeftoverFiles
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 只有会被原地修改的偏好需要副本。其余路径在 ready 落盘后移走，回滚时逐项移回。 */
internal class RestoreJournal(private val context: Context) {
    private val data = File(context.applicationInfo.dataDir)
    private val root = File(context.noBackupFilesDir, "restore-journal")
    private val manifest = AtomicFile(File(root, "ready.json"))
    val ready get() = manifest.baseFile.isFile || File(manifest.baseFile.path + ".bak").isFile
    companion object {
        val trees = listOf(BackupArchive.FEATURES.trimEnd('/'), BackupArchive.PROMPTS.trimEnd('/'),
            BackupArchive.SKILLS.trimEnd('/'), "files/night")
    }
    private val databases = listOf("", "-wal", "-shm", "-journal").map { BackupArchive.DATABASE + it }
    private val samples = "voiceprint-samples"
    private fun live(path: String) = if (path == samples) SampleAudioStore.directory(context) else File(data, path)
    private val paths = databases + trees + samples + "shared_prefs"

    fun prepare(replaceDatabase: Boolean) {
        clear()
        check(root.mkdirs())
        // 仅恢复设置时不动数据库及其日志。先准备好所有父目录，避免移动到一半才需要建目录。
        val entries = paths.filter { replaceDatabase || it !in databases }
        val rows = JSONArray()
        val moves = mutableListOf<Pair<File, File>>()
        for (path in entries) {
            val source = live(path)
            val exists = source.exists()
            rows.put(JSONObject().put("path", path).put("exists", exists))
            if (!exists) continue
            val saved = File(root, "original/$path")
            if (path == "shared_prefs") check(source.copyRecursively(saved))
            else {
                check(saved.parentFile!!.isDirectory || saved.parentFile!!.mkdirs())
                moves += source to saved
            }
        }
        // 旧系统 AtomicFile 首次写可能直接创建目标文件。完整写入并同步后才让 ready 可见。
        val part = File(root, "ready.part")
        part.outputStream().use { it.write(rows.toString().toByteArray()); it.fd.sync() }
        check(part.renameTo(manifest.baseFile))
        for ((source, saved) in moves) check(source.renameTo(saved))
    }

    fun rollback() {
        if (!ready) { clear(); return }
        val currentPrefs = File(data, "shared_prefs").listFiles().orEmpty()
            .filter { it.extension == "xml" }.map { it.nameWithoutExtension }.toSet()
        val rows = JSONArray(manifest.openRead().bufferedReader().use { it.readText() })
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val path = row.getString("path")
            require(path in paths)
            val saved = File(root, "original/$path")
            val target = live(path)
            if (!row.getBoolean("exists")) LeftoverFiles.discardRestore(target, context.noBackupFilesDir)
            else if (saved.exists()) {
                LeftoverFiles.discardRestore(target, context.noBackupFilesDir)
                target.parentFile!!.mkdirs()
                check(saved.renameTo(target))
            } else check(target.exists()) // 在移走前或移回后中断，原路径仍是旧数据。
        }
        // 同进程失败恢复时还要纠正 SharedPreferences 的内存缓存。
        val original = File(data, "shared_prefs").listFiles().orEmpty().filter { it.extension == "xml" }
        val names = original.map { it.nameWithoutExtension }.toSet()
        (currentPrefs - names).forEach { check(context.getSharedPreferences(it, 0).edit().clear().commit()) }
        original.forEach { BackupRestore.restorePreferences(context, it, replace = true) }
        app.resound.calendar.CalendarLinks.invalidateAfterRollback()
        context.recoveryStore().refresh()
    }

    fun clear() = LeftoverFiles.discardRestore(root)
}
