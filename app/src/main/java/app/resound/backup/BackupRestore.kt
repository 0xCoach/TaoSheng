package app.resound.backup

import app.resound.diagnostics.FailureNotes

import app.resound.data.CaptureDatabase
import app.resound.voiceprint.SampleAudioStore

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Process
import app.resound.platform.LeftoverFiles
import java.io.File
import app.resound.data.*
import app.resound.transcribe.migratePlayback
import kotlinx.coroutines.runBlocking

/** 恢复在下次进程启动、任何 Room/设置仓库初始化之前提交。
 * 修改前保存本机回滚副本；失败或中断时还原，不能打开混合版本数据。
 */
internal object BackupRestore {
    const val CHECKING = "正在检查备份，记录多的话要几分钟…"
    private const val SNAPSHOT = "正在给手机上现在的记录留一份快照…"
    private const val RESTARTING = "准备好了，正在重启…"
    /** 重启后首页提示一次“恢复成功”；只在恢复已经提交后写，写不进去也不影响恢复结果 */
    const val JUST_RESTORED = "restoreJustCompleted"
    private fun announce(context: Context) {
        context.getSharedPreferences("backup", 0).edit().putBoolean(JUST_RESTORED, true).commit()
    }
    private fun pending(context: Context) = File(context.noBackupFilesDir, "backup-restore")
    fun restore(
        context: Context, client: RemoteStore, name: String, database: CaptureDatabase,
        storedPassphrase: String? = null, suppliedPassphrase: String? = null,
        closeDatabase: () -> Unit, restartProcess: () -> Unit, onProgress: (String) -> Unit = {},
    ) {
        if (client.metadata(name) == null) throw BackupFailure("备份文件名无效")
        val download = File(context.cacheDir, "resound-restore-${java.util.UUID.randomUUID()}.download")
        try {
            onProgress("正在下载备份…")
            client.download(name, download)
            restoreFile(context, download, database, storedPassphrase, suppliedPassphrase, closeDatabase, restartProcess,
                fetchBase = client::download, expectedName = name, onProgress = onProgress)
        } finally { download.delete() }
    }
    fun restoreFile(
        context: Context, source: File, database: CaptureDatabase,
        storedPassphrase: String? = null, suppliedPassphrase: String? = null,
        closeDatabase: () -> Unit, restartProcess: () -> Unit,
        fetchBase: ((String, File) -> Unit)? = null, expectedName: String? = null, onProgress: (String) -> Unit = {},
    ) {
        if (DayVolumes.isBundle(source)) {
            val bundle = File(context.cacheDir, "resound-bundle-${java.util.UUID.randomUUID()}")
            try {
                onProgress("正在读取备份…")
                DayVolumes.unzip(source, bundle, ::volumePath)
                restoreVolumes(context, DirectoryVolumeStore(bundle), database, storedPassphrase, suppliedPassphrase, closeDatabase, restartProcess, onProgress = onProgress)
            } finally { bundle.deleteRecursively() }
            return
        }
        if (pending(context).exists()) throw BackupFailure("已有待恢复数据，请重启 App")
        val id = java.util.UUID.randomUUID()
        val workspace = File(context.cacheDir, "resound-restore-$id").apply { check(mkdirs()) }
        val verified = File(context.noBackupFilesDir, "resound-restore-$id")
        try {
            onProgress(CHECKING)
            IncrementalBackup.verify(source, verified, workspace, database.readSqlBlocking("PRAGMA user_version") { check(it.step()); it.getLong(0).toInt() },
                storedPassphrase, suppliedPassphrase, fetchBase, expectedName)
            // 先在隔离副本上走同一套 Room 迁移和 schema 校验，失败不替换本机数据。
            try {
                val migrated = CaptureDatabase.open(context, File(verified, BackupArchive.DATABASE).absolutePath)
                try {
                    runBlocking {
                        // 整库 ZIP 可能携带来源手机的本地文件状态和远端备份水位。
                        migrated.writeTransaction {
                            migrated.writeSql("UPDATE segments SET localAudio=0 WHERE localAudio!=0")
                            if (migrated.readSql("SELECT 1 FROM sqlite_master WHERE name='volume_checkpoints'") { it.step() }) {
                                migrated.writeSql("DELETE FROM volume_checkpoints")
                            }
                        }
                        migrated.checkpoint("TRUNCATE")
                    }
                } finally { migrated.close() }
                listOf("-wal", "-shm", "-journal", ".lck").forEach { File(File(verified, BackupArchive.DATABASE).path + it).delete() }
            } catch (caught: Exception) {
                FailureNotes.record("backup/BackupRestore.kt:62", caught)
                throw BackupFailure("备份数据库迁移或校验失败，未恢复数据") }
            onProgress(SNAPSHOT)
            snapshot(context, database)
            stage(context, verified)
            onProgress(RESTARTING)
            closeDatabase()
            restartProcess()
        } finally { workspace.deleteRecursively(); verified.deleteRecursively() }
    }
    fun restoreVolumes(context: Context, store: VolumeStore, database: CaptureDatabase,
        stored: String?, supplied: String?, closeDatabase: () -> Unit, restartProcess: () -> Unit, checkpoint: String? = null,
        onProgress: (String) -> Unit = {}) {
        if (pending(context).exists()) throw BackupFailure("已有待恢复数据，请重启 App")
        val id = java.util.UUID.randomUUID()
        val work = File(context.cacheDir, "resound-restore-$id").apply { check(mkdirs()) }
        val verified = File(context.noBackupFilesDir, "resound-restore-$id")
        try {
            onProgress("正在读取备份…")
            val source = if (checkpoint == null) HistoryVolumes.latest(store, work) else HistoryVolumes.selected(store, checkpoint, work)
            DayVolumes.restore(context, source, work, verified, stored, supplied, onProgress)
            onProgress(SNAPSHOT)
            snapshot(context, database)
            stage(context, verified)
            onProgress(RESTARTING)
            closeDatabase()
            restartProcess()
        } finally { work.deleteRecursively(); verified.deleteRecursively() }
    }
    private fun snapshot(context: Context, database: CaptureDatabase) {
        val directory = File(context.noBackupFilesDir, "before-restore").apply { check(isDirectory || mkdirs()) }
        val id = java.util.UUID.randomUUID()
        val stage = File(directory, ".$id-content").apply { check(mkdirs()) }
        val part = File(directory, ".$id.part")
        try {
            DayVolumes.export(context, database, stage, part, null)
            check(part.renameTo(File(directory, "$id.zip")))
        } finally { stage.deleteRecursively(); part.delete() }
    }
    fun clearSnapshots(context: Context) {
        // 上传成功后才调用；清理失败不把成功上传误报成失败。
        File(context.noBackupFilesDir, "before-restore").deleteRecursively()
    }
    // 私有暂存目录由校验流程独占。把大量声纹和夜间片段的逐项检查放在重启前的 IO 任务里。
    private const val CHECKED_TREES = ".checked-trees"
    private fun validateTrees(dir: File) {
        for (path in RestoreJournal.trees) {
            val tree = File(dir, path)
            if (!tree.exists()) continue
            require(tree.isDirectory)
            tree.walkTopDown().onFail { _, error -> throw error }.forEach { file ->
                require(!java.nio.file.Files.isSymbolicLink(file.toPath()))
                if (!file.isDirectory) require(file.isFile && BackupArchive.allowed(file.relativeTo(dir).invariantSeparatorsPath))
            }
        }
    }

