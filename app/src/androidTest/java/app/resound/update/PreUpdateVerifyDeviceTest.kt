package app.resound.update

import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.resound.backup.BackupArchive
import app.resound.data.CaptureDatabase
import app.resound.data.writeSql
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 用手机系统自带的 SQLite 校验更新前快照。SQLite 3.44～3.45（安卓 15/16）检查 FTS4 表时要写库，
 * 只读打开会被误判为损坏。独立 validation 包、合成数据，不读取用户数据库。
 */
@RunWith(AndroidJUnit4::class)
class PreUpdateVerifyDeviceTest {
    @Test fun snapshotWithFtsTablesPassesVerificationOnSystemSqlite() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.resound.validation")
        context.deleteDatabase("verify-source.db")
        val copy = File(context.filesDir, "verify-copy/capture.db").apply { parentFile!!.deleteRecursively(); parentFile!!.mkdirs() }
        val database = Room.databaseBuilder(context, CaptureDatabase::class.java, "verify-source.db")
            .setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
        try {
            runBlocking { database.writeSql("INSERT INTO lines_fts(rowid, text) VALUES(1, '更新前备份校验')") }
            BackupArchive.snapshot(database, copy)
        } finally { database.close(); context.deleteDatabase("verify-source.db") }

        val version = SQLiteDatabase.create(null).use { db -> db.rawQuery("SELECT sqlite_version()", null).use { it.moveToFirst(); it.getString(0) } }
        val readOnly = runCatching { SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READONLY) { }.use { db ->
            db.rawQuery("PRAGMA quick_check(1)", null).use { it.moveToFirst(); it.getString(0) }
        } }.getOrElse { it.javaClass.simpleName }
        Log.i("PreUpdateVerify", "sqlite=$version readonly_quick_check=$readOnly")

        val before = copy.readBytes()
        PreUpdateBackup.verifyDatabase(copy)
        PreUpdateBackup.verifyDatabase(copy) // 可重复校验
        assertArrayEquals("校验不能改动副本", before, copy.readBytes())
        assertFalse(File(copy.path + "-journal").exists())
        copy.parentFile!!.deleteRecursively()
    }
}
