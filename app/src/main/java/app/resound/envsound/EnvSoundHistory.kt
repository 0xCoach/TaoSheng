package app.resound.envsound

import android.content.SharedPreferences
import app.resound.data.CaptureDatabase
import app.resound.data.writeTransaction
import kotlinx.coroutines.delay
import org.json.JSONException
import org.json.JSONObject

internal class EnvSoundHistory(
    private val db: CaptureDatabase,
    private val progress: SharedPreferences,
    private val settings: () -> EnvSoundSettings,
    private val batchSize: Int = 64,
    private val betweenBatches: suspend () -> Unit = { delay(150) },
) {
    suspend fun run() {
        if (progress.getBoolean(DONE, false)) return
        val dao = db.envSound()
        val through = if (progress.contains(THROUGH)) progress.getLong(THROUGH, 0L) else {
            val last = dao.lastSegmentId() ?: 0L
            check(progress.edit().apply { putLong(THROUGH, last) }.commit())
            last
        }
        var after = progress.getLong(AFTER, Long.MIN_VALUE)
        while (after < through) {
            val batch = dao.historyBatch(after, through, batchSize)
            if (batch.isEmpty()) break
            val config = settings()
            val changes = batch.mapNotNull { original ->
                compactEnvHistoryRow(original, config)?.let { original.segmentId to (original to it) }
            }.toMap()
            if (changes.isNotEmpty()) db.writeTransaction {
                val replacements = dao.historyRows(changes.keys.toList()).mapNotNull { current ->
                    val (original, updated) = changes.getValue(current.segmentId)
                    // 以事务内读到的行保留刚发生的找回和纠错。
                    if (current.scores != original.scores) null
                    else current.copy(scores = updated.scores, tags = updated.tags, sounds = updated.sounds)
                }
                if (replacements.isNotEmpty()) {
                    // 成批移出并写回，SQLite 才能合并稀疏页，让新写入复用空页。
                    dao.deleteHistoryRows(replacements.map { it.segmentId })
                    dao.insertHistoryRows(replacements)
                }
            }
            // 先提交数据库。若进程在写断点前退出，本批用压缩后分数重算仍得到相同结果。
            after = batch.last().segmentId
            check(progress.edit().apply { putLong(AFTER, after) }.commit())
            if (after < through) betweenBatches()
        }
        check(progress.edit().apply { putBoolean(DONE, true); remove(AFTER); remove(THROUGH) }.commit())
    }

    companion object {
        const val PREFS = "env-sound-history-284"
        const val DONE = "done"
        private const val AFTER = "after"
        private const val THROUGH = "through"
    }
}

internal fun compactEnvHistoryRow(row: EnvSoundRow, settings: EnvSoundSettings): EnvSoundRow? {
    val whole = try { JSONObject(row.scores) } catch (_: JSONException) { return null }
    val gap = whole.optJSONObject("_gap075")
    val gapScores = gap?.optJSONObject("scores")
    val labels = if (gap?.optString("status") == "ready" && gapScores != null) {
        val scores = gapScores.keys().asSequence().mapNotNull { name ->
            (gapScores.opt(name) as? Number)?.let { name to it.toFloat() }
        }.toMap()
        val media = row.verdict == SegmentVerdict.Media.name
        if (whole.optJSONObject("_tiny")?.optInt("version") == 1) EnvSoundRules.tinyLabels(scores, settings, media)
        else EnvSoundRules.labels(scores, settings, media)
    } else null
    compactScores(whole)
    if (gapScores != null) compactScores(gapScores)
    return row.copy(scores = whole.toString(), tags = labels?.tags?.encoded() ?: row.tags,
        sounds = labels?.sounds?.encoded() ?: row.sounds).takeUnless { it == row }
}

private fun compactScores(json: JSONObject) {
    for (name in json.keys().asSequence().toList()) {
        val value = json.opt(name) as? Number ?: continue
        val score = compactEnvScore(value.toFloat())
        if (score == null) json.remove(name) else json.put(name, score)
    }
}
