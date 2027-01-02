package app.resound.voiceprint

import app.resound.diagnostics.FailureNotes

import app.resound.transcribe.AsrPart
import app.resound.transcribe.cleanupImportedAudio
import app.resound.transcribe.measureAsr

import app.resound.data.writeTransaction
import app.resound.data.*
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** gate 只保护快照和提交；耗时解码/推理在锁外，纠正通过版本号使旧轮次失效。 */
class LocalVoiceprintRepository(
    private val db: CaptureDatabase,
    private val scope: CoroutineScope,
    private val readPcm: suspend (File) -> ShortArray,
    private val createEngine: () -> SpeakerEmbedding,
    private val schedule: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    internal val sampleAudioStore: SampleAudioStore = SampleAudioStore(null),
) : VoiceprintRepository {
    private val dao = db.voiceprint()
    private val gate = Mutex()
    private val actions = Mutex()
    private val playback = Mutex()
    override val sampleAudioBytes: StateFlow<Long> get() = sampleAudioStore.bytes
    override suspend fun clearSampleAudio(): Result<Unit> {
        return try {
            withContext(Dispatchers.IO) {
                actions.withLock { playback.withLock(action = sampleAudioStore::clear) }
            }
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }
    private val rounds = Mutex()
    private var revision = 0L
    private val reading = mutableMapOf<Long, Int>()
    private val cache by lazy {
        val path = db.filePath
        VoiceprintFeatureCache(path?.takeUnless { it.isBlank() || it == ":memory:" }
            ?.let { File(it + VoiceprintFeatureCache.DIRECTORY) })
    }
    private val error = MutableStateFlow<String?>(null)
    private val anonymousCount = combine(
        dao.observeOthers("manual", null, OtherReferences.MANUAL),
        dao.observeOthers("auto", null, OtherReferences.AUTO)
    ) { manual, auto -> OtherReferences.vectors(manual + auto).size }.distinctUntilChanged()

    private val namedCount = combine(dao.observeAllSamples(), dao.observePeople()) { samples, people ->
        val registered = people.mapTo(hashSetOf()) { it.id }
        WindowedVoiceprint.trusted(samples.filter { it.personId in registered })
            .groupBy { it.personId }.values.filter(::enough).sumOf { it.size }
    }.distinctUntilChanged()

    private fun day(at: Long) = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate()
    private suspend fun trustedDates(rows: List<VoiceprintSampleRow>, trusted: List<VoiceprintSampleEntity>): Set<java.time.LocalDate> {
        val starts = rows.associate { it.sample.id to it.lineStart }
        // 旧样本的来源句可能已被重转替换，仍以录音段时间为准，不拿标注日期补数。
        val fallback = trusted.filter { starts[it.id] == null }.mapNotNull { it.segmentId }.distinct()
            .chunked(500).flatMap { db.transcribe().segmentsByIds(it) }.associate { it.id to it.startAt }
        return trusted.mapNotNull { if (it.source == "enroll") it.createdAt else starts[it.id] ?: fallback[it.segmentId] }
            .mapTo(hashSetOf(), ::day)
    }

    override val state = combine(dao.observePersonSamples(0), db.observeVoiceprintCounts().distinctUntilChanged(),
        error, namedCount, anonymousCount) { rows, counts, lastError, named, anonymous ->
        val trusted = WindowedVoiceprint.trusted(rows.map { it.sample })
        VoiceprintState(trusted.size, (trusted.sumOf { it.durationMillis } / 1000).toInt(), enough(trusted),
            counts.processed, counts.pending, lastError, trustedDates(rows, trusted).size, named + anonymous)
    }.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, VoiceprintState(0, 0, false, 0, 0, null))

    override val people = combine(dao.observePeople(), dao.observeAllSamples()) { people, samples ->
        (listOf(VoiceprintPersonEntity(0, "我", 0)) + people).map { person ->
            val own = WindowedVoiceprint.trusted(samples.filter { it.personId == person.id })
            VoiceprintPerson(person.id, person.name, own.size, (own.sumOf { it.durationMillis } / 1000).toInt(), enough(own))
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    override suspend fun addPerson(name: String): Result<Long> = withContext(Dispatchers.IO) {
        try { Result.success(actions.withLock { gate.withLock {
            val value = validName(name)
            dao.insertPerson(VoiceprintPersonEntity(name = value, createdAt = now())).also { revision++ }
        } }) } catch (e: CancellationException) { throw e }
        catch (caught: Exception) {
            FailureNotes.record("voiceprint/LocalVoiceprintRepository.kt:62", caught)
            Result.failure(IllegalArgumentException("请使用不重复的 1–30 字人物名")) }
    }
    private fun validName(name: String): String = name.trim().also {
        require(it.isNotBlank() && it.length <= 30 && it != "我") { "请填写 1–30 字且不重复的人物名" }
    }
    override fun renamePerson(id: Long, name: String) = launchAction {
        require(id != 0L)
        gate.withLock {
            val value = validName(name)
            db.writeTransaction { dao.renamePerson(id, value); dao.renameResults(id, value) }
            revision++
        }
    }
    override fun deletePerson(id: Long) = launchAudioAction {
        require(id != 0L)
        val retained = retainedIds()
        gate.withLock {
            db.writeTransaction {
                removeSampleClipsFor(id)
                dao.clearPersonResults(id)
                dao.clearPersonSamples(id)
                dao.deletePerson(id)
                invalidateRetained(retained)
            }
            revision++
        }
    }

    override fun samples(personId: Long): Flow<List<VoiceprintSample>> =
        dao.observePersonSamples(personId).combine(sampleAudioStore.changes) { rows, _ ->
            rows.map { row ->
                val saved = sampleAudioStore.file(sampleClipName(row.sample.id))
                val canReadSource = saved == null && sampleAudioStore.fallbackAllowed() &&
                    row.sample.sourceLineId != null && row.segmentPath?.let { File(it).isFile } == true
                sampleView(row, saved != null || canReadSource)
            }
        }.flowOn(Dispatchers.IO)

    override suspend fun sampleAudio(key: String): File? = withContext(Dispatchers.IO) {
        if (key.substringBefore(':') != "local") return@withContext null
        val sampleId = key.substringAfter(':').toLongOrNull() ?: return@withContext null
        playback.withLock {
            val item = dao.sample(sampleId) ?: return@withLock null
            val clip = sampleAudioStore.file(sampleClipName(sampleId))
            if (clip != null || !sampleAudioStore.fallbackAllowed()) return@withLock clip
            item.sourceLineId?.let { dao.line(it) }?.let { clipLine(it) }
        }
    }

    /** 清理任务可跳过正在读的片段，解码或存盘失败时也要解除保护。 */
    internal suspend fun clipLine(line: TranscriptLineEntity): File? {
        val segment = db.transcribe().findSegment(line.segmentId) ?: return null
        val original = File(segment.path)
        val available = gate.withLock {
            original.isFile.also { if (it) pin(segment.id) }
        }
        if (!available) return null
        return try {
            val speech = readPcm(original)
            val sentence = VoiceprintAudio.group(speech, segment.startAt, listOf(line))
            sampleAudioStore.temp(sentence)
        } finally {
            unpin(segment.id)
        }
    }

    override suspend fun questions(limit: Int): List<VoiceprintQuestion> = withContext(Dispatchers.IO) {
        if (limit <= 0) return@withContext emptyList()
        actions.withLock { } // 上一轮刚点的回答先落库，免得又问同一句
        val rows = dao.observePersonSamples(0).first()
        val trusted = WindowedVoiceprint.trusted(rows.map { it.sample })
        val covered = trustedDates(rows, trusted)
        val until = now()
        val choices = dao.questionLines(until - VoiceQuestions.RANGE, until).map { row ->
            ensureActive()
            val date = day(row.startAt)
            val prior = row.speakerScore?.takeIf { trusted.isNotEmpty() && row.speakerPersonId == null }
            VoiceQuestions.Choice(row, date, trusted.isNotEmpty() && date !in covered, prior, row.endAt - row.startAt)
        }
        val measured = mutableListOf<VoiceQuestions.Choice>()
        var attempts = 0
        VoiceWindows(cache, readPcm, createEngine).use { extractor ->
            for (choice in VoiceQuestions.ranked(choices)) {
                ensureActive()
                if (attempts == VoiceQuestions.BUDGET) break
                val row = choice.row
                if (!File(row.path).isFile) continue
                val segment = db.transcribe().findSegment(row.segmentId) ?: continue
                val lines = dao.lines(row.segmentId)
                val line = lines.find { it.id == row.id && it.startAt == row.startAt && it.endAt == row.endAt } ?: continue
                if (segment.path != row.path || !eligible(line)) continue
                // 期间标注别的句子、后台识别都会改版本号，不影响这一句；版本只用来挡住重置后的旧缓存。
                val expected = gate.withLock { pin(segment.id); revision }
                try {
                    if (!File(row.path).isFile) continue
                    attempts++
                    val windows = WindowedVoiceprint.windows(segment.startAt, segment.endAt, listOf(line))
                    val result = extractor.extract(segment, lines, windows)
                    saveFeatures(segment, lines, expected, result.additions)
                    val templates = trusted.filter { it.segmentId != segment.id }.map { VoiceprintMath.decode(it.vector) }
                    choice.measured(line, result.observations, templates)?.let(measured::add)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { FailureNotes.record("voiceprint/快速确认", e) }
                finally { unpin(segment.id) }
            }
        }
        val selected = mutableListOf<VoiceprintQuestion>()
        for (choice in VoiceQuestions.ranked(measured)) {
            ensureActive()
            val question = choice.question()
            val line = dao.line(question.lineId) ?: continue
            if (line.segmentId == choice.row.segmentId && line.text == question.text && line.startAt == question.at &&
                line.endAt == choice.row.endAt && File(choice.row.path).isFile && eligible(line)) selected += question
            if (selected.size == limit) break
        }
        selected
    }

    private suspend fun eligible(line: TranscriptLineEntity) =
        dao.questionLines(line.startAt, line.startAt).any { it.id == line.id && it.segmentId == line.segmentId }

    override suspend fun questionAudio(lineId: Long): File? = withContext(Dispatchers.IO) {
        playback.withLock {
            val line = dao.line(lineId) ?: return@withLock null
            val until = now()
            if (line.startAt !in (until - VoiceQuestions.RANGE)..until || line.voiceInputJson != null) return@withLock null
            val segment = db.transcribe().findSegment(line.segmentId) ?: return@withLock null
            if (segment.sourceId == "voice-input") return@withLock null
            val file = File(segment.path)
            withAudioReading(listOf(segment.id)) {
                if (!file.isFile) return@withAudioReading null
                try {
                    val pcm = readPcm(file)
                    ensureActive()
                    // 回放保留句内停顿，严格截在所选句的起止时间。
                    val from = ((line.startAt - segment.startAt) * 16).coerceIn(0, pcm.size.toLong()).toInt()
                    val to = ((line.endAt - segment.startAt) * 16).coerceIn(from.toLong(), pcm.size.toLong()).toInt()
                    if (to <= from || !file.isFile) return@withAudioReading null
                    val clip = pcm.copyOfRange(from, to)
                    sampleAudioStore.question(clip) { publish ->
                        gate.withLock {
                            ensureActive()
                            // 只看录音和原话还在不在：上一句的回答正在存、回头重听答过的句子，都要能放。
                            val now = dao.line(lineId)
                            if (!segment.sameAudio(db.transcribe().findSegment(segment.id)) || now == null ||
                                now.segmentId != line.segmentId || now.startAt != line.startAt || now.endAt != line.endAt || now.text != line.text) null
                            else publish()
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { FailureNotes.record("voiceprint/问题回放", e); null }
            }
        }
    }

    override fun lines(personId: Long): Flow<List<PersonLine>> =
        dao.observePersonLines(personId).combine(dao.observePersonSamples(personId)) { recognized, samples ->
            val sampleGroups = buildSet {
                for (row in samples) {
                    val sample = row.sample
                    val segment = sample.segmentId ?: continue
                    if (sample.source != "line-review") add(segment to sample.groupKey)
                }
            }
            recognized.map { row ->
                val used = (row.segmentId to VoiceprintAudio.groupKey(row)) in sampleGroups
                PersonLine(row.id, row.text, row.startAt, row.endAt, row.speakerManual, used)
            }
        }

    override fun deleteSample(key: String) = launchAudioAction {
        val id = requireNotNull(key.removePrefix("local:").toLongOrNull())
        val retained = retainedIds()
        gate.withLock {
            db.writeTransaction {
                val item = dao.sample(id) ?: return@writeTransaction
                dao.deleteSample(item.id)
                sampleAudioStore.delete(sampleClipName(item.id))
                excludeDeletedSample(item)
                invalidateRetained(retained)
            }
            revision++
        }
    }

    private suspend fun excludeDeletedSample(item: VoiceprintSampleEntity) {
        // “我”的样本删除后禁止同组录音再次自动入库。
        if (item.personId != 0L) return
        val segment = item.segmentId ?: return
        val key = item.groupKey ?: return
        dao.exclude(VoiceprintExclusionEntity(segment, key, now()))
    }
    override fun clearIdentity(lineId: Long, onlyThis: Boolean) = launchAudioAction {
        val retained = retainedIds()
        gate.withLock {
            db.writeTransaction {
                val whole = group(lineId)
                val alone = onlyThis && whole.lines.size > 1
                if (alone) saveDetached(whole, lineId)
                val group = if (alone) whole.only(lineId) else whole
                dropFile(group.segment.id, group.key)
                dao.removeSample(group.segment.id, group.key)
                dao.removeOther(group.segment.id, group.key)
                dao.identity(group.lines.map { it.id }, null, null, null, true)
                invalidateRetained(retained)
            }
            revision++
        }
    }
    /** 转写前只做“我”的保守保护，不写声纹样本，不依赖尚未产生的转写句。 */
    suspend fun recognizesMeBeforeTranscribe(pcm: ShortArray): Boolean = rounds.withLock {
        val samples = gate.withLock { dao.samples() }
        if (!ready(samples)) return@withLock false
        val reference = representative(samples)
        engine { embedding ->
            // 遍历短窗，避免整段多人混合把本人稀释掉；不确定时由调用者整段保留。
            (pcm.indices step (5 * 16000)).any { start ->
                val chunk = VoiceprintAudio.trimSilence(pcm.copyOfRange(start, minOf(pcm.size, start + 10 * 16000)))
                chunk.size >= VoiceprintAudio.MIN_SAMPLES && VoiceprintMath.cosine(embedding.compute(chunk), reference) >= VoiceprintThresholds.SURE
            }
        }
    }
    suspend fun isReady(): Boolean = dao.allSamples().groupBy { it.personId }.values.any(::ready)
    private fun ready(samples: List<VoiceprintSampleEntity>) = enough(WindowedVoiceprint.trusted(samples))
    private fun enough(trusted: List<VoiceprintSampleEntity>) =
        trusted.size >= 3 && trusted.sumOf { it.durationMillis } >= 30_000
    private fun representative(samples: List<VoiceprintSampleEntity>) =
        VoiceprintMath.representative(WindowedVoiceprint.trusted(samples).map { VoiceprintMath.decode(it.vector) })
    private fun pin(id: Long) { reading[id] = (reading[id] ?: 0) + 1 }
    private suspend fun unpin(id: Long) = withContext(NonCancellable) {
        gate.withLock { if (reading.getValue(id) == 1) reading.remove(id) else reading[id] = reading.getValue(id) - 1 }
    }
    private suspend fun <T> engine(block: suspend (SpeakerEmbedding) -> T): T {
        val model = createEngine()
        try { return block(model) } finally { (model as? AutoCloseable)?.close() }
    }
    /**
     * 声纹变了只需重配录音还在的段：录音已删的段 process() 也只是原样标记完成，
     * 全部置回待处理只会让进度显示成“全量重配”，并让清理录音、整理白白多等一轮。
     */
    private suspend fun retainedIds(): List<Long> {
        app.resound.transcribe.checkOriginalFiles(db.transcribe())
        return buildList {
            var after = Long.MIN_VALUE
            while (true) {
                val page = dao.doneAudio(after, RETAINED_PAGE)
                page.forEach { if (File(it.path).isFile) add(it.id) }
                if (page.size < RETAINED_PAGE) break
                after = page.last().id
            }
        }
    }
    private suspend fun invalidateRetained(ids: List<Long>) {
        ids.chunked(500).forEach { dao.invalidateSegments(it) }
    }
    private fun launchAudioAction(block: suspend () -> Unit) = launchAction { playback.withLock { block() } }
    private fun launchAction(block: suspend () -> Unit) = launchScheduled {
        actions.withLock { error.value = null; block() }
    }
    private fun launchScheduled(block: suspend () -> Unit) {
        scope.launch(Dispatchers.IO) {
            try { block(); schedule() }
            catch (e: CancellationException) { throw e }
            catch (caught: Exception) {
                FailureNotes.record("voiceprint/LocalVoiceprintRepository.kt:177", caught)
                error.value = "声纹操作未完成：请检查名字是否重复、录音是否可用后重试" }
        }
    }
    private data class Group(
        val segment: SegmentEntity, val key: String, val all: List<TranscriptLineEntity>,
    ) {
        val lines = all.filter { VoiceprintAudio.groupKey(it) == key }
    }
    /** 单独改一句时，把它当成没有编号的句子；[saveDetached] 在同一事务里落库。 */
    private fun Group.only(lineId: Long): Group =
        all.map { if (it.id == lineId) it.copy(speakerTag = null) else it }.let { Group(segment, "line:$lineId", it) }
    /**
     * 原来那组混了别人的声音：自动取的样本和参照不可信，取自这一句的也不能再代表原来的人，一并去掉；
     * 取自其他句子的人工样本留着。剩下的句子会按各自的声音重新比对。
     */
    private suspend fun saveDetached(old: Group, lineId: Long) {
        val id = old.segment.id
        if (dao.segmentSample(id, old.key)?.let { it.source == "auto" || it.sourceLineId == lineId } == true) {
            dropFile(id, old.key)
            dao.removeSample(id, old.key)
        }
        dao.removeOther(id, old.key)
        dao.detach(lineId)
    }
    override suspend fun groupSize(lineId: Long): Int = withContext(Dispatchers.IO) {
        val line = dao.line(lineId) ?: return@withContext 1
        dao.lines(line.segmentId).count { VoiceprintAudio.groupKey(it) == VoiceprintAudio.groupKey(line) }
    }
    private suspend fun group(lineId: Long): Group {
        val line = requireNotNull(dao.line(lineId))
        require(line.voiceInputJson == null) { "语音输入的身份固定为我，不参与声纹" }
        val segment = db.transcribe().segment(line.segmentId)
        require(segment.sourceId != "voice-input")
        val group = Group(segment, VoiceprintAudio.groupKey(line), dao.lines(segment.id))
        require(line in group.lines)
        return group
    }

    private suspend fun current(segment: SegmentEntity, lines: List<TranscriptLineEntity>) =
        segment.sameAudio(db.transcribe().findSegment(segment.id)) && lines.sameSpeech(dao.lines(segment.id))

    private suspend fun cachedSample(group: Group, lineId: Long): VoiceprintFeatureCache.Feature? {
        val segment = group.segment
        val sample = dao.segmentSample(segment.id, group.key)
        return sample?.let { VoiceprintFeatureCache.Feature(VoiceprintMath.decode(it.vector), it.durationMillis) }
            ?: cache.read(cache.key(segment, group.lines))
            ?: WindowedVoiceprint.windows(segment.startAt, segment.endAt, group.lines.filter { it.id == lineId })
                .firstNotNullOfOrNull { cache.read(cache.windowKey(segment, group.all, it))?.takeIf { f -> f.vector != null } }
    }

    private suspend fun dropFile(segmentId: Long, key: String) {
        dao.segmentSample(segmentId, key)?.let { sampleAudioStore.delete(sampleClipName(it.id)) }
    }

    private suspend fun removeSampleClipsFor(personId: Long) {
        for (sample in dao.allSamples()) {
            if (sample.personId == personId) sampleAudioStore.delete(sampleClipName(sample.id))
        }
    }
    override fun markMe(lineId: Long) = assignPerson(lineId, 0)
    override fun assignPerson(lineId: Long, personId: Long) = launchAction { assign(lineId, personId) }
    override suspend fun nameAndAssign(lineId: Long, name: String, onlyThis: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            actions.withLock {
                require(requireNotNull(dao.line(lineId)).voiceInputJson == null) { "语音输入不参与声纹" }
                error.value = null
                val id = gate.withLock {
                    if (name.trim() == "我") 0L else {
                        val value = validName(name)
                        dao.people().find { it.name == value }?.id
                            ?: dao.insertPerson(VoiceprintPersonEntity(name = value, createdAt = now())).also { revision++ }
                    }
                }
                assign(lineId, id, onlyThis)
            }
            schedule()
            Result.success(Unit)
        } catch (e: CancellationException) { throw e }
        catch (caught: Exception) {
            FailureNotes.record("voiceprint/LocalVoiceprintRepository.kt:221", caught)
            Result.failure(IllegalArgumentException("保存未完成，请检查名字和原话后重试")) }
    }
    private suspend fun assign(lineId: Long, personId: Long, onlyThis: Boolean = false) {
        val personName = if (personId == 0L) "我" else requireNotNull(dao.people().find { it.id == personId }).name
        val whole = gate.withLock { group(lineId).also { pin(it.segment.id) } }
        val alone = onlyThis && whole.lines.size > 1
        val group = if (alone) whole.only(lineId) else whole
        var clip: ShortArray? = null
        try {
            val feature = if (!File(group.segment.path).isFile) cachedSample(group, lineId) else {
                // 用户确认仍按约定锁定整组；补样本只使用所点句子的连续窗口。
                val clicked = group.lines.first { it.id == lineId }
                val pcm = readPcm(File(group.segment.path))
                val slices = WindowedVoiceprint.windows(group.segment.startAt, group.segment.endAt, listOf(clicked))
                    .mapNotNull { window ->
                        val from = ((window.start - group.segment.startAt) * 16).coerceIn(0, pcm.size.toLong()).toInt()
                        val to = ((window.end - group.segment.startAt) * 16).coerceIn(from.toLong(), pcm.size.toLong()).toInt()
                        VoiceprintAudio.trimSilence(pcm.copyOfRange(from, to)).takeIf { it.size >= VoiceprintAudio.MIN_SAMPLES }
                    }
                clip = slices.firstOrNull()
                if (slices.isEmpty()) null else engine { model ->
                    val vectors = slices.map { VoiceprintMath.unit(model.compute(it)) }
                    val coherent = vectors.indices.all { i -> (0 until i).all { j ->
                        VoiceprintMath.cosine(vectors[i], vectors[j]) >= 0.65f
                    } }
                    if (!coherent) null
                    else VoiceprintFeatureCache.Feature(vectors.first(), slices.first().size / 16L)
                }
            }
            val vector = feature?.vector
            val retained = retainedIds()
            gate.withLock {
                // 转写若被替换，不能将旧向量写给新句子。只核对本段，别处的删除不影响这次标注。
                db.writeTransaction {
                    require(current(whole.segment, whole.all))
                    if (alone) saveDetached(whole, lineId)
                    dao.removeOther(group.segment.id, group.key)
                    val existing = dao.segmentSample(group.segment.id, group.key)
                    require(personId == 0L || dao.people().any { it.id == personId })
                    // 自动样本经用户确认后晋升为手动样本，保留 id，永不自动淘汰。
                    if (vector != null) dao.saveSample(existing?.copy(source = "line", sourceLineId = lineId, personId = personId,
                        vector = VoiceprintMath.encode(vector), durationMillis = feature.durationMillis)
                        ?: VoiceprintSampleEntity(source = "line", sourceLineId = lineId, segmentId = group.segment.id,
                            groupKey = group.key, vector = VoiceprintMath.encode(vector),
                            durationMillis = feature.durationMillis, createdAt = now(), personId = personId))
                        .also { id -> clip?.let { sampleAudioStore.save(sampleClipName(id), it) } }
                    // 明确重标但无法提取一致声音时，保留人工记录并隔离旧向量。
                    if (vector == null && existing != null && existing.source != "auto")
                        dao.saveSample(existing.copy(source = "line-review", sourceLineId = lineId, personId = personId))
                    dao.unexclude(group.segment.id, group.key)
                    dao.identity(group.lines.map { it.id }, personId, personName, 1f, true)
                    invalidateRetained(retained)
                }
                revision++
            }
        } finally { unpin(group.segment.id) }
    }
    // 识别恰好正在处理同段时，立即提交排除。只借用这次推理的纯向量，按纠正后的新快照另行核对。
    private data class InFlight(val segment: SegmentEntity, val lines: List<TranscriptLineEntity>,
                                var correction: Group? = null)
    private var active: InFlight? = null

    override fun markNotMe(lineId: Long) = launchScheduled {
        val group = actions.withLock {
            error.value = null
            val retained = retainedIds()
            playback.withLock { excludeGroup(lineId, retained) }
        } ?: return@launchScheduled
        collectManual(group)
    }

    private suspend fun excludeGroup(lineId: Long, retained: List<Long>): Group? = gate.withLock {
        val group = group(lineId)
        val segment = group.segment
        val running = active?.takeIf { segment.sameAudio(it.segment) && it.lines.sameSpeech(group.all) }
        val correctedLines = db.writeTransaction {
            require(current(segment, group.all))
            dropFile(segment.id, group.key)
            dao.removeSample(segment.id, group.key)
            if (group.key !in dao.exclusions(segment.id)) dao.removeOther(segment.id, group.key)
            dao.exclude(VoiceprintExclusionEntity(segment.id, group.key, now()))
            dao.identity(group.lines.map { it.id }, null, null, null, true)
            invalidateRetained(retained)
            dao.lines(segment.id)
        }
        val corrected = group.copy(all = correctedLines)
        revision++
        if (running != null) {
            running.correction = corrected
            return@withLock null
        }
        pin(segment.id)
        corrected
    }

    private suspend fun collectManual(group: Group) {
        try {
            val segment = group.segment
            val windows = WindowedVoiceprint.windows(segment.startAt, segment.endAt, group.lines)
            val result = VoiceWindows(cache, readPcm, createEngine).use {
                it.extract(segment, group.all, windows, File(segment.path).isFile)
            }
            saveCorrection(group, result.observations)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            // 原声不可用也不能撤回已经提交的排除。
            FailureNotes.record("voiceprint/手动参照", e)
        } finally { unpin(group.segment.id) }
    }

    private suspend fun saveCorrection(group: Group, observations: List<WindowedVoiceprint.Observation>) {
        val pick = OtherReferences.pick(observations) ?: return
        val line = group.lines.first { it.startAt < pick.observation.window.end && it.endAt > pick.observation.window.start }
        actions.withLock {
            gate.withLock {
                // 连续点几句“不是我”时，后一句不能挤掉前一句：只核对本段原话、身份和排除记录。
                val saved = db.writeTransaction {
                    if (!current(group.segment, group.all) || group.key !in dao.exclusions(group.segment.id))
                        return@writeTransaction false
                    dao.saveOther(pick.row(line, "manual", now()))
                    true
                }
                if (saved) revision++
            }
        }
    }

    override fun reset() = launchAudioAction {
        val retained = retainedIds()
        gate.withLock {
            sampleAudioStore.discardQuestion()
            db.writeTransaction {
                removeSampleClipsFor(0)
                dao.clearSamples(); dao.clearOthers(); dao.clearExclusions(); dao.clearResults(); invalidateRetained(retained)
            }
            revision++
        }
        cache.clear()
    }
    override suspend fun enrollPcm(pcm: ShortArray): Result<Unit> = enrollPerson(0, pcm)
    override suspend fun enrollPerson(personId: Long, pcm: ShortArray): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            actions.withLock {
                val speech = VoiceprintAudio.trimSilence(pcm)
                require(speech.size >= VoiceprintAudio.MIN_SAMPLES)
                val vector = engine { VoiceprintMath.unit(it.compute(speech)) }
                val retained = retainedIds()
                gate.withLock {
                    db.writeTransaction {
                        require(personId == 0L || dao.people().any { it.id == personId })
                        dao.saveSample(VoiceprintSampleEntity(source = "enroll", sourceLineId = null, segmentId = null, groupKey = null,
                            vector = VoiceprintMath.encode(vector), durationMillis = speech.size / 16L, createdAt = now(), personId = personId))
                            .also { id -> sampleAudioStore.save(sampleClipName(id), speech) }
                        invalidateRetained(retained)
                    }
                    revision++
                    error.value = null
                }
            }
            schedule()
            Result.success(Unit)
        } catch (e: CancellationException) { throw e }
        catch (caught: Exception) {
            FailureNotes.record("voiceprint/LocalVoiceprintRepository.kt:320", caught)

            error.value = "录入失败：需要至少 1.5 秒有效人声，请重新录制"
            Result.failure(IllegalArgumentException(error.value))
        }
    }

    private data class Round(val samples: List<VoiceprintSampleEntity>, var revision: Long, val people: List<VoiceprintPersonEntity>, val inputs: Map<Long, String?>)


    /** 返回 true 表示仍需重试。并发 worker 串行；每轮自动补样本只在下一轮参与平均。 */
    suspend fun run(onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): Boolean =
        withContext(Dispatchers.IO) { rounds.withLock { process(onProgress = onProgress) } }
    suspend fun hasPending(): Boolean = dao.hasPending()

    suspend fun runSegment(segmentId: Long): Boolean = withContext(Dispatchers.IO) {
        measureAsr(AsrPart.Voiceprint) { rounds.withLock { processLoaded(db.transcribe().exportSegments(listOf(segmentId)).map { it.segment }) } }
    }
    data class SampleHealth(val sampleId: Long, val automatic: Boolean, val outlier: Boolean)

    /** 只返回样本状态，不返回声音/向量；供后续界面展示人工样本离群提示。 */
    suspend fun sampleHealth(): List<SampleHealth> = withContext(Dispatchers.Default) {
        gate.withLock { dao.allSamples() }.groupBy { it.personId }.values.flatMap { samples ->
            val manual = WindowedVoiceprint.trusted(samples)
            val center = if (manual.isEmpty()) null else representative(manual)
            samples.map { sample ->
                val score = center?.let { runCatching { VoiceprintMath.cosine(VoiceprintMath.decode(sample.vector), it) }.onFailure {
                    FailureNotes.record("voiceprint/LocalVoiceprintRepository.kt:345", it)
                }.getOrDefault(0f) }
                SampleHealth(sample.id, sample.source == "auto", sample.source == "line-review" || score == null || score < WindowedVoiceprint.OUTLIER)
            }
        }
    }

    /** 仅本地声纹重算；不调用转写/整理调度，不改变已过期录音的结果。 */
    suspend fun recomputeRecent(days: Int): Boolean = withContext(Dispatchers.IO) {
        require(days in 1..30)
        rounds.withLock {
            val since = now() - days * 86_400_000L
            val retained = db.transcribe().recentRecognizable(since).filter { File(it.path).isFile }
                .map { VoiceprintPending(it.id, it.imported) }
            process(retained, { id -> db.transcribe().findSegment(id)?.takeIf { it.status == "Done" } })
        }
    }

    internal suspend fun recognizeRedo(ids: List<Long>): Boolean = withContext(Dispatchers.IO) {
        rounds.withLock { processLoaded(db.transcribe().exportSegments(ids).map { it.segment }, train = false) }
    }
    private fun Round.candidates(segment: SegmentEntity): List<SpeakerIdentity.Candidate> =
        samples.filter { it.segmentId != segment.id }.groupBy { it.personId }
            .mapValues { (id, group) -> if (id == 0L) WindowedVoiceprint.forInput(group, segment.sourceId, inputs)
                else WindowedVoiceprint.trusted(group) }
            .filterValues(::enough).mapNotNull { (id, group) ->
                val name = if (id == 0L) "我" else people.find { it.id == id }?.name ?: return@mapNotNull null
                val templates = group.map { VoiceprintMath.decode(it.vector) }
                SpeakerIdentity.Candidate(id, name, VoiceprintMath.representative(templates), templates, WindowedVoiceprint.SURE)
            }

    private data class Decision(
        val matches: Map<Long, SpeakerIdentity.Match>,
        val samples: List<VoiceprintSampleEntity>,
        val other: VoiceprintOtherEntity?,
        val obsolete: List<VoiceprintSampleEntity>,
    )

    private suspend fun decide(round: Round, segment: SegmentEntity, excluded: Set<String>,
                               groups: Map<String, List<TranscriptLineEntity>>,
                               features: Map<String, List<WindowedVoiceprint.Observation>>, train: Boolean): Decision {
        val candidates = round.candidates(segment)
        val me = candidates.find { it.id == 0L }
        val anonymous = if (me == null) emptyList() else OtherReferences.vectors(
            dao.recentOthers("manual", segment.id, OtherReferences.MANUAL) +
                dao.recentOthers("auto", segment.id, OtherReferences.AUTO))
        val matches = mutableMapOf<Long, SpeakerIdentity.Match>()
        val samples = mutableListOf<VoiceprintSampleEntity>()
        val picks = mutableListOf<Pair<OtherReferences.Pick, TranscriptLineEntity>>()
        for ((key, lines) in groups) {
            currentCoroutineContext().ensureActive()
            val observations = features.getValue(key)
            val allowed = candidates.filter { it.id != 0L || key !in excluded }
            val improved = OtherReferences.enabled(allowed, anonymous)
            val uncertain = lines.first().speakerTag?.startsWith("uncertain:") == true
            val scored = if (uncertain) emptyList() else WindowedVoiceprint.prepare(observations, allowed, improved, anonymous)
            for (line in lines) {
                matches[line.id] = if (uncertain) SpeakerIdentity.Match(null, null, null)
                    else WindowedVoiceprint.votePrepared(line, scored, allowed, improved)
            }
            if (!train || me == null || key in excluded || uncertain || lines.any { it.speakerManual }) continue
            if (round.people.isEmpty() && segment.playbackMillis == 0L) {
                WindowedVoiceprint.autoSample(observations, allowed)?.let { feature ->
                    samples += VoiceprintSampleEntity(source = "auto", sourceLineId = lines.first().id,
                        segmentId = segment.id, groupKey = key, vector = VoiceprintMath.encode(requireNotNull(feature.vector)),
                        durationMillis = feature.durationMillis, createdAt = now())
                }
            }
            OtherReferences.automatic(segment, lines, observations, me)?.let { pick ->
                picks += pick to lines.first { it.startAt < pick.observation.window.end && it.endAt > pick.observation.window.start }
            }
        }
        val other = picks.minWithOrNull { a, b -> OtherReferences.order.compare(a.first, b.first) }
            ?.let { (pick, line) -> pick.row(line, "auto", now()) }
        val obsolete = if (!train || me == null) emptyList() else dao.allSamples().filter { sample ->
            sample.source == "auto" && (sample.durationMillis > WindowedVoiceprint.WINDOW_MILLIS ||
                runCatching { VoiceprintMath.cosine(VoiceprintMath.decode(sample.vector), me.vector) }
                    .getOrDefault(0f) < WindowedVoiceprint.AUTO_SCORE)
        }
        return Decision(matches, samples, other, obsolete)
    }

    private suspend fun commitDecision(segment: SegmentEntity, decision: Decision, train: Boolean) {
        for (sample in decision.obsolete) dao.deleteSample(sample.id)
        for ((id, match) in decision.matches) dao.identity(listOf(id), match.personId, match.name, match.score)
        for (sample in decision.samples) {
            if (dao.segmentSample(segment.id, requireNotNull(sample.groupKey)) == null) dao.saveSample(sample)
        }
        if (train) dao.trimAutoSamples()
        decision.other?.let {
            dao.removeAutomaticOther(segment.id)
            dao.saveOther(it)
            dao.trimOthers(OtherReferences.AUTO)
        }
        dao.processed(segment.id, now())
    }

    private suspend fun saveFeatures(segment: SegmentEntity, lines: List<TranscriptLineEntity>, expected: Long,
                                     additions: Map<String, VoiceprintFeatureCache.Feature>): Boolean {
        if (additions.isEmpty()) return true
        if (!current(segment, lines)) return false
        // 缓存键含录音路径、全段原话编号、时间和分组。每个文件写入间隙允许删除或重置。
        for ((key, feature) in additions) gate.withLock {
            currentCoroutineContext().ensureActive()
            if (revision != expected) return false
            cache.write(key, feature)
        }
        return true
    }

    private suspend fun processLoaded(segments: List<SegmentEntity>, train: Boolean = true): Boolean {
        val byId = segments.filter { it.separateSpeakers != false || (it.importChannel != null && it.speakerCount != 0) }.associateBy { it.id }
        return process(byId.values.map { VoiceprintPending(it.id, it.sourceId == "import") }, byId::get, train)
    }

    // 仅用于自动队列。恢复后已确认缺件的段不必逐段加载原话、触发一次数据库通知。
    private suspend fun finishMissing(ids: List<Long>, round: Round): Set<Long> {
        val missing = dao.missingPending(ids).filterNot { File(it.path).exists() }.associateBy { it.id }
        if (missing.isEmpty()) return emptySet()
        return gate.withLock {
            if (round.revision != revision) return@withLock emptySet()
            db.writeTransaction {
                val confirmed = dao.missingPending(missing.keys.toList()).filter {
                    it == missing[it.id] && it.id !in reading && !File(it.path).exists()
                }.map { it.id }
                if (confirmed.isNotEmpty()) dao.finishMissing(confirmed, now())
                confirmed.toSet()
            }
        }
    }

    /** 可能一次排着全部历史录音：只拿编号排队，轮到哪段再用 [load] 读哪段。 */
    private suspend fun process(selected: List<VoiceprintPending>? = null, load: suspend (Long) -> SegmentEntity? = dao::pendingSegment,
                                train: Boolean = true, onProgress: (Int, Int) -> Unit = { _, _ -> }): Boolean {
        val candidates = selected ?: dao.pending()
        if (candidates.isEmpty()) return false
        val round = gate.withLock { Round(dao.allSamples(), revision, dao.people(), dao.sampleInputs().associate { it.sampleId to it.sourceId }) }
        val canIdentify = round.samples.groupBy { it.personId }.values.any(::ready)
        val pending = candidates.filter { canIdentify || it.imported }
        var retry = false
        var lastError: String? = null
        VoiceWindows(cache, readPcm, createEngine).use { extractor ->
            var finished = emptySet<Long>()
            for ((index, item) in pending.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (selected == null && index % RETAINED_PAGE == 0) {
                    val page = pending.subList(index, minOf(index + RETAINED_PAGE, pending.size))
                    finished = finishMissing(page.map { it.id }, round)
                }
                if (item.id in finished) continue
                onProgress(index, pending.size)
                // 排队期间被删除或重新转写的段，留给下一轮按最新状态处理。
                val segment = load(item.id)
                if (segment == null) { retry = true; continue }
                val input = gate.withLock {
                    if (revision != round.revision) return true
                    val input = InFlight(segment, dao.lines(segment.id))
                    active = input
                    pin(segment.id)
                    input
                }
                try {
                    if (!File(segment.path).isFile) {
                        gate.withLock {
                            active = null
                            if (revision != round.revision) return true
                            db.writeTransaction {
                                if (current(segment, input.lines)) dao.processed(segment.id, now()) else retry = true
                            }
                        }
                        continue
                    }
                    val groups = input.lines.groupBy(VoiceprintAudio::groupKey)
                    val layout = groups.mapValues { WindowedVoiceprint.windows(segment.startAt, segment.endAt, it.value) }
                    val result = extractor.extract(segment, input.lines, layout.values.flatten())
                    val byWindow = result.observations.associateBy { it.window }
                    val features = layout.mapValues { (_, windows) -> windows.map(byWindow::getValue) }
                    val correction = gate.withLock { active = null; input.correction }
                    if (correction != null) {
                        saveCorrection(correction, features.getValue(correction.key))
                        return true
                    }
                    val decision = decide(round, segment, dao.exclusions(segment.id).toSet(), groups, features, train)
                    currentCoroutineContext().ensureActive()
                    if (!saveFeatures(segment, input.lines, round.revision, result.additions)) return true
                    suspend fun commit(): Boolean = gate.withLock {
                        if (revision != round.revision) return@withLock false
                        val saved = db.writeTransaction {
                            if (!current(segment, input.lines)) return@writeTransaction false
                            commitDecision(segment, decision, train)
                            true
                        }
                        if (!saved) retry = true
                        // 仅本轮接续自己的改动，下一段重读参照，不使已经完成的段重新排队。
                        if (saved && decision.other != null) round.revision = ++revision
                        true
                    }
                    val valid = if (decision.other == null) commit() else actions.withLock { commit() }
                    if (!valid) return true
                } catch (e: CancellationException) { throw e }
                catch (caught: Exception) {
                    FailureNotes.record("voiceprint/识别", caught)
                    retry = true; lastError = "声纹处理失败，录音已保留，稍后重试"
                } finally {
                    withContext(NonCancellable) { gate.withLock { active = null }; unpin(segment.id) }
                }
                yield()
            }
        }
        return gate.withLock {
            if (revision != round.revision) true else { error.value = lastError; retry }
        }
    }

    /** 只用于短暂的读写提交。删除要排这把锁，网络请求、音频计算一律放在锁外。 */
    suspend fun <T> withStableResults(block: suspend () -> T): T = gate.withLock { block() }

    /** 与快照/提交互斥；正在推理的旧轮次不能再落特征或样本。 */
    internal suspend fun <T> withPrivacyDeletion(block: suspend () -> T): T = gate.withLock {
        revision++
        sampleAudioStore.discardQuestion()
        block()
    }

    /** 这段录音已存下的特征文件；与删除同事务写进清理队列，进程中途退出也会继续清。 */
    internal fun featureFiles(segment: SegmentEntity, lines: List<TranscriptLineEntity>): List<String> {
        val prefix = cache.key(segment, lines)
        val groups = lines.groupBy(VoiceprintAudio::groupKey).values
        val keys = buildSet {
            groups.forEach { add(cache.key(segment, it)) }
            // 快速确认使用单句边界，与整组的连续窗可能不同。
            for (source in groups + lines.map { listOf(it) }) {
                WindowedVoiceprint.windows(segment.startAt, segment.endAt, source).forEach { add(cache.windowKey(prefix, it)) }
            }
        }
        return cache.files(keys.toList())
    }

    /** 锁外读这些录音期间，自动清理会跳过它们；用户主动删除不受影响。 */
    internal suspend fun <T> withAudioReading(ids: List<Long>, block: suspend () -> T): T {
        gate.withLock { ids.forEach(::pin) }
        try { return block() } finally { withContext(NonCancellable) { ids.forEach { unpin(it) } } }
    }

    internal var cleanupOriginalAudio: (suspend () -> Unit)? = null
    internal suspend fun <T> withAudioCleanup(block: suspend (Set<Long>) -> T): T = gate.withLock { block(reading.keys.toSet()) }

    suspend fun cleanupAudio() {
        cleanupImportedAudio(db.transcribe(), now()) { id, commit ->
            gate.withLock { if (id !in reading) commit() }
        }
        cleanupOriginalAudio?.invoke()
    }

}

private const val RETAINED_PAGE = 500
private fun sampleClipName(id: Long) = "local-$id"

internal fun sampleView(row: VoiceprintSampleRow, playable: Boolean = false): VoiceprintSample = row.sample.run {
    val sampleOrigin = when (source) {
        "enroll" -> SampleOrigin.Recorded
        "auto" -> SampleOrigin.Auto
        else -> SampleOrigin.Line
    }
    val excluded = source == "line-review"
    VoiceprintSample(
        key = "local:$id",
        origin = sampleOrigin,
        lineId = sourceLineId,
        text = row.text,
        at = row.lineStart ?: createdAt,
        millis = durationMillis,
        state = if (excluded) SampleState.Failed else SampleState.Active,
        note = if (excluded) "这段声音不够清晰一致，暂不参与认人" else null,
        playable = playable,
    )
}
