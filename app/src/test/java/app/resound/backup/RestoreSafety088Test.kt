package app.resound.backup

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class RestoreSafety088Test {
    private fun checkRollback(interrupted: Boolean) {
        val context = RuntimeEnvironment.getApplication()
        val db = File(context.applicationInfo.dataDir, BackupArchive.DATABASE).apply { parentFile!!.mkdirs(); writeText("original-db") }
        val prefs = context.getSharedPreferences("asr-speed", 0)
        val stage = File(context.cacheDir, "restore-test-stage").apply { deleteRecursively(); mkdirs() }
        listOf("backup-restore", "backup-restore-done", "backup-restore-failed", "restore-journal")
            .forEach { File(context.noBackupFilesDir, it).deleteRecursively() }
        try {
            prefs.edit().putString("history", "restored-value").commit()
            BackupSettings.capture(context, stage) { _, _ -> "synthetic" }
            prefs.edit().putString("history", "original-value").commit()
            File(stage, "day-volumes").writeText("")
            File(stage, BackupArchive.DATABASE).apply { parentFile!!.mkdirs(); writeText("restored-db") }
            BackupRestore.stage(context, stage)
            try {
                BackupRestore.applyPending(context) { path ->
                    if (path == BackupArchive.DATABASE) {
                        assertEquals("restored-value", prefs.getString("history", null))
                        db.writeText("partial-db")
                        if (interrupted) throw SimulatedProcessDeath()
                        throw IOException("synthetic disk error")
                    }
                }
                assertFalse(interrupted)
            } catch (_: SimulatedProcessDeath) { assertTrue(interrupted) }
            if (interrupted) BackupRestore.applyPending(context)
            assertEquals("original-db", db.readText())
            assertEquals("original-value", prefs.getString("history", null))
            assertFalse(File(context.noBackupFilesDir, "backup-restore").exists())
            assertTrue(context.getSharedPreferences("backup", 0).getString("error", "")!!.contains("已保留原来的数据"))
            BackupRestore.applyPending(context) // 下次启动不再重试坏恢复或覆盖原数据。
            assertEquals("original-db", db.readText())
        } finally {
            db.delete(); stage.deleteRecursively()
            listOf("backup-restore", "backup-restore-done", "backup-restore-failed", "restore-journal")
                .forEach { File(context.noBackupFilesDir, it).deleteRecursively() }
        }
    }
    private class SimulatedProcessDeath : Error()
    @Test fun ioFailureRollsBackFilesAndCachedSettings() = checkRollback(false)
    @Test fun interruptedRestoreRollsBackOnNextStartup() = checkRollback(true)

    @Test fun interruptedAfterDatabaseSwapRestoresWholeOldGeneration() {
        val ctx = RuntimeEnvironment.getApplication()
        val data = File(ctx.applicationInfo.dataDir)
        val stage = File(ctx.cacheDir, "swap-interrupted")
        val features = BackupArchive.FEATURES + "a".repeat(64)
        val paths = listOf(BackupArchive.DATABASE, BackupArchive.DATABASE + "-wal", BackupArchive.DATABASE + "-shm",
            features, "files/night/1/1-a.ogg", "files/skills/overrides.json")
        val sample = File(app.resound.voiceprint.SampleAudioStore.directory(ctx), "local-1.wav")
        fun put(root: File, path: String, value: String) = File(root, path).apply { parentFile!!.mkdirs(); writeText(value) }
        try {
            for (path in paths) put(data, path, "old-$path")
            sample.parentFile!!.mkdirs(); sample.writeText("original")
            put(stage, BackupArchive.DATABASE, "new-db")
            put(stage, features, "new-feature")
            put(stage, "files/night/1/1-a.ogg", "new-night")
            BackupRestore.stage(ctx, stage)
            assertThrows(SimulatedProcessDeath::class.java) {
                BackupRestore.applyPending(ctx) { path ->
                    if (path == "files/night") {
                        assertEquals("new-db", File(data, BackupArchive.DATABASE).readText())
                        assertEquals("new-feature", File(data, features).readText())
                        assertFalse(File(data, BackupArchive.DATABASE + "-wal").exists())
                        throw SimulatedProcessDeath()
                    }
                }
            }
            BackupRestore.applyPending(ctx)
            for (path in paths) assertEquals("old-$path", File(data, path).readText())
            assertEquals("original", sample.readText())
            assertFalse(File(ctx.noBackupFilesDir, "restore-journal").exists())
        } finally { paths.forEach { File(data,it).delete() }; sample.delete() }
    }

    @Test fun swapsVerifiedDatabaseAndDirectoriesWithoutRecopyingAndReclaimsOldFiles() {
        val ctx = RuntimeEnvironment.getApplication()
        val data = File(ctx.applicationInfo.dataDir)
        val stage = File(ctx.cacheDir, "swap-success")
        val db = File(data, BackupArchive.DATABASE)
        val wal = File(db.path + "-wal")
        val features = BackupArchive.FEATURES + "b".repeat(64)
        fun key(file: File) = checkNotNull(Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).fileKey())
        try {
            db.parentFile!!.mkdirs(); db.writeText("old"); wal.writeText("old-wal")
            val dbKey = key(File(stage, BackupArchive.DATABASE).apply { parentFile!!.mkdirs(); writeText("new") })
            val featureKey = key(File(stage, features).apply { parentFile!!.mkdirs(); writeText("feature") })
            BackupRestore.stage(ctx, stage)
            BackupRestore.applyPending(ctx)
            app.resound.platform.LeftoverFiles.clean(ctx.cacheDir, ctx.noBackupFilesDir, 0L)
            assertEquals(dbKey, key(db))
            assertEquals(featureKey, key(File(data, features)))
            assertFalse(wal.exists())
            assertFalse(ctx.noBackupFilesDir.listFiles()!!.any { it.name.startsWith("restore-discard-") })
        } finally { db.delete(); wal.delete(); File(data, features).delete() }
    }

    @Test fun missingStagedDatabaseCannotApplyPartialBackup() {
        val ctx = RuntimeEnvironment.getApplication()
        val db = File(ctx.applicationInfo.dataDir, BackupArchive.DATABASE).apply { parentFile!!.mkdirs(); writeText("original") }
        val stage = File(ctx.cacheDir, "missing-database").apply { mkdirs() }
        try {
            File(stage, "manifest.json").writeText("{}")
            File(stage, BackupArchive.DATABASE).apply { parentFile!!.mkdirs(); writeText("new") }
            BackupRestore.stage(ctx, stage)
            check(File(ctx.noBackupFilesDir, "backup-restore/" + BackupArchive.DATABASE).delete())
            BackupRestore.applyPending(ctx)
            assertEquals("original", db.readText())
            assertNotNull(ctx.getSharedPreferences("backup", 0).getString("error", null))
        } finally { db.delete() }
    }
}
