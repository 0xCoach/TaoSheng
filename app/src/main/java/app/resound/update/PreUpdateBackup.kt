package app.resound.update

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Xml
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.resound.backup.BackupArchive
import app.resound.backup.BackupRepository
import app.resound.backup.BackupScheduler
import app.resound.data.CaptureDatabase
import app.resound.data.checkpoint
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

internal class PreUpdateBackup(
    private val context: Context,
    private val database: CaptureDatabase,
    private val backup: BackupRepository,
    private val log: (String) -> Unit,
) {
    /** [progress]：给更新页看的步骤和整体进度。本机快照占前 30%，其余按要做的备份平分 */
    suspend fun run(progress: (String, Float) -> Unit = { _, _ -> }) {
        val start = System.nanoTime()
        progress("正在保存本机数据", 0.05f)
        try { snapshot(); log("backup_private ms=${elapsed(start)} result=ok") }
        catch (e: Exception) { log("backup_private ms=${elapsed(start)} failure=${reason(e)}"); throw e }
        // 卡 210：本机文件夹 / 云端 6 小时内成功备份过就跳过（升级出问题靠上面的本机快照；这两处防的是卸载重装，几小时内的差别不值得每次等几分钟）
        val now = System.currentTimeMillis()
        fun recent(at: Long?) = at != null && now - at in 0 until RECENT
        val localRecent = backup.local.value.folder != null && recent(backup.local.value.lastAt)
        val cloudRecent = backup.state.value.account != null && backup.state.value.hasPassword && recent(backup.state.value.lastBackupAt)
        val local = backup.local.value.folder != null && !localRecent
        val cloud = backup.state.value.account != null && backup.state.value.hasPassword && !cloudRecent
        if (localRecent || cloudRecent) log("backup_optional skipped_recent local=$localRecent cloud=$cloudRecent")
        val total = listOf(local, cloud).count { it }
        if (total == 0) { progress(if (localRecent || cloudRecent) "最近已备份，这次跳过" else "备份完成", 1f); return }
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        fun waiting() = listOfNotNull("本机文件夹".takeIf { local }, "云端存储".takeIf { cloud }).joinToString("和")
        progress("正在备份到${waiting()}（最多 3 分钟）", 0.3f)
        // 两种现有备份均先触发，再一起等；总共最多三分钟，不叠加为六分钟。
        val completed = withTimeoutOrNull(3 * 60 * 1000L) {
            coroutineScope {
                val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
                fun finished(name: String) {
                    val n = done.incrementAndGet()
                    progress(if (n < total) "${name}已备份，还在备份另一处" else "备份完成", 0.3f + 0.7f * n / total)
                }
                if (local) jobs += async { optional(true); finished("本机文件夹") }
                if (cloud) jobs += async { optional(false); finished("云端存储") }
                jobs.awaitAll()
            }
            true
        }
        if (completed == null) log("backup_optional ms=${elapsed(start)} failure=timeout")
    }

    companion object {
        private const val RECENT = 6 * 60 * 60 * 1000L
        private const val KEEP = 7 * 24 * 60 * 60 * 1000L
        private val snapshotLock = Any()
        internal val DIRECTORIES = listOf("pre-update", "pre-update-staging", "pre-update-previous", "pre-update-legacy")

        /** 卡 376：删掉 [before] 之前存下的副本，返回腾出的字节数。与存副本互斥，不会删到正在写的那份。 */
        internal fun deleteCopies(filesDir: File, before: Long): Long = synchronized(snapshotLock) {
            File(filesDir, "pre-update").listFiles().orEmpty()
                .filter { it.isDirectory && (it.name.toLongOrNull() ?: Long.MAX_VALUE) < before }
                .sumOf { copy ->
                    val bytes = copy.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
                    if (copy.deleteRecursively()) bytes else 0L
                }
        }

        /** 首次启动收起旧副本；删除中断或失败时，下次启动会继续。 */
        internal fun cleanUpOnStartup(context: Context, now: Long = System.currentTimeMillis()) = synchronized(snapshotLock) {
            val target = File(context.filesDir, "pre-update")
            val stage = File(context.filesDir, "pre-update-staging")
            val previous = File(context.filesDir, "pre-update-previous")
            val legacy = File(context.filesDir, "pre-update-legacy")
            if (!target.exists() && !previous.exists() && !legacy.exists()) return@synchronized

            migrateLegacy(target, previous, legacy)
            // 新版能正常启动并已用了 7 天，更新前的副本不再需要；它和数据库一样大。
            deleteCopies(context.filesDir, now - KEEP)
            val copies = copies(target)
            if (copies.size <= 1 && !stage.exists()) return@synchronized
            val latest = copies.sortedByDescending { it.name.toLongOrNull() ?: 0L }.firstOrNull { copy ->
                try { verifyDatabase(File(copy, BackupArchive.DATABASE)); true }
                catch (e: Exception) {
                    UpdateDiagnostics.record(context, "backup_private cleanup_verify=${reason(e)}")
                    false
                }
            } ?: return@synchronized
            keepOnly(target, latest)
            check(stage.deleteRecursively())
        }

        private fun migrateLegacy(target: File, previous: File, legacy: File) {
            // 兼容早期单份目录，以及改名后进程退出留下的旧目录。整个目录移动，副本始终在磁盘上。
            if (File(target, "databases").exists()) {
                check(!legacy.exists())
                check(target.renameTo(legacy))
            }
            check(target.isDirectory || target.mkdirs())
            for (old in listOf(legacy, previous).filter { it.exists() }) {
                // 用改名前的时间排序。遇到同一毫秒，优先保留已发布的副本。
                var savedAt = old.lastModified()
                while (snapshotDirectory(target, savedAt).exists()) savedAt--
                check(old.renameTo(snapshotDirectory(target, savedAt)))
            }
        }

        private fun copies(target: File) = checkNotNull(target.listFiles()).filter { it.isDirectory }

        private fun snapshotDirectory(target: File, at: Long) = File(target, "%019d".format(Locale.ROOT, at))

        private fun keepOnly(target: File, latest: File) {
            copies(target).filter { it != latest }.forEach { check(it.deleteRecursively()) }
        }

        internal fun verifyDatabase(file: File) {
            check(file.isFile && file.length() > 0) { "snapshot_database_missing" }
            // 副本是本应用私有的，读写打开：SQLite 3.44～3.45（安卓 15/16 自带）检查 FTS 表时会执行一次写语句，
            // 只读打开会让 quick_check 报“无法校验倒排索引”，好副本被误判为坏。
            // 空的出错处理避免 SQLite 默认删除损坏文件；不建 android_metadata，副本内容不变。
            try {
                SQLiteDatabase.openDatabase(file.path, null,
                    SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS) { }.use { database ->
                    database.rawQuery("PRAGMA quick_check(1)", null).use {
                        check(it.moveToFirst() && it.getString(0) == "ok") { "snapshot_quick_check_failed" }
                    }
                }
            } finally { File(file.path + "-journal").delete() } // 系统默认日志模式可能留下空日志文件
        }
    }

    internal fun snapshot() = synchronized(snapshotLock) {
        val stage = File(context.filesDir, "pre-update-staging")
        val target = File(context.filesDir, "pre-update")
        migrateLegacy(target, File(context.filesDir, "pre-update-previous"), File(context.filesDir, "pre-update-legacy"))
        check(stage.deleteRecursively()); check(stage.mkdirs())
        try {
            kotlinx.coroutines.runBlocking { database.checkpoint("FULL") }
            val db = File(stage, BackupArchive.DATABASE).apply { check(parentFile!!.mkdirs()) }
            // 复用已有的事务内主库 + WAL 复制及副本检查点，防止检查点之后的新写入造成不一致。
            BackupArchive.snapshot(database, db)
            val prefs = File(context.applicationInfo.dataDir, "shared_prefs")
            val output = File(stage, "shared_prefs").apply { check(mkdirs()) }
            if (prefs.exists()) {
                val files = checkNotNull(prefs.listFiles())
                files.filter { it.name.endsWith(".xml") || it.name.endsWith(".xml.bak") }
                    .map { it.name.removeSuffix(".bak").removeSuffix(".xml") }.distinct().forEach { name ->
                        // 从内存快照写出原生 SharedPreferences XML，包含尚未落盘的 apply，且避开复制时的原子换名竞态。
                        writePreferences(context.getSharedPreferences(name, Context.MODE_PRIVATE).all, File(output, "$name.xml"))
                    }
            }
            File(stage, "snapshot.txt").writeText("涛声更新前备份\nat=${System.currentTimeMillis()}\ndatabaseVersion=${CaptureDatabase.VERSION}\n")
            verifyDatabase(db)
            val latest = copies(target).maxOfOrNull { it.name.toLongOrNull() ?: 0L } ?: 0L
            val published = snapshotDirectory(target, maxOf(System.currentTimeMillis(), latest + 1))
            check(stage.renameTo(published)) { "snapshot_publish_failed" }
            keepOnly(target, published)
        } finally { stage.deleteRecursively() }
    }

    private suspend fun optional(local: Boolean) {
        val start = System.nanoTime()
        try {
            val manager = WorkManager.getInstance(context)
            val name = if (local) BackupScheduler.LOCAL_IMMEDIATE else BackupScheduler.IMMEDIATE
            val before = manager.getWorkInfosForUniqueWorkFlow(name).first()
            val known = before.map { it.id }.toSet()
            val unfinished = before.filter { !it.state.isFinished }.map { it.id }.toSet()
            val oldAt = if (local) backup.local.value.lastAt else backup.state.value.lastBackupAt
            if (local) backup.backupLocalNow() else backup.backupNow()
            // KEEP 可能复用已有任务；只等待本次新任务或原本尚未结束的任务，不能把旧 SUCCEEDED 当本次成功。
            val results = manager.getWorkInfosForUniqueWorkFlow(name).first { list ->
                list.any { (it.id !in known || it.id in unfinished) &&
                    (it.state.isFinished || it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount > 0) }
            }
            val result = results.first { it.id !in known || it.id in unfinished }
            val error = if (local) backup.local.value.lastError else backup.state.value.lastError
            val at = if (local) backup.local.value.lastAt else backup.state.value.lastBackupAt
            val ok = result.state == WorkInfo.State.SUCCEEDED && error == null && at != null && at != oldAt
            log("backup_optional local=$local ms=${elapsed(start)} result=${if (ok) "ok" else "failed"}")
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { log("backup_optional local=$local ms=${elapsed(start)} failure=${reason(e)}") }
    }

    private fun writePreferences(values: Map<String, *>, target: File) {
        FileOutputStream(target).use { output ->
            val xml = Xml.newSerializer().apply { setOutput(output, "UTF-8"); startDocument("UTF-8", true); startTag(null, "map") }
            for ((name, value) in values) {
                val tag = when (value) {
                    is Boolean -> "boolean"; is Int -> "int"; is Long -> "long"; is Float -> "float"
                    is String -> "string"; is Set<*> -> "set"; else -> error("unsupported_preference")
                }
                xml.startTag(null, tag).attribute(null, "name", name)
                when (value) {
                    is String -> xml.text(value)
                    is Set<*> -> value.forEach { xml.startTag(null, "string").text(it as String).endTag(null, "string") }
                    else -> xml.attribute(null, "value", value.toString())
                }
                xml.endTag(null, tag)
            }
            xml.endTag(null, "map"); xml.endDocument(); xml.flush(); output.fd.sync()
        }
    }
}
