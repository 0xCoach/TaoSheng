package app.resound.redo

import app.resound.testing.cancelAndWait
import app.resound.data.testSql
import android.app.Application
import android.content.Context
import androidx.room.Room
import app.resound.data.*
import app.resound.transcribe.*
import app.resound.digest.*
import app.resound.importer.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class Redo071Test {
    private lateinit var db: CaptureDatabase
    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var scope: CoroutineScope
    private val chooser = object : AsrChooser {
        override val options = MutableStateFlow(TranscribeSource.entries.map { AsrOption(it, it.title, true) })
        override val lastChoice = MutableStateFlow(TranscribeSource.Local)
        override fun remember(source: TranscribeSource) { lastChoice.value = source }
        override fun estimate(durationMs: Long, source: TranscribeSource) = AsrEstimate(durationMs / 2, 0.0)
    }
    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        listOf("redo-jobs", "redo-choices", "imports", "transcribe", "digest").forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
        root = File(context.cacheDir, "redo071-${System.nanoTime()}").apply { mkdirs() }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
    @After fun finish() { scope.cancelAndWait(); db.close(); root.deleteRecursively() }
    private fun event(id: Long = 1, start: Long = 1000, end: Long = 3000, starred: Boolean = true) = MemoryEventEntity(id,
        start, end, "工作", "旧事件", "旧摘要", "[]", "[]", null, null, null, false, createdAt = 1, model = "old", starred = starred)
    private suspend fun seed(expired: Boolean = false, id: Long = 1) {
        val start = id * 1000
        db.memory().insertEvent(event(id, start, start + 2000))
        val file = File(root, "$id.wav"); if (!expired) file.writeText("audio")
        db.capture().segment(SegmentEntity(id, start, start + 2000, "mic", file.path, 5, "Done", completedAt = 1))
        db.transcribe().insertLines(listOf(TranscriptLineEntity(id, id, start, start + 2000, "旧原话", null, eventId = id, digestedAt = 1)))
    }
    private fun engine(onDigest: suspend () -> Unit = {}, onRecognize: (TranscribeSource) -> Unit = {}) = RedoEngine(db, chooser,
        recognize = { _, source -> onRecognize(source); AsrResult(listOf(AsrSentence(0, 2000, "新原话", null)), 2000, null) },
        digest = { lines, preset ->
            onDigest()
            val e = event(0, lines.minOf { it.startAt }, lines.maxOf { it.endAt }, false).copy(title = "新事件", model = preset ?: "default")
            RedoDigest(listOf(e to lines.map { it.id })) { ids -> listOf(MemoryItemEntity(eventId = ids[0], category = "待办", kind = null,
                content = "交报告", dueText = null, dueAt = null, who = null, lineId = lines.first().id, status = "Pending", createdAt = 10)) }
        }, now = { 100 }, importSummary = {
            ImportSummary({ kind ->
                val skill = File("src/main/assets/skills/import_${kind.name.lowercase()}/skill.json")
                app.resound.skills.SkillJson.parse(skill.readText(), app.resound.skills.SkillOrigin.Builtin).skill to ""
            }, { _, _ -> LlmReply("""{"sections":[{"title":"新事件","notes":[{"text":"整理内容","lines":[1]}]}],
                "actions":[],"decisions":[]}""", 0, 0) })
        })
    private suspend fun run(e: RedoEngine, id: String = "one", request: RedoRequest = RedoRequest(eventIds = listOf(1), scope = RedoScope.DigestOnly)) = e.run(id, request, {}, { _, _ -> })

    @Test fun deviceRedoIncludesOverlappingPhoneButKeepsFile() = runBlocking {
        seed()
        for (id in 2L..3L) {
            seed(id = id)
            val record = db.imports().insert(ImportRecordRow(pendingId = "test$id", fileName = "合成", kind = "Normal",
                startAt = id * 1000, endAt = id * 1000 + 2000, byChannel = false, deviceRecording = id == 2L))
            db.transcribe().update(db.transcribe().segment(id).copy(importRecordId = record))
        }
        run(engine(), request = RedoRequest(listOf(2), scope = RedoScope.DigestOnly))
        val replaced = db.transcribe().linesForRedo(2).single().eventId!!
        assertEquals("新事件", db.memory().event(replaced)!!.title)
        assertEquals(replaced, db.transcribe().linesForRedo(1).single().eventId)
        assertEquals(3L, db.transcribe().linesForRedo(3).single().eventId)
    }

    @Test fun redoSelectedImportDoesNotReplaceOverlappingPhoneEvent() = runBlocking {
        seed(); seed(id = 2)
        val card = db.skills().save(app.resound.skills.SkillCardRow(0, "meeting", 1, "纪要", "", 0,
            "test", 2000, 4000, "合成纪要", "", "[]", "{}", "[2]", 1, false))
        val id = db.imports().insert(ImportRecordRow(pendingId = "test", fileName = "合成", kind = "Meeting",
            startAt = 1000, endAt = 4000, byChannel = false, cardId = card,
            status = "Summarizing", error = "整理未完成，等网络恢复", ingestComplete = true))
        db.transcribe().update(db.transcribe().segment(2).copy(importRecordId = id))
        val engine = engine()
        val request = RedoRequest(listOf(2), scope = RedoScope.DigestOnly)
        val files = listOf(id)
        assertTrue(app.resound.importer.ImportRuns.acquire(db, files))
        try { assertTrue(runCatching { run(engine, request = request) }.exceptionOrNull()?.message?.contains("正在整理") == true) }
        finally { app.resound.importer.ImportRuns.release(db, files) }
        run(engine, request = request)
        assertEquals(1L, db.transcribe().linesForRedo(1).single().eventId)
        assertEquals("旧事件", db.memory().event(1)!!.title)
        assertEquals("新事件", db.memory().event(db.imports().observeEventIds(id).first().single())!!.title)
        assertNotEquals(card, db.imports().get(id)!!.cardId)
        assertTrue(engine.undo("one").isSuccess)
        assertEquals(card, db.imports().get(id)!!.cardId)
        assertEquals("合成纪要", db.skills().activeCard(card)!!.title)
    }

    @Test fun digestReplacesAndInheritsStarAndPreservesCompletedTodo() = runBlocking {
        seed()
        db.memory().insertItems(listOf(MemoryItemEntity(id = 7, eventId = 1, category = "待办", kind = null, content = "交报告",
            dueText = null, dueAt = null, who = null, lineId = 1, status = "Done", createdAt = 1, doneAt = 9)))
        run(engine())
        val events = db.redoData().events(0, 10000)
        assertEquals(listOf("新事件"), events.map { it.title }); assertTrue(events.single().starred)
        val items = db.redoData().items(events.map { it.id })
        assertEquals(1, items.size); assertEquals(7, items.single().id); assertEquals("Done", items.single().status)
        assertEquals("旧原话", db.transcribe().exportSegments(listOf(1)).single().lines.single().text)
    }
    private fun resultEdits() = ResultEdits(db.memory(), { java.time.ZoneOffset.UTC }, { 50 })
    private fun item(id: Long, event: Long, category: String, who: String? = "林清") =
        MemoryItemEntity(id, event, category, null, "原内容", null, null, who, id, "Pending", id)

    @Test fun editsSurviveDigestAndTranscriptFlagClearsOnlyOnSuccess() = runBlocking {
        seed()
        val dao = db.memory()
        val categories = listOf("待办", "约定", "备忘", "关键信息", "灵感", "决定", "知识")
        val rows = categories.mapIndexed { index, category -> item(index + 1L, 1, category) }
        dao.insertItems(rows)
        rows.forEach {
            if (it.category in setOf("待办", "约定", "备忘")) dao.updateItem(it.id, "人工" + it.category, null, false, null, 20)
            else resultEdits().updateContent(it.id, "人工" + it.category)
        }
        dao.updatePeople(1, """["林清"]""", "{}")
        resultEdits().rename(1, "林清", "林青", false)
        db.transcribe().editLineText(1, "改过的原话", 30)
        try { run(engine(onDigest = { throw LlmException(LlmError.Format) })); fail() } catch (_: LlmException) {}
        assertEquals(30L, dao.event(1)!!.transcriptEditedAt)
        run(engine(), "retry")
        val event = db.redoData().events(0, 10000).single()
        assertNull(event.transcriptEditedAt)
        assertEquals(listOf("林青"), event.peopleJson.personNames())
        assertEquals(categories.map { "人工" + it }.toSet(), db.redoData().items(listOf(event.id)).map { it.content }.toSet())
    }

    @Test fun freshItemFromRedoUsesCorrectedPerson() = runBlocking {
        seed()
        db.memory().updatePeople(1, """["林清"]""", "{}")
        resultEdits().rename(1, "林清", "林青", false)
        val redo = RedoEngine(db, chooser, recognize = { _, _ -> error("只重新整理") }, digest = { lines, _ ->
            RedoDigest(listOf(event(0).copy(peopleJson = """["林清"]""") to lines.map { it.id })) { ids ->
                listOf(item(0, ids.single(), "待办"), item(0, ids.single(), "约定"))
            }
        })
        run(redo)
        val event = db.redoData().events(0, 10000).single()
        val kept = db.redoData().items(listOf(event.id)).single()
        assertEquals("约定", kept.category)
        assertEquals("林青", kept.who)
        assertEquals(listOf("林青"), event.peopleJson.personNames())
    }

    @Test fun renameUsesLocalDayOrSingleEventAndExactWho() = runBlocking {
        val dao = db.memory()
        for ((id, start) in listOf(1L to 0L, 2L to 80000L, 3L to 86400000L)) {
            dao.insertEvent(event(id, start, start + 10).copy(peopleJson = """["林清","林清华"]"""))
            dao.insertItems(listOf(item(id, id, "约定")))
        }
        dao.insertItems(listOf(item(4, 2, "待办", "林清华")))
        resultEdits().rename(2, "林清", "林青", true)
        resultEdits().rename(2, "林青", "小林", false)
        val expected = listOf("林青", "小林", "林清")
        assertEquals(expected, (1L..3L).map { dao.event(it)!!.peopleJson.personNames().first() })
        assertEquals(expected + "林清华", (1L..4L).map { dao.itemIncludingDeleted(it)!!.who })
        assertEquals(0L, dao.itemIncludingDeleted(2)!!.reminderVersion)
    }

    @Test fun mergeKeepsEarliestAndSourcesThenUndoesOnce() = runBlocking {
        seed()
        val dao = db.memory()
        val rows = listOf(item(1, 1, "待办").copy(attributionUncertain = true), item(2, 1, "约定"), item(3, 1, "待办").copy(mergedInto = 2))
        dao.insertItems(rows)
        val edits = resultEdits()
        val merge = edits.merge(setOf(2, 1), "合并内容")!!
        assertFalse(dao.itemIncludingDeleted(1)!!.attributionUncertain)
        assertEquals("合并内容", dao.itemIncludingDeleted(1)!!.content)
        assertEquals(listOf(2L, 3L), dao.mergedItems(1).first().map { it.lineId })
        assertTrue(edits.undo(merge))
        assertEquals(rows, rows.map { dao.itemIncludingDeleted(it.id) })
        assertFalse(edits.undo(merge))
    }

    @Test fun retranscribeSkipsExpiredAndEstimates() = runBlocking {
        seed(); seed(expired = true, id = 2)
        val e = engine(); val request = RedoRequest(listOf(1, 2), scope = RedoScope.TranscribeAndDigest, asr = TranscribeSource.Local)
        val estimate = e.estimate(request)
        assertEquals(2, estimate.segments); assertEquals(1, estimate.expiredSegments); assertEquals(2000, estimate.audioMs)
        run(e, request = request)
        assertEquals(listOf("新原话", "旧原话"), db.transcribe().exportSegments(listOf(1, 2)).flatMap { it.lines }.map { it.text })
        val eventsBeforeRetry = db.redoData().events(0, 10000)
        val failed = RedoEngine(db, chooser, recognize = { _, _ -> throw AsrException(AsrError.Server) }, digest = { _, _ -> error("unexpected") }, now = { 100 })
        try { run(failed, "failed", RedoRequest(segmentIds = listOf(1), scope = RedoScope.TranscribeOnly, asr = TranscribeSource.Custom)); fail() }
        catch (_: AsrException) { }
        assertTrue(db.transcribe().segment(1).redoPending)
        val provider = object : AsrProvider {
            override suspend fun recognize(audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit): AsrResult {
                assertEquals("Custom", key)
                return AsrResult(listOf(AsrSentence(0, 2000, "重试后的原话", null)), 2000, null)
            }
        }
        TranscribeRunner(db.transcribe(), provider, { "default" }, { _, _ -> }, now = { 100000 },
            beforeTranscribe = { error("重做重试不能再跑环境音") }, sourceKey = { it.name }).run()
        assertFalse(db.transcribe().segment(1).redoPending)
        assertEquals(eventsBeforeRetry, db.redoData().events(0, 10000))
        assertTrue(db.memory().undigestedLines().isEmpty())

    }
    @Test fun transcribeOnlyAndUndoRestoreOriginalLinesWithoutChangingEvents() = runBlocking {
        seed(); val e = engine(); val old = db.memory().event(1)
        run(e, request = RedoRequest(segmentIds = listOf(1), scope = RedoScope.TranscribeOnly))
        assertEquals(old, db.memory().event(1)); assertEquals("新原话", db.transcribe().exportSegments(listOf(1)).single().lines.single().text)
        assertTrue(e.undo("one").isSuccess)
        assertEquals("旧原话", db.transcribe().exportSegments(listOf(1)).single().lines.single().text)
    }
    /** 卡 211：人工改过的句子，重新转写前计数提醒；重转后回到机器识别的结果 */
    @Test fun retranscribeCountsAndReplacesManuallyEditedLines() = runBlocking {
        seed(); val e = engine()
        db.transcribe().editLineText(1, "人工改过的原话", 50)
        val request = RedoRequest(segmentIds = listOf(1), scope = RedoScope.TranscribeOnly)
        assertEquals(1, e.estimate(request).editedLines)
        assertEquals(0, e.estimate(RedoRequest(eventIds = listOf(1), scope = RedoScope.DigestOnly)).editedLines)
        run(e, request = request)
        val line = db.transcribe().exportSegments(listOf(1)).single().lines.single()
        assertEquals("新原话", line.text); assertNull(line.textEditedAt)
    }
    @Test fun undoRestoresEventsItemsAndSecondRunInvalidatesFirst() = runBlocking {
        seed(); val e = engine(); run(e)
        val newId = db.redoData().events(0, 10000).single().id
        run(e, "two", RedoRequest(listOf(newId), scope = RedoScope.DigestOnly))
        assertTrue(e.undo("one").isFailure); assertTrue(e.undo("two").isSuccess)
        assertEquals(newId, db.redoData().events(0, 10000).single().id)
        assertEquals(1, db.redoData().items(listOf(newId)).size)
    }
    @Test fun cancellationDuringDigestKeepsEventsAndNewTranscript() = runBlocking {
        seed(); val e = engine(onDigest = { throw CancellationException("cancel") })
        try { run(e, request = RedoRequest(listOf(1), scope = RedoScope.TranscribeAndDigest)); fail() } catch (_: CancellationException) { }
        assertEquals("旧事件", db.memory().event(1)!!.title)
        assertEquals("新原话", db.transcribe().exportSegments(listOf(1)).single().lines.single().text)
        assertTrue(e.undo("one").isSuccess)
    }
    @Test fun llmFailureKeepsEventsAndLaterEditsBlockUnsafeUndo() = runBlocking {
        seed(); val bad = engine(onDigest = { throw LlmException(LlmError.Format) })
        try { run(bad); fail() } catch (_: LlmException) { }
        assertNotNull(db.memory().event(1))
        val e = engine(); run(e, "two")
        val id = db.redoData().events(0, 10000).single().id
        db.memory().editEvent(id, "人工修改", "", "[]", 200)
        assertTrue(e.undo("two").isFailure); assertEquals("人工修改", db.memory().event(id)!!.title)
    }
    @Test fun formatFailureSplitsBatchAndCombinesEventsAndItemsInOrder() = runBlocking {
        db.memory().insertEvent(event(end = 41_000))
        db.capture().segment(SegmentEntity(1, 1000, 41_000, "mic", File(root, "split.wav").path, 0, "Done"))
        val lines = (1L..40L).map { i -> TranscriptLineEntity(i, 1, i * 1000, i * 1000 + 500,
            "合成原话$i", null, eventId = 1, digestedAt = 1) }
        db.transcribe().insertLines(lines)
        val calls = mutableListOf<List<Long>>()
        val progress = mutableListOf<String>()
        val e = RedoEngine(db, chooser, recognize = { _, _ -> error("unexpected") }, digest = { batch, preset ->
            assertEquals("split-preset", preset)
            calls += batch.map { it.id }
            if (batch.size == 40) throw LlmException(LlmError.Format)
            val firstId = batch.first().id
            RedoDigest(listOf(event(0, batch.first().startAt, batch.last().endAt, false).copy(title = "新事件$firstId") to batch.map { it.id })) { ids ->
                listOf(MemoryItemEntity(eventId = ids.single(), category = "待办", kind = null, content = "事项$firstId",
                    dueText = null, dueAt = null, who = null, lineId = firstId, status = "Pending", createdAt = 100))
            }
        }, now = { 100 })
        e.run("split", RedoRequest(listOf(1), scope = RedoScope.DigestOnly, llmPresetId = "split-preset"), {}, { text, _ -> progress += text })
        assertEquals(listOf(lines, lines.take(20), lines.drop(20)).map { batch -> batch.map { it.id } }, calls)
        assertEquals(listOf("重新整理"), progress)
        val events = db.redoData().events(0, 50_000).sortedBy { it.startAt }
        assertEquals(listOf("新事件1", "新事件21"), events.map { it.title })
        assertEquals(listOf(1L, 21L), events.map { db.redoData().items(listOf(it.id)).single().lineId })
        val saved = db.memory().refreshLines(lines.map { it.id })
        assertEquals(List(20) { events[0].id } + List(20) { events[1].id }, saved.map { it.eventId })
        assertTrue(db.redoData().fullSnapshot()!!.applied)
    }
    @Test fun explicitChoicesDoNotChangeSettingsAndReadyRejectsMissingConfiguration() = runBlocking {
        seed(); val settings = AndroidTranscribeSettings(context)
        val llm = AndroidDigestSettings(context, LlmClient())
        val before = settings.source.value; val model = llm.presetId.value
        var used: TranscribeSource? = null
        run(engine(onRecognize = { used = it }), request = RedoRequest(listOf(1), scope = RedoScope.TranscribeAndDigest, asr = TranscribeSource.Custom, llmPresetId = "custom"))
        assertEquals(TranscribeSource.Custom, used); assertEquals(before, settings.source.value); assertEquals(model, llm.presetId.value)
        val options = AndroidAsrChooser(context, settings, scope) { 1.0 }
        assertTrue(options.options.value.none { it.ready }); assertTrue(llmOptions(llm).none { it.ready })
        options.record(TranscribeSource.Local, 1000, 200)
        assertEquals(400L, options.estimate(2000, TranscribeSource.Local).etaMillis)
        assertEquals(0.0, options.estimate(2000, TranscribeSource.Local).costYuan!!, 0.0)
    }
    @Test fun importChoicePersistsAcrossRestartAndIsStoredOnlyOnItsSegments() = runBlocking {
        val pending = "00000000-0000-0000-0000-000000000071"
        context.getSharedPreferences("imports", 0).edit().putString("entries", """[{"id":"$pending","name":"test","duration":2000,"suggested":null,"start":null}]""").commit()
        val importer = AndroidAudioImporter(context, scope, enqueue = {})
        importer.start(pending, 1000, TranscribeSource.Custom)
        withTimeout(3000) { while (importer.next() == null) delay(10) }
        assertEquals(TranscribeSource.Custom, importer.next()!!.asr)
        val restored = AndroidAudioImporter(context, scope, enqueue = {})
        assertEquals(TranscribeSource.Custom, restored.next()!!.asr)
        db.capture().segment(SegmentEntity(1, 1, 2, "import", "a", 0, asrSource = restored.next()!!.asr!!.name))
        db.capture().segment(SegmentEntity(2, 1, 2, "mic", "b", 0))
        assertEquals("Custom", db.transcribe().segment(1).asrSource); assertNull(db.transcribe().segment(2).asrSource)
        val keys = mutableListOf<String>()
        listOf("a", "b").forEach { File(root, it).writeText("audio") }
        for (id in listOf(1L, 2L)) db.transcribe().update(db.transcribe().segment(id).let { it.copy(path = File(root, it.path).path) })
        val provider = object : AsrProvider {
            override suspend fun recognize(audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit): AsrResult {
                keys += key; return AsrResult(emptyList(), 1, null)
            }
        }
        TranscribeRunner(db.transcribe(), provider, { "global-key" }, { _, _ -> }, sourceKey = { it.name }).run()
        assertEquals(listOf("Custom", "global-key"), keys)

    }
    @Test fun queuedJobsAreSerialAndRestartUsesPersistedRequests() = runBlocking {
        seed()
        val service = AndroidRedoService(context, db, chooser, engine(), scope, { listOf(LlmOption("x", "x", true)) }, { "x" }, enqueue = {}, now = { 100 })
        val a = service.start(RedoRequest(segmentIds = listOf(1), scope = RedoScope.TranscribeOnly))
        val b = service.start(RedoRequest(segmentIds = listOf(1), scope = RedoScope.TranscribeOnly))
        val restored = AndroidRedoService(context, db, chooser, engine(), scope, { listOf(LlmOption("x", "x", true)) }, { "x" }, enqueue = {}, now = { 100 })
        assertEquals(listOf(a, b), restored.jobs.value.map { it.id })
        restored.drain { }
        assertTrue(restored.jobs.value.all { it.state is RedoJobState.Done })
        assertFalse((restored.job(a)!!.state as RedoJobState.Done).undoable)
        assertTrue(restored.undo(b).isSuccess)
    }
    /** 卡 370：默认用平时正在用的模型；它用不了时先选别的自己的模型，官方服务放最后 */
    @Test fun defaultModelIsTheOneInUse() {
        val official = LlmOption(app.resound.digest.OfficialLlmProvider.ID, "官方", true)
        val mine = LlmOption("mine", "我的", true); val other = LlmOption("other", "另一个", true)
        assertEquals("mine", defaultLlm(listOf(official, other, mine.copy(current = true))))
        assertEquals(official.presetId, defaultLlm(listOf(official.copy(current = true), mine)))
        assertEquals("other", defaultLlm(listOf(official, mine.copy(ready = false, current = true), other)))
        assertEquals(official.presetId, defaultLlm(listOf(official, mine.copy(ready = false, current = true))))
        assertNull(defaultLlm(listOf(mine.copy(ready = false))))
    }
    /** 卡 370：以前选过的不再悄悄沿用；失败时说清原因 */
    @Test fun redoUsesTheCurrentModelAndSaysWhyItFailed() = runBlocking {
        seed()
        context.getSharedPreferences("redo-choices", 0).edit().putString("llm", "old").commit()
        var error: LlmException = LlmException(LlmError.OfficialNeedsUser, detail = OUT_OF_CREDITS, officialError = app.resound.official.OfficialError.InsufficientCredits)
        val service = AndroidRedoService(context, db, chooser, engine(onDigest = { throw error }), scope,
            { listOf(LlmOption("old", "旧", true), LlmOption("mine", "我的", true, current = true)) }, { "mine" }, enqueue = {}, now = { 100 })
        suspend fun fail(): String {
            val id = service.start(RedoRequest(eventIds = listOf(1), scope = RedoScope.DigestOnly))
            assertEquals("mine", service.job(id)!!.request.llmPresetId)
            service.drain { }
            return (service.job(id)!!.state as RedoJobState.Failed).message
        }
        assertEquals(OUT_OF_CREDITS, fail())
        error = LlmException(LlmError.Quota, received = """{"error":{"message":"余额不足"}}""")
        assertTrue(fail().contains("看起来是余额或额度不足"))
    }
    /** 卡 219（#61）：点“好”关掉任务后，撤销入口仍按快照保留；0.5.4 关掉的（没留类型）也能撤；撤完入口消失 */
    @Test fun dismissedJobStaysUndoableUntilUndone() = runBlocking {
        seed()
        fun service() = AndroidRedoService(context, db, chooser, engine(), scope, { listOf(LlmOption("x", "x", true)) }, { "x" }, enqueue = {}, now = { 100 })
        val s = service()
        val id = s.start(RedoRequest(segmentIds = listOf(1), scope = RedoScope.TranscribeOnly))
        assertNull(s.undoable.value) // 还没跑完不能撤
        s.drain { }
        s.dismiss(id)
        assertTrue(s.jobs.value.isEmpty())
        val kept = withTimeout(5000) { s.undoable.first { it != null } }!!
        assertEquals(id, kept.jobId); assertEquals(RedoScope.TranscribeOnly, kept.scope); assertEquals(100 + 86_400_000L, kept.expiresAt)
        // 模拟 0.5.4 已关掉的任务：没有类型记录，重启后仍能看到并撤销
        context.getSharedPreferences("redo-jobs", 0).edit().remove("undo-meta").commit()
        val legacy = service()
        val old = withTimeout(5000) { legacy.undoable.first { it != null } }!!
        assertEquals(id, old.jobId); assertNull(old.scope); assertNull(old.title)
        assertTrue(legacy.undo(id).isSuccess)
        assertEquals("旧原话", db.transcribe().exportSegments(listOf(1)).single().lines.single().text)
        withTimeout(5000) { legacy.undoable.first { it == null } }
        Unit
    }
    @Test fun largeSnapshotIsReadBackInPartsUnchanged() = runBlocking {
        val big = "整天的快照" .repeat(90_000) + "尾"
        db.redoData().snapshot(RedoSnapshotRow(jobId = "big", at = 5, payload = big))
        assertEquals("", db.redoData().snapshotMeta()!!.payload)
        assertEquals(big, db.redoData().fullSnapshot()!!.payload)
    }
    @Test fun nearbySelectedEventsAreDigestedTogetherButNotAcrossUnselected() = runBlocking {
        suspend fun at(id: Long, start: Long) {
            db.memory().insertEvent(event(id, start, start + 1000))
            db.capture().segment(SegmentEntity(id, start, start + 1000, "mic", File(root, "$id.wav").path, 5, "Done", completedAt = 1))
            db.transcribe().insertLines(listOf(TranscriptLineEntity(id, id, start, start + 1000, "原话$id", null, eventId = id, digestedAt = 1)))
        }
        at(1, 0); at(2, 5_000); at(3, 9_000); at(4, 13_000)
        val batches = mutableListOf<List<Long>>()
        val e = RedoEngine(db, chooser, recognize = { _, _ -> error("unexpected") }, digest = { lines, _ ->
            batches += lines.map { it.id }
            RedoDigest(listOf(event(0, lines.minOf { it.startAt }, lines.maxOf { it.endAt }, false) to lines.map { it.id })) { emptyList() }
        }, now = { 100 }, pauseMillis = { 10_000 })
        // 1、2 挨着（隔 4 秒）一起整理；4 和 2 之间夹着没选的 3，单独整理
        e.run("near", RedoRequest(listOf(1, 2, 4), scope = RedoScope.DigestOnly), {}, { _, _ -> })
        assertEquals(listOf(listOf(1L, 2L), listOf(4L)), batches)
    }
    @Test fun adjacentRangesMergeButGapsRemainAndExpiredEditedCountsAreHonest() = runBlocking {
        assertEquals(listOf(RedoRange(1, 6), RedoRange(8, 9)), mergedRanges(listOf(RedoRange(4, 6), RedoRange(1, 4), RedoRange(8, 9))))
        seed(expired = true); db.memory().editEvent(1, "改过", "", "[]", 5)
        val e = engine().estimate(RedoRequest(listOf(1), scope = RedoScope.TranscribeAndDigest))
        assertEquals(1, e.expiredEvents); assertEquals(1, e.editedEvents); assertEquals(0, e.audioMs)
    }
    @Test fun migration23PreservesDataAndAddsScopedOverrideAndSnapshot() = runBlocking {
        val name = "redo071-migration.db"; context.deleteDatabase(name)
        val schema = org.json.JSONObject(File("../shared/schemas/app.resound.data.CaptureDatabase/23.json").readText()).getJSONObject("database")
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                fun sql(value: String) = value.replace("\u0024{TABLE_NAME}", entity.getString("tableName"))
                old.execSQL(sql(entity.getString("createSql")))
                val indices = entity.optJSONArray("indices") ?: org.json.JSONArray()
                for (j in 0 until indices.length()) old.execSQL(sql(indices.getJSONObject(j).getString("createSql")))
            }
            val queries = schema.getJSONArray("setupQueries")
            for (i in 0 until queries.length()) old.execSQL(queries.getString(i))
            old.execSQL("INSERT INTO segments(id,startAt,endAt,sourceId,path,sizeBytes,status) VALUES(1,1,2,'mic','old',0,'Done')")
            old.version = 23
        }
        val migrated = Room.databaseBuilder(context, CaptureDatabase::class.java, name).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries()
            .addMigrations(*CaptureDatabase.MIGRATIONS).build()
        try {
            assertEquals(CaptureDatabase.VERSION, migrated.testSql.version)
            assertEquals("old", migrated.transcribe().segment(1).path)
            assertNull(migrated.transcribe().segment(1).asrSource); assertFalse(migrated.transcribe().segment(1).redoPending)
            assertNull(migrated.redoData().snapshotMeta())
        } finally { migrated.close(); context.deleteDatabase(name) }
    }
    @Test fun skillReplacementProtectsManualAndUndoRestoresCards() = runBlocking {
        seed()
        fun card(id: Long, manual: Boolean) = app.resound.skills.SkillCardRow(id, "meeting", 1, "会议", "", 0,
            "entity$id", 1000, 3000, "旧卡$id", "", "[]", "{}", "[]", 1, manual)
        db.skills().save(card(1, false)); db.skills().save(card(2, true).copy(skillId = "manual"))
        val e = RedoEngine(db, chooser, recognize = { _, _ -> error("unexpected") },
            digest = { lines, _ -> RedoDigest(listOf(event(0).copy(title = "新事件") to lines.map { it.id })) { emptyList() } },
            regenerate = { old, _, _ -> old.map { it.copy(id = 0, title = "新卡") } }, now = { 100 })
        run(e)
        assertEquals(setOf("新卡", "旧卡2"), db.redoData().cards().map { it.title }.toSet())
        assertTrue(e.undo("one").isSuccess)
        assertEquals(setOf("旧卡1", "旧卡2"), db.redoData().cards().map { it.title }.toSet())
    }

}
