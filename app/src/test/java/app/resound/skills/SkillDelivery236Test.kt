package app.resound.skills

import android.app.Application
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.sqlite.execSQL
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import app.resound.AppGraph
import app.resound.data.CaptureDatabase
import app.resound.data.readSql
import app.resound.data.userVersion
import app.resound.digest.LlmPreset
import app.resound.digest.LlmReply
import app.resound.push.Notifier
import app.resound.push.PushTopic
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SkillDelivery236Test {
    private val context get() = RuntimeEnvironment.getApplication()
    private val day = LocalDate.parse("2026-11-30")
    private val zone = ZoneId.systemDefault()
    private fun time(hour: Int, minute: Int = 0) = day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
    private suspend fun <T> withDatabase(folder: File, block: suspend (CaptureDatabase) -> T): T {
        val db = Room.databaseBuilder(context, CaptureDatabase::class.java, File(folder, "skills.db").path)
            .setDriver(AndroidSQLiteDriver()).addMigrations(*CaptureDatabase.MIGRATIONS).build()
        try { return block(db) } finally { db.close() }
    }
    private fun files(folder: File) = SkillFiles(File(folder, "definitions")) {
        listOf("meeting", "evening_note", CLASSROOM_SKILL_ID).map { id ->
            val dir = File("src/main/assets/skills/$id")
            SkillJson.parse(File(dir, "skill.json").readText(), SkillOrigin.Builtin) to File(dir, "prompt.md").readText()
        }
    }
    private fun row(entity: String = "lesson", fields: List<SkillField> = emptyList(), values: Map<String, FieldValue> = emptyMap()) =
        SkillCardRow(skillId = "meeting", skillVersion = 1, skillName = "会议速记", icon = "meeting",
            date = day.toEpochDay(), entity = entity, at = time(8), endAt = null, title = entity, summary = "",
            fieldsJson = SkillJson.fields(fields).toString(), valuesJson = SkillJson.values(values).toString(),
            evidenceJson = "[]", generatedAt = time(8), manual = false)
    private fun folder() = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "skills236").toFile()

    @Test fun editingAllFieldTypesPersistsAndKeepsOriginalAcrossRegeneration() = runBlocking {
        val folder = folder()
        try {
            val values = FieldType.entries.zip(listOf(
                FieldValue(text = "一句"), FieldValue(text = "第一行\n第二行"),
                FieldValue(items = listOf("甲", "乙")), FieldValue(quotes = listOf(CardQuote(42, "老师", time(8), "修订引用"))),
                FieldValue(number = 2.5, unit = "小时"), FieldValue(items = listOf("标签")),
                FieldValue(items = listOf("交作业"), checked = listOf(true)), FieldValue(rating = 4),
            )).associate { (type, value) -> type.name.lowercase() to value }
            val fields = FieldType.entries.map { type -> SkillField(type.name.lowercase(), type.name, type, "") }
            val original = mapOf("text" to FieldValue(text = "生成原文"))
            val incoming = row(fields = fields, values = original)
            val id = withDatabase(folder) { db ->
                val cards = db.skills()
                val saved = cards.merge(incoming, 1)!!.first
                cards.editCardFields(saved.id, values)
                saved.id
            }
            withDatabase(folder) { db ->
                val cards = db.skills()
                val edited = cards.activeCard(id)!!
                assertEquals(original, edited.originalFields().values)
                assertEquals(values, edited.card().values)
                val refreshed = incoming.copy(valuesJson = SkillJson.values(mapOf("text" to FieldValue(text = "再次生成"))).toString())
                val new = cards.merge(refreshed, 1, manual = true)!!.first
                assertNotEquals(id, new.id)
                assertEquals(new.id, cards.merge(refreshed, 1)!!.first.id)
                assertEquals(values, cards.activeCard(id)!!.card().values)
            }
        } finally { folder.deleteRecursively() }
    }

    @Test fun migrationKeepsOldCardsAndStartsWithNoEditsOrPendingNotifications() = runBlocking {
        val folder = folder()
        try {
            val schema = JSONObject(File("../shared/schemas/app.resound.data.CaptureDatabase/45.json").readText()).getJSONObject("database")
            AndroidSQLiteDriver().open(File(folder, "skills.db").path).use { sql ->
                val tables = schema.getJSONArray("entities")
                fun create(statement: JSONObject, name: String) =
                    sql.execSQL(statement.getString("createSql").replace("\${TABLE_NAME}", name))
                repeat(tables.length()) { index ->
                    val table = tables.getJSONObject(index)
                    val tableName = table.getString("tableName")
                    create(table, tableName)
                    table.optJSONArray("indices")?.let { indices ->
                        repeat(indices.length()) { create(indices.getJSONObject(it), tableName) }
                    }
                }
                sql.execSQL("""INSERT INTO skill_cards VALUES
                    (7, 'meeting', 1, '会议速记', 'meeting', 0, 'old', 1, NULL, '旧卡', '', '[]', '{}', '[]', 1, 0, NULL, '[]')""")
                sql.userVersion = 45
            }
            withDatabase(folder) { db ->
                assertEquals(CaptureDatabase.VERSION, db.readSql("PRAGMA user_version") { check(it.step()); it.getLong(0).toInt() })
                val saved = db.skills().activeCard(7)!!
                assertEquals("旧卡", saved.title)
                assertNull(saved.editedValuesJson)
                assertFalse(saved.phoneNotificationPending)
            }
        } finally { folder.deleteRecursively() }
    }

    @Test fun windowIncludesStartExcludesEndAndSupportsCrossingMidnight() {
        val dayTime = SkillPushWindow(9 * 60, 18 * 60)
        assertEquals(time(9), dayTime.nextOpening(time(8, 59), zone))
        assertNull(dayTime.nextOpening(time(9), zone))
        assertTrue(dayTime.nextOpening(time(18), zone)!! > time(18))
        val overnight = SkillPushWindow(22 * 60, 8 * 60)
        assertNull(overnight.nextOpening(time(22), zone))
        assertNull(overnight.nextOpening(time(7, 59), zone))
        assertEquals(time(22), overnight.nextOpening(time(8), zone))
        assertNull(SkillPushWindow(0, 0).nextOpening(time(8), zone))
    }

    @Test fun phoneQueuePersistsAcrossReopenAndWorkerSendsOneNotificationAtOpening() = runBlocking {
        val folder = folder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val files = files(folder)
            files.setPush("meeting", true)
            files.setPushWindow("meeting", SkillPushWindow(9 * 60, 18 * 60))
            val sent = mutableListOf<String>()
            val notifier = object : Notifier {
                override suspend fun send(title: String, body: String, deepLink: String?, topic: PushTopic?) {
                    assertEquals(PushTopic.SkillCard, topic)
                    assertTrue(deepLink!!.startsWith("resound://card?open=card&id="))
                    sent += "$title\n$body"
                }
            }
            withDatabase(folder) { db ->
                val phones = SkillPhoneNotifications(db.skills(), files, notifier, { time(8) })
                val store = RoomSkillRunStore(db.skills(), db.memory(), phones::defer)
                for (entity in listOf("第一张", "第二张")) store.mergeWithReason(row(entity).snapshot(), 8, manual = false)
                assertEquals(2, db.skills().cards(day.toEpochDay()).first().size)
                assertEquals(time(9), phones.dispatch().next)
                assertTrue(sent.isEmpty())
            }
            withDatabase(folder) { db ->
                val repo = LocalSkillRepository(files(folder), db.skills(), db.memory(), scope,
                    { LlmPreset("test", "测试", "https://example.invalid", "test") to "test-only" },
                    { _, _, _, _ -> LlmReply("{}", 0, 0) }, { emptyList() }, notifier, { _, _ -> },
                    { time(9) }, io = Dispatchers.IO)
                AppGraph.skills = repo
                repeat(2) {
                    val worker = TestListenableWorkerBuilder<SkillPhoneNotificationWork>(context).build()
                    assertEquals(ListenableWorker.Result.success(), worker.doWork())
                }
                assertEquals(listOf("会议速记 · 2 张新卡\n· 第二张\n· 第一张"), sent)
                assertTrue(db.skills().pendingPhoneSkills().isEmpty())
            }
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin(); folder.deleteRecursively() }
    }

    @Test fun onlyAfterDigestSkillsAcceptAndRetainAWindow() {
        val folder = folder()
        try {
            val files = files(folder)
            val window = SkillPushWindow(540, 1080)
            assertTrue(files.pushWindows.value.isEmpty())
            files.setPushWindow("meeting", window)
            val mine = files.copyAsMine("meeting").getOrThrow()
            val copy = files.skills.value.single { it.id == mine }
            files.saveMine(copy.copy(trigger = SkillTrigger.Manual), "合成提示词", window).getOrThrow()
            assertTrue(runCatching { files.setPushWindow(mine, window) }.isFailure)
            assertTrue(runCatching { files.setPushWindow("evening_note", window) }.isFailure)
            assertEquals(mapOf("meeting" to window), files(folder).pushWindows.value)
        } finally { folder.deleteRecursively() }
    }

    @Test fun officialClassNotesAreOffByDefaultAndParsedHomeworkEntersTodosOnce() = runBlocking {
        val folder = folder()
        try {
            val skill = files(folder).skills.value.single { it.id == CLASSROOM_SKILL_ID }
            assertFalse(skill.enabled)
            assertTrue(skill.trigger is SkillTrigger.AfterDigest)
            assertTrue(skill.gate!!.minLines > 0)
            val output = SkillOutput.parse("""{"cards":[{"entity":"algebra","title":"线性代数","at":"08:00","end":"08:45",
                "values":{"topic":"矩阵","points":["矩阵的秩"],"emphasis":["注意初等变换"],
                "homework":{"items":["完成第七题｜2026-12-02 18:00"],"checked":[false]},"questions":["秩与解集有什么关系？"]}}]}""",
                skill, day, SkillInput("", emptyMap()), time(9), false).rows.single()
            assertEquals(FieldValue(items = listOf("矩阵的秩")), output.card().values["points"])
            withDatabase(folder) { db ->
                val store = RoomSkillRunStore(db.skills(), db.memory()) { false }
                repeat(2) { store.mergeWithReason(output.snapshot(), 8, manual = false) }
                val todo = db.memory().pendingItems().first().single()
                assertEquals("完成第七题", todo.content)
                assertEquals("2026-12-02 18:00", todo.dueText)
                assertNotNull(todo.dueAt)
            }
        } finally { folder.deleteRecursively() }
    }
}
