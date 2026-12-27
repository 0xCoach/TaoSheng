package app.resound.update

import app.resound.data.testSql
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import app.resound.backup.BackupRepository
import app.resound.backup.BackupState
import app.resound.data.CaptureDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class UpdateAndroidTest {
    @Test fun checkpointSnapshotIncludesWalAndPreferencesAndKeepsLatestCopy() = withBackup { context, database, backup ->
        val target = File(context.filesDir, "pre-update")
        val sql = database.testSql
        sql.execSQL("CREATE TABLE update_backup_probe(value TEXT)")
        sql.execSQL("INSERT INTO update_backup_probe VALUES('before')")
        context.getSharedPreferences("voice-input", 0).edit().putBoolean("enabled", true).putString("probe", "涛声<&").apply()
        backup.snapshot()
        val first = target.listFiles()!!.single()
        val earlier = (1L..2L).map { File(target, it.toString().padStart(19, '0')) }
        earlier.forEach { check(first.copyRecursively(it)) }

        sql.execSQL("UPDATE update_backup_probe SET value='latest'")
        backup.snapshot()

        val latest = target.listFiles()!!.single()
        assertTrue(latest.name > first.name)
        assertFalse(first.exists())
        assertTrue(earlier.none { it.exists() })
        SQLiteDatabase.openDatabase(File(latest, "databases/capture.db").path, null, SQLiteDatabase.OPEN_READONLY).use { copy ->
            copy.rawQuery("SELECT value FROM update_backup_probe", null).use { cursor ->
                assertTrue(cursor.moveToFirst()); assertEquals("latest", cursor.getString(0))
            }
            copy.rawQuery("PRAGMA quick_check", null).use { cursor -> assertTrue(cursor.moveToFirst()); assertEquals("ok", cursor.getString(0)) }
        }
        val prefs = File(latest, "shared_prefs/voice-input.xml").readText()
        assertTrue(prefs.contains("enabled")); assertTrue(prefs.contains("涛声&lt;&amp;"))
        assertFalse(File(context.filesDir, "pre-update-staging").exists())
    }

    @Test fun snapshotFailureAfterDatabaseCopyPreservesPublishedCopy() = withBackup { context, database, backup ->
        context.getSharedPreferences("voice-input", 0).edit().putBoolean("enabled", true).commit()
        backup.snapshot()
        val target = File(context.filesDir, "pre-update")
        val previous = target.listFiles()!!.single()
        val stage = File(context.filesDir, "pre-update-staging")
        val failingContext = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                assertTrue(File(stage, "databases/capture.db").length() > 0)
                throw IOException("无法读取设置")
            }
        }

        assertThrows(IOException::class.java) { PreUpdateBackup(failingContext, database, EmptyBackup(), {}).snapshot() }

        assertEquals(previous, target.listFiles()!!.single())
        assertTrue(File(previous, "databases/capture.db").length() > 0)
        assertFalse(stage.exists())
    }

    @Test fun startupMigratesOldLayoutAndKeepsNewestUsableCopy() = withBackup { context, _, backup ->
        backup.snapshot()
        val target = File(context.filesDir, "pre-update")
        val previous = File(context.filesDir, "pre-update-previous")
        val legacy = File(context.filesDir, "pre-update-legacy")
        val stage = File(context.filesDir, "pre-update-staging")
        val saved = target.listFiles()!!.single()
        check(saved.copyRecursively(previous))
        check(previous.setLastModified(1000))
        check(saved.renameTo(legacy))
        check(target.delete())
        check(legacy.renameTo(target))
        check(target.setLastModified(2000))
        check(stage.mkdirs())

        PreUpdateBackup.cleanUpOnStartup(context, now = 4000L)

        val migrated = target.listFiles()!!.single()
        assertEquals(2000L, migrated.name.toLong())
        assertTrue(File(migrated, "databases/capture.db").length() > 0)
        assertFalse(previous.exists())
        assertFalse(legacy.exists())
        assertFalse(stage.exists())

        // 模拟启动前留下了更新一份但已损坏的副本，仍保留可用的那份。
        val damaged = File(target, "3000".padStart(19, '0'))
        File(damaged, "databases/capture.db").apply { parentFile!!.mkdirs(); writeText("损坏的副本") }
        PreUpdateBackup.cleanUpOnStartup(context, now = 4000L)
        assertEquals(migrated, target.listFiles()!!.single())
    }

    private fun withBackup(block: (Context, CaptureDatabase, PreUpdateBackup) -> Unit) {
        val context = RuntimeEnvironment.getApplication() as Context
        context.deleteDatabase("capture.db")
        val database = Room.databaseBuilder(context, CaptureDatabase::class.java, "capture.db").setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
        try {
            block(context, database, PreUpdateBackup(context, database, EmptyBackup(), {}))
        } finally {
            database.close()
            context.deleteDatabase("capture.db")
            for (name in listOf("pre-update", "pre-update-previous", "pre-update-legacy", "pre-update-staging")) {
                File(context.filesDir, name).deleteRecursively()
            }
        }
    }

    @Test fun validatesPackageVersionAndCurrentSigningCertificates() {
        fun verify(name: String = "app.resound", version: Long = 26, signers: Set<String> = setOf("current")) =
            AndroidUpdatePlatform.validateIdentity(name, version, 25, 26, signers, setOf("current"))
        verify()
        assertEquals("安装包签名不对，已删除", assertThrows(UpdateFailure::class.java) { verify(signers = setOf("other")) }.human)
        assertThrows(UpdateFailure::class.java) { verify(name = "app.other") }
        assertThrows(UpdateFailure::class.java) { verify(version = 25) }
    }
}


/** 卡 210：云端 6 小时内成功备份过，更新前不再等它 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PreUpdateRecent210Test {
    @Test fun recentCloudBackupIsSkipped() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("recent210.db")
        val database = Room.databaseBuilder(context, CaptureDatabase::class.java, "recent210.db").setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).build()
        try {
            val logs = mutableListOf<String>()
            val recent = EmptyBackup(BackupState(true, "me@example.invalid", true, false, System.currentTimeMillis() - 3_600_000L, 1, 1, null))
            val steps = mutableListOf<String>()
            PreUpdateBackup(context, database, recent, { logs += it }).run { step, _ -> steps += step }
            assertEquals(0, recent.cloudRuns)
            assertTrue(logs.any { "skipped_recent" in it && "cloud=true" in it })
            assertEquals("最近已备份，这次跳过", steps.last())
        } finally { database.close(); context.deleteDatabase("recent210.db"); File(context.filesDir, "pre-update").deleteRecursively() }
    }
}

private class EmptyBackup(state: BackupState = BackupState(false, null, false, false, null, null, null, null)) : BackupRepository {
    var cloudRuns = 0
    override val state = MutableStateFlow(state)
    override fun saveCredentials(account: String, appPassword: String) {}
    override fun clearCredentials() {}
    override fun setEnabled(enabled: Boolean) {}
    override fun backupNow() { cloudRuns++ }
    override suspend fun test() = Result.success("ok")
}
