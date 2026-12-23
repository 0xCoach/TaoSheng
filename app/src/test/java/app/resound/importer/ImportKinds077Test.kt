package app.resound.importer

import app.resound.testing.cancelAndWait
import app.resound.data.testSql
import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.room.Room
import app.resound.backup.BackupArchive
import app.resound.backup.DayVolumeRows
import app.resound.data.*
import app.resound.digest.LlmError
import app.resound.digest.LlmException
import app.resound.digest.LlmReply
import app.resound.privacy.RoomPrivacyActions
import app.resound.push.snapshot
import app.resound.ask.AskTools
import app.resound.ask.AskSource
import app.resound.ask.core.AskRange
import app.resound.ask.sources.SourceDatabase
import app.resound.skills.*
import app.resound.transcribe.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.ByteArrayInputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ImportKinds077Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: CaptureDatabase
    private lateinit var scope: CoroutineScope
    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries()
            .addCallback(ImportRecordSchema.callback).addCallback(app.resound.search.SearchIndex.callback).build()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        context.getSharedPreferences("imports", 0).edit().clear().commit()
    }
    @After fun close() { scope.cancelAndWait(); db.close() }
    private fun template(kind: ImportKind): Pair<Skill, String> {
        val id = "import_${kind.name.lowercase()}"
        return SkillJson.parse(File("src/main/assets/skills/$id/skill.json").readText(), SkillOrigin.Builtin).skill to
            File("src/main/assets/skills/$id/prompt.md").readText()
    }
    private fun reply(action: String = "提交报告") = LlmReply(
        """{"sections":[{"title":"会议安排","notes":[{"head":"安排","text":"会议定在周五","lines":[1]}]}],
            "decisions":[],"actions":[{"text":"$action","who":"我","due":"","lines":[1]}]}""", 0, 0)

    private fun outline(user: String): LlmReply {
        val sections = Regex("(?m)^S([0-9]+) ").findAll(user).map { it.groupValues[1] }.toList()
        val assign = sections.joinToString(",") { """{"s":$it,"c":"安排"}""" }
        return LlmReply("""{"chapters":["安排"],"assign":[$assign],"title":"会议安排","summary":"会议定在周五",
            "highlights":["重点甲","重点乙","重点丙"],"todos":[]}""", 0, 0)
    }
    private fun summary(checkpoints: app.resound.topic.TopicCheckpointStore = app.resound.topic.MemoryTopicCheckpoints(),
        request: suspend (String, String) -> LlmReply = { _, _ -> reply() }) = ImportSummary(::template, request, checkpoints = checkpoints)
    private suspend fun record(kind: ImportKind = ImportKind.Meeting, complete: Boolean = true): ImportRecordRow {
        val row = ImportRecordRow(pendingId = "file-${db.imports().ids().size}", fileName = "测试录音", kind = kind.name,
            startAt = 1000, endAt = 6000, byChannel = false, ingestComplete = complete)
        return row.copy(id = db.imports().insert(row))
    }
    private suspend fun segment(record: ImportRecordRow, id: Long, status: String = "Done", path: String = "/no-audio-$id.ogg") {
        db.capture().segment(SegmentEntity(id = id, startAt = id * 1000, endAt = id * 1000 + 2000,
            sourceId = "import", path = path, sizeBytes = 1, status = status, importRecordId = record.id,
            voiceprintProcessedAt = if (status == "Done") 9000 else null,
            separateSpeakers = ImportKindPolicy.separate(ImportKind.valueOf(record.kind), false),
            speakerCount = ImportKindPolicy.speakers(ImportKind.valueOf(record.kind), false)))
        if (status == "Done") db.transcribe().insertLines(listOf(TranscriptLineEntity(id = id, segmentId = id,
            startAt = id * 1000, endAt = id * 1000 + 1500, text = "我会提交报告", speakerTag = "0", speakerName = "我")))
    }

    @Test fun suggestionsPreferCallCluesThenLastThenMeeting() {
        assertEquals(KindReason.CallFolder, ImportKindPolicy.suggest("录音", "primary:MIUI/sound_recorder/call_rec/a.m4a", false, ImportKind.Training).reason)
        for (name in listOf("通话录音.m4a", "13800138000_20261030.m4a", "010-88888888.m4a"))
            assertEquals(ImportKind.Call, ImportKindPolicy.suggest(name, "", false, null).kind)
        assertEquals(KindReason.DualChannel, ImportKindPolicy.suggest("录音", "", true, ImportKind.Normal).reason)
        assertEquals(KindSuggestion(ImportKind.Training, KindReason.LastUsed), ImportKindPolicy.suggest("20261030103000.m4a", "", false, ImportKind.Training))
        assertEquals(KindSuggestion(ImportKind.Meeting, KindReason.Default), ImportKindPolicy.suggest("录音", "", false, null))
    }

    @Test fun channelDecoderKeepsSidesAcrossOddBufferBoundariesAndIgnoresDuplicateStereo() {
        val samples = ShortArray(64_000) { i -> if (i % 2 == 0) if (i % 8 < 4) 3000 else -3000 else if (i % 10 < 5) 2000 else -2000 }
        val left = StreamingResampler(16000, 2, 0); val right = StreamingResampler(16000, 2, 1)
        val chunks = samples.toList().chunked(777)
        assertArrayEquals(samples.filterIndexed { i, _ -> i % 2 == 0 }.toShortArray(), chunks.flatMap { left.accept(it.toShortArray()).toList() }.toShortArray())
        assertArrayEquals(samples.filterIndexed { i, _ -> i % 2 == 1 }.toShortArray(), chunks.flatMap { right.accept(it.toShortArray()).toList() }.toShortArray())
        assertTrue(StereoEvidence().apply { accept(samples, 2) }.distinct())
        assertFalse(StereoEvidence().apply { accept(ShortArray(64_000) { if (it % 2 == 0) 3000 else -1500 }, 2) }.distinct())
    }

    @Test fun callAlignmentComputesOutsideLockAndKeepsChangesMadeMeanwhile() = runBlocking {
        val row = record(ImportKind.Call); segment(row, 1); segment(row, 2)
        val lock = kotlinx.coroutines.sync.Mutex()
        var reads = 0
        val speakers = ImportSpeakers(db, { _ ->
            assertFalse(lock.isLocked)
            // 计算期间整理写回了归属，用户又手动改了第二句。
            if (reads++ == 0) {
                val lines = db.imports().lines(row.id)
                db.imports().line(lines[0].copy(digestedAt = 7))
                db.imports().line(lines[1].copy(speakerManual = true, speakerName = "小王"))
            }
            ShortArray(32_000) { 1000 }
        }, { app.resound.voiceprint.SpeakerEmbedding { FloatArray(192).also { it[0] = 1f } } },
            commit = { block -> lock.lock(); try { block() } finally { lock.unlock() } })
        assertNull(speakers.prepare(row))
        assertEquals(2, reads)
        val (first, second) = db.imports().lines(row.id)
        assertEquals(7L, first.digestedAt); assertTrue(first.speakerTag!!.startsWith("call:"))
        assertEquals("小王", second.speakerName); assertEquals("0", second.speakerTag)
    }

    @Test fun trainingDisablesSpeakersAndCallPassesFixedTwoToAsr() = runBlocking {
        val files = (1..2).map { File.createTempFile("import077", ".ogg", context.cacheDir).apply { writeText("pcm") } }
        try {
            val training = record(ImportKind.Training); val call = record(ImportKind.Call)
            segment(training, 1, "Pending", files[0].path); segment(call, 2, "Pending", files[1].path)
            val requests = mutableListOf<AsrAudio>()
            val provider = object : AsrProvider {
                override suspend fun recognize(audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit): AsrResult {
                    requests += audio; beforeAudio()
                    return AsrResult(listOf(AsrSentence(0, 1000, "原话", "0")), 1000, null)
                }
            }
            TranscribeRunner(db.transcribe(), provider, { "fake" }, { _, _ -> }).run()
            assertEquals(listOf(false, true), requests.map { it.separateSpeakers })
            assertEquals(2, requests.last().speakerCount)
            assertNull(db.imports().lines(training.id).single().speakerTag)
            assertTrue(ImportKindPolicy.separate(ImportKind.Meeting, false)); assertNull(ImportKindPolicy.speakers(ImportKind.Normal, false))
            db.capture().segment(SegmentEntity(id = 3, startAt = 3000, endAt = 4000, sourceId = "import", path = "/channel.ogg", sizeBytes = 1,
                status = "Done", separateSpeakers = false, importRecordId = call.id, importChannel = 0))
            db.transcribe().insertLines(listOf(TranscriptLineEntity(3, 3, 3000, 4000, "我去提交报告", "channel:0", "我")))
            assertEquals(listOf(1L), db.transcribe().unseparated(listOf(1, 2, 3)))
            val text = app.resound.digest.DigestPrompt.transcript(db.imports().lines(call.id),
                unseparated = db.transcribe().unseparated(listOf(2, 3)).toSet()).first
            assertTrue(text.contains("我：我去提交报告")); assertEquals(2, db.memory().voiceprintPending(listOf(2, 3)))
        } finally { files.forEach { it.delete() } }
    }

    @Test fun speakerMergeUsesSimilarityAndChannelsOrderWithMeAndOther() {
        val groups = ImportSpeakerGroups.two(listOf(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f), floatArrayOf(.99f, .01f), floatArrayOf(.01f, .99f)))
        assertEquals(2, groups.distinct().size); assertEquals(groups[0], groups[2]); assertEquals(groups[1], groups[3])
        val lines = listOf(TranscriptLineEntity(2, 2, 2000, 3000, "回答", "channel:1"),
            TranscriptLineEntity(1, 1, 1000, 1500, "提问", "channel:0", "我"), TranscriptLineEntity(3, 3, 4000, 5000, "再问", "channel:0"))
        val result = ImportSpeakerGroups.channelNames(lines)
        assertEquals(listOf(1L, 2L, 3L), result.map { it.id }); assertEquals(listOf("我", "对方", "我"), result.map { it.speakerName })
        assertEquals(listOf("左声道", "右声道", "左声道"), ImportSpeakerGroups.channelNames(lines.map { it.copy(speakerName = null) }).map { it.speakerName })
    }

    @Test fun importKeepsOneLedgerRunAcrossRestartAndNumbersPartsByTime() = runBlocking {
        val length = app.resound.topic.core.TopicBlocks.MILLIS
        val row = record().copy(endAt = 1000 + 2 * length)
        val lines = (0..1).map { i -> TranscriptLineEntity(i + 1L, 1, 1000 + i * length, 2000 + i * length, "段落${i + 1}", "0", "我") }
        val second = CompletableDeferred<Unit>()
        val sent = mutableListOf<JSONObject>()
        val store = app.resound.topic.MemoryTopicCheckpoints()
        var broken = true
        suspend fun attempt() = withTimeout(5000) {
            summary(checkpoints = store) { system, user ->
                val run = JSONObject(requireNotNull(currentCoroutineContext()[app.resound.official.LedgerRun]).wire().toString())
                if ("排目录" in system) {
                    sent += run
                    if (broken) throw LlmException(LlmError.Auth)
                    outline(user)
                } else {
                    // 让第 2 段先完成，编号仍按录音时间
                    if ("段落2" in user) second.complete(Unit) else second.await()
                    sent += run
                    reply()
                }
            }.generate(row, lines)
        }
        assertTrue(runCatching { attempt() }.isFailure)
        broken = false
        attempt()
        assertEquals(listOf(2, 1, 0), sent.take(3).map { it.optInt("part") })
        assertEquals("summary", sent.last().getString("stage"))
        assertEquals(setOf("import_meeting"), sent.map { it.getString("name") }.toSet())
        assertEquals(1, sent.map { it.getString("id") }.distinct().size)
    }

    @Test fun longRecordingSummarizesEveryChunkAndPreservesBoundaryActions() = runBlocking {
        val row = record().copy(endAt = 1000 + 3 * app.resound.topic.core.TopicBlocks.MILLIS)
        val lines = (0..2).map { i -> TranscriptLineEntity(i + 1L, 1, 1000 + i * app.resound.topic.core.TopicBlocks.MILLIS,
            2000 + i * app.resound.topic.core.TopicBlocks.MILLIS, "第${i + 1}块结论与行动", "0", "我") }
        val inputs = mutableListOf<String>()
        val result = summary { system, user ->
            inputs += user
            if ("排目录" in system) outline(user) else reply("行动${inputs.size}")
        }.generate(row, lines)!!
        assertEquals(4, inputs.size)
        lines.forEach { line -> assertTrue(inputs.any { it.contains(line.text) }) }
        assertTrue(inputs[1].contains("前情："))
        val actions = SkillJson.values(JSONObject(result.card!!.valuesJson)).getValue("actions").items
        assertEquals(listOf("行动1", "行动2", "行动3"), actions.map { it.substringBefore("（") })
        assertEquals(row.endAt, result.card!!.endAt); assertEquals(3, result.items.size)
    }

    @Test fun typeChangeDeletesOldCardAndRequeuesOnlyWhenSpeakerModeNeedsAudio() = runBlocking {
        val file = File.createTempFile("import077", ".ogg", context.cacheDir).apply { writeText("pcm") }
        try {
            val row = record(); segment(row, 1, path = file.path)
            val engine = ImportKindEngine(db, summary())
            engine.run(); val first = db.imports().get(row.id)!!.cardId!!
            engine.change(row.id, ImportKind.Training)
            assertNull(db.skills().card(first).first()); assertFalse(db.transcribe().segment(1).separateSpeakers!!)
            assertNull(db.voiceprint().line(1)!!.speakerName)
            engine.run(); assertEquals("import_training", db.skills().card(db.imports().get(row.id)!!.cardId!!).first()!!.skillId)
            engine.change(row.id, ImportKind.Call)
            assertEquals("Pending", db.transcribe().segment(1).status); assertEquals(2, db.transcribe().segment(1).speakerCount)
            file.delete(); engine.change(row.id, ImportKind.Meeting)
            assertEquals("Failed", db.imports().get(row.id)!!.status)
            assertTrue(db.imports().get(row.id)!!.error!!.startsWith("原声已清理"))
        } finally { file.delete() }
    }

    @Test fun waitsForEntireFileAndSpeakerCompletionAndRegeneratesFailure() = runBlocking {
        var fail = true; var calls = 0
        val row = record(complete = false); segment(row, 1)
        val engine = ImportKindEngine(db, summary { _, _ -> calls++; if (fail) error("fake") else reply() })
        engine.run(); assertEquals(0, calls)
        db.imports().update(row.copy(ingestComplete = true))
        db.transcribe().update(db.transcribe().segment(1).copy(voiceprintProcessedAt = null))
        engine.run(); assertEquals(0, calls)
        db.transcribe().update(db.transcribe().segment(1).copy(voiceprintProcessedAt = 1))
        engine.run(); assertEquals("Failed", db.imports().get(row.id)!!.status)
        fail = false; engine.regenerate(row.id); engine.run()
        assertEquals("Done", db.imports().get(row.id)!!.status); assertEquals(2, calls)
    }

    @Test fun deletionInvalidatesSummaryAndInFlightResponseCannotResurrectIt() = runBlocking {
        val row = record(); segment(row, 1); segment(row, 2)
        val engine = ImportKindEngine(db, summary())
        engine.run(); val card = db.imports().get(row.id)!!.cardId!!
        RoomPrivacyActions(db).forgetSegment(1)
        assertNull(db.skills().card(card).first()); assertEquals(listOf(2L), db.imports().segments(row.id).map { it.id })
        val entered = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>()
        val delayed = ImportKindEngine(db, summary { _, _ -> entered.complete(Unit); finish.await(); reply() })
        val job = launch { delayed.run() }; entered.await()
        RoomPrivacyActions(db).forgetSegment(2); finish.complete(Unit); job.join()
        assertNull(db.imports().get(row.id)); assertTrue(db.skills().cardsOf("import_meeting").first().isEmpty())
    }

    @Test fun batchGroupingAndPersistentQueueRespectMergeSwitchAndUnknownTimes() = runBlocking {
        val inputs = listOf(ImportKindPolicy.BatchFile("b", 5000, 1000, true), ImportKindPolicy.BatchFile("a", 1000, 2000, true),
            ImportKindPolicy.BatchFile("c", 9000, 1000, false), ImportKindPolicy.BatchFile("d", 900000, 1000, true))
        val groups = ImportKindPolicy.batch(inputs, true)
        assertEquals(listOf(listOf("a", "c", "b"), listOf("d")), groups.map { it.map { it.id } })
        assertEquals(3000L, groups.first()[1].start); assertEquals(4, ImportKindPolicy.batch(inputs, false).size)
        fun importer() = AndroidAudioImporter(context, scope, inspect = { AudioMetadata(1000, null) }, describe = { SharedAudio("音频", null) }, enqueue = {}, clock = { 1500L })
        val source = importer()
        val pending = source.receive((1..2).map { i -> Uri.parse("content://audio/$i").also {
            shadowOf(context.contentResolver).registerInputStream(it, ByteArrayInputStream(byteArrayOf(1)))
        } }).map { it.getOrThrow() }
        source.startBatch(listOf(pending.mapIndexed { i, p -> ImportKindPolicy.BatchFile(p.id, i * 1000L, 1000, true) }), null, ImportKind.Training)
        withTimeout(3000) { source.progress.first { it.queued == 2 } }
        val restored = importer(); val next = restored.next()!!
        assertEquals(ImportKind.Training, next.kind); assertEquals(2000L, next.recordEnd)
        assertEquals(500L, next.recordStart)
        assertTrue(next.pending.info.importTime)
        assertTrue(next.record(4000L).startEstimated)
        assertTrue(restored.groupRemaining(next.recordKey!!, next.pending.id))
    }

    @Test fun migration25PreservesRowsAndValidatesCurrentSchema() = runBlocking {
        val name = "imports-v25.db"; context.deleteDatabase(name)
        val schema = JSONObject(File("../shared/schemas/app.resound.data.CaptureDatabase/25.json").readText()).getJSONObject("database")
        context.openOrCreateDatabase(name, 0, null).use { old ->
            val entities = schema.getJSONArray("entities")
            repeat(entities.length()) { i ->
                val entity = entities.getJSONObject(i)
                fun sql(s: String) = s.replace("\u0024{TABLE_NAME}", entity.getString("tableName"))
                old.execSQL(sql(entity.getString("createSql")))
                entity.optJSONArray("indices")?.let { indices -> repeat(indices.length()) { j -> old.execSQL(sql(indices.getJSONObject(j).getString("createSql"))) } }
            }
            schema.getJSONArray("setupQueries").let { repeat(it.length()) { i -> old.execSQL(it.getString(i)) } }
            old.execSQL("INSERT INTO segments(id,startAt,endAt,sourceId,path,sizeBytes,status) VALUES(1,1000,2000,'import','old.ogg',10,'Done')")
            old.version = 25
        }
        val migrated = Room.databaseBuilder(context, CaptureDatabase::class.java, name).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).addMigrations(*CaptureDatabase.MIGRATIONS).build()
        try {
            assertEquals(CaptureDatabase.VERSION, migrated.testSql.version)
            assertNull(migrated.transcribe().segment(1).importRecordId); assertTrue(migrated.imports().ids().isEmpty())
            assertTrue(migrated.testSql.query("PRAGMA foreign_key_check").use { !it.moveToFirst() })
        } finally { migrated.close(); context.deleteDatabase(name) }
    }

    @Test fun summaryTodosStayPendingAndMergeWithDigestWithoutRevivingDeletedItems() = runBlocking {
        val row = record(); segment(row, 1)
        val engine = ImportKindEngine(db, summary()); engine.run()
        assertEquals("Pending", db.imports().todos(row.id).single().status)
        db.memory().insertItems(listOf(db.imports().todos(row.id).single().copy(id = 0, content = "我提交报告")))
        ImportTodoMerge.all(db)
        assertEquals(1, db.imports().todos(row.id).count { it.mergedInto == null })
        db.testSql.execSQL("UPDATE memory_items SET deleted = 1 WHERE mergedInto IS NULL")
        engine.regenerate(row.id); engine.run()
        assertEquals(2, db.imports().todos(row.id).size)
        assertTrue(db.imports().todos(row.id).filter { it.mergedInto == null }.all { it.deleted })
    }

    @Test fun incrementalRowsRoundTripImportsAndTemplatesStayHidden() = runBlocking {
        db.close(); context.deleteDatabase("backup077.db"); db = CaptureDatabase.open(context, "backup077.db")
        val row = record(); segment(row, 1); ImportKindEngine(db, summary()).run()
        val folder = File(context.cacheDir, "backup077").apply { deleteRecursively(); mkdirs() }
        try {
            val snapshot = File(folder, "snapshot.db"); BackupArchive.snapshot(db, snapshot)
            val (version, rows) = DayVolumeRows.write(snapshot, File(folder, "rows"))
            val target = File(folder, "restore.db")
            DayVolumeRows.rebuild(context, target, version, rows.getValue("state"), rows.filterKeys { it != "state" }.values.toList())
            val restored = CaptureDatabase.open(context, target.path)
            try {
                assertEquals(row.id, restored.transcribe().segment(1).importRecordId)
                assertEquals("Done", restored.imports().get(row.id)!!.status)
                assertNotNull(restored.skills().card(restored.imports().get(row.id)!!.cardId!!).first())
            } finally { restored.close() }
            val files = SkillFiles(File(folder, "skills")) {
                File("src/main/assets/skills").listFiles()!!.filter { it.isDirectory }.map { dir ->
                    SkillJson.parse(File(dir, "skill.json").readText(), SkillOrigin.Builtin) to File(dir, "prompt.md").readText()
                }
            }
            assertFalse(files.skills.value.any { it.id.startsWith("import_") })
            for (kind in listOf(ImportKind.Meeting, ImportKind.Training, ImportKind.Call)) assertEquals(SkillTrigger.Manual, template(kind).first.trigger)
        } finally { folder.deleteRecursively() }
    }
    @Test fun adaptiveImportFailuresSplitBothTypesAndRetainAllActions() = runBlocking {
        for (type in listOf(app.resound.digest.LlmError.TooSlow, app.resound.digest.LlmError.Truncated)) {
            val row = record()
            val lines = (1L..4L).map { TranscriptLineEntity(it, 1, it * 1000, it * 1000 + 500, "合成原话$it", "0", "我") }
            var calls = 0
            val result = summary { system, user ->
                calls++
                if (calls == 1) throw app.resound.digest.LlmException(type)
                if ("排目录" in system) outline(user) else reply("行动$calls")
            }.generate(row.copy(endAt = 700000), lines)!!
            assertEquals(4, calls)
            assertTrue(result.items.map { it.content }.containsAll(listOf("行动2", "行动3")))
        }
    }


    @Test fun rejectedSentenceAndMalformedOutlineKeepOtherNotesAndAllSpeech() = runBlocking {
        val row = record().copy(endAt = 701000)
        db.imports().update(row)
        for (i in 1L..3L) {
            segment(row, i)
            db.imports().line(db.imports().lines(row.id).last().copy(text = "合成原话$i"))
        }
        var reject = true
        val engine = ImportKindEngine(db, summary { system, user ->
            if ("排目录" in system) LlmReply("{}", 0, 0)
            else if (reject && "合成原话2" in user) throw app.resound.digest.LlmException(app.resound.digest.LlmError.Server, 422)
            else reply(if ("合成原话1" in user) "第一项" else "末项")
        })
        engine.run()
        val saved = db.imports().get(row.id)!!
        assertEquals("Done", saved.status)
        val event = db.imports().eventsOfImport(row.id).single()
        assertEquals(3, db.memory().eventLines(event).first().size)
        assertEquals(2, db.imports().todos(row.id).size)
        val card = db.skills().activeCard(saved.cardId!!)!!
        val chapters = SkillJson.values(JSONObject(card.valuesJson)).getValue("chapters")
        assertTrue(chapters.items.any { "定在周五" in it })
        val gap = chapters.items.single { "没整理" in it }
        assertTrue(gap, gap.contains("00:00:01–00:00:02"))
        assertTrue(db.memory().event(event)!!.summary.contains(gap))
        reject = false
        engine.regenerate(row.id)
        engine.run()
        assertFalse(db.memory().event(event)!!.summary.contains("没整理"))
    }

    @Test fun estimatedFileSkipsPhoneMarksAndUnavailableLines() = runBlocking {
        val row = record()
        segment(row, 1)
        segment(row, 2, "Failed")
        db.transcribe().insertLines(listOf(db.imports().lines(row.id).single().copy(id = 2, segmentId = 2)))
        val input = db.imports().availableLines(row.id)
        assertEquals(listOf(1L), input.map { it.id })
        val marked = mutableListOf<Boolean>()
        val generator = ImportSummary(::template, { _, user -> marked += "用户标的重点" in user; reply() },
            marks = { _, _ -> listOf(app.resound.marks.MarkRow(1, 1200, 100, 300, null, "test", 1200)) })
        generator.generate(row.copy(startEstimated = true), input)
        generator.generate(row, input)
        assertEquals(listOf(false, true), marked)
    }

    @Test fun pushAndAskKeepLegacyCardAndReadBoundChaptersOnTheEvent() = runBlocking {
        val row = record().copy(endAt = 701000)
        db.imports().update(row)
        segment(row, 1)
        ImportKindEngine(db, summary { system, user ->
            if ("排目录" in system) outline(user)
            else LlmReply("""{"sections":[{"title":"议程","notes":[{"text":"合成章节内容","lines":[1]}]}],
                "decisions":[{"text":"合成决定","lines":[1]}],"actions":[]}""", 0, 0)
        }).run()
        val event = db.imports().observeEventIds(row.id).first().single()
        val card = db.skills().activeCard(db.imports().get(row.id)!!.cardId!!)!!
        val legacy = db.skills().save(card.copy(id = 0, entity = "import:99", title = "旧纪要"))
        for (snapshot in listOf(db.push().snapshot(0, false),
            db.push().snapshot(0, false, archived = java.time.LocalDate.ofEpochDay(card.date), end = 86400000L))) {
            assertEquals(listOf(legacy), snapshot.cards.map { it.id })
            val body = snapshot.events.single().summary
            assertTrue(body.contains("合成决定") && body.contains("合成章节内容"))
        }
        val tools = AskTools(db, JSONObject(File("src/main/assets/prompts/ask-sql.json").readText()))
        val refs = mutableListOf<AskSource>()
        val found = tools.execute("search_events", JSONObject("""{"keywords":["合成章节内容"]}"""), refs).getJSONArray("results")
        assertEquals(1, found.length())
        assertEquals(event, refs.single().id)
        assertTrue(found.getJSONObject(0).getString("notes").contains("合成决定"))
        val reader = app.resound.ask.AskContextReader(db)
        assertTrue(reader.refresh(refs.single())!!.contains("合成章节内容"))
        assertTrue(reader.record(refs.single()).summary.contains("合成决定"))
        val skills = SourceDatabase(db, kotlinx.datetime.TimeZone.UTC).skillCards()
        val cards = skills.query(AskRange("1970-01-01","1970-01-01"), emptyList(), 10, app.resound.net.Obj())
        assertEquals(listOf(legacy), cards.records.map { it.source.id })
    }

    @Test fun splitRetrySkipsTheParentAndSuccessfulHalf() = runBlocking {
        val row = record()
        segment(row, 1)
        segment(row, 2)
        val calls = mutableListOf<String>()
        val engine = ImportKindEngine(db, summary { _, user ->
            calls += user
            when (calls.size) {
                1 -> throw app.resound.digest.LlmException(app.resound.digest.LlmError.Truncated)
                3 -> throw app.resound.digest.LlmException(app.resound.digest.LlmError.Quota)
                else -> reply("行动${calls.size}")
            }
        })
        engine.run()
        assertEquals("Failed", db.imports().get(row.id)!!.status)
        engine.regenerate(row.id)
        engine.run()
        assertEquals(4, calls.size)
        assertEquals(calls[2], calls[3])
        assertEquals(2, db.imports().todos(row.id).size)
    }

    @Test fun transcribeOnlyInvalidatesRevisionAndKeepsManualSpeakerWithoutStartingAnotherSummary() = runBlocking {
        val row = record()
        segment(row, 1)
        val engine = ImportKindEngine(db, summary())
        engine.run()
        val original = db.imports().get(row.id)!!
        val line = db.imports().lines(row.id).single()
        db.imports().line(line.copy(speakerName = "甲", speakerManual = true))
        db.transcribe().completeRedo(db.imports().segments(row.id).single(), listOf(line.copy(text = "更新后的原话")), 9000)
        val after = db.imports().get(row.id)!!
        assertTrue(after.revision > original.revision)
        assertFalse(after.summaryRequested)
        assertEquals(original.cardId, after.cardId)
        assertEquals("甲", db.imports().lines(row.id).single().speakerName)
    }

    @Test fun hourRetriesOnlyTheMissingBlockThenPublishesOneEvent() = runBlocking {
        val row = record().copy(endAt = 3_601_000)
        db.imports().update(row)
        val calls = mutableListOf<Int>()
        var reject = true
        val store = app.resound.topic.MemoryTopicCheckpoints()
        fun worker() = ImportKindEngine(db, ImportSummary(::template, { system, user ->
            if ("排目录" in system) {
                assertFalse(reject)
                assertEquals(6, Regex("(?m)^S[0-9]+ ").findAll(user).count())
                outline(user)
            } else {
                val i = user.substringAfterLast("原话：").substringAfterLast("合成块").trim().toInt()
                calls += i
                if (i == 3 && reject) throw app.resound.digest.LlmException(app.resound.digest.LlmError.Quota)
                reply("独立行动$i")
            }
        }, checkpoints = store))
        for (i in 1L..6L) {
            segment(row, i)
            val at = 1000 + (i - 1) * 600000
            db.imports().line(db.imports().lines(row.id).last { it.id == i }.copy(startAt = at, endAt = at + 100, text = "合成块$i"))
        }
        assertTrue(db.memory().undigestedLines().isEmpty())
        worker().run()
        assertEquals("Failed", db.imports().get(row.id)!!.status)
        assertTrue(db.imports().get(row.id)!!.error!!.contains("额度"))
        assertNull(db.imports().get(row.id)!!.cardId)
        assertTrue(db.imports().eventsOfImport(row.id).isEmpty())
        assertEquals(5, store.read(row.id)!!.progress.blocksDone)
        reject = false
        val resumed = worker()
        resumed.regenerate(row.id)
        resumed.run()
        assertEquals(listOf(1, 2, 3, 3, 4, 5, 6), calls.sorted())
        val event = db.imports().observeEventIds(row.id).first().single()
        assertEquals(6, db.memory().eventLines(event).first().size)
        assertEquals(6, db.imports().todos(row.id).size)
        val card = db.skills().activeCard(db.imports().get(row.id)!!.cardId!!)!!
        assertEquals(6, SkillJson.values(JSONObject(card.valuesJson)).getValue("chapters").items.size)
        assertTrue(db.topics().all().isEmpty())
        assertTrue(db.skills().events(0, row.endAt, -1, Long.MAX_VALUE).isEmpty())
        assertTrue(db.skills().lines(0, row.endAt).isEmpty())
        assertTrue(db.push().cards(0).isEmpty())
        assertEquals(event, db.review().input(0, row.endAt).events.single().id)
    }

    @Test fun compactNormalKeepsSeparateActionsAndUserChangesAndMovesOnlyRelativeDates() = runBlocking {
        val row = record(ImportKind.Normal).copy(startEstimated = true)
        db.imports().update(row)
        segment(row, 1)
        val engine = ImportKindEngine(db, summary { system, user ->
            if ("排目录" in system) outline(user) else LlmReply("""{"sections":[{"title":"行程","notes":[{"text":"周五到站","lines":[1]}]}],"decisions":[],
                "actions":[{"text":"订车","who":"我","due":"明天","lines":[1]},
                {"text":"买票","who":"我","due":"2026-12-20","lines":[1]},
                {"text":"订餐","who":"我","lines":[1]},{"text":"取件","who":"我","lines":[1]},
                {"text":"接站","who":"我","lines":[1]}]}""", 0, 0)
        })
        engine.run()
        val id = db.imports().eventsOfImport(row.id).single()
        val card = db.skills().activeCard(db.imports().get(row.id)!!.cardId!!)!!
        assertFalse(SkillJson.values(JSONObject(card.valuesJson)).containsKey("chapters"))
        val items = db.imports().todos(row.id)
        assertEquals(5, items.size)
        assertTrue(items[0].attributionUncertain)
        db.memory().editEvent(id, "手改标题", "手改概要", "[]", 100)
        db.memory().updatePeople(id, """["新名"]""", """{"旧名":"新名"}""")
        val protected = listOf(items[2].copy(editedAt = 300, content = "手改内容"),
            items[3].copy(status = "Done", doneAt = 100), items[4].copy(status = "Ignored"))
        protected.forEach { db.memory().writeItem(it) }
        engine.regenerate(row.id)
        engine.run()
        val saved = db.memory().event(id)!!
        assertEquals("手改标题", saved.title)
        assertTrue(saved.peopleJson.contains("新名"))
        val day = 86400000L
        db.moveImport(row.id, row.startAt + day)
        val updated = db.imports().get(row.id)!!
        assertFalse(updated.summaryRequested)
        assertEquals(row.startAt + day, db.skills().activeCard(updated.cardId!!)!!.at)
        assertEquals(row.startAt + day, db.memory().event(id)!!.startAt)
        assertTrue(db.memory().undigestedLines().isEmpty())
        val moved = db.imports().todos(row.id)
        assertEquals(5, moved.size)
        assertEquals(items.first().dueAt!! + day, moved.first().dueAt)
        assertEquals(items[1].dueAt, moved[1].dueAt)
        assertEquals(protected, moved.drop(2))
    }

    @Test fun emptyNotesKeepRecordingAndNoEventAndCompletedLegacyIsIdle() = runBlocking {
        val old = record()
        db.imports().update(old.copy(summaryRequested = false, status = "Done"))
        val row = record(ImportKind.Training)
        segment(old, 1); segment(row, 2)
        var count = 0
        val engine = ImportKindEngine(db, summary { _, _ ->
            count++
            LlmReply("""{"sections":[],"decisions":[],"actions":[]}""", 0, 0)
        })
        engine.run()
        assertEquals(1, count)
        assertEquals("Done", db.imports().get(row.id)!!.status)
        assertNull(db.imports().get(row.id)!!.cardId)
        assertEquals(2L, db.imports().lines(row.id).single().id)
        assertTrue(db.imports().eventsOfImport(row.id).isEmpty())
    }

    @Test fun explicitLegacyRegenerationOnlyTakesBackTheFilesOwnSpeech() = runBlocking {
        val row = record()
        segment(row, 1); segment(row, 2)
        val old = db.memory().insertEvent(MemoryEventEntity(0, 1000, 6000, "工作", "旧标题", "", "[]", "[]",
            null, null, null, false, createdAt = 1, model = "test"))
        db.capture().segment(SegmentEntity(3, 1100, 1500, "mic", "/test", 1, "Done"))
        db.transcribe().insertLines(listOf(TranscriptLineEntity(3, 3, 1200, 1300, "合成手机原话", null)))
        db.memory().assignLines(listOf(1, 2, 3), old)
        db.memory().markDigested(listOf(1, 2, 3), 99)
        db.imports().update(row.copy(status = "Done", summaryRequested = false, speakersReady = true))
        val engine = ImportKindEngine(db, summary { _, user ->
            assertFalse(user.contains("合成手机原话"))
            reply()
        })
        engine.run()
        assertEquals(3, db.memory().eventLines(old).first().size)
        engine.regenerate(row.id)
        engine.run()
        assertEquals(3L, db.memory().eventLines(old).first().single().id)
        val event = db.imports().observeEventIds(row.id).first().single()
        assertEquals(listOf(1L, 2L), db.memory().eventLines(event).first().map { it.id })
    }

    @Test fun moreThanFourHoursKeepsOneCardAndAllSections() = runBlocking {
        val row = record().copy(endAt = 15_001_000L)
        db.imports().update(row)
        segment(row, 1); segment(row, 2)
        db.imports().line(db.imports().lines(row.id).last().copy(startAt = row.endAt, endAt = row.endAt + 1, text = "末尾原话"))
        var outlines = 0
        ImportKindEngine(db, summary { system, user ->
            if ("排目录" in system) { outlines++; outline(user) }
            else if ("末尾原话" in user) reply("最后的行动") else reply()
        }).run()
        assertEquals(2, outlines)
        val id = db.imports().observeEventIds(row.id).first().single()
        assertEquals(listOf(1L, 2L), db.memory().eventLines(id).first().map { it.id })
        val card = db.skills().activeCard(db.imports().get(row.id)!!.cardId!!)!!
        assertEquals(2, SkillJson.values(JSONObject(card.valuesJson)).getValue("chapters").items.size)
    }

    @Test fun topicTakesOwnershipAndCancellationReturnsSpeechToFile() = runBlocking {
        val row = record()
        segment(row, 1)
        var calls = 0
        val engine = ImportKindEngine(db, summary { _, _ -> calls++; reply() })
        engine.run()
        val repo = app.resound.topic.RoomTopicRepository(db, scope, { 100000L }, { "Asia/Shanghai" })
        val id = repo.createFromEvents(db.imports().eventsOfImport(row.id), app.resound.topic.TopicKind.Normal, null).getOrThrow()
        assertTrue(db.imports().availableLines(row.id).isEmpty())
        assertNull(db.imports().get(row.id)!!.cardId)
        engine.regenerate(row.id); engine.run()
        assertEquals(1, calls)
        assertEquals(1L, db.topics().lines(id).single().id)
        repo.cancel(id)
        assertTrue(db.memory().undigestedLines().isEmpty())
        engine.run()
        assertEquals(2, calls)
        assertEquals(1, db.imports().eventsOfImport(row.id).size)
    }
}
