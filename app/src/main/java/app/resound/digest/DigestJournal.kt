package app.resound.digest

import android.content.SharedPreferences
import app.resound.data.MemoryDao
import app.resound.data.PendingDigest
import app.resound.diagnostics.FailureNotes
import app.resound.official.BillingTask
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import org.json.JSONException
import org.json.JSONObject

/** WorkManager 重跑同一个任务时仍使用同一份用户授权。 */
internal class DigestRetryConsent(val id: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<DigestRetryConsent>
}

internal class DigestJournal(private val prefs: SharedPreferences, private val dao: MemoryDao, private val now: () -> Long) {
    private fun batchNote(stage: String, batch: String, error: Exception) {
        FailureNotes.record("digest/$stage/${batch.takeLast(12).filter { it in "0123456789abcdef" }}", error)
    }

    /** [official]：发给官方服务的请求带 [task]，重发不会多扣点，结果不明时可以自动重试。 */
    fun start(batch: String, lines: String, consent: String?, task: String, official: Boolean) {
        // 同一批先发给过用户自己的服务，再换官方也不解除保护。
        val safe = official && (prefs.getString("inflight", null) != batch || prefs.getBoolean(OFFICIAL, false))
        check(prefs.edit().putString("inflight", batch).putString("inflight-lines", lines)
            .putString(TASK + task, lines).putBoolean(OFFICIAL, safe)
            .putLong("inflight-at", now()).putString("inflight-consent", consent).commit())
    }

    fun clearActive(splitFirstLine: Long? = null) {
        val editor = prefs.edit()
        // 部分输出超时后，用同一次提交把原批凭据换成拆批标记，重启也不重发原批。
        if (splitFirstLine != null) {
            val batch = checkNotNull(prefs.getString("inflight", null))
            editor.putLong("split-$batch", splitFirstLine)
        }
        check(editor.remove("inflight").remove(OFFICIAL).remove("inflight-lines").remove("inflight-consent").remove("inflight-at").commit())
    }

    /** 同一次 commit 把旧全局凭据转成按批保护。重启不会漏掉或覆盖上一批。 */
    fun parkActive() {
        val batch = prefs.getString("inflight", null) ?: return
        if (prefs.getBoolean(OFFICIAL, false)) return clearActive()
        // 旧版没记发给了谁，不加标记。
        val own = if (prefs.contains(OFFICIAL)) OWN else ""
        val consent = prefs.getString("inflight-consent", "").orEmpty()
        val lines = prefs.getString("inflight-lines", "").orEmpty()
        val started = prefs.getLong("inflight-at", now())
        check(prefs.edit().putString("held/$batch/$started/$consent$own", lines)
            .remove("inflight").remove(OFFICIAL).remove("inflight-lines").remove("inflight-consent").remove("inflight-at").commit())
    }

    /** 发出过、还没整理完的每一批：下次仍按原来的句子、原来的任务编号发，断网、重启都不会变成另一批。 */
    suspend fun tasks(): Map<String, List<Long>> {
        val tasks = mutableMapOf<String, List<Long>>()
        for ((key, value) in prefs.all) {
            if (!key.startsWith(TASK)) continue
            val ids = (value as String).split(',').mapNotNull(String::toLongOrNull)
            val left = dao.refreshLines(ids).filter { it.digestedAt == null }.map { it.id }
            if (left.isEmpty()) finishTask(key.removePrefix(TASK)) else tasks[key.removePrefix(TASK)] = left
        }
        return tasks.toList().sortedBy { it.second.first() }.toMap()
    }

    fun taskOf(lines: List<Long>): String = prefs.all.entries.firstOrNull { (key, value) ->
        key.startsWith(TASK) && (value as String).split(',').mapNotNull(String::toLongOrNull).containsAll(lines)
    }?.key?.removePrefix(TASK) ?: BillingTask.newId()

