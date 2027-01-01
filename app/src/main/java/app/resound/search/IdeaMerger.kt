package app.resound.search

import app.resound.data.*
import app.resound.diagnostics.FailureNotes
import kotlinx.coroutines.ensureActive
import java.lang.ref.WeakReference
import kotlin.coroutines.coroutineContext

/** 只比较当前模型、向量已就绪的独立灵感；早记录为主，原文和出处始终保留。 */
class IdeaMerger(private val db: CaptureDatabase) {
    private data class Key(val id: Long, val row: Long, val updatedAt: Long)
    private data class Idea(val key: Key, val vector: FloatArray)
    private data class Checked(val db: WeakReference<CaptureDatabase>, val model: String, val roots: Set<Key>)

    private val candidates = """FROM memory_items i JOIN memory_events e ON e.id=i.eventId
        JOIN embeddings v ON v.kind='item' AND v.refId=i.id AND v.model=?
        WHERE i.deleted=0 AND e.deleted=0 AND i.category='灵感' AND i.mergedInto IS NULL AND i.noMerge=0 AND i.editedAt IS NULL
        ORDER BY i.createdAt,i.id"""

    private suspend fun keys(model: String) = db.readSql("SELECT i.id,v.rowid,v.updatedAt $candidates", arrayOf(model)) { cursor ->
        buildList { while (cursor.step()) add(Key(cursor.getLong(0), cursor.getLong(1), cursor.getLong(2))) }
    }

    private suspend fun ideas(model: String) = db.readSql("SELECT i.id,v.rowid,v.updatedAt,v.vector,v.dim $candidates", arrayOf(model)) { cursor ->
        buildList {
            while (cursor.step()) {
                val vector = runCatching { Vectors.normalize(Vectors.decode(cursor.getBlob(3), cursor.getLong(4).toInt())) }.onFailure {
                    FailureNotes.record("search/IdeaMerger.kt:decode", it)
                }.getOrNull()
                if (vector != null) add(Idea(Key(cursor.getLong(0), cursor.getLong(1), cursor.getLong(2)), vector))
            }
        }
    }

    // 上次合并后留下的主项两两均低于阈值。历史主项只需与本轮新增的主项比较；
    // 新增项仍按创建顺序与全部早期主项比较，包含晚到但时间更早的录音。
    private suspend fun plan(ideas: List<Idea>, known: Set<Key>): Map<Long, Long> {
        val roots = mutableListOf<Idea>()
        val added = mutableListOf<Idea>()
        val result = mutableMapOf<Long, Long>()
        for (idea in ideas) {
            coroutineContext.ensureActive()
            val fresh = idea.key !in known
            var best: Idea? = null
            var score = Double.NEGATIVE_INFINITY
            for (root in if (fresh) roots else added) {
                val similarity = Vectors.cosine(idea.vector, root.vector)
                if (similarity > score) { score = similarity; best = root }
            }
            if (best != null && score >= THRESHOLD) result[idea.key.id] = best.key.id
            else {
                roots += idea
                if (fresh) added += idea
            }
        }
        return result
    }

    suspend fun merge(model: String) = db.writeTransaction {
        for ((id, target) in plan(ideas(model), emptySet())) db.memory().mergeInto(id, target)
    }

    private fun remaining(ideas: List<Idea>, moves: Map<Long, Long>): Set<Key> =
        ideas.mapNotNullTo(mutableSetOf()) { it.key.takeUnless { key -> key.id in moves } }

    // 首次补算时在写事务外找出互不相似的历史主项。事务内按当前版本复核，
    // 期间新增、改写或尚未合并的项仍参加有序比较。
    private suspend fun knownRoots(model: String): Set<Key> {
        checked?.takeIf { it.db.get() === db && it.model == model }?.let { return it.roots }
        val existing = ideas(model)
        return remaining(existing, plan(existing, emptySet()))
    }

    internal suspend fun commit(model: String, computed: List<Pair<EmbeddingStore.Document, FloatArray>>) {
        if (computed.isEmpty()) return
        val store = EmbeddingStore(db)
        val previous = knownRoots(model)
        val rewritten = computed.mapNotNullTo(mutableSetOf()) { (doc, _) -> doc.id.takeIf { doc.kind == "item" } }
        val known = if (rewritten.isEmpty()) previous else previous.filterNotTo(mutableSetOf()) { it.id in rewritten }
        val roots = db.writeTransaction {
            for ((document, vector) in computed) store.save(document, model, vector)
            val current = keys(model)
            if (current.all { it in known }) return@writeTransaction current.toSet()
            val eligible = ideas(model)
            val moves = plan(eligible, known)
            for ((id, target) in moves) db.memory().mergeInto(id, target)
            remaining(eligible, moves)
        }
        // 仅在提交成功后缓存主项版本，不持有向量或数据库。中断或重启后按完整算法重建一次。
        checked = Checked(WeakReference(db), model, roots)
    }

    companion object {
        // 同模型合成句对出现 0.860014 的不同想法，按卡 040 微调以降低误并。
        const val THRESHOLD = 0.88
        @Volatile private var checked: Checked? = null
    }
}
