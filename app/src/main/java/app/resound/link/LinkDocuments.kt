package app.resound.link

import app.resound.AppGraph
import app.resound.data.*
import app.resound.location.*
import app.resound.platform.HistoricalZones
import app.resound.platform.ZoneHistory
import app.resound.push.*
import app.resound.skills.*
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.io.Writer
import java.time.*
import kotlin.coroutines.coroutineContext

internal fun weekOf(date: LocalDate): WeekSync {
    val start = date.with(DayOfWeek.MONDAY)
    val thursday = start.plusDays(3)
    return WeekSync(thursday.monthValue, (thursday.dayOfMonth - 1) / 7 + 1, start, start.plusDays(6), WeekStage.Waiting)
}

internal data class PackSpec(val kind: String, val from: LocalDate, val to: LocalDate) {
    fun describe() = JSONObject().put("kind", kind).put("from", from.toString()).put("to", to.toString())
        .put("label", if (kind == "library") "专题、每周回顾与待办" else weekOf(from).let { "${it.year}年${it.month}月第${it.index}周" })
}

/** 开放的第一天。固定范围按整周滚动；[earliest] 是最早有记录的一天，更早的不用列。 */
internal fun LinkRange.start(today: LocalDate, earliest: LocalDate?): LocalDate {
    val first = earliest?.coerceAtMost(today)?.with(DayOfWeek.MONDAY)
    val asked = when (span) {
        LinkSpan.All -> first
        LinkSpan.Since -> since?.coerceAtMost(today)
        else -> null
    } ?: today.with(DayOfWeek.MONDAY).minusWeeks((span.weeks ?: LinkSpan.Quarter.weeks!!) - 1L)
    return if (first != null && first > asked) first else asked
}

/** 按下载顺序：整理结果从近到远、专题和待办、原话从近到远。[recorded] 用来跳过很早以前的空周。 */
internal fun packSpecs(today: LocalDate, shares: Set<LinkShare>, start: LocalDate = LinkRange().start(today, null),
                       recorded: (LocalDate) -> Boolean = { true }): List<PackSpec> {
    val weeks = generateSequence(weekOf(today)) { weekOf(it.from.minusWeeks(1)) }.takeWhile { it.to >= start }
        .filterIndexed { i, week -> i < LinkSpan.Quarter.weeks!! || recorded(week.from) }
        .map { maxOf(it.from, start) to it.to }.toList()
    return buildList {
        weeks.forEach { (from, to) -> add(PackSpec("digest", from, to)) }
        add(PackSpec("library", start, weeks.first().second))
        if (LinkShare.Transcript in shares) weeks.forEach { (from, to) -> add(PackSpec("transcript", from, to)) }
    }
}

private val subscription = PushSubscription(records = RecordKind.entries.toSet(), excludeMedia = false, lineContext = false)
private fun String.cleanHeader() = replace("更新: \"${MemoryFolder.UPDATED}\"\n", "")

/** 不把提取项来源原文、未编辑稿和引用原话夹带进整理包。 */
private fun SkillCardRow.digestCard(): SkillCardRow {
    val card = storedCard()
    val fields = card.fields.filterNot { it.type == FieldType.Quotes }
    return copy(fieldsJson = SkillJson.fields(fields).toString(),
        valuesJson = SkillJson.values(card.values.filterKeys { key -> fields.any { it.key == key } }
            .mapValues { it.value.copy(quotes = emptyList()) }).toString(), editedValuesJson = null)
}