    /** 拆批后各份接着原任务编号，一次提交换掉，重启后直接从拆好的几份继续。 */
    fun splitTask(task: String, parts: List<List<Long>>): List<String> {
        val ids = parts.indices.map { BillingTask.part(task, it) }
        val editor = prefs.edit().remove(TASK + task)
        ids.zip(parts).forEach { (id, lines) -> editor.putString(TASK + id, lines.joinToString(",")) }
        check(editor.commit())
        return ids
    }

    fun finishTask(task: String) = prefs.edit().remove(TASK + task).apply()

    data class Holds(val protected: Set<Long>, val retries: List<List<Long>>, val recent: Set<Long>)

    /** [release]：接下来走官方服务，旧版扣住的批次自动放行；发给过用户自己服务的仍等用户同意。 */
    suspend fun holds(consent: String?, release: Boolean = false): Holds {
        parkActive()
        val protected = mutableSetOf<Long>()
        val retries = mutableListOf<List<Long>>()
        val recent = mutableSetOf<Long>()
        for ((key, value) in prefs.all) {
            if (!key.startsWith("held/")) continue
            val (_, batch, started, owner) = key.split('/')
            val ids = (value as String).split(',').mapNotNull(String::toLongOrNull)
            val remaining = dao.refreshLines(ids).filter { it.digestedAt == null }
            if (remaining.isEmpty() || dao.pendingDigest(batch) != null) {
                check(prefs.edit().remove(key).commit())
            } else if ((!release || key.endsWith(OWN)) && (consent == null || owner == consent)) {
                remaining.mapTo(protected) { it.id }
                if (now() - started.toLong() in 0 until ACTIVE_WINDOW_MS) remaining.mapTo(recent) { it.id }
            } else retries += remaining.map { it.id }
        }
        return Holds(protected, retries, recent)
    }

    /** 主库存不下时，同步写入本机恢复偏好；备份恢复已有的清理步骤也会清除此处。 */
    suspend fun receive(row: PendingDigest, cachedTokens: Long): Boolean {
        try {
            return dao.rememberDigest(row, cachedTokens)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            batchNote("暂存回复", row.id, e)
            val encoded = JSONObject().put("lines", row.lineIds).put("content", row.content).put("day", row.day)
                .put("prompt", row.promptTokens).put("completion", row.completionTokens)
                .put("revision", row.thingRevision).put("cached", cachedTokens).put("strategy", row.strategy)
            check(prefs.edit().putString("reply/${row.id}", encoded.toString()).commit())
            throw e
        }
    }

    /** 单批仍写不进主库时只跳过该批；其余已收到的回复继续恢复。 */
    suspend fun restore(): Set<Long> {
        val blocked = mutableSetOf<Long>()
        for ((key, value) in prefs.all) {
            if (!key.startsWith("reply/")) continue
            val batch = key.removePrefix("reply/")
            val row: PendingDigest
            val cachedTokens: Long
            try {
                val data = JSONObject(value as String)
                row = PendingDigest(batch, data.getString("lines"), data.getString("content"), data.getString("day"),
                    data.getLong("prompt"), data.getLong("completion"), if (data.isNull("revision")) null else data.getLong("revision"),
                    if (data.isNull("strategy")) null else data.getString("strategy"))
                cachedTokens = data.getLong("cached")
            } catch (e: JSONException) {
                // 在途凭据独立保存。损坏的副本按未知结果处理，不能拖住其余副本。
                batchNote("读取暂存", batch, e)
                check(prefs.edit().remove(key).commit())
                continue
            }
            try {
                if (dao.refreshLines(row.ids()).any { it.digestedAt == null })
                    dao.rememberDigest(row, cachedTokens)
                check(prefs.edit().remove(key).commit())
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                batchNote("恢复暂存", batch, e)
                blocked += row.ids()
            }
        }
        return blocked
    }
    private companion object {
        const val TASK = "task/"
        const val OFFICIAL = "inflight-official"
        const val OWN = "/own"
        const val ACTIVE_WINDOW_MS = 24 * 60 * 60_000L
    }
}
