package app.resound.recordings

import app.resound.data.CaptureDatabase
import app.resound.data.SegmentWithLines
import java.io.File
import java.io.OutputStream
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.zip.*
import kotlinx.coroutines.*

internal data class RecordingSource(override val row: SegmentWithLines, override val excluded: Boolean = false, override val eventTitle: String? = null, val call: Boolean = false) : RecordingSourceFields {
    fun keep(expiresAt: Long = Long.MAX_VALUE) = KeepRecording(id, day.toString(), row.segment.sizeBytes, expiresAt, excluded, speech, call, row.segment.sourceId == "import")
    val dailyLines get() = row.lines.filter { it.text.isNotBlank() }.sortedWith(compareBy({ it.startAt }, { it.id })).joinToString("\n") {
        val clock = Instant.ofEpochMilli(it.startAt).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        "[$clock] ${RecordingTextRules.speakerLabel(it.speakerName, it.speakerTag)}：${it.text}"
    }
    val id get() = row.segment.id
    val file get() = File(row.segment.path)
    val day get() = Instant.ofEpochMilli(row.segment.startAt).atZone(ZoneId.systemDefault()).toLocalDate()
    val duration get() = RecordingTextRules.duration(this)
    val durationText get() = RecordingTextRules.durationText(this)
    val stem get() = Instant.ofEpochMilli(row.segment.startAt).atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm")) + " " + RecordingTextRules.label(this)
    val completed get() = RecordingTextRules.completed(this)
    val text get() = RecordingTextRules.text(this)
    val speech get() = RecordingTextRules.speech(this)
}

/** 睡眠记录单独保存的一段声音（鼾声、咳嗽等），录音包可选附上 */
internal data class NightClipSource(val id: Long, val start: Long, val end: Long, val label: String, val file: File) {
    val day get() = Instant.ofEpochMilli(start).atZone(ZoneId.systemDefault()).toLocalDate()
    val stem get() = Instant.ofEpochMilli(start).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm.ss")) + " " + label
}

internal class RecordingSources(private val database: CaptureDatabase, private val root: File, private val includeImports: Boolean = false,
                                private val nightFile: ((String) -> File)? = null) {
    private val nightJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    /** 所选时间里还保存着声音的睡眠片段，按所属事件命名；用户说“不是”的、或没对上事件的叫“夜间声音” */
    suspend fun nightClips(range: RecordingRange): List<NightClipSource> {
        val resolve = nightFile ?: return emptyList()
        val dao = database.night()
        val clips = dao.keptClips(range.startMillis(), range.endMillis())
        val labels = clips.map { it.nightId }.distinct().flatMap { night ->
            dao.events(night).mapNotNull { row -> runCatching { nightJson.decodeFromString<app.resound.night.NightEvent>(row.payload) }.getOrNull()
                ?.takeIf { !row.vetoed && it.clipId != null }?.let { it.clipId!! to it } }
        }.toMap()
        return clips.mapNotNull { clip ->
            val file = runCatching { resolve(clip.path!!) }.getOrNull()?.takeIf { it.isFile } ?: return@mapNotNull null
            val event = labels[clip.id]?.takeIf { it.feedback != app.resound.night.Feedback.No }
            val label = when (event?.kind) {
                app.resound.night.NightEventKind.Snore -> "鼾声"
                app.resound.night.NightEventKind.Cough -> "咳嗽清嗓"
                app.resound.night.NightEventKind.SleepTalk -> if (event.mine) "梦话" else "夜间人声"
                else -> "夜间声音"
            }
            NightClipSource(clip.id, clip.start, clip.end, label, file)
        }
    }

    private val queries = RecordingSourceQueries(database) {
        // 手动导出包含恢复原声，自动推送不接收从录音包恢复的内容。
        val bases = listOf(root, File(root.parentFile, if (includeImports) "import-segments" else RESTORED_RECORDINGS)).map { it.canonicalPath + File.separator }
        val accept: (String) -> Boolean = { path -> File(path).extension.lowercase() in (if (includeImports) setOf("ogg", "m4a") else setOf("ogg")) && bases.any { File(path).canonicalPath.startsWith(it) } }
        accept
    }
    suspend fun load(range: RecordingRange? = null): List<RecordingSource> {
        return loadSince(range?.startMillis() ?: Long.MIN_VALUE, range?.endMillis() ?: Long.MAX_VALUE)
    }
    suspend fun loadSince(start: Long, end: Long = Long.MAX_VALUE, extraIds: Set<Long> = emptySet()): List<RecordingSource> {
        return decorate(queries.load(start, end, extraIds))
    }
    suspend fun loadIds(ids: Set<Long>): List<RecordingSource> = decorate(queries.loadIds(ids))

    private suspend fun decorate(rows: List<RecordingSourceData>): List<RecordingSource> {
        val calls = rows.mapNotNull { it.row.segment.importRecordId }.distinct().chunked(500)
            .flatMap { database.imports().callIds(it) }.toSet()
        return rows.filterNot { includeImports && isRestoredRecording(it.row.segment.path) }.map { RecordingSource(it.row, it.excluded, it.eventTitle, it.row.segment.importRecordId in calls) }
    }
    suspend fun metadata(exclusions: Boolean, range: RecordingRange? = null) =
        queries.metadata(range?.startMillis() ?: Long.MIN_VALUE, range?.endMillis() ?: Long.MAX_VALUE, exclusions)
            .map { RecordingSource(it.row, it.excluded, it.eventTitle) }
    suspend fun titles(ids: Set<Long>): Map<Long, String> =
        ids.chunked(400).flatMap { database.transcribe().recordingEventsByIds(it) }.associate { it.id to it.title }
    suspend fun days(): List<LocalDate> {
        val dao = database.transcribe()
        app.resound.transcribe.checkOriginalFiles(dao)
        suspend fun dates(dir: File) = dao.recordingDays(dir.absolutePath + File.separator, dir.canonicalPath + File.separator)
        val restored = File(root.parentFile, RESTORED_RECORDINGS)
        val days = dates(root)
        if (includeImports || !restored.isDirectory) return days.map(LocalDate::parse)
        return (days + dates(restored)).distinct().sortedDescending().map(LocalDate::parse)
    }
}

