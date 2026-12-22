package app.resound.recordings

import app.resound.audio.OpusAudio
import app.resound.audio.OpusJoiner
import app.resound.platform.ZoneHistory
import app.resound.push.AudioLayout
import app.resound.push.AudioText
import app.resound.push.PushFailure
import app.resound.push.PushSubscription
import app.resound.push.sha256
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

/** 当地 0 点起每 2 小时一格；[shift] 是当时的时差（秒），出国后按当地时间分。 */
internal data class RecordingSlot(val start: Long, val shift: Int) {
    private val offset get() = ZoneOffset.ofTotalSeconds(shift)
    private val local get() = Instant.ofEpochMilli(start).atOffset(offset)
    val end get() = start + LENGTH
    val day: LocalDate get() = local.toLocalDate()
    private fun span(separator: Char) = "%02d${separator}00-%02d${separator}00".format(local.hour, local.hour + 2)
    val hours get() = span(':')
    val zone get() = "UTC%+d".format(shift / 3600) + if (shift % 3600 == 0) "" else ".%02d".format(Math.abs(shift) / 60 % 60)
    /** 文件名开头，也是存储用的键；按它排序就是时间顺序 */
    val key get() = "$day ${span('.')} $zone"
    fun clock(at: Long, seconds: Boolean = false) = Instant.ofEpochMilli(at).atOffset(offset).run {
        if (seconds) "%02d:%02d:%02d".format(hour, minute, second) else "%02d:%02d".format(hour, minute) }

    companion object {
        const val LENGTH = 2 * 3_600_000L
        fun of(at: Long, zones: ZoneHistory): RecordingSlot {
            val local = Instant.ofEpochMilli(at).atZone(ZoneId.of(zones.zoneAt(at).id))
            val start = local.toLocalDate().atTime(local.hour / 2 * 2, 0)
            return RecordingSlot(start.toInstant(local.offset).toEpochMilli(), local.offset.totalSeconds)
        }
    }
}

/**
 * 把一个时段里的录音拼成一个文件推出去，同名 .txt 放逐字稿，每天一份目录。
 * 文件名定下后不再改；之后改了说话人、标题或重新转写，只重写文字。晚到的录音另存“补1”“补2”。
 */
