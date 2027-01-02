package app.resound.recordings

import app.resound.audio.OggOpusWriter
import app.resound.data.CaptureDatabase
import app.resound.data.SegmentWithLines
import kotlinx.coroutines.*
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

internal data class RestorePlan(val total: Int, val existing: Int, val legacy: Boolean, val tracks: Map<Long, PackTrack>) {
    val bytes = tracks.values.sumOf { it.bytes }
}

/** 不创建新片段，不经过普通音频导入队列。只有已转写且仍然匹配的原话可以补回原声。 */
internal class RestoredFiles(
    private val root: File, database: CaptureDatabase,
    private val guard: suspend (suspend (Set<Long>) -> Unit) -> Unit,
) {
    private val dao = database.transcribe()
    private val pending = File(root, ".pending")

    private fun source(row: SegmentWithLines): RecordingSource? {
        val s = row.segment
        if (s.sourceId == "voice-input" || s.sourceId == "import" || !s.path.endsWith(".ogg", true)) return null
        return RecordingSource(row)
    }

    private suspend fun load(ids: List<Long>) = ids.chunked(250).flatMap { page ->
        dao.exportSegments(page).mapNotNull(::source)
    }

    suspend fun plan(index: RecordingPackIndex): RestorePlan {
        val matches = index.match(::load) { from, until ->
            load(dao.recordingRange(from, until - 1).map { it.id })
        }
        val byId = index.tracks.mapNotNull { track -> matches[track.entry]?.let { it to track } }.toMap()
        val tracks = linkedMapOf<Long, PackTrack>()
        var existing = 0
        for (page in byId.keys.chunked(250)) {
            currentCoroutineContext().ensureActive()
            for (row in dao.segmentsByIds(page)) {
                if (File(row.path).exists()) existing++ else tracks[row.id] = byId.getValue(row.id)
            }
        }
        return RestorePlan(index.tracks.size, existing, index.legacy, tracks)
    }

    private data class Staged(val id: Long, val track: PackTrack, val file: File)

    suspend fun apply(zip: ZipFile, work: File, plan: RestorePlan, progress: (Int, Int) -> Unit) {
        // 等用户确认期间可能新增同一时段的候选。旧包再验证一次唯一性。
        val eligible = if (plan.legacy) plan(RecordingPackIndex.read(zip)).tracks else plan.tracks
        if (!root.isDirectory && !root.mkdirs()) throw IOException()
        var done = 0
        for (page in plan.tracks.entries.chunked(64)) {
            val staged = mutableListOf<Staged>()
            try {
                for ((id, track) in page) {
                    currentCoroutineContext().ensureActive()
                    if (eligible[id] != track) continue
                    val file = File(work, "$id-${UUID.randomUUID()}.ogg")
                    if (extract(zip, track, file)) staged += Staged(id, track, file)
                    else file.delete()
                }
                currentCoroutineContext().ensureActive()
                val written = if (staged.isEmpty()) 0 else publish(staged)
                done += page.size
                progress(done, written)
            } finally {
                staged.forEach { it.file.delete() }
            }
            yield()
        }
    }

    // 只在短事务内持有清理/隐私锁。事务中重新读原话，防止预览后删改、重转或文件重新出现。
    private suspend fun publish(staged: List<Staged>): Int {
        var written = 0
        guard { reading ->
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                recoverPending()
                pending.outputStream().use { out ->
                    out.write(staged.joinToString("\n") { it.file.name }.toByteArray())
                    out.fd.sync()
                }
                try {
                    dao.transaction {
                        val rows = dao.exportSegments(staged.map { it.id }).associateBy { it.segment.id }
                        val now = System.currentTimeMillis()
                        for ((id, track, file) in staged) {
                            val row = rows[id] ?: continue
                            val s = row.segment
                            if (id in reading || File(s.path).exists() || !track.matches(source(row) ?: continue)) continue
                            val target = File(root, file.name)
                            if (target.exists() || !file.renameTo(target)) throw IOException()
                            dao.update(s.copy(path = target.absolutePath, localAudio = 1,
                                voiceprintProcessedAt = s.voiceprintProcessedAt ?: now))
                            written++
                        }
                    }
                    pending.delete()
                } catch (e: Exception) {
                    recoverPending()
                    throw e
                }
            }
        }
        return written
    }

    // 进程在改名和数据库提交之间退出时，按上批日志回收未被数据库接纳的文件。
    suspend fun reconcile() {
        if (!pending.isFile) return
        try { guard { recoverPending() } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* 保留日志，下次提交前重试。 */ }
    }

    private suspend fun recoverPending() {
        if (!pending.isFile) return
        val names = pending.readLines().filter { it.matches(Regex("[0-9]+-[a-f0-9-]{36}\\.ogg")) }
        val ids = names.map { it.substringBefore('-').toLong() }
        val paths = if (ids.isEmpty()) emptySet() else dao.segmentsByIds(ids).mapTo(hashSetOf()) { it.path }
        for (name in names) {
            val file = File(root, name)
            if (file.absolutePath !in paths && file.exists() && !file.delete()) throw IOException()
        }
        if (!pending.delete()) throw IOException()
    }
}

