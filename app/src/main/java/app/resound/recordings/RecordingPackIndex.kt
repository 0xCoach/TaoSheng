package app.resound.recordings

import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FilterReader
import java.io.InputStreamReader
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** 只关联已有的原话。包内路径仅作 ZIP 条目名，绝不当成本地写入路径。 */
internal data class PackTrack(
    val entry: String, val bytes: Long, val sha256: String?,
    val reference: PackReference? = null, val old: LegacyKey? = null,
) {
    fun matches(row: RecordingSource): Boolean {
        if (!row.eligible() || row.row.segment.sizeBytes != bytes) return false
        if (reference != null) return reference == row.reference()
        return old != null && old == row.legacyKey(old.precision)
    }
}

internal data class PackReference(val id: Long, val start: Long, val end: Long, val lines: String)
internal data class LegacyKey(val start: Long, val precision: Long, val bytes: Long, val duration: String, val textHash: String)

private fun RecordingSource.eligible() = row.segment.status == "Done" && !row.segment.redoPending &&
    row.lines.any { it.text.isNotBlank() }

// 原话被部分遗忘后不能恢复整段声音。保留修改文字和说话人后正常回听的能力。
private fun RecordingSource.reference(): PackReference {
    val digest = MessageDigest.getInstance("SHA-256")
    for (line in row.lines.sortedBy { it.id }) {
        digest.update("${line.id},${line.startAt},${line.endAt}\n".toByteArray())
    }
    return PackReference(id, row.segment.startAt, row.segment.endAt, digest.digest().toHexString())
}

private fun RecordingSource.legacyKey(precision: Long) = LegacyKey(
    Math.floorDiv(row.segment.startAt, precision) * precision, precision, row.segment.sizeBytes,
    durationText, hashText(text),
)

