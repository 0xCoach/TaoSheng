package app.resound.push

import android.app.Application
import android.content.Context
import app.resound.data.CaptureDatabase
import app.resound.data.MemoryEventEntity
import app.resound.data.SegmentEntity
import app.resound.data.TranscriptLineEntity
import app.resound.data.open
import app.resound.night.NightRow
import app.resound.night.NightState
import app.resound.night.NightSummary
import app.resound.night.NightTimes
import app.resound.things.ThingRecordRow
import app.resound.things.ThingRow
import app.resound.topic.TopicMarkRow
import app.resound.topic.TopicRow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.toKotlinLocalDate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class AdditionalPush289bTest {
    @get:Rule val temp = TemporaryFolder()
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val zone = ZoneOffset.UTC
    private val date = LocalDate.now(zone)
    private fun at(hour: Int) = date.atTime(hour, 0).toInstant(zone).toEpochMilli()
    private fun prefs() = context.getSharedPreferences(UUID.randomUUID().toString(), 0)

    private class Destination : SubscriptionDelivery, FolderStorage {
        val messages = mutableListOf<PushMessage>()
        val files = mutableMapOf<String, String>()
        override suspend fun send(kind: PushKind, format: PushFormat, values: Map<String, String>, message: PushMessage): Result<Unit> {
            messages += message
            return Result.success(Unit)
        }
        override fun deleteNotionDay(values: Map<String, String>, date: String) = Unit
        override fun syncFolder(values: Map<String, String>, state: PushSyncState, files: Map<String, String>, category: Boolean,
            now: Long, limit: Int, deleteWithin: Set<String>?): SyncBatch = FolderSync(this, state).run(files, category, now, limit, deleteWithin)
        override fun directories(path: String) = Unit
        override fun delete(path: String) { files.remove(path) }
        override fun put(path: String, content: String, state: PushSyncState) { files[path] = content }
    }

    private inner class Fixture(val db: CaptureDatabase, kind: PushKind, subscription: PushSubscription) {
        val output = Destination()
        val prefs = prefs()
        val directory = temp.newFolder()
        val sources = AdditionalPushSources(db)
        var clock = at(8)
        var queuedAt: Long? = null
        var channel = PushChannel(1, kind, "测试", true, emptySet(), PushFormat.Markdown, "", subscription = subscription)
        var runtime = newRuntime()
        fun newRuntime() = SubscriptionRuntime(prefs, directory, { channel }, { channel to emptyMap() }, output,
            { _, at, _ -> queuedAt = at }, { _, _, _ -> }, { clock }, { zone }).apply {
            attachPublicationSources(db) { at(0) }
            additionalSources = sources
            sleepSource = { day, _, _ ->
                db.night().onDate(day.toString())?.let { row ->
                    val summary = NightSummary(row.id, day.toKotlinLocalDate(), NightState.valueOf(row.state),
                        NightTimes(row.start, row.start, row.end, false), 28_800_000, 1, 120_000, 180_000,
                        0, 0, null, listOf("有一段没有记录"), "早上观察", emptyList())
                    SleepPublication(summary, "## 昨晚\n\n早上观察")
                }
            }
        }
        suspend fun run(manual: Boolean = false) = runtime.run(1, manual = manual).getOrThrow()
        fun changed(content: PushContent) = runtime.additionalChanged(channel, setOf(content))
        suspend fun line(id: Long, day: LocalDate, text: String) {
            val start = day.atTime(9, 0).toInstant(zone).toEpochMilli()
            db.capture().segment(SegmentEntity(id, start, start + 1_000, "mic", "synthetic-$id", 4, "Done"))
            db.transcribe().insertLines(listOf(TranscriptLineEntity(id, id, start, start + 500, text, null)))
        }
        suspend fun topic(name: String, body: String): TopicRow {
            val eventId = db.memory().insertEvent(MemoryEventEntity(startAt = clock, endAt = clock + 60_000,
                scene = "工作", title = name, summary = body, pointsJson = "[]", peopleJson = "[]", place = null,
                emotion = null, intensity = null, important = false, createdAt = clock, model = "test"))
            val row = TopicRow(kind = "Meeting", name = name, status = "Done", createdAt = clock, eventId = eventId)
            return row.copy(id = db.topics().insert(row))
        }
        suspend fun thing(name: String, place: String): Long {
            val dao = db.things()
            val id = dao.insert(ThingRow(name = name, owner = "Mine", createdAt = clock, updatedAt = clock))
            place(id, name, place)
            return id
        }
        suspend fun place(id: Long, name: String, location: String) {
            db.things().insertRecord(ThingRecordRow(thingId = id, name = name, action = "Placed", place = location,
                who = null, owner = "Mine", at = clock, sourceLineId = null, sourceText = "放在这里", status = "Accepted", createdAt = clock))
        }
        suspend fun night(state: NightState): NightRow {
            val row = NightRow(date = date.toString(), start = at(0), end = at(8), state = state.name,
                payload = "{}", signals = "{}", createdAt = at(0), updatedAt = clock)
            return row.copy(id = db.night().insert(row))
        }
    }

    private fun fixture(kind: PushKind, subscription: PushSubscription, test: suspend Fixture.() -> Unit) = runBlocking {
        val db = CaptureDatabase.open(context, temp.newFolder().resolve("capture.db").path)
        try {
            val fixture = Fixture(db, kind, subscription.copy(summaries = false, dailyReview = false, weeklyReview = false, skillCards = false))
            fixture.sources.journal.initialize()
            fixture.runtime.configure(fixture.channel, fresh = true)
            fixture.test()
        } finally {
            db.close()
        }
    }

    private val topicsOnChange = PushSubscription(topics = true, topicsTiming = PushTiming.OnChange(30), legacyTiming = false)
    private val linesAndTopics = topicsOnChange.copy(lines = LinesMode.All, linesTiming = PushTiming.OnChange(5),
        backfillDays = null, fullCheckAt = null, layout = FolderLayout.ByDay)

    private suspend fun Fixture.firstTopicBatch(count: Int) {
        repeat(count) { topic("历史专题 ${it + 1}", "历史纪要") }
        changed(PushContent.Topics)
        assertEquals(NextPush(clock, setOf(PushContent.Topics)), runtime.nextPush(channel))
        assertFalse(runtime.scheduled(channel.id))
        assertEquals(20, output.files.keys.count { it.startsWith("专题/") })
    }

    private fun topicBatches(count: Int, added: Boolean) = fixture(PushKind.LocalFolder, topicsOnChange) {
        clock = at(10)
        runtime.configure(channel, fresh = true)
        firstTopicBatch(count)
        val continuation = NextPush(at(10) + 30_000, setOf(PushContent.Topics))
        assertEquals(continuation.takeIf { count > 20 }, runtime.nextPush(channel))

        val newPath = "专题/新专题.md"
        if (added) {
            clock = at(10) + 10_000
            topic("新专题", "新增纪要")
            changed(PushContent.Topics)
        }
        if (count > 20) {
            clock = continuation.at
            assertEquals(continuation, runtime.nextPush(channel))
            assertFalse(runtime.scheduled(channel.id))
        }
        assertEquals(count, output.files.size)
        assertFalse(newPath in output.files)

        val next = at(10) + 30 * 60_000L
        assertEquals(if (added) NextPush(next, setOf(PushContent.Topics)) else null, runtime.nextPush(channel))
        if (added) {
            clock = next
            assertFalse(runtime.scheduled(channel.id))
            assertEquals(count + 1, output.files.size)
            assertTrue("新增纪要" in output.files.getValue(newPath))
            assertNull(runtime.nextPush(channel))
        }
    }

    @Test fun singleTopicBatchSchedulesTheTwentyFirstTopic() = topicBatches(20, added = true)

    @Test fun completingTopicBatchesWithNoChangesLeavesNoDeadline() = topicBatches(21, added = false)

    @Test fun completingTopicBatchesPreservesTheDeadlineForTheTwentySecondTopic() = topicBatches(21, added = true)

    @Test fun topicChangesGetTheirOwnDeadlineBetweenLineBatches() = fixture(PushKind.LocalFolder, linesAndTopics) {
        run() // 消耗首次配置的排期，让两个内容各自等待后续变化。
        clock = at(10)
        repeat(21) { line(it + 1L, date.minusDays(it.toLong()), "历史原话 $it") }
        runtime.changed(channel, contents = setOf(PushContent.Lines))
        assertFalse(runtime.scheduled(channel.id))
        val continuation = NextPush(at(10) + 30_000, setOf(PushContent.Lines))
        assertEquals(continuation, runtime.nextPush(channel))

        clock += 10_000
        topic("新专题", "原话续传期间的专题")
        changed(PushContent.Topics)
        val next = NextPush(clock + 1, setOf(PushContent.Topics))
        assertEquals(next, runtime.nextPush(channel))
        assertEquals(next.at, queuedAt)
        assertFalse(runtime.scheduled(channel.id))
        assertFalse("专题/新专题.md" in output.files)
        clock = next.at
        assertFalse(runtime.scheduled(channel.id))
        assertTrue("原话续传期间的专题" in output.files.getValue("专题/新专题.md"))
        assertEquals(continuation, runtime.nextPush(channel))
        clock = continuation.at
        assertFalse(runtime.scheduled(channel.id))
        assertNull(runtime.nextPush(channel))
    }

    @Test fun lineChangesGetTheirOwnDeadlineBetweenTopicBatches() = fixture(PushKind.LocalFolder, linesAndTopics) {
        run()
        clock = at(10)
        firstTopicBatch(21)
        val continuation = NextPush(at(10) + 30_000, setOf(PushContent.Topics))
        assertEquals(continuation, runtime.nextPush(channel))

        clock += 10_000
        val path = MemoryFolder.transcriptPath(date)
        line(1, date, "专题续传期间的原话")
        runtime.changed(channel, contents = setOf(PushContent.Lines))
        val next = NextPush(clock + 1, setOf(PushContent.Lines))
        assertEquals(next, runtime.nextPush(channel))
        assertEquals(next.at, queuedAt)
        assertFalse(runtime.scheduled(channel.id))
        assertFalse(path in output.files)
        clock = next.at
        assertFalse(runtime.scheduled(channel.id))
        assertTrue("专题续传期间的原话" in output.files.getValue(path))
        assertEquals(continuation, runtime.nextPush(channel))
        clock = continuation.at
        assertFalse(runtime.scheduled(channel.id))
        assertNull(runtime.nextPush(channel))
    }

    @Test fun readyNightPushesOnceAcrossRuntimeRestarts() = fixture(PushKind.PushPlus, PushSubscription(sleep = true)) {
        val row = night(NightState.Processing)
        run()
        assertTrue(output.messages.isEmpty())
        db.night().update(row.copy(state = NightState.Ready.name))
        changed(PushContent.Sleep)
        assertEquals(setOf(PushContent.Sleep), runtime.nextPush(channel)?.contents)
        assertEquals(setOf(PushContent.Sleep), runtime.preview(channel).contents)
        assertTrue(output.messages.isEmpty())
        run()
        assertTrue(output.messages.single().body.contains("醒来 1 次"))
        assertTrue(output.messages.single().body.contains("早上观察"))
        assertTrue(output.messages.single().body.contains("有一段没有记录"))
        runtime = newRuntime()
        runtime.configure(channel, fresh = false)
        run(manual = true)
        assertEquals(1, output.messages.size)
    }

    @Test fun timedNightWaitsForReadyEvenAfterMidnight() =
        fixture(PushKind.Webhook, PushSubscription(sleep = true, sleepAt = 9 * 60)) {
            val row = night(NightState.Processing)
            run()
            assertEquals(at(9), runtime.nextPush(channel)?.at)
            clock = at(9)
            run()
            assertTrue(output.messages.isEmpty())
            clock = at(8) + 86_400_000L
            db.night().update(row.copy(state = NightState.Ready.name))
            changed(PushContent.Sleep)
            run()
            val message = output.messages.single().memory!!
            assertEquals(date.toString(), message.getString("date"))
            assertEquals(180_000L, message.getLong("snoreMillis"))
            assertEquals(1, message.getJSONArray("reasons").length())
        }

    @Test fun migrationUsesOldSleepSettingOnlyOnceForDocumentDestinations() = runBlocking {
        val secret = object : PushSecrets {
            override fun read(ref: String) = ""
            override fun write(ref: String, value: String) = Unit
            override fun remove(ref: String) = Unit
        }
        for (include in listOf(true, false)) {
            val settings = prefs()
            fun legacy(kind: PushKind, id: Long) = JSONObject().put("id", id).put("kind", kind.name)
                .put("name", "测试").put("enabled", true).put("format", PushFormat.Markdown.name)
                .put("values", JSONObject()).put("secrets", JSONObject()).put("messageDocuments", true)
                .put("subscription", Subscriptions.json(PushSubscription.defaults(kind)).apply { remove("sleep") })
            settings.edit().putString("channels", JSONArray(listOf(legacy(PushKind.Notion, 1), legacy(PushKind.Email, 2))).toString()).commit()
            fun open(oldValue: Boolean) = AndroidPushChannels(settings, prefs(), secret, PushTransport(), {}, legacySleep = { oldValue })
            val channels = open(include).channels.first()
            assertEquals(include, channels.first { it.id == 1L }.subscription.sleep)
            assertFalse(channels.first { it.id == 2L }.subscription.sleep)
            assertEquals(include, open(!include).channels.first().first { it.id == 1L }.subscription.sleep)
        }
    }

    @Test fun topicFileUsesSafeNameUpdatesInPlaceAndDeletes() =
        fixture(PushKind.LocalFolder, PushSubscription(topics = true, topicsTiming = PushTiming.Manual)) {
            val topic = topic("测试/会议", "纪要正文")
            changed(PushContent.Topics)
            assertNull(runtime.nextPush(channel))
            val path = "专题/测试_会议.md"
            assertEquals(listOf(path), runtime.preview(channel).files)
            run(manual = true)
            assertTrue(output.files.getValue(path).contains("纪要正文"))
            db.topics().mark(TopicMarkRow(topicId = topic.id, at = clock))
            run(manual = true)
            assertTrue(output.files.getValue(path).contains("关键节点"))
            db.topics().deleteTopic(topic.id)
            run(manual = true)
            assertFalse(output.files.containsKey(path))
        }

    @Test fun topicMessageUsesOnlyChangesOrFullTextAndTodayWaitsForItsSlot() =
        fixture(PushKind.Telegram, PushSubscription(topics = true, topicsTiming = PushTiming.Today(listOf(9 * 60)))) {
            val topic = topic("测试专题", "原有纪要正文")
            changed(PushContent.Topics)
            assertFalse(runtime.scheduled(1))
            assertTrue(output.messages.isEmpty())
            clock = at(9)
            run()
            assertTrue(output.messages.single().memory!!.getString("markdown").contains("原有纪要正文"))
            channel = channel.copy(subscription = channel.subscription.copy(messageUpdate = MessageUpdate.OnlyChanges))
            db.topics().mark(TopicMarkRow(topicId = topic.id, at = clock))
            run(manual = true)
            val delta = output.messages.last().memory!!.getString("markdown")
            assertTrue(delta.contains("新关键节点"))
            assertFalse(delta.contains("原有纪要正文"))
            channel = channel.copy(subscription = channel.subscription.copy(messageUpdate = MessageUpdate.WholeDay))
            db.topics().mark(TopicMarkRow(topicId = topic.id, at = clock + 1_000))
            run(manual = true)
            assertTrue(output.messages.last().memory!!.getString("markdown").contains("原有纪要正文"))
        }

    @Test fun thingsFolderRegeneratesEntireCatalogAndKeepsUnchangedItems() =
        fixture(PushKind.LocalFolder, PushSubscription(things = true)) {
            val key = thing("钥匙", "抽屉")
            thing("雨伞", "门口")
            run()
            clock += 31 * 60_000
            place(key, "钥匙", "桌上")
            changed(PushContent.Things)
            run()
            val file = output.files.getValue("物品.md")
            assertTrue(file.contains("钥匙 · 桌上"))
            assertTrue(file.contains("雨伞 · 门口"))
            assertFalse(file.contains("抽屉"))
        }

    @Test fun thingsWebhookOnlySendsAddedMovedAndDeletedItems() =
        fixture(PushKind.Webhook, PushSubscription(things = true)) {
            val key = thing("钥匙", "抽屉")
            thing("雨伞", "门口")
            run()
            clock += 31 * 60_000
            place(key, "钥匙", "桌上")
            changed(PushContent.Things)
            run()
            assertEquals(3, output.messages.size)
            assertEquals("桌上", output.messages.last().memory!!.getString("location"))
            val dao = db.things()
            dao.update(dao.thing(key)!!.copy(deleted = true))
            run(manual = true)
            assertTrue(output.messages.last().memory!!.getBoolean("deleted"))
        }
}