internal class LinkDocuments(
    private val db: CaptureDatabase, private val zone: ZoneId, private val now: Long,
    private val shares: Set<LinkShare>, private val zones: ZoneHistory = HistoricalZones.history(),
) {
    private val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    private val folder = MemoryFolder(today, zone, zones)
    private val push = db.push()

    suspend fun write(zip: LinkZip, link: String, spec: PackSpec) = with(zip) {
        val dates = generateSequence(spec.from) { it.plusDays(1) }.takeWhile { it <= spec.to && it <= today }
        if (spec.kind == "digest") for (date in dates) daily(this, date)
        text("manifest.json", spec.describe().put("v", 1).put("link", link).toString())
        when (spec.kind) {
            "digest" -> entry("stats.json") { writer ->
                writer.write("{\"days\":[")
                for (date in dates) {
                    if (date != spec.from) writer.write(",")
                    writer.write(stats(date).toString())
                }
                writer.write("]}")
            }
            "transcript" -> {
                check(LinkShare.Transcript in shares)
                for (date in dates) entry("transcript/$date.md") { transcript(it, date) }
            }
            "library" -> library(this, dates, spec)
            else -> error("未知类型")
        }
    }

    private suspend fun daily(zip: LinkZip, date: LocalDate) {
        val (start, end) = zones.documentBounds(date)
        val selected = push.snapshot(start, false, archived = date, end = end).select(subscription, null, today, zone)
        val data = selected.copy(reviews = selected.reviews.filter { it.type == "daily" },
            items = selected.items.map { it.copy(sourceText = null) }, cards = selected.cards.filterNot { it.skillId == "weekly" }.map { it.digestCard() })
        // 关掉足迹后，事件上的地点也不给
        val (media, events) = data.events.map { if (LinkShare.Places in shares) it else it.copy(place = null) }.filter { zones.documentDate(it.startAt) == date }.partition { it.scene == "媒体" }
        val records = RecordDelta.selectedRecords(data, subscription, events)
        val json = JSONObject().put("date", date.toString())
        for (kind in listOf("event", "item", "review", "card")) {
            json.put(kind + "s", JSONArray(records.filterKeys { it.startsWith("$kind:") }.values.toList()))
        }
        json.put("media", JSONArray(RecordDelta.selectedRecords(PushSnapshot(), subscription, media).values.toList()))
        zip.text("days/$date.json", json.toString())
        zip.entry("days/$date.md") { out ->
            out.write(folder.render(date, data, subscription, events).getValue(MemoryFolder.dailyPath(date)).cleanHeader())
            if (media.isNotEmpty()) {
                val part = folder.sections(date, PushSnapshot(events = media), subscription, media)
                out.write("\n" + part.body.replaceFirst("## 时间线", "## 媒体"))
            }
        }
    }

    private suspend fun transcript(out: Writer, date: LocalDate) {
        val (start, end) = zones.documentBounds(date)
        out.write("# $date · 原话\n")
        var at = start
        var id = -1L
        val clock = app.resound.OutputTime(zone, today) { ZoneId.of(zones.zoneAt(it).id) }
        while (true) {
            coroutineContext.ensureActive()
            val previous = id
            val rows = db.readSql("""SELECT l.startAt,l.id,coalesce(l.speakerName,l.speakerTag,'某人'),l.text
                FROM transcript_lines l CROSS JOIN segments s ON s.id=l.segmentId
                LEFT JOIN memory_events e ON e.id=l.eventId
                WHERE l.startAt>=? AND (l.startAt,l.id)>(?,?) AND l.startAt<? AND s.status='Done'
                AND (l.eventId IS NULL OR e.deleted=0) ORDER BY l.startAt,l.id LIMIT 128""", arrayOf(at, at, id, end)) { c ->
                buildString {
                    while (c.step()) {
                        at = c.getLong(0)
                        id = c.getLong(1)
                        if (zones.documentDate(at) == date && c.getText(3).isNotBlank()) {
                            appendLine("\n### L$id · ${clock.moment(at)} · ${c.getText(2)}")
                            appendLine(c.getText(3))
                        }
                    }
                }
            }
            out.write(rows)
            if (previous == id) break
        }
    }

    private suspend fun library(zip: LinkZip, dates: Sequence<LocalDate>, spec: PackSpec) {
        val from = zones.documentBounds(spec.from).first
        zip.entry("todos.md") { out ->
            out.write("# 未完成待办与约定\n")
            ids("""SELECT i.id FROM memory_items i LEFT JOIN memory_events e ON e.id=i.eventId
                WHERE i.deleted=0 AND i.mergedInto IS NULL AND i.status IN ('Pending','Accepted')
                AND i.category IN ('待办','约定','备忘') AND (i.eventId IS NULL OR e.deleted=0)
                AND coalesce(e.startAt,i.createdAt)>=$from AND i.id>? ORDER BY i.id LIMIT 128""") { id ->
                val item = db.memory().itemIncludingDeleted(id)?.takeUnless { it.deleted } ?: return@ids
                val data = PushSnapshot(items = listOf(item), events = listOfNotNull(item.eventId?.let { db.memory().event(it) }))
                folder.categoryRows(data, subscription).forEach { out.write(it.body + "\n") }
            }
        }
        zip.entry("topics.md") { out ->
            out.write("# 专题\n")
            val source = AdditionalPushSources(db)
            ids("SELECT id FROM topics WHERE createdAt>=$from AND id>? ORDER BY id LIMIT 128") { id ->
                val topic = source.topic(id.toString(), zones) { it.digestCard() } ?: return@ids
                out.write("\n## ${topic.getString("title")}\n${topic.getString("body")}\n")
            }
        }
        zip.entry("weekly.md") { out ->
            for (date in dates) {
                val reviews = push.archivedReviews(date.toString()).filter { it.type != "daily" }
                for (row in push.archivedCards(date.toEpochDay()).filter { it.skillId == "weekly" }) {
                    out.write(SkillCardPush.body(row.digestCard().card()) + "\n")
                }
                folder.weekly(reviews).values.forEach { out.write(it.cleanHeader() + "\n") }
            }
        }
    }

    private suspend fun ids(sql: String, action: suspend (Long) -> Unit) {
        var last = -1L
        while (true) {
            val page = db.readSql(sql, arrayOf(last)) { c -> buildList { while (c.step()) add(c.getLong(0)) } }
            if (page.isEmpty()) return
            for (id in page) action(id)
            last = page.last()
        }
    }

    private suspend fun stats(date: LocalDate): JSONObject {
        val (start, end) = zones.documentBounds(date)
        val result = JSONObject().put("date", date.toString())
        val scenes = JSONObject()
        val events = push.archivedEvents(start, end).filterNot { it.deleted || it.scene == "媒体" }
        for ((scene, group) in events.groupBy { it.scene }) {
            var duration = 0L
            var previous = start
            val spans = JSONArray()
            for (event in group) {
                val a = maxOf(start, event.startAt)
                val b = minOf(end, event.endAt)
                if (a >= b) continue
                duration += (b - maxOf(previous, a)).coerceAtLeast(0)
                previous = maxOf(previous, b)
                spans.put(JSONObject().put("start", zones.iso(a)).put("end", zones.iso(b)))
            }
            scenes.put(scene, JSONObject().put("minutes", duration / 60000).put("spans", spans))
        }
        result.put("scenes", scenes)
        if (LinkShare.Sleep in shares) readSleepPublication(date, zones, false)?.summary?.let { sleep ->
            sleep.times?.let { times ->
                result.put("sleep", JSONObject().put("onset", zones.iso(times.onset)).put("wake", zones.iso(times.wake))
                    .put("sleepMillis", sleep.sleepMillis))
            }
        }
        if (LinkShare.ScreenTime in shares) loadScreenTimeReport(date, now, zone, AppGraph.screenTimeReader)?.let { report ->
            result.put("screenTime", JSONObject().put("totalMinutes", report.totalMinutes).put("apps", JSONArray(
                report.apps.map { JSONObject().put("name", it.name).put("package", it.pkg).put("minutes", it.minutes) })))
        }
        if (LinkShare.Places in shares) {
            val repo = AppGraph.location
            val points = repo.day(date).first()
            val names = Track.day(points).stays.associate { Places.cell(it.lat, it.lng) to repo.places.cached(it.lat, it.lng) }
            val report = FootprintReports.render(date, zone, points, minOf(now, end),
                { a, b -> names[Places.cell(a, b)]?.home == true }, { a, b -> names[Places.cell(a, b)] })
            result.put("places", report?.json?.optJSONArray("stays") ?: JSONArray())
        }
        return result
    }
}
