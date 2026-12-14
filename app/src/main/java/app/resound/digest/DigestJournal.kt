package app.resound.digest

import android.content.SharedPreferences
import app.resound.data.MemoryDao
import app.resound.data.PendingDigest
import app.resound.diagnostics.FailureNotes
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

    fun start(batch: String, lines: String, consent: String?) {
        check(prefs.edit().putString("inflight", batch).putString("inflight-lines", lines)
            .putLong("inflight-at", now()).putString("inflight-consent", consent).commit())
    }

    fun clearActive(splitFirstLine: Long? = null) {
        val editor = prefs.edit()
        // 部分输出超时后，用同一次提交把原批凭据换成拆批标记，重启也不重发原批。
        if (splitFirstLine != null) {
            val batch = checkNotNull(prefs.getString("inflight", null))
            editor.putLong("split-$batch", splitFirstLine)
        }
        check(editor.remove("inflight").remove("inflight-lines").remove("inflight-consent").remove("inflight-at").commit())
    }

    /** 同一次 commit 把旧全局凭据转成按批保护。重启不会漏掉或覆盖上一批。 */
    fun parkActive() {
        val batch = prefs.getString("inflight", null) ?: return
        val consent = prefs.getString("inflight-consent", "").orEmpty()
        val lines = prefs.getString("inflight-lines", "").orEmpty()
        val started = prefs.getLong("inflight-at", now())
        check(prefs.edit().putString("held/$batch/$started/$consent", lines)
            .remove("inflight").remove("inflight-lines").remove("inflight-consent").remove("inflight-at").commit())
    }

    data class Holds(val protected: Set<Long>, val retries: List<List<Long>>, val recent: Set<Long>)

    suspend fun holds(consent: String?): Holds {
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
            } else if (consent == null || owner == consent) {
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
        const val ACTIVE_WINDOW_MS = 24 * 60 * 60_000L
    }
}