private fun hashText(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toHexString()

internal class RecordingPackIndex private constructor(val tracks: List<PackTrack>, val legacy: Boolean) {
    /** 按编号分页。旧包没有编号，只按有候选的时间窗取原话，正反两个方向都须唯一。 */
    suspend fun match(
        loadByIds: suspend (List<Long>) -> List<RecordingSource>,
        load: suspend (from: Long, until: Long) -> List<RecordingSource>,
    ): Map<String, Long> {
        val result = mutableMapOf<String, Long>()
        if (!legacy) {
            for (page in tracks.chunked(250)) {
                currentCoroutineContext().ensureActive()
                val rows = loadByIds(page.map { it.reference!!.id }).associateBy { it.id }
                for (track in page) {
                    val row = rows[track.reference!!.id] ?: continue
                    if (track.matches(row)) result[track.entry] = row.id
                }
            }
            return result
        }
        val windows = tracks.filter { it.old != null }.groupBy { Math.floorDiv(it.old!!.start, WINDOW) * WINDOW }
        for ((from, page) in windows) {
            currentCoroutineContext().ensureActive()
            val wanted = page.groupBy { it.old!! }
            val precisions = wanted.keys.map { it.precision }.distinct()
            val candidates = mutableMapOf<LegacyKey, Long?>()
            for (row in load(from, from + WINDOW)) {
                if (!row.eligible()) continue
                for (precision in precisions) {
                    val key = row.legacyKey(precision)
                    if (key in wanted) candidates[key] = if (key in candidates) null else row.id
                }
            }
            for ((key, rows) in wanted) {
                val id = candidates[key] ?: continue
                val track = rows.singleOrNull() ?: continue
                result[track.entry] = id
            }
        }
        val counts = result.values.groupingBy { it }.eachCount()
        return result.filterValues { counts[it] == 1 }
    }

    companion object {
        const val NAME = "manifest.json"
        private const val FORMAT = "taosheng.recordings"
        private const val WINDOW = 6 * 3_600_000L
        private const val INDEX_LIMIT = 48L * 1024 * 1024
        private val audioName = Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}/[^/\\]+\.ogg""")
        private val hash = Regex("[a-f0-9]{64}")
        private val oldDuration = Regex("[0-9]{1,16}分[0-9]{1,2}秒")

        /** 与音频同时写出索引，不在内存中拼接整份 JSON。 */
        suspend fun write(file: File, rows: List<RecordingSource>, add: suspend (Int, RecordingSource) -> PackTrack) {
            JsonWriter(file.bufferedWriter()).use { out ->
                out.beginObject().name("format").value(FORMAT).name("version").value(1L).name("tracks").beginArray()
                rows.forEachIndexed { i, row ->
                    val (path, size, digest) = add(i, row)
                    val ref = row.reference()
                    out.beginObject().name("entry").value(path).name("segmentId").value(ref.id)
                        .name("startAt").value(ref.start).name("endAt").value(ref.end)
                        .name("bytes").value(size).name("sha256").value(digest)
                        .name("lines").value(ref.lines).endObject()
                }
                out.endArray().endObject()
            }
        }

        suspend fun read(zip: ZipFile): RecordingPackIndex {
            val files = linkedMapOf<String, Long>()
            val manifest = zip.getEntry(NAME)
            for (entry in zip.entries().asSequence()) {
                currentCoroutineContext().ensureActive()
                if (entry.isDirectory || !entry.name.endsWith(".ogg") || entry.name.startsWith("睡眠声音/")) continue
                require(entry.name.length <= 256 && entry.name.matches(audioName) && entry.size > 0)
                require(files.put(entry.name, entry.size) == null)
            }
            if (manifest == null) return RecordingPackIndex(legacyTracks(zip, files), true)
            val tracks = mutableListOf<PackTrack>()
            val ids = hashSetOf<Long>()
            val fields = hashSetOf<String>()
            checkedText(zip, manifest, INDEX_LIMIT) { stream ->
                val input = JsonReader(stream)
                input.beginObject()
                while (input.hasNext()) {
                    val key = input.nextName()
                    require(fields.add(key))
                    when (key) {
                        "format" -> require(input.nextString() == FORMAT)
                        "version" -> require(input.nextLong() == 1L)
                        "tracks" -> {
                            input.beginArray()
                            while (input.hasNext()) {
                                currentCoroutineContext().ensureActive()
                                val track = readTrack(input)
                                stream.nextRecord()
                                require(files.remove(track.entry) == track.bytes && ids.add(track.reference!!.id))
                                tracks += track
                            }
                            input.endArray()
                        }
                        else -> error("录音包索引字段不受支持")
                    }
                }
                input.endObject()
                require(input.peek() == JsonToken.END_DOCUMENT && fields.size == 3 && files.isEmpty())
            }
            return RecordingPackIndex(tracks, false)
        }

        private fun readTrack(input: JsonReader): PackTrack {
            input.beginObject()
            val values = mutableMapOf<String, String>()
            while (input.hasNext()) {
                val name = input.nextName()
                require(values.size < 7 && values.put(name, input.nextString()) == null)
            }
            input.endObject()
            fun number(key: String) = values.getValue(key).toLong()
            fun digest(key: String) = values.getValue(key).also { require(it.matches(hash)) }
            val ref = PackReference(number("segmentId"), number("startAt"), number("endAt"), digest("lines"))
            require(ref.id > 0 && ref.start <= ref.end)
            return PackTrack(values.getValue("entry"), number("bytes"), digest("sha256"), ref)
        }

        // 在解析器分配超长字符串之前限制连续读取量。给缓冲器的预读和单条原话留余量。
        private class RecordReader(reader: InputStreamReader) : FilterReader(reader) {
            private var consumed = 0
            fun nextRecord() { consumed = 0 }
            override fun read(buffer: CharArray, offset: Int, length: Int): Int {
                val n = super.read(buffer, offset, length)
                if (n > 0) consumed += n
                require(consumed <= 2 * 1024 * 1024)
                return n
            }
        }

        private inline fun <T> checkedText(zip: ZipFile, entry: ZipEntry, limit: Long, read: (RecordReader) -> T): T {
            require(entry.method == ZipEntry.STORED && entry.size in 1..limit && entry.size == entry.compressedSize)
            val check = CRC32()
            return CheckedInputStream(zip.getInputStream(entry), check).use { input ->
                val result = read(RecordReader(InputStreamReader(input, Charsets.UTF_8.newDecoder())))
                require(check.value == entry.crc)
                result
            }
        }

        // 旧录音包总表有本地时间、时长、文件名和单行原话。同名文本保留换行，用它核对完整原话。
        private suspend fun legacyTracks(zip: ZipFile, files: Map<String, Long>): List<PackTrack> {
            val context = currentCoroutineContext()
            val zone = ZoneId.systemDefault()
            val keys = mutableMapOf<String, LegacyKey>()
            val table = zip.getEntry("原话.txt")
            if (table != null) checkedText(zip, table, INDEX_LIMIT) { stream ->
                stream.buffered().forEachLine { line ->
                    context.ensureActive()
                    stream.nextRecord()
                    val fields = line.split('\t', limit = 4)
                    if (fields.size != 4) return@forEachLine
                    val (whenLocal, duration, name, flatText) = fields
                    if (!duration.matches(oldDuration)) return@forEachLine
                    val size = files[name] ?: return@forEachLine
                    val precision = when (whenLocal.length) {
                        16 -> 60_000L
                        19 -> 1_000L
                        else -> return@forEachLine
                    }
                    val clock = runCatching { LocalDateTime.parse(whenLocal.replace(' ', 'T')) }.getOrNull() ?: return@forEachLine
                    val offset = zone.rules.getValidOffsets(clock).singleOrNull() ?: return@forEachLine
                    val prefix = if (precision == 60_000L) whenLocal.replace(':', '.') else whenLocal.takeLast(8).replace(':', '-')
                    if (!name.startsWith("${clock.toLocalDate()}/$prefix ")) return@forEachLine
                    val sidecar = zip.getEntry(name.removeSuffix(".ogg") + ".txt") ?: return@forEachLine
                    val text = checkedText(zip, sidecar, 1024L * 1024) { it.readText() }
                    require(text.replace('\n', ' ') == flatText && name !in keys)
                    keys[name] = LegacyKey(clock.toInstant(offset).toEpochMilli(), precision, size, duration, hashText(text))
                }
            }
            return files.map { (name, size) -> PackTrack(name, size, null, old = keys[name]) }
        }
    }
}