internal class RecordingBundler(
    private val state: RecordingUploadState,
    private val remote: suspend () -> RecordingRemote,
    private val directory: File,
    private val titles: suspend (Set<Long>) -> Map<Long, String>,
    private val interrupt: StateFlow<Int>,
) {
    /** [retryAt] 还没到时候，到点再看；[replaced] 去掉已删除的录音后重新生成过的文件 */
    class Result(val uploaded: Int, val retryAt: Long?, val replaced: Set<String>, val interrupted: Boolean)

    private class Piece(val row: RecordingSource, val position: Long)
    /** 写文字共用一个连接，少发建目录的请求 */
    private var shared: RecordingRemote? = null
    private suspend fun texts() = shared ?: remote().also { shared = it }
    private var uploaded = 0
    private val replaced = mutableSetOf<String>()

    suspend fun run(slot: RecordingSlot, rows: List<RecordingSource>, deleted: Set<Long>, s: PushSubscription, now: Long, today: LocalDate,
                    ready: () -> Long, allowed: () -> Boolean): Result {
        uploaded = 0; replaced.clear()
        state.loadIds((rows.map { it.id } + state.bundleMembers(slot)).distinct())
        val byId = rows.associateBy { it.id }
        try {
            for ((_, entry) in bundles(slot)) if (entry.optBoolean("done")) forget(entry, byId, deleted, now)

            val fresh = state.candidates(rows, s, today).filter { !state.uploaded(it.id) && it.file.isFile }
            val retryAt = if (fresh.isEmpty()) null else waitUntil(slot, rows, fresh, now, ready)
            if (fresh.isNotEmpty() && retryAt == null) {
                val (audio, singles) = fresh.partition { it.file.extension.equals("ogg", true) }
                val broken = mutableListOf<RecordingSource>()
                // 导入的录音常和手机录音同一时间，混在一起会来回跳，单独成一个
                for ((imported, group) in audio.groupBy { it.row.segment.sourceId == "import" }.toSortedMap()) {
                    if (!allowed()) return Result(uploaded, null, replaced, true)
                    broken += publish(slot, group.sortedWith(compareBy({ it.row.segment.startAt }, { it.id })), imported, now)
                }
                separate(rows, singles + broken, s, now, allowed)
            } else separate(rows, emptyList(), s, now, allowed)
            if (s.audioText != AudioText.None) {
                for ((_, entry) in bundles(slot)) if (entry.optBoolean("done") && !entry.optBoolean("empty")) text(slot, entry, byId, now)
                index(slot, now)
            }
            state.save()
            val left = fresh.any { !state.uploaded(it.id) && it.file.isFile }
            return Result(uploaded, retryAt ?: now.takeIf { left }, replaced, !allowed())
        } catch (e: Interrupted) {
            return Result(uploaded, null, replaced, true)
        }
    }

    private fun bundles(slot: RecordingSlot): List<Pair<String, JSONObject>> {
        val prefix = slot.key + "#"
        return state.bundles.keys().asSequence().filter { it.startsWith(prefix) }.toList()
            .sortedWith(compareBy({ it.length }, { it })).map { it to state.bundles.getJSONObject(it) }
    }

    /** 还在转写就等，最多等一天；转写完但还没整理出标题，再等两小时。很早以前的录音不等标题。 */
    private fun waitUntil(slot: RecordingSlot, rows: List<RecordingSource>, fresh: List<RecordingSource>, now: Long, ready: () -> Long): Long? {
        val last = maxOf(slot.end, bundles(slot).maxOfOrNull { it.second.optLong("at") } ?: 0)
        val limit = when {
            rows.any { it.row.segment.status in UNFINISHED && it.file.isFile } -> last + DAY
            now - slot.end < DAY && fresh.any { row -> row.speech && row.row.lines.none { it.eventId != null } } -> maxOf(slot.end, ready()) + TITLE_WAIT
            else -> return null
        }
        return if (now < limit) minOf(limit, now + RETRY) else null
    }

    /** 返回拼不进去的（格式不同或文件损坏），它们单独推。 */
    private suspend fun publish(slot: RecordingSlot, rows: List<RecordingSource>, imported: Boolean, now: Long): List<RecordingSource> {
        val previous = bundles(slot).filter { it.second.optBoolean("imported") == imported }
        // 上次没传完的，继续用同一个文件名，不会在网盘里留下两份
        val started = previous.lastOrNull()?.takeUnless { it.second.optBoolean("done") }
        val broken = mutableListOf<RecordingSource>()
        val file = join(rows, broken) { pieces, length ->
            val (key, entry) = started ?: (slot.key + "#" + (if (imported) "i" else "") + previous.size to
                JSONObject().put("imported", imported).put("path", path(slot, pieces.map { it.row }, imported, previous.size)))
            val path = entry.getString("path")
            entry.optJSONObject("members")?.keys()?.asSequence()?.toList().orEmpty().filter { id -> pieces.none { it.row.id.toString() == id } }
                .forEach { state.records.remove(it) }
            entry.put("done", false).put("millis", length).put("members", members(pieces))
            state.bundles.put(key, entry)
            for (piece in pieces) state.records.put(piece.row.id.toString(), JSONObject().put("path", path).put("day", piece.row.day.toString())
                .put("slot", slot.start).put("temporary", RecordingPrivacyRules.partPath(path)))
            state.save()
            entry to path
        } ?: return broken
        try {
            val (entry, path) = file.target
            upload(path, file.audio)
            for (id in entry.getJSONObject("members").keys()) state.records.getJSONObject(id)
                .put("audio", true).put("verified", 1).remove("temporary")
            entry.put("done", true).put("at", now)
            state.account(file.audio.length(), now); state.save()
            uploaded += entry.getJSONObject("members").length()
        } finally { file.audio.delete() }
        return broken
    }

    /** 推出去之后又在涛声里删了几段：其余原录音都还在就重新生成，盖掉旧的；不在了就留给用户自己删。 */
    private suspend fun forget(entry: JSONObject, byId: Map<Long, RecordingSource>, deleted: Set<Long>, now: Long) {
        val members = entry.getJSONObject("members")
        val ids = members.keys().asSequence().map(String::toLong).toList()
        val gone = ids.filter { it in deleted }
        if (gone.isEmpty()) return
        if (gone.size == ids.size) { entry.put("empty", true); return }
        val rest = ids.filterNot { it in deleted }.map { byId[it]?.takeIf { row -> row.file.isFile } }
        val path = entry.getString("path")
        if (null !in rest) {
            val broken = mutableListOf<RecordingSource>()
            val rows = rest.filterNotNull().sortedWith(compareBy({ it.row.segment.startAt }, { it.id }))
            val file = join(rows, broken) { pieces, length -> members(pieces) to length }
            if (file != null) try {
                if (broken.isEmpty()) {
                    upload(path, file.audio)
                    entry.put("members", file.target.first).put("millis", file.target.second).remove("hash")
                    replaced += path
                    replaced += RecordingPrivacyRules.partPath(path)
                    state.account(file.audio.length(), now); state.save()
                }
            } finally { file.audio.delete() }
        }
        // 文字会按剩下的重写，不用再请用户删
        replaced += RecordingPrivacyRules.textPath(path)
    }

    private fun members(pieces: List<Piece>) = JSONObject().apply { pieces.forEach { put(it.row.id.toString(), it.position) } }

    private class Joined<T>(val audio: File, val target: T)
    private suspend fun <T> join(rows: List<RecordingSource>, broken: MutableList<RecordingSource>, prepare: suspend (List<Piece>, Long) -> T): Joined<T>? {
        directory.mkdirs()
        directory.listFiles()?.forEach { it.delete() }
        if (directory.usableSpace < rows.sumOf { it.file.length() } + SPARE) throw PushFailure("手机空间不足，录音没法合成")
        val target = File(directory, "bundle.ogg")
        var complete = false
        try {
            val pieces = mutableListOf<Piece>()
            val length = OpusJoiner(target).use { joiner ->
                for (row in rows) {
                    currentCoroutineContext().ensureActive()
                    if (interrupt.value > 0) throw Interrupted()
                    val audio: OpusAudio? = OpusJoiner.read(row.file)
                    if (audio == null) broken += row else pieces += Piece(row, joiner.append(audio))
                }
                if (pieces.isEmpty()) return null
                joiner.finish()
                joiner.millis
            }
            return Joined(target, prepare(pieces, length)).also { complete = true }
        } finally { if (!complete) target.delete() }
    }

    /** 隐私删除在等时立即停下，不让用户等几十 MB 传完。 */
    private suspend fun upload(path: String, file: File) = coroutineScope {
        var stopped = false
        val task = async { remote().audio(path, file) }
        val watch = launch { interrupt.first { it > 0 }; stopped = true; task.cancel() }
        try { task.await() }
        catch (e: CancellationException) { currentCoroutineContext().ensureActive(); if (stopped) throw Interrupted() else throw e }
        finally { watch.cancel() }
    }
    private class Interrupted : Exception()

    /** 拼不进去的按原来的办法每段一个文件，文字也各自一份。 */
    private suspend fun separate(rows: List<RecordingSource>, fresh: List<RecordingSource>, s: PushSubscription, now: Long, allowed: () -> Boolean) {
        for (row in fresh) state.path(row).put("single", true)
        val singles = rows.filter { state.records.optJSONObject(it.id.toString())?.optBoolean("single") == true }
        if (singles.isEmpty()) return
        val own = s.copy(audioLayout = AudioLayout.PerSegment, audioText = if (s.audioText == AudioText.None) AudioText.None else AudioText.PerSegment)
        uploaded += RecordingUploader(state, texts()).run(singles, own, now, includeDaily = false, allowed = allowed)
    }

    /** 时段内说话时间最长的事作标题 */
    private suspend fun path(slot: RecordingSlot, rows: List<RecordingSource>, imported: Boolean, n: Int): String {
        val spoken = mutableMapOf<Long, Long>()
        for (line in rows.flatMap { it.row.lines }) line.eventId?.let { spoken[it] = (spoken[it] ?: 0) + (line.endAt - line.startAt) }
        val names = titles(spoken.keys).mapValues { clean(it.value) }.filterValues { it.isNotEmpty() }
        val main = names.keys.maxWithOrNull(compareBy({ spoken.getValue(it) }, { -it }))
        val label = when {
            main != null -> names.getValue(main) + if (names.size > 1) " 等${names.size}件事" else ""
            rows.any { row -> row.row.lines.any { it.text.isNotBlank() } } -> "未整理"
            else -> "无人声"
        }
        val base = "录音/${slot.day}/${slot.key} $label" + (if (imported) " 导入" else "") + if (n == 0) "" else " 补$n"
        var path = "$base.ogg"; var again = 2
        while (state.pathUsed(path)) path = "$base（${again++}）.ogg"
        return path
    }
    private fun clean(title: String): String {
        val text = title.filter { it !in "/\\:*?\"<>|" && !it.isISOControl() }.replace(Regex("\\s+"), " ").trim()
        val end = if (text.length <= TITLE) text.length else if (text[TITLE - 1].isHighSurrogate()) TITLE - 1 else TITLE
        return text.take(end).trim().trimEnd('.')
    }

    private suspend fun text(slot: RecordingSlot, entry: JSONObject, byId: Map<Long, RecordingSource>, now: Long) {
        val members = entry.getJSONObject("members")
        val path = entry.getString("path")
        class Line(val at: Long, val id: Long, val position: Long, val text: String, val event: Long?)
        val lines = members.keys().asSequence().toList().mapNotNull { byId[it.toLong()] }.flatMap { row ->
            val start = members.getLong(row.id.toString())
            row.row.lines.filter { it.text.isNotBlank() }.map { line ->
                val speaker = if (line.speakerName.isNullOrBlank() && line.speakerTag == null) "" else RecordingTextRules.speakerLabel(line.speakerName, line.speakerTag) + "："
                Line(line.startAt, line.id, start + (line.startAt - row.row.segment.startAt).coerceIn(0, row.duration), speaker + line.text.trim().replace('\n', ' '), line.eventId)
            }
        }.sortedWith(compareBy({ it.position }, { it.at }, { it.id }))
        val events = lines.filter { it.event != null }.distinctBy { it.event }
        val names = titles(events.mapNotNullTo(mutableSetOf()) { it.event })
        val named = events.mapNotNull { line -> names[line.event]?.trim()?.takeIf { it.isNotEmpty() }?.let { line to it } }
        val name = path.substringAfterLast('/')
        val content = buildString {
            append("\uFEFF${slot.day} ${slot.hours}（${slot.zone}）\n录音：$name（${length(entry.getLong("millis"))}）\n\n")
            if (named.isNotEmpty()) {
                append("这段时间的事：\n")
                for ((line, title) in named) append("  ${slot.clock(line.at)}  $title（录音 ${length(line.position)}）\n")
                append('\n')
            }
            if (lines.isEmpty()) append("（没有文字）\n")
            for (line in lines) append("[${slot.clock(line.at, true)} | 录音 ${length(line.position)}] ${line.text}\n")
        }
        entry.put("events", JSONArray(named.map { (line, title) -> "${slot.clock(line.at)} $title" }))
        val hash = sha256(content)
        if (entry.optString("hash") != hash) {
            write(RecordingPrivacyRules.textPath(path), content, now)
            entry.put("hash", hash); state.save()
        }
    }

    /** 每天一份目录：先看它，就知道该打开哪个文件。 */
    private suspend fun index(slot: RecordingSlot, now: Long) {
        val day = slot.day.toString()
        state.loadBundles("$day ")
        val entries = state.bundles.keys().asSequence().filter { it.startsWith("$day ") && '#' in it }.map { it to state.bundles.getJSONObject(it) }
            .filter { it.second.optBoolean("done") && !it.second.optBoolean("empty") }.sortedWith(compareBy({ it.first.substringBefore('#') }, { it.first.length }, { it.first })).toList()
        val key = "$day 目录"
        if (entries.isEmpty() && !state.bundles.has(key)) return
        val content = "\uFEFF$day 录音目录\n\n" + entries.joinToString("\n") { (id, entry) ->
            val (hours, zone) = id.substringBefore('#').removePrefix("$day ").split(' ', limit = 2)
            val events = entry.optJSONArray("events")
            "${hours.replace('.', ':')}（$zone）  录音 ${length(entry.getLong("millis"))}\n  文件：${entry.getString("path").substringAfterLast('/')}\n" +
                (0 until (events?.length() ?: 0)).joinToString("") { "  ${events!!.getString(it)}\n" }
        }
        val hash = sha256(content)
        if (state.bundles.optJSONObject(key)?.optString("hash") != hash) {
            write("录音/$day/$day 目录.txt", content, now)
            state.bundles.put(key, JSONObject().put("hash", hash)); state.save()
        }
    }

    private suspend fun write(path: String, content: String, now: Long) {
        texts().text(path, content)
        state.account(content.toByteArray().size.toLong(), now)
    }

    private fun length(millis: Long) = "%02d:%02d".format(millis / 60_000, millis / 1000 % 60)

    private companion object {
        val UNFINISHED = setOf("Pending", "Running", "Failed")
        const val DAY = 86_400_000L
        const val TITLE_WAIT = 2 * 3_600_000L
        const val RETRY = 10 * 60_000L
        const val SPARE = 50L * 1024 * 1024
        const val TITLE = 20
    }
}
