package app.resound.push

import app.resound.skills.storedCard
import app.resound.importer.notesFor
import app.resound.importer.withNotes

import androidx.room.*
import app.resound.data.*
import app.resound.skills.SkillCardRow
import java.time.*
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toJavaLocalDate

internal data class PushSnapshot(
    val events: List<MemoryEventEntity> = emptyList(), val items: List<MemoryItemEntity> = emptyList(),
    val cards: List<SkillCardRow> = emptyList(), val reviews: List<ReviewEntity> = emptyList(),
    val lines: List<TranscriptLineEntity> = emptyList(), val repeats: Map<Long, Int> = emptyMap(),
    val startDate: LocalDate? = null,
    val lineOrigins: Map<Long, Long?> = emptyMap(),
    val lineMarks: List<app.resound.marks.LineMark> = emptyList(),
) {
    fun forChannel(kind: PushKind) = if (kind in folderKinds || lineMarks.isEmpty()) this else copy(lineMarks = emptyList())

    fun documentEvents(s: PushSubscription) = events.filter { RecordKind.Timeline in s.records || (RecordKind.Starred in s.records && it.starred) }

    suspend fun select(s: PushSubscription, since: LocalDate?, today: LocalDate, zone: ZoneId): PushSnapshot {
        val lower = PushRecordRules.lower(s, since?.toKotlinLocalDate(), today.toKotlinLocalDate())?.toJavaLocalDate()
        fun included(at: Long) = lower == null || day(at, zone) >= lower
        val allowed = events.filter { PushRecordRules.event(it.deleted, it.scene, s.excludeMedia) }
        val origins = if (lineOrigins.isNotEmpty()) lineOrigins else lines.associate { it.id to it.eventId }
        val ids = allowed.map { it.id }.toSet()
        val visible = allowed.filter { included(it.startAt) }.filter { e -> localRecord("event", e.id) {
            org.json.JSONArray(e.pointsJson).strings(); org.json.JSONArray(e.peopleJson).strings(); true
        } == true }
        val starredIds = visible.filter { it.starred && RecordKind.Starred in s.records }.map { it.id }.toSet()
        val selectedItems = items.filter { !it.deleted && (it.eventId == null || it.eventId in ids) && it.mergedInto == null && it.status != "Ignored" && included(it.createdAt) }.filter {
            PushRecordRules.item(s, it.category, it.eventId in starredIds)
        }
        // 保留可见事件作来源/场景元数据，渲染与 delta 时再按 Timeline/Starred 选择。
        val visibleLines = if (s.lines == LinesMode.Off) emptyList() else lines.filter {
            included(it.startAt) && (it.eventId == null || it.eventId in ids) &&
                PushRecordRules.line(s.lines, it.speakerName, it.text)
        }
        val visibleIds = if (lineMarks.isEmpty()) emptySet() else visibleLines.mapTo(hashSetOf()) { it.id }
        return PushSnapshot(visible, selectedItems,
            if (if (s.legacyTiming) s.summaries else s.skillCards) cards.filter { c ->
                c.deletedAt == null && included(c.at) && localRecord("card", c.id) {
                    org.json.JSONArray(c.evidenceJson).strings().mapNotNull(String::toLongOrNull).all { id -> origins.containsKey(id) && (origins[id] == null ||
                        origins[id] in ids) }.also { if (it) c.storedCard() }
                } == true
            } else emptyList(),
            reviews.filter { r -> (if (s.legacyTiming) s.summaries else if (r.type == "daily") s.dailyReview else s.weeklyReview) &&
                localRecord("review", r.id) {
                (lower == null || LocalDate.parse(r.endDate) >= lower).also { if (it) { LocalDate.parse(r.startDate); org.json.JSONArray(r.sectionsJson).objects() } }
            } == true },
            visibleLines, repeats, lower, origins, lineMarks.filter { it.lineId in visibleIds })
    }
}
/** 文件夹完整核对的目录只问哪天有原话。同一天、同一件事留一句作代表，正文等生成那天的文件时再读。 */
internal fun PushSnapshot.linesForCatalog(s: PushSubscription, zones: app.resound.platform.ZoneHistory, zone: ZoneId) = copy(
    lines = lines.filter { PushRecordRules.line(s.lines, it.speakerName, it.text) }
        .distinctBy { Triple(zones.documentDate(it.startAt), day(it.startAt, zone), it.eventId) })

