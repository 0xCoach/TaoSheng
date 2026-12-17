package app.resound.importer

import app.resound.data.TranscriptLineEntity
import app.resound.digest.LlmReply
import app.resound.digest.snapshot
import app.resound.marks.MarkRow
import app.resound.skills.SKILL_ZONE
import app.resound.skills.Skill
import app.resound.topic.MemoryTopicCheckpoints
import app.resound.topic.TopicCheckpointStore
import app.resound.topic.TopicGenerator
import app.resound.topic.TopicOutput
import app.resound.topic.core.*
import app.resound.topic.output
import kotlinx.datetime.TimeZone
import org.json.JSONArray

/** 文件只提供来源快照和独立检查点。分块、提取、编排与专题走同一个处理器。 */
internal class ImportSummary(
    template: (ImportKind) -> Pair<Skill, String>,
    request: suspend (String, String) -> LlmReply,
    private val now: () -> Long = System::currentTimeMillis,
    private val callName: suspend (Long) -> String? = { null },
    val checkpoints: TopicCheckpointStore = MemoryTopicCheckpoints(),
    hotwords: () -> List<String> = { emptyList() },
    userRules: () -> String = { "" },
    marks: (suspend (Long, Long) -> List<MarkRow>)? = null,
) {
    private val createGenerator = { mode: NotesMode ->
        TopicGenerator({ error("文件不生成口播稿") }, template, request, hotwords, now,
            marks = marks, userRules = userRules, mode = mode)
    }

    suspend fun generate(record: ImportRecordRow, lines: List<TranscriptLineEntity>, unseparated: Set<Long> = emptySet()): TopicOutput? {
        if (lines.none { it.text.isNotBlank() }) return null
        val party = if (record.kind == ImportKind.Call.name) callName(record.id) ?: CallNamePolicy.prompt(
            CallFileNames.parse(record.fileName, null, null, null, TimeZone.of(SKILL_ZONE(record.startAt).id)).name) else null
        // 转写时间戳偶有越界。原话按来源已圈定，半开区间必须包住最后一句的起点。
        val start = minOf(record.startAt, lines.first().startAt)
        val end = maxOf(record.endAt, lines.maxOf { maxOf(it.endAt, it.startAt + 1) })
        val group = TopicGroup(TopicRow(record.id, record.kind, party, "Ended", record.startAt, revision = record.revision),
            listOf(TopicSpanRow(topicId = record.id, startAt = start, endAt = end)), emptyList())
        val compact = end - start <= TopicBlocks.MILLIS && lines.sumOf { it.text.length } < SHORT_CHARS &&
            lines.sumOf { it.text.length + TopicProcessingRules.LINE_OVERHEAD } <= TopicNotes.READ_CHARS
        val generator = createGenerator(if (compact) NotesMode.ShortFile else NotesMode.File)
        val marks = if (record.startEstimated) emptyMap() else TopicBlocks.timeline(group, now()).associate {
            it.index to generator.marks(it).filter { mark -> mark.topicMarkId == null }
        }
        // 网络恢复、进程恢复和手动重试都只打开失败块。块内已校验的回答也保留。
        checkpoints.read(record.id)?.let { old ->
            checkpoints.write(record.id, old.copy(revision = record.revision, generationStartedAt = null,
                progress = old.progress.copy(lastProgressAt = now(), error = null),
                blocks = old.blocks.mapValues { (_, b) ->
                    if (b.state == TopicBlockState.Failed) b.copy(state = TopicBlockState.Waiting, error = null) else b
                }))
        }
        val run = generator.processor(record.id, checkpoints, now).run(group, lines.map { it.snapshot() },
            emptyList(), { false }, true, { "" }, { marks[it.index].orEmpty() }, unseparated)
        val parsed = requireNotNull(run.summary?.event)
        if (run.results.none { it.extract?.let { e ->
                e.sections.isNotEmpty() || e.decisions.isNotEmpty() || e.actions.isNotEmpty()
            } == true }) return null
        val result = run.output(group, now)
        val title = if (party == null || party in parsed.title) parsed.title else "和${party}通话 · ${parsed.title}"
        val people = if (party == null || party == "对方") parsed.people else
            (parsed.people.filterNot { it == "对方" } + party).distinct()
        return result.copy(event = result.event.copy(title = title, peopleJson = JSONArray(people).toString()),
            card = requireNotNull(result.card).copy(title = title))
    }

    companion object {
        // 两分钟左右的连续发言已能写清一个主题，少于这个量硬拆两章容易重复。
        const val SHORT_CHARS = 320
    }
}
