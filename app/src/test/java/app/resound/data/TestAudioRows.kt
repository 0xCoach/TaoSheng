package app.resound.data

import kotlinx.coroutines.flow.map

/** 小型合成库的全表对照。生产 DAO 只暴露有范围的录音查询。 */
internal suspend fun TranscribeDao.allAudio() = recordingRange(Long.MIN_VALUE, Long.MAX_VALUE).sortedBy { it.id }
internal fun TranscribeDao.observeSegments() = observeOverlapping(Long.MIN_VALUE, Long.MAX_VALUE).map { rows -> rows.sortedBy { it.id } }

internal fun CaptureDatabase.observedInputRows() = voiceInput().changes().map {
    val ids = readSql("SELECT id FROM transcript_lines WHERE voiceInputJson IS NOT NULL ORDER BY startAt DESC,id DESC") { c ->
        buildList { while (c.step()) add(c.getLong(0)) }
    }
    ids.mapNotNull { voiceprint().line(it) }
}