/** 日期窗口会因跨日事件、同一事项的多个日期而重叠。按原 DAO 排序去重。 */
internal fun mergePublicationDays(parts: List<PushSnapshot>) = PushSnapshot(
    events=parts.flatMap { it.events }.distinctBy { it.id }.sortedWith(compareBy({it.startAt},{it.id})),
    items=parts.flatMap { it.items }.distinctBy { it.id }.sortedWith(compareBy({it.createdAt},{it.id})),
    cards=parts.flatMap { it.cards }.distinctBy { it.id }.sortedWith(compareBy({it.at},{it.id})),
    reviews=parts.flatMap { it.reviews }.distinctBy { it.id }.sortedWith(compareBy({it.startDate},{it.id})),
    lines=parts.flatMap { it.lines }.distinctBy { it.id }.sortedWith(compareBy({it.startAt},{it.id})),
    lineMarks=parts.flatMap { it.lineMarks }.distinctBy { it.id }.sortedWith(compareBy({ it.at }, { it.id })),
    repeats=parts.flatMap { it.repeats.entries }.associate { it.key to it.value },
    lineOrigins=parts.flatMap { it.lineOrigins.entries }.associate { it.key to it.value },
)

internal fun app.resound.platform.ZoneHistory.documentDate(at: Long) = day(at, ZoneId.of(zoneAt(at).id))

internal fun day(at: Long, zone: ZoneId) = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()

internal suspend fun PushDao.snapshot(start: Long, withLines: Boolean, extraOrigins: Set<Long> = emptySet(), archived: LocalDate? = null,
    end: Long = Long.MAX_VALUE): PushSnapshot = transaction {
        val current = if (archived!=null) archivedItems(start,end-1) else if (start == Long.MAX_VALUE) emptyList() else items(start)
        val reminders = if (archived!=null || start == Long.MIN_VALUE) emptyList() else reminderItems()
        val roots = (current + reminders).map { it.mergedInto ?: it.id }.distinct()
        val children = if (start == Long.MIN_VALUE || start == Long.MAX_VALUE) emptyList()
            else roots.chunked(500).flatMap { repeatChildren(it) }
        val rows = (current + reminders + children).distinctBy { it.id }
            .sortedWith(compareBy({ it.createdAt }, { it.id }))
        val repeats = rows.groupingBy { it.mergedInto ?: it.id }.eachCount()
        val cards = if (archived!=null) archivedCards(archived.toEpochDay()) else if (start == Long.MAX_VALUE) emptyList() else cards(start)
        val evidence = extraOrigins.toMutableSet()
        cards.forEach { card ->
            localRecord("card", card.id) {
                org.json.JSONArray(card.evidenceJson).strings().mapNotNullTo(evidence, String::toLongOrNull)
            }
        }
        val origins = evidence.chunked(500).flatMap { lineOrigins(it) }.associate { it.id to it.eventId }
        val lines = if (!withLines) emptyList() else if(archived!=null) archivedLines(start,end) else lines(start)
        val events = if (archived!=null) archivedEvents(start,end) else if (start == Long.MAX_VALUE) reminderEvents() else events(start)
        val known = events.mapTo(hashSetOf()) { it.id }
        val linked = (rows.mapNotNull { it.eventId } + origins.values.filterNotNull() + lines.mapNotNull { it.eventId })
            .distinct().filterNot { it in known }.chunked(500).flatMap { references(it) }
        val reviews = if(archived!=null) archivedReviews(archived.toString()) else when (start) {
            Long.MAX_VALUE -> emptyList()
            Long.MIN_VALUE -> reviews("")
            else -> reviews(day(start, ZoneId.systemDefault()).toString())
        }
        val timeline = (events + linked).sortedWith(compareBy({ it.startAt }, { it.id }))
        val notes = notesFor(timeline.map { it.id })
        val enriched = timeline.map { event ->
            notes[event.id]?.let { event.copy(summary = event.summary.withNotes(it)) } ?: event
        }
        PushSnapshot(enriched, rows, cards, reviews,
            lines, repeats, lineOrigins = origins,
            lineMarks = if (lines.isEmpty()) emptyList() else {
                val last = lines.maxOf { it.endAt }.coerceAtMost(Long.MAX_VALUE - app.resound.marks.MARK_GRACE_MS - 1)
                lineMarks(lines.first().startAt, last + app.resound.marks.MARK_GRACE_MS + 1)
            })
    }

/** 非订阅调用也逐条验证；重复生成文档时由 trace 的记录键去重计数。 */
internal suspend fun PushSnapshot.validated(): PushSnapshot = copy(
    events = events.filter { e -> localRecord("event", e.id) { org.json.JSONArray(e.pointsJson).strings(); org.json.JSONArray(e.peopleJson).strings(); true } == true },
    cards = cards.filter { c -> localRecord("card", c.id) { c.storedCard(); true } == true },
    reviews = reviews.filter { r -> localRecord("review", r.id) { LocalDate.parse(r.startDate); LocalDate.parse(r.endDate); org.json.JSONArray(r.sectionsJson).objects(); true } == true },
)
