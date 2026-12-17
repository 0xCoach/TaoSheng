package app.resound.digest

import app.resound.data.MemoryDao

/** 只等待本来源仍可能补进来的录音段。 */
internal class RoomDigestWindowStore(private val dao: MemoryDao, private val source: Long?) : DigestWindowStore {
    override suspend fun unfinishedSegments(start: Long, end: Long) = dao.unfinishedSegments(start, end, source)
}
