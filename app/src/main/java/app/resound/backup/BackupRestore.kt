package app.resound.backup

import app.resound.diagnostics.FailureNotes

import app.resound.data.CaptureDatabase
import app.resound.voiceprint.SampleAudioStore

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Process
import android.util.AtomicFile
import java.io.File
import app.resound.data.*
import app.resound.transcribe.migratePlayback
import kotlinx.coroutines.runBlocking

/** 恢复在下次进程启动、任何 Room/设置仓库初始化之前提交。
 * 修改前保存本机回滚副本；失败或中断时还原，不能打开混合版本数据。
 */
internal object BackupRestore {
    private fun pending(context: Context) = File(context.noBackupFilesDir, "backup-restore")
    /** 解析校验通过、还没拿到用户确认的恢复数据；确认后才挪到 pending 供下次启动提交 */
    private fun staged(context: Context) = File(context.noBackupFilesDir, "backup-restore-staged")
    private fun awaiting(context: Context) = File(context.noBackupFilesDir, "backup-restore-awaiting-confirm")
    fun hasStaged(context: Context) = staged(context).exists()
    /** 生产端暂存前打标记：下次启动不能直接提交，必须等用户确认 */
    fun markAwaitingConfirm(context: Context) { awaiting(context).createNewFile() }
    fun cancelStaged(context: Context) { staged(context).deleteRecursively(); awaiting(context).delete() }
    /** 用户点确认：暂存数据转为正式待恢复，关库重启；重启和关库由调用方注入以便测试 */
    fun confirmStaged(context: Context, closeDatabase: () -> Unit = {}, restart: () -> Unit = {}) {
        val source = staged(context)
        if (!source.exists()) throw BackupFailure("恢复数据已失效，请重新恢复")
        val target = pending(context)
        check(!target.exists()) { "已有待恢复数据，请重启 App" }
        check(source.renameTo(target))
        awaiting(context).delete()
        closeDatabase()
        restart()
    }
    fun restore(
        context: Context, client: RemoteStore, name: String, database: CaptureDatabase,
        storedPassphrase: String? = null, suppliedPassphrase: String? = null,
        closeDatabase: () -> Unit, restartProcess: () -> Unit,
        onStage: (String) -> Unit = {}, beforeStage: () -> Unit = {},
    ) {
        if (client.metadata(name) == null) throw BackupFailure("备份文件名无效")
        val download = File(context.cacheDir, "resound-restore-${java.util.UUID.randomUUID()}.download")
        try {
            onStage("正在下载备份…")
            client.download(name, download)
            restoreFile(context, download, database, storedPassphrase, suppliedPassphrase, closeDatabase, restartProcess,
                fetchBase = client::download, expectedName = name, onStage = onStage, beforeStage = beforeStage)
        } finally { download.delete() }
    }
    fun restoreFile(
        context: Context, source: File, database: CaptureDatabase,
        storedPassphrase: String? = null, suppliedPassphrase: String? = null,
        closeDatabase: () -> Unit, restartProcess: () -> Unit,
        fetchBase: ((String, File) -> Unit)? = null, expectedName: String? = null,
        onStage: (String) -> Unit = {}, beforeStage: () -> Unit = {},
    ) {
        if (DayVolumes.isBundle(source)) {
            val bundle = File(context.cacheDir, "resound-bundle-${java.util.UUID.randomUUID()}")
            try {
                onStage("正在解包历史备份…")
                DayVolumes.unzip(source, bundle, ::volumePath)
                restoreVolumes(context, DirectoryVolumeStore(bundle), database, storedPassphrase, suppliedPassphrase, closeDatabase, restartProcess,
                    onStage = onStage, beforeStage = beforeStage)
            } finally { bundle.deleteRecursively() }
            return
        }
        if (pending(context).exists()) throw BackupFailure("已有待恢复数据，请重启 App")
        val id = java.util.UUID.randomUUID()
        val workspace = File(context.cacheDir, "resound-restore-$id").apply { check(mkdirs()) }
        val verified = File(context.noBackupFilesDir, "resound-restore-$id")
        try {
            onStage("正在校验备份完整性…")
            IncrementalBackup.verify(source, verified, workspace, database.readSqlBlocking("PRAGMA user_version") { check(it.step()); it.getLong(0).toInt() },
                storedPassphrase, suppliedPassphrase, fetchBase, expectedName)
            // 先在隔离副本上走同一套 Room 迁移和 schema 校验，失败不替换本机数据。
            onStage("正在校验数据库兼容性…")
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
            onStage("正在保存本机快照…")
            snapshot(context, database)
            onStage("正在暂存恢复数据…")
            // 先落“待确认”标记再暂存：两步之间进程被杀时，重启也绝不能绕过用户确认自动提交。
            beforeStage()
            stage(context, verified)
            onStage("解析完成，等待确认")
            closeDatabase()
            restartProcess()
        } finally { workspace.deleteRecursively(); verified.deleteRecursively() }
    }
    fun restoreVolumes(context: Context, store: VolumeStore, database: CaptureDatabase,
        stored: String?, supplied: String?, closeDatabase: () -> Unit, restartProcess: () -> Unit,
        checkpoint: String? = null, onStage: (String) -> Unit = {}, beforeStage: () -> Unit = {}) {
        if (pending(context).exists()) throw BackupFailure("已有待恢复数据，请重启 App")
        val id = java.util.UUID.randomUUID()
        val work = File(context.cacheDir, "resound-restore-$id").apply { check(mkdirs()) }
        val verified = File(context.noBackupFilesDir, "resound-restore-$id")
        try {
            onStage("正在读取备份分卷…")
            val source = if (checkpoint == null) HistoryVolumes.latest(store, work) else HistoryVolumes.selected(store, checkpoint, work)
            onStage("正在校验备份完整性…")
            DayVolumes.restore(context, source, work, verified, stored, supplied, onProgress = onStage)
            onStage("正在保存本机快照…")
            snapshot(context, database)
            onStage("正在暂存恢复数据…")
            beforeStage()
            stage(context, verified)
            onStage("解析完成，等待确认")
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
    internal fun stage(context: Context, verified: File) {
        val target = staged(context)
        if (target.exists()) check(target.deleteRecursively())
        check(verified.renameTo(target))
    }
    fun applyPending(context: Context, beforeWrite: (String) -> Unit = {}) {
        val pending = pending(context)
        // 解析完但还在等用户确认的暂存数据不能自动提交；没有确认标记的（测试/旧流程）照旧提交。
        if (!pending.exists() && staged(context).exists() && !awaiting(context).exists()) staged(context).renameTo(pending)
        val done = File(context.noBackupFilesDir, "backup-restore-done")
        val journal = RestoreJournal(context)
        if (!pending.exists()) {
            // pending -> done 是提交点；此后启动不能再回滚覆盖新记录。
            if (done.exists()) {
                app.resound.importer.ImportCheckpoints.clearAfterRestore(context)
                journal.clear()
                done.deleteRecursively()
            }
            else if (journal.ready) { journal.rollback(); journal.clear() }
            return
        }
        fun failed() {
            val rejected = File(context.noBackupFilesDir, "backup-restore-failed")
            if (rejected.deleteRecursively()) pending.renameTo(rejected)
            context.getSharedPreferences("backup", 0).edit()
                .putString("error", "恢复未完成，已保留原来的数据；请检查存储空间后重新恢复").commit()
        }
        if (journal.ready) {
            journal.rollback(); failed(); journal.clear()
            return
        }
        try {
            journal.prepare()
            applyContents(context, pending, beforeWrite)
            check(done.deleteRecursively())
            check(pending.renameTo(done))
            // 下次进主页弹一次“恢复成功”卡片，用户点掉后清除
            context.getSharedPreferences("backup", 0).edit()
                .putBoolean("restoreJustCompleted", true).commit()
        } catch (caught: Exception) {
            FailureNotes.record("backup/BackupRestore.kt:128", caught)

            // 回滚失败仍须阻止初始化；不能把半恢复数据当正常数据继续运行。
            journal.rollback(); failed(); journal.clear()
            return
        }
        app.resound.importer.ImportCheckpoints.clearAfterRestore(context)
        journal.clear()
        done.deleteRecursively()
    }

    private fun applyContents(context: Context, pending: File, beforeWrite: (String) -> Unit) {
        val data = File(context.applicationInfo.dataDir)
        val db = File(data, BackupArchive.DATABASE)
        listOf("-wal", "-shm", "-journal").forEach { suffix ->
            val file = File(db.path + suffix); check(!file.exists() || file.delete())
        }
        // 回放副本不属于备份；恢复后旧样本不得借用本机残留文件或原录音。
        SampleAudioStore.afterRestore(context)
        // 缓存可重建；旧缓存不能混入恢复后的数据。
        check(File(data, BackupArchive.FEATURES).deleteRecursively())
        // 旧备份没有自定义模板时，也必须清掉本机的覆盖文本。
        check(File(data, BackupArchive.PROMPTS).deleteRecursively())
        check(File(data, BackupArchive.SKILLS).deleteRecursively())
        check(File(data, "files/night").deleteRecursively())
        val volumes = File(pending, "day-volumes").isFile
        // 日卷沿用既有顺序：先恢复设置再替换数据库，journal 仍负责整体回滚。
        if (volumes) BackupSettings.apply(context, pending)
        pending.walkTopDown().filter { it.isFile }.forEach { source ->
            val path = source.relativeTo(pending).invariantSeparatorsPath
            if (path in setOf("manifest.json", "settings.json", "secrets.json") || volumes && path == "day-volumes") return@forEach
            require(BackupArchive.allowed(path))
            beforeWrite(path)
            if (path.startsWith("shared_prefs/")) {
                writePreferences(context, source, replace = false, configurationOnly = true)
                return@forEach
            }
            val target = File(data, path).apply { parentFile!!.mkdirs() }
            val atomic = AtomicFile(target)
            val stream = atomic.startWrite()
            try { source.inputStream().use { it.copyTo(stream) }; atomic.finishWrite(stream) }
            catch (e: Exception) { atomic.failWrite(stream); throw e }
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