    fun stage(context: Context, verified: File) {
        val target = pending(context)
        check(!target.exists()) { "已有待恢复数据" }
        validateTrees(verified)
        check(File(verified, CHECKED_TREES).createNewFile())
        check(verified.renameTo(target))
    }
    fun applyPending(context: Context, beforeWrite: (String) -> Unit = {}) {
        val pending = pending(context)
        val done = File(context.noBackupFilesDir, "backup-restore-done")
        val journal = RestoreJournal(context)
        if (!pending.exists()) {
            // pending -> done 是提交点；此后启动不能再回滚覆盖新记录。
            if (done.exists()) {
                app.resound.importer.ImportCheckpoints.clearAfterRestore(context)
                journal.clear()
                announce(context)
                LeftoverFiles.discardRestore(done)
            }
            else if (journal.ready) { journal.rollback(); journal.clear() }
            return
        }
        fun failed() {
            val rejected = File(context.noBackupFilesDir, "backup-restore-failed")
            LeftoverFiles.discardRestore(rejected)
            // 暂存目录的部分文件可能已移到正式位置，必须隔离后才能清除回滚标记。
            check(pending.renameTo(rejected))
            context.getSharedPreferences("backup", 0).edit()
                .putString("error", "恢复未完成，已保留原来的数据；请检查存储空间后重新恢复").commit()
        }
        if (journal.ready) {
            journal.rollback(); failed(); journal.clear()
            return
        }
        try {
            // 兼容在旧版上完成暂存、在新版上首次启动的恢复。
            if (!File(pending, CHECKED_TREES).isFile) validateTrees(pending)
            val replaceDatabase = File(pending, BackupArchive.DATABASE).isFile
            // 完整备份缺库时不能降级为仅恢复配置，否则会把旧记录和新设置拼在一起。
            require(replaceDatabase || (!File(pending, "manifest.json").exists() && !File(pending, "day-volumes").exists()))
            journal.prepare(replaceDatabase)
            applyContents(context, pending, beforeWrite)
            LeftoverFiles.discardRestore(done)
            check(pending.renameTo(done))
        } catch (caught: Exception) {
            FailureNotes.record("backup/BackupRestore.kt:128", caught)

            // 回滚失败仍须阻止初始化；不能把半恢复数据当正常数据继续运行。
            journal.rollback(); failed(); journal.clear()
            return
        }
        app.resound.importer.ImportCheckpoints.clearAfterRestore(context)
        journal.clear()
        announce(context)
        LeftoverFiles.discardRestore(done)
    }