/** 只读涛声逐页写出的 Ogg Opus。即使索引损坏，也不按包里声明的长度分配整段内存。 */
private suspend fun extract(zip: ZipFile, track: PackTrack, file: File): Boolean {
    val entry = zip.getEntry(track.entry) ?: return false
    if (entry.method != ZipEntry.STORED || entry.size != track.bytes || entry.compressedSize != track.bytes) return false
    val crc = CRC32()
    val digest = MessageDigest.getInstance("SHA-256")
    val header = ByteArray(27)
    val fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    var left = track.bytes
    var serial = 0
    var page = 0
    var audio = false
    try {
        DataInputStream(CheckedInputStream(zip.getInputStream(entry).buffered(), crc)).use { input ->
            file.outputStream().buffered().use { output ->
                fun put(bytes: ByteArray) {
                    output.write(bytes)
                    digest.update(bytes)
                }
                while (left > 0) {
                    currentCoroutineContext().ensureActive()
                    input.readFully(header)
                    if (fields.getInt(0) != 0x5367674f || header[4].toInt() != 0 || fields.getInt(18) != page) return false
                    if (page == 0) serial = fields.getInt(14)
                    if (fields.getInt(14) != serial) return false
                    val lacing = ByteArray(header[26].toInt() and 255).also(input::readFully)
                    val body = ByteArray(lacing.sumOf { it.toInt() and 255 }).also(input::readFully)
                    left -= header.size + lacing.size + body.size
                    val flags = header[5].toInt()
                    if (left < 0 || (flags and 2 != 0) != (page == 0) || (flags and 4 != 0) != (left == 0L)) return false
                    when (page) {
                        0 -> if (body.size < 19 || String(body, 0, 8, Charsets.US_ASCII) != "OpusHead") return false
                        1 -> if (body.size < 8 || String(body, 0, 8, Charsets.US_ASCII) != "OpusTags") return false
                        else -> if (body.isNotEmpty()) audio = true
                    }
                    val expected = fields.getInt(22)
                    fields.putInt(22, 0)
                    val check = OggOpusWriter.crc(OggOpusWriter.crc(OggOpusWriter.crc(0, header), lacing), body)
                    if (check != expected) return false
                    fields.putInt(22, expected)
                    put(header)
                    put(lacing)
                    put(body)
                    page++
                }
                if (input.read() != -1) return false
            }
        }
    } catch (_: EOFException) { return false }
    catch (_: ZipException) { return false }
    return audio && crc.value == entry.crc && (track.sha256 == null || track.sha256 == digest.digest().toHexString())
}
