package app.resound.backup

import android.app.Application
import app.resound.data.CaptureDatabase
import app.resound.data.open
import app.resound.data.testSql
import app.resound.push.AdditionalPushSources
import app.resound.push.NextPush
import app.resound.push.PushChannel
import app.resound.push.PushContent
import app.resound.push.PushFailure
import app.resound.push.PushFormat
import app.resound.push.PushKind
import app.resound.push.PushSubscription
import app.resound.push.PushSyncState
import app.resound.push.PushTiming
import app.resound.push.PushTransport
import app.resound.push.RecordKind
import app.resound.push.SubscriptionRuntime
import app.resound.things.ThingRecordRow
import app.resound.things.ThingRow
import app.resound.voiceprint.FeatureChanges
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class BackupQuota290Test {
    private lateinit var context: Application
    private lateinit var database: CaptureDatabase
    private lateinit var root: File
    private lateinit var features: File
    private var now = 1_800_000_000_000L
    private val day = 86_400_000L
    private val prefix = "/dav/${WebDavClient.FOLDER}/"
    private val account = "synthetic@example.test"

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        root = File(context.cacheDir, "quota-290").apply { deleteRecursively(); mkdirs() }
        features = File(context.applicationInfo.dataDir, BackupArchive.FEATURES)
        features.deleteRecursively()
        File(features.parentFile, features.name + ".changes").deleteRecursively()
        context.deleteDatabase("capture.db")
        database = CaptureDatabase.open(context)
        database.testSql
        webDavPause = {}
        add(1)
        add(2)
    }

    @After fun cleanup() {
        database.close()
        root.deleteRecursively()
        webDavPause = { Thread.sleep(it) }
    }

    private fun add(id: Long) = database.testSql.execSQL(
        "INSERT INTO ask_conversations(id,createdAt,title) VALUES(?,?,?)",
        arrayOf(id, 1_800_000_000_000L - id * day, "记录 $id"),
    )

    private fun workspace() = File(root, UUID.randomUUID().toString()).apply { mkdirs() }

    private inner class Remote(private val server: MockWebServer, limit: Int = NutstoreRequests.REQUESTS_PER_WINDOW) {
        val mock = BackupWebDavDispatcher().apply {
            now = { this@BackupQuota290Test.now }
            quota = 600
            listLimit = 750
        }
        private val prefs = context.getSharedPreferences(UUID.randomUUID().toString(), 0)
        var quota = NutstoreRequests(prefs, limit) { now }
        private val pendingRoot = File(workspace(), "pending")
        val url = server.url("/dav/").newBuilder().host("127.0.0.1").build().toString()
        init { server.dispatcher = mock }

        fun reloadBudget(limit: Int) { quota = NutstoreRequests(prefs, limit) { now } }

        fun client() = WebDavClient(BackupConfig(url), "", account, "synthetic", budget = quota.account(account))
        fun run(passphrase: String? = null): Pair<BackupSummary, Int> {
            val requests = mock.requests.size
            val work = workspace()
            try {
                val client = client()
                client.ensureDirectory()
                val summary = HistoryVolumes.sync(context, database, client.volumes(), work, passphrase, 30, now,
                    PendingWebDavBackup(pendingRoot, "test-destination", passphrase))
                return summary to (mock.requests.size - requests)
            } finally { work.deleteRecursively() }
        }

        fun pause(passphrase: String? = null): Pair<WebDavRateLimit, Int> {
            val requests = mock.requests.size
            val failure = runCatching { run(passphrase) }.exceptionOrNull()
            check(failure is WebDavRateLimit) { failure.toString() }
            return failure to (mock.requests.size - requests)
        }

        fun seed(directory: File) {
            directory.walkTopDown().filter(File::isFile).forEach {
                mock.seed(prefix + it.relativeTo(directory).invariantSeparatorsPath, it.readBytes())
            }
        }

        fun tip(): String = HistoryVolumes.list(client().volumes()).first().name
        fun point(name: String) = JSONObject(mock.read(prefix + name).decodeToString())
        fun skipSweep() = mock.seed(prefix + HistoryVolumes.GC_MARKER, JSONObject().put("completed", now).toString().toByteArray())
        fun uploads() = mock.requests.filter { it.method == "PUT" && objectPath(it.path!!.removePrefix(prefix)) }

        fun restore(point: String?, count: Int, passphrase: String? = null, featureFiles: List<File> = emptyList()) {
            val work = workspace()
            val store = client().forRestore { now = maxOf(now + 1, it.until) }.volumes()
            val verified = File(work, "verified")
            DayVolumes.restore(context, if (point == null) store else HistoryVolumes.selected(store, point, work), work, verified, passphrase, null)
            val restored = CaptureDatabase.open(context, File(verified, BackupArchive.DATABASE).absolutePath)
            try {
                restored.testSql.query("SELECT id,title FROM ask_conversations ORDER BY id").use { rows ->
                    assertEquals(count, rows.count)
                    for (id in 1..count) {
                        assertTrue(rows.moveToNext())
                        assertEquals(id, rows.getInt(0))
                        assertEquals("记录 $id", rows.getString(1))
                    }
                }
                featureFiles.forEach { assertArrayEquals(it.readBytes(), File(verified, BackupArchive.FEATURES + it.name).readBytes()) }
            } finally { restored.close(); work.deleteRecursively() }
        }
    }

    @Test fun firstLargeBackupCompletesAndRestoresInBothModes() {
        val oldMutable = workspace()
        DayVolumes.sync(context, database, DirectoryVolumeStore(oldMutable), workspace(), null, now)
        val oldFlat = workspace()
        val passphrase = "synthetic-passphrase"
        HistoryVolumes.sync(context, database, DirectoryVolumeStore(oldFlat), workspace(), passphrase, now = now)
        val oldPoint = HistoryVolumes.list(DirectoryVolumeStore(oldFlat)).single().name
        for (id in 3L..700L) add(id)
        val featureFiles = (1..2).map { index ->
            val name = index.toString().repeat(64)
            FeatureChanges.change(features, name) {
                File(features, name).apply {
                    parentFile!!.mkdirs()
                    writeText("voice-$index")
                    check(setLastModified(now - index * day))
                }
            }
        }
        for (pass in listOf(null, passphrase)) {
            MockWebServer().use { server ->
                val remote = Remote(server)
                remote.seed(if (pass == null) oldMutable else oldFlat)
                val (deferred, first) = remote.pause(pass)
                assertFalse(deferred.server)
                assertEquals(480, first)
                assertEquals(0, remote.mock.throttled)
                now = deferred.until
                if (pass == null) remote.restore(null, 2)
                else remote.restore(oldPoint, 2, pass)
                now += NutstoreRequests.WINDOW_MS + NutstoreRequests.MINUTE_MS
                val (summary, second) = remote.run(pass)
                assertEquals(700, summary.days)
                val point = remote.tip()
                val uploads = remote.uploads()
                assertEquals(if (pass == null) 703 else 701, uploads.size)
                assertEquals(uploads.size, uploads.distinctBy { it.path }.size)
                assertTrue(uploads.all { "/$OBJECT_PAGES/" in it.path!! })
                assertTrue(remote.mock.requests.none { it.method == "HEAD" })
                assertEquals(0, remote.mock.throttled)
                println("290 first encrypted=${pass != null} rounds=$first+$second objects=${uploads.size}")
                remote.restore(point, 700, pass, featureFiles)
                remote.restore(if (pass == null) null else oldPoint, 2, pass)
            }
        }
    }

    @Test fun onlyExportedSchemaChangesInvalidateCheckpoints() {
        val sql = database.testSql
        val segmentSchema = sql.query("SELECT sql FROM sqlite_master WHERE name='segments'").use {
            check(it.moveToFirst()); it.getString(0)
        }
        sql.execSQL("DROP TABLE segments")
        val withoutLocalAudio = segmentSchema.replace("`localAudio` INTEGER NOT NULL DEFAULT 0, ", "")
        check(withoutLocalAudio != segmentSchema)
        sql.execSQL(withoutLocalAudio)
        sql.execSQL("DROP TABLE ask_conversations")
        sql.execSQL("CREATE TABLE ask_conversations(id INTEGER PRIMARY KEY, createdAt INTEGER NOT NULL)")
        sql.execSQL("INSERT INTO ask_conversations VALUES (1, 1799913600000), (2, 1799827200000)")
        MockWebServer().use { server ->
            val remote = Remote(server).apply { skipSweep() }
            remote.run()
            sql.execSQL("INSERT INTO volume_checkpoints VALUES ('other-target','other-token',1)")
            fun otherCheckpoint() = sql.query("SELECT 1 FROM volume_checkpoints WHERE target='other-target'").use { it.moveToFirst() }
            val baseline = remote.run().second
            sql.execSQL("CREATE INDEX quota_test_index ON ask_conversations(createdAt)")
            sql.execSQL("PRAGMA user_version = ${CaptureDatabase.VERSION + 1}")
            val index = remote.run().second
            assertTrue(otherCheckpoint())
            sql.execSQL("ALTER TABLE segments ADD COLUMN localAudio INTEGER NOT NULL DEFAULT 0")
            val skipped = remote.run().second
            assertTrue(otherCheckpoint())
            assertEquals(baseline, index)
            assertEquals(baseline, skipped)
            val soFar = remote.mock.requests.size
            sql.execSQL("ALTER TABLE ask_conversations ADD COLUMN title TEXT NOT NULL DEFAULT ''")
            sql.execSQL("UPDATE ask_conversations SET title='记录 ' || id")
            val added = remote.run().second
            assertFalse(otherCheckpoint())
            assertEquals(3, remote.mock.requests.drop(soFar).count { it.method == "PUT" && "/$OBJECT_PAGES/" in it.path!! })
            assertTrue(remote.mock.requests.none { it.method == "HEAD" })
            println("290 schema normal=$baseline index=$index ignored=$skipped exported=$added")
            remote.restore(remote.tip(), 2)
        }
    }

    @Test fun truncatedFlatDirectoryKeepsOldPointAndVerifiesOmittedReferencesOnce() {
        MockWebServer().use { server ->
            val remote = Remote(server)
            val flat = workspace()
            HistoryVolumes.sync(context, database, DirectoryVolumeStore(flat), workspace(), null, now = now)
            val first = HistoryVolumes.list(DirectoryVolumeStore(flat)).single().name
            remote.seed(flat)
            remote.skipSweep()
            repeat(760) { index ->
                remote.mock.seed(prefix + "objects/" + index.toString(16).padStart(64, '0') + ".bin", byteArrayOf(1))
            }

            val (_, firstScan) = remote.run()
            val (_, incremental) = remote.run()
            assertEquals(2, remote.uploads().size)
            val refs = remote.point(first).getJSONArray("refs")
            val oldDays = (0 until refs.length()).map(refs::getJSONObject).filter { it.getString("logical").startsWith("days/") }
            oldDays.forEach { assertEquals(1, remote.mock.requests.count { request ->
                request.method == "GET" && request.path == prefix + it.getString("path")
            }) }
            println("290 truncated first=$firstScan incremental=$incremental uploads=2")
            remote.restore(first, 2)
            remote.restore(remote.tip(), 2)
        }
    }

    @Test fun agedBatchWithNewHeadReusesCiphertextAndReuploadsOnlyMissingBytes() {
        MockWebServer().use { server ->
            val remote = Remote(server)
            val pass = "synthetic-passphrase"
            remote.run(pass)
            val first = remote.tip()
            add(3)
            // Defer MOVE after the new day's ciphertext is already on the server.
            remote.mock.reject = { it.method == "MOVE" && "/history/" in it.path!! }
            val (pause, firstRound) = remote.pause(pass)
            val beforeResume = remote.uploads().mapNotNull { it.path }.toSet()
            val missing = remote.uploads().last().path!!
            remote.mock.remove(missing)
            remote.mock.reject = { false }
            now = pause.until + 8 * day
            val third = workspace()
            val thirdStore = DirectoryVolumeStore(third)
            val thirdTime = now
            HistoryVolumes.sync(context, database, thirdStore, workspace(), pass, now = thirdTime)
            remote.seed(third)
            remote.skipSweep()
            val changedHead = HistoryVolumes.list(thirdStore).single().name
            assertEquals(changedHead, remote.tip())
            remote.restore(first, 2, pass)
            val before = remote.mock.requests.size
            val (summary, secondRound) = remote.run(pass)
            assertEquals(thirdTime + 1, summary.lastAt)
            val resumed = remote.mock.requests.drop(before).filter { it.method == "PUT" && "/$OBJECT_PAGES/" in it.path!! }
            assertEquals(listOf(missing), resumed.map { it.path })
            assertTrue(missing in beforeResume)
            println("290 age and head first=$firstRound resumed=$secondRound restoredMissing=1")
            remote.restore(changedHead, 3, pass)
            remote.restore(remote.tip(), 3, pass)
        }
    }

    @Test fun losingAnInheritedVolumeRebuildsOnlyThatDay() {
        MockWebServer().use { server ->
            val remote = Remote(server)
            val pass = "synthetic-passphrase"
            remote.run(pass)
            val first = remote.tip()
            add(3)
            remote.run(pass)
            val base = remote.tip()
            val refs = remote.point(base).getJSONArray("refs")
            val dayThree = "days/resound-day-${DayVolumeRows.day(1_800_000_000_000L - 3 * day)}.zip.enc"
            val lost = (0 until refs.length()).map(refs::getJSONObject).single { it.getString("logical") == dayThree }.getString("path")
            add(4)
            remote.mock.reject = { it.method == "MOVE" && "/history/" in it.path!! }
            val (paused, firstRound) = remote.pause(pass)
            val staged = remote.uploads().takeLast(2).map { it.path }.toSet()
            remote.mock.remove(prefix + base)
            remote.mock.remove(prefix + lost)
            remote.mock.reject = { false }
            now = paused.until
            remote.skipSweep()
            val before = remote.uploads().size
            val (_, resumed) = remote.run(pass)
            val repairs = remote.uploads().drop(before)
            assertEquals(2, repairs.size) // 被删除的日卷和新状态卷。
            assertTrue(repairs.none { it.path in staged })
            println("290 removed inherited first=$firstRound resumed=$resumed repairedUploads=${repairs.size}")
            remote.restore(first, 2, pass)
            remote.restore(remote.tip(), 4, pass)
        }
    }

    @Test fun sameAccountCombinesFolderPushAndSharesRollingBudgetAcrossRestart() {
        MockWebServer().use { server ->
            val remote = Remote(server, limit = 25)
            remote.quota.account(account).backupPending(true)
            val transport = PushTransport(nutstore = { _, login -> remote.quota.account(login) })
            val values = mapOf("url" to remote.url, "account" to account.uppercase(), "password" to "push-test", "folder" to "sync")
            val state = File(root, "push.json")
            fun push(content: String) = transport.syncFolder(values, PushSyncState(state), mapOf("README.md" to content), false, now)
            assertEquals(1, push("第一笔").updated)
            val pushed = remote.mock.requests.size
            val deferred = runCatching { push("第二笔") }.exceptionOrNull() as PushFailure
            assertEquals(now + 600_000, deferred.retryAt)
            assertEquals(pushed, remote.mock.requests.size)

            // A separate account still gets its own first request.
            val other = values + ("account" to "other@example.test") + ("folder" to "other")
            assertEquals(1, transport.syncFolder(other, PushSyncState(File(root, "other.json")), mapOf("README.md" to "其他"), false, now).updated)
            val beforeProbe = remote.mock.requests.size
            repeat(5) { remote.client().ensureDirectory() }
            val (_, backup) = remote.run()
            assertTrue(pushed + 5 + backup <= 25)
            while (remote.mock.requests.size - beforeProbe + pushed < 25) remote.client().ensureDirectory()
            val beforeLimit = remote.mock.requests.size
            remote.reloadBudget(25)
            val limited = runCatching { remote.client().ensureDirectory() }.exceptionOrNull() as WebDavRateLimit
            assertEquals(beforeLimit, remote.mock.requests.size)
            now = limited.until
            assertEquals(1, push("合并后的最新内容").updated)
            assertEquals("合并后的最新内容", remote.mock.read("/dav/sync/README.md").decodeToString())
            println("290 shared push=$pushed backup=$backup blockedWire=0")
            remote.restore(remote.tip(), 2)
        }
    }

    @Test fun oldJournalKeepsCheckpointAndFolderPushResumesAtQuotaDeadline() = runBlocking {
        MockWebServer().use { server ->
            val remote = Remote(server).apply { skipSweep() }
            remote.run()
            val sql = database.testSql
            val tracked = (DayVolumeRows.dated.keys + DayVolumeRows.global).joinToString { "'$it'" }
            val legacySchema = File(workspace(), "schema").apply {
                writeText(buildString {
                    appendLine(sql.version)
                    sql.query("""SELECT sql FROM sqlite_master WHERE tbl_name IN ($tracked)
                        AND type IN ('table','index') AND sql IS NOT NULL ORDER BY type,name""").use { cursor ->
                        while (cursor.moveToNext()) appendLine(cursor.getString(0))
                    }
                })
            }
            fun tracking() = sql.query("SELECT fingerprint, triggers, since FROM volume_structure").use {
                check(it.moveToFirst()); Triple(it.getString(0), it.getString(1), it.getLong(2))
            }
            val before = tracking()
            assertTrue(before.second.startsWith("2:"))
            sql.execSQL("UPDATE volume_structure SET fingerprint=?", arrayOf(BackupArchive.sha(legacySchema)))
            sql.execSQL("INSERT INTO volume_checkpoints VALUES ('other-target','other-token',?)", arrayOf(before.third))
            DayVolumeJournal.seal(database, emptyList())
            assertEquals(before, tracking())
            sql.query("SELECT token,revision FROM volume_checkpoints WHERE target='other-target'").use {
                assertTrue(it.moveToFirst())
                assertEquals("other-token", it.getString(0))
                assertEquals(before.third, it.getLong(1))
            }
            val uploads = remote.uploads().size
            sql.execSQL("UPDATE OR REPLACE ask_conversations SET id=2,createdAt=? WHERE id=1", arrayOf(now))
            remote.run()
            assertEquals(2, remote.uploads().size - uploads) // 新日期和状态卷。
            val refs = remote.point(remote.tip()).getJSONArray("refs")
            val days = (0 until refs.length()).map { refs.getJSONObject(it).getString("logical") }.filter { it.startsWith("days/") }
            assertEquals(listOf("days/resound-day-${DayVolumeRows.day(now)}.zip"), days)

            val values = mapOf("url" to remote.url, "account" to account.uppercase(), "password" to "push-test", "folder" to "sync")
            val prefs = context.getSharedPreferences("combined-push-290", 0)
            val transport = PushTransport(nutstore = { _, login -> remote.quota.account(login) })
            val ordinaryAt = now + 2 * 3_600_000L
            val slot = Instant.ofEpochMilli(ordinaryAt).atOffset(ZoneOffset.UTC).let { it.hour * 60 + it.minute }
            val subscription = PushSubscription(summaries = false, fullCheckAt = null, legacyTiming = false,
                things = true, records = setOf(RecordKind.Timeline), recordsTiming = PushTiming.Today(listOf(slot)))
            val channel = PushChannel(1, PushKind.MarkdownFolder, "模拟网盘", true, emptySet(), PushFormat.Markdown, "", subscription = subscription)
            val sources = AdditionalPushSources(database)
            sources.journal.initialize()
            val thing = database.things().insert(ThingRow(name = "测试钥匙", owner = "Mine", createdAt = now, updatedAt = now))
            database.things().insertRecord(ThingRecordRow(thingId = thing, name = "测试钥匙", action = "Placed", place = "桌上",
                who = null, owner = "Mine", at = now, sourceLineId = null, sourceText = "放在桌上", status = "Accepted", createdAt = now))
            val scheduled = mutableListOf<Pair<Long, Boolean>>()
            val directory = workspace()
            fun runtime() = SubscriptionRuntime(prefs, directory, { channel }, { channel to values }, transport,
                { _, at, continuation -> scheduled.add(at to continuation) }, { _, _, _ -> }, { now }, { ZoneOffset.UTC }).apply {
                additionalSources = sources
            }
            var push = runtime()
            push.configure(channel, fresh = true)
            remote.mock.reject = { it.requestUrl!!.pathSegments.getOrNull(1) == "sync" }
            val retryAt = now + NutstoreRequests.WINDOW_MS
            assertFalse(push.scheduled(channel.id))
            assertEquals(retryAt to true, scheduled.last())
            assertEquals(NextPush(retryAt, setOf(PushContent.Things)), push.nextPush(channel))
            assertEquals("WebDavRateLimit", JSONArray(prefs.getString("diagnostics", "[]"))
                .getJSONObject(0).getString("exception"))
            assertEquals(1, remote.mock.throttled)

            remote.mock.reject = { false }
            val requests = remote.mock.requests.size
            now += 10 * NutstoreRequests.MINUTE_MS
            push = runtime()
            push.configure(channel, fresh = false)
            assertFalse(push.scheduled(channel.id))
            assertEquals(requests, remote.mock.requests.size)
            assertEquals(retryAt to true, scheduled.last())

            now = retryAt
            assertFalse(push.scheduled(channel.id))
            val files = remote.mock.paths().filter { it.startsWith("/dav/sync/") }
            assertTrue(remote.mock.read(files.single()).decodeToString().contains("测试钥匙 · 桌上"))
            assertEquals(NextPush(ordinaryAt, setOf(PushContent.Records)), push.nextPush(channel))
        }
    }
}