internal object RecordingZip {
    fun select(all: List<RecordingSource>, range: RecordingRange, options: RecordingPackOptions): List<RecordingSource> {
        require(range.startMillis() <= range.endMillis()) { "开始时间不能晚于结束时间" }
        val start = range.startMillis(); val end = range.endMillis()
        return RecordingSelection.select(all, start, end, options.skipMedia) { it.file.isFile }
    }
    fun estimate(rows: List<RecordingSource>) = RecordingSelection.estimate(rows, { it.day.toString() }, { it.file.length() }).let {
        RecordingPackEstimate(it.days, it.count, it.bytes, it.millis)
    }
    fun name(range: RecordingRange) = RecordingSelection.name(range.from.toString(), range.to.toString(), range.wholeDays,
        { clock(range.fromTime) }, { clock(range.toTime) })
    private fun clock(t: LocalTime) = "%02d.%02d".format(t.hour, t.minute)
    suspend fun write(output: OutputStream, rows: List<RecordingSource>, withText: Boolean, night: List<NightClipSource> = emptyList(), progress: suspend (Int) -> Unit) {
        val context = currentCoroutineContext()
        val used = mutableSetOf<String>()
        // 总表用临时文件，避免将整个包/全部原话攒进内存。
        val index = File.createTempFile("recording-index-", ".txt")
        val manifest = File(index.path + ".json")
        try {
            ZipOutputStream(output).use { zip ->
                val buffer = ByteArray(64 * 1024)
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                suspend fun entry(name: String, file: File, measure: Boolean = false): Long {
                    val crc = CRC32(); var size = 0L
                    file.inputStream().use { input ->
                        while (true) { context.ensureActive(); val n = input.read(buffer); if (n < 0) break; crc.update(buffer, 0, n); size += n }
                    }
                    zip.putNextEntry(ZipEntry(name).apply { method = ZipEntry.STORED; this.size = size; compressedSize = size; this.crc = crc.value })
                    file.inputStream().use { input ->
                        while (true) {
                            context.ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            zip.write(buffer, 0, n)
                            if (measure) digest.update(buffer, 0, n)
                        }
                    }
                    zip.closeEntry() // STORED 会核对读到的长度和 CRC。
                    return size
                }
                fun textEntry(name: String, text: String) {
                    val bytes = text.toByteArray(Charsets.UTF_8)
                    zip.putNextEntry(ZipEntry(name).apply { method = ZipEntry.STORED; size = bytes.size.toLong(); compressedSize = size; crc = CRC32().apply { update(bytes) }.value })
                    zip.write(bytes); zip.closeEntry()
                }
                index.bufferedWriter().use { table -> RecordingPackIndex.write(manifest, rows) { i, row ->
                    context.ensureActive()
                    // 同一件事、同一分钟的几段：加序号“… 2”“… 3”
                    val base = "${row.day}/${row.stem}"; var path = "$base.ogg"; var suffix = 2
                    while (!used.add(path)) path = "$base ${suffix++}.ogg"
                    val size = entry(path, row.file, measure = true)
                    if (withText) {
                        textEntry(path.removeSuffix(".ogg") + ".txt", row.text)
                        table.appendLine("${row.stem.substring(0, 16).replace('.', ':')}\t${row.durationText}\t$path\t${row.text.replace('\n', ' ')}")
                    }
                    progress(i + 1)
                    PackTrack(path, size, digest.digest().toHexString())
                } }
                if (rows.isNotEmpty()) entry(RecordingPackIndex.NAME, manifest)
                if (withText && rows.isNotEmpty()) entry("原话.txt", index)
                // 睡眠声音单独一个文件夹，按天分，保留原格式
                night.forEachIndexed { i, clip ->
                    context.ensureActive()
                    val extension = clip.file.extension.ifBlank { "ogg" }
                    val base = "睡眠声音/${clip.day}/${clip.stem}"; var path = "$base.$extension"; var suffix = 2
                    while (!used.add(path)) path = "$base ${suffix++}.$extension"
                    entry(path, clip.file)
                    progress(rows.size + i + 1)
                }
            }
        } finally { index.delete(); manifest.delete() }
    }
}
