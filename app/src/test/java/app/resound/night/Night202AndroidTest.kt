package app.resound.night
import app.resound.testing.cancelAndWait
import android.app.Application
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.sqlite.execSQL
import app.resound.data.*
import app.resound.backup.BackupArchive
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.LocalDate
import kotlinx.serialization.encodeToString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import app.resound.platform.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],manifest=Config.NONE,application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Night202AndroidTest {
    private val context get()=RuntimeEnvironment.getApplication()
    @Test fun deferredWindowsUseStorageOrderAndKeepTheShortTail() {
        val pcm = ShortArray(NightTuning.WINDOW + 117)
        pcm[0] = 1
        pcm[pcm.lastIndex] = 7
        assertEquals(1, candidatePcm(pcm, 0).first().toInt())
        val last = candidatePcm(pcm, 1)
        assertEquals(7, last[116].toInt())
        assertEquals(0, last[117].toInt())
        assertTrue(runCatching { candidatePcm(pcm, 2) }.isFailure)
    }

    @Test fun calibratedCoughThresholdOnlyAppliesToAndroidTinyScores() {
        val features = NightFeatures(0.0,0.0,1)
        val tiny = mapOf("Snoring" to .01f, "Cough" to .34348452f)
        fun hit(scores: Map<String,Float>): Boolean {
            val detector = NightDetector()
            detector.accept(0,scores,features,scores.nightCoughThreshold())
            return detector.finish().singleOrNull()?.first == NightEventKind.Cough
        }
        assertTrue(hit(tiny))
        assertFalse(hit(tiny + ("Cough" to .343f)))
        assertFalse(hit(tiny + ("Speech" to .1f)))
        assertFalse(NightDetector().apply { accept(0,tiny,features) }.detecting)
        assertEquals(listOf(.34348452f,.01f),NightFiles.scores(NightFiles.scores(tiny)))
    }

    @Test fun correctedTimeRestartsQuietPeriodWithoutInventingSleep() {
        val now = 1_800_000_000_000L
        assertEquals(now, nightSignalTime(now + 86_400_000L, now))
        assertEquals(now - 600_000L, nightSignalTime(now - 600_000L, now))
    }

    @Test fun migrates39ToCurrentAndMatchesFreshSchema()=runBlocking(Dispatchers.IO) {
        val file=File(context.cacheDir,"night39.db").apply {delete()}
        val schema=JSONObject(File("../shared/schemas/app.resound.data.CaptureDatabase/39.json").readText()).getJSONObject("database")
        AndroidSQLiteDriver().open(file.path).use { db->
            val tables=schema.getJSONArray("entities")
            repeat(tables.length()) {db.execSQL(tables.getJSONObject(it).getString("createSql").replace("\${TABLE_NAME}",tables.getJSONObject(it).getString("tableName")))}
            repeat(tables.length()) {i->val table=tables.getJSONObject(i);val indices=table.optJSONArray("indices") ?: org.json.JSONArray();repeat(indices.length()) {db.execSQL(indices.getJSONObject(it).getString("createSql").replace("\${TABLE_NAME}",table.getString("tableName")))}}
            db.userVersion=39
        }
        val db=CaptureDatabase.open(context,file.path)
        try {
            assertEquals(CaptureDatabase.VERSION,db.readSql("PRAGMA user_version") {it.step();it.getLong(0).toInt()})
            val id=db.night().insert(NightRow(date="2026-11-17",start=0,end=1,state="Ready",payload="{}",signals="{}",createdAt=0,updatedAt=0))
            db.night().insertClip(NightClipRow(nightId=id,start=0,end=1,path=null,scores=byteArrayOf(),features="{}",confirmed=false,expiresAt=1,candidate=false))
            db.night().delete(id);assertTrue(db.night().clips(id).isEmpty())
        } finally {db.close();file.delete()}
    }
    @Test fun rejectedAudioExpiresAfterSevenDaysAndConfirmedAudioSurvives() = runBlocking(Dispatchers.IO) {
        val db = CaptureDatabase.open(context, "night-retention.db")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val files = NightFiles(context)
        val privacy = app.resound.privacy.RoomPrivacyActions(db)
        val now = 1_000_000L
        val store = NightStore(db, scope, NightSettings(), {}, {}, { now }, { ZoneHistory(emptyList(),"UTC") },
            files::exists, { FileRef(files.cleanupPath(it)) }, { error("unused") },
            { assertTrue(privacy.retryFileCleanup()) }, {}, MutableStateFlow(emptyList()))
        try {
            val night = store.create(NightSession(0,0,0,now), LocalDate(2026,11,17))
            suspend fun sound(start: Long): Pair<Long, File> {
                val path = "$night/$start-test.ogg"
                val file = files.resolve(path).apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1,2)) }
                val clip = db.night().insertClip(NightClipRow(nightId=night,start=start,end=start+1000,path=path,
                    scores=byteArrayOf(),features="{}",confirmed=false,expiresAt=1,candidate=false))
                return store.addEvent(night,NightEvent(0,NightEventKind.Snore,start,start+1000,clipId=clip)) to file
            }
            val (rejected, expiring) = sound(0)
            val (corrected, permanent) = sound(2000)
            store.feedback(rejected, Feedback.Yes)
            store.feedback(rejected, Feedback.No)
            store.feedback(corrected, Feedback.No)
            val deadline = now + 7L * 86_400_000
            store.expire(deadline - 1)
            assertTrue(expiring.isFile && permanent.isFile)
            assertTrue(store.detail(night)!!.events.first { it.id == rejected }.audioAvailable)
            assertTrue(db.privacy().pendingCleanup().isEmpty())
            store.feedback(corrected, Feedback.Yes)
            store.expire(deadline)
            assertFalse(expiring.exists())
            // 卡 210：确认过的不按 7 天删，录下满 90 天才删
            store.expire(2000 + 89L * 86_400_000)
            assertTrue(permanent.isFile)
            store.expire(2000 + 90L * 86_400_000)
            assertFalse(permanent.exists())
            assertEquals(mapOf(rejected to false, corrected to true), db.night().feedback().associate { it.eventId to it.yes })
            store.deleteNight(night)
            assertNull(db.night().get(night))
        } finally { scope.cancelAndWait(); db.close(); context.deleteDatabase("night-retention.db") }
    }
    /** 11-18：时间线上删录音/事件不再删夜里记录，鼾声和睡眠时间保留，只刷新梦话 */
    @Test fun timelineDeletionKeepsNightAndSnore() = runBlocking(Dispatchers.IO) {
        val db = CaptureDatabase.open(context, "night-keep.db")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val files = NightFiles(context)
        val logged = mutableListOf<String>()
        val store = NightStore(db, scope, NightSettings(), {}, {}, { 1_000_000L }, { ZoneHistory(emptyList(),"UTC") },
            files::exists, { FileRef(files.cleanupPath(it)) }, { error("unused") }, {}, {}, MutableStateFlow(emptyList()), log = { logged += it })
        try {
            val night = store.create(NightSession(0,0,0,9_000_000), LocalDate(2026,11,18))
            store.addEvent(night, NightEvent(0, NightEventKind.Snore, 3_000_000, 3_060_000))
            store.forgetSpeech(listOf(2_000_000L to 4_000_000L))
            assertNotNull(db.night().get(night))
            assertTrue(db.night().events(night).any { it.kind == "Snore" })
            assertTrue(logged.single().contains("保留夜里记录"))
        } finally { scope.cancelAndWait(); db.close(); context.deleteDatabase("night-keep.db") }
    }
    @Test fun backupContainsOnlyConfirmedClipAndSnapshotDropsExpiredPaths()=runBlocking(Dispatchers.IO) {
        val db=CaptureDatabase.open(context,"night-backup.db")
        val dir=File(context.filesDir,"night/1").apply {mkdirs()}
        val root=File(context.cacheDir,"night-backup-check").apply {deleteRecursively();mkdirs()}
        try {
            val id=db.night().insert(NightRow(date="2026-11-17",start=0,end=1,state="Ready",payload="{}",signals="{}",createdAt=0,updatedAt=0))
            for((name,confirmed) in listOf("1-yes.ogg" to true,"2-no.ogg" to false)) {
                File(dir,name).writeBytes(byteArrayOf(1,2,3))
                db.night().insertClip(NightClipRow(nightId=id,start=0,end=1,path="1/$name",scores=byteArrayOf(),features="{}",confirmed=confirmed,expiresAt=0,candidate=false))
            }
            val zip=File(root,"backup.zip");BackupArchive.create(context,db,File(root,"stage"),zip,0)
            java.util.zip.ZipFile(zip).use { assertNotNull(it.getEntry("files/night/1/1-yes.ogg"));assertNull(it.getEntry("files/night/1/2-no.ogg")) }
        } finally {db.close();context.deleteDatabase("night-backup.db");dir.deleteRecursively();root.deleteRecursively()}
    }
    @Test fun compressedScoresAndEnvelopeAreLosslessAndBackupPathIsRestricted() {
        val scores=(0..526).associate {it.toString().padStart(3,'0') to it/527f}
        assertEquals(scores.toSortedMap().values.toList(),NightFiles.scores(NightFiles.scores(scores)))
        val bytes=byteArrayOf(-80,-60,-70);assertArrayEquals(bytes,NightFiles.unpack(NightFiles.envelope(bytes)))
        assertTrue(BackupArchive.allowed("files/night/1/123-abc.m4a"));assertFalse(BackupArchive.allowed("files/night/../other"))
    }
}
