package app.resound.topic

import app.resound.data.RecordingOrigin

/** 多选事件可以明确选择多个来源。用两端带逗号的整数集合，避免 1 命中 11。 */
object TopicSources {
    const val PHONE = ",0,"
    fun encode(ids: Collection<Long>) = ids.distinct().sorted().joinToString(",", ",", ",")
    fun includes(sources: String, id: Long?) = ",${id ?: 0}," in sources
    fun intersect(a: String, b: String) = a.split(',').any { it.isNotEmpty() && ",$it," in b }

    internal const val MATCH = "instr(t.sources, ',' || COALESCE(${RecordingOrigin.ID},0) || ',') > 0"

    // 旧专题保留手机与当时范围内的导入（包括尚未转写的段），不再吸收日后新导入的文件。
    // 升级和旧日卷恢复共用。只在旧库执行，不触碰事件、原话、状态与版本。
    const val KEEP_EXISTING = """UPDATE topics SET sources=',0,' || COALESCE((
        SELECT group_concat(DISTINCT origin) || ',' FROM (
        SELECT ${RecordingOrigin.ID} AS origin FROM topic_spans ts
        CROSS JOIN segments s INDEXED BY index_segments_startAt
        WHERE ts.topicId=topics.id AND ${RecordingOrigin.ID} IS NOT NULL
        AND s.startAt>=ts.startAt-COALESCE((SELECT duration FROM history_bounds WHERE source='segments'),1e25)
        AND s.startAt<COALESCE(ts.endAt,9223372036854775807) AND s.endAt>ts.startAt
        UNION ALL
        SELECT ${RecordingOrigin.ID} FROM topic_spans ts CROSS JOIN transcript_lines l INDEXED BY index_transcript_lines_startAt
        CROSS JOIN segments s ON s.id=l.segmentId WHERE ts.topicId=topics.id
        AND l.startAt>=ts.startAt AND l.startAt<COALESCE(ts.endAt,9223372036854775807)
        AND ${RecordingOrigin.ID} IS NOT NULL)
    ), '') WHERE sources=''"""
}