    private fun applyContents(context: Context, pending: File, beforeWrite: (String) -> Unit) {
        val data = File(context.applicationInfo.dataDir)
        // 老库、WAL、样本和自定义目录已整体移入 journal。恢复后禁止回退到旧录音。
        SampleAudioStore.afterRestore(context)
        val volumes = File(pending, "day-volumes").isFile
        if (volumes) BackupSettings.apply(context, pending)

        // 与回滚目录在同一文件系统。新库已在隔离区校验和 checkpoint，启动时不再复制大文件。
        for (path in listOf(BackupArchive.DATABASE) + RestoreJournal.trees) {
            val source = File(pending, path)
            if (!source.exists()) continue
            require(if (path == BackupArchive.DATABASE) source.isFile else source.isDirectory)
            beforeWrite(path)
            val target = File(data, path)
            check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs())
            check(!target.exists() && source.renameTo(target))
        }
        val metadata = setOf("manifest.json", "settings.json", "secrets.json", CHECKED_TREES)
        pending.walkTopDown().onFail { _, error -> throw error }.filter { it.isFile }.forEach { source ->
            val path = source.relativeTo(pending).invariantSeparatorsPath
            if (path in metadata || volumes && path == "day-volumes") return@forEach
            require(path.startsWith("shared_prefs/") && BackupArchive.allowed(path))
            beforeWrite(path)
            writePreferences(context, source, replace = false, configurationOnly = true)
        }
        val settings = File(pending, "settings.json")
        val secrets = File(pending, "secrets.json")
        require(settings.isFile == secrets.isFile)
        if (!volumes && settings.isFile) BackupSettings.apply(context, pending)
        // 队列是运行时数据，不能继续发送恢复前的消息；密钥与未出现的设置项全部保留。
        check(context.getSharedPreferences("push-retries", Context.MODE_PRIVATE).edit().clear().commit())
        check(context.getSharedPreferences("digest-state", Context.MODE_PRIVATE).edit().clear().commit())
        // 卡 296：待办编号随恢复的数据库变了，“哪条已在日历”的记录对不上，清掉（日历里的日程不动）
        app.resound.calendar.CalendarLinks.clear(context)
        // 恢复后的数据库可能来自旧版本，需重新检查其中的环境音证据。
        check(context.getSharedPreferences(app.resound.envsound.EnvSoundHistory.PREFS, Context.MODE_PRIVATE).edit().clear().commit())
    }
    internal fun restorePreferences(context: Context, source: File, replace: Boolean = false) =
        writePreferences(context, source, replace, configurationOnly = false)

    private fun writePreferences(context: Context, source: File, replace: Boolean, configurationOnly: Boolean) {
        val parser = android.util.Xml.newPullParser()
        val edit = context.getSharedPreferences(source.nameWithoutExtension, Context.MODE_PRIVATE).edit()
        val restorePlayback = configurationOnly && source.nameWithoutExtension == "transcribe"
        var hasPlaybackMode = false
        var skipPlayback: Boolean? = null
        var playbackDigest: Boolean? = null
        if (replace) edit.clear()
        // 旧完整 ZIP 没有 cloud 字段；后续读到新字段会覆盖此默认值。
        if (!replace && source.nameWithoutExtension == "backup") edit.putString("cloud", CloudKind.Nutstore.name)
        source.inputStream().use { input ->
            parser.setInput(input, "UTF-8")
            while (parser.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != org.xmlpull.v1.XmlPullParser.START_TAG) continue
                val name = parser.getAttributeValue(null, "name") ?: continue
                if (!replace && name in app.resound.backup.PreferenceBackupPolicy.asrKeys) continue
                // 导入旧 XML 也过滤运行字段；本机 journal 回滚不经过此过滤，仍完整还原。
                if (configurationOnly && !BackupSettings.setting(source.nameWithoutExtension, name)) continue
                val value = parser.getAttributeValue(null, "value")
                when (parser.name) {
                    "string" -> {
                        val text = parser.nextText()
                        if (restorePlayback && name == "playbackMode") hasPlaybackMode = true
                        edit.putString(name, if (configurationOnly) PreferenceBackupPolicy.stringValue(source.nameWithoutExtension, name, text) else text)
                    }
                    "boolean" -> {
                        val flag = value.toBooleanStrict()
                        if (restorePlayback && name == "skipPlayback") skipPlayback = flag
                        if (restorePlayback && name == "includePlaybackDigest") playbackDigest = flag
                        edit.putBoolean(name, flag)
                    }
                    "int" -> edit.putInt(name, value.toInt())
                    "long" -> edit.putLong(name, value.toLong())
                    "float" -> edit.putFloat(name, value.toFloat())
                    "set" -> {
                        val entries = mutableSetOf<String>()
                        while (!(parser.next() == org.xmlpull.v1.XmlPullParser.END_TAG && parser.name == "set")) {
                            if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "string") entries += parser.nextText()
                        }
                        edit.putStringSet(name, entries)
                    }
                }
            }
        }
        if (restorePlayback && !hasPlaybackMode && (skipPlayback != null || playbackDigest != null))
            edit.putString("playbackMode", migratePlayback(skipPlayback, playbackDigest).name)
        check(edit.commit())
    }

    fun restart(context: Context) {
        val launch = requireNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
        val intent = Intent.makeRestartActivityTask(launch.component)
        val pending = PendingIntent.getActivity(context, 1010, intent, PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        context.getSystemService(AlarmManager::class.java).set(AlarmManager.RTC, System.currentTimeMillis() + 1500, pending)
        Process.killProcess(Process.myPid())
    }
}
