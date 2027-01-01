package app.resound.push

import org.json.JSONObject

/** 只有明确超长才分篇。每次请求前保存位置，回复不明时按稳定标题核对，进度不保存正文。 */
internal class ImaNoteParts(
    private val titlePrefix: String,
    private val hash: String,
    saved: JSONObject?,
    private val find: (String) -> String?,
    private val create: (String) -> String,
    private val save: (JSONObject) -> Unit,
) {
    private val progress = saved ?: JSONObject().put("hash", hash)

    fun send(content: String): String {
        if (content.isBlank() || progress.optBoolean("rejected")) throw PushFailure(IMA_TOO_LARGE)
        val base = titlePrefix.take(52).dropLastWhile { it.isHighSurrogate() }
        var offset = progress.optInt("offset")
        var limit = progress.optInt("limit", minOf(8192, maxOf(1, content.length / 2)))
        if (offset !in 0..content.length || limit !in 1..8192 || offset > 0 && progress.optString("first").isBlank())
            throw PushFailure("ima 分篇进度异常，请检查已推送的笔记")
        while (offset < content.length) {
            val number = progress.optInt("count") + 1
            val title = "$base · 第${number}篇 · ${hash.take(10)}"
            val end = imaPartEnd(content, offset, limit)
            val existing = if (progress.optBoolean("writing")) find(title) else null
            progress.put("writing", true).put("limit", limit)
            save(progress)
            val id = try {
                existing ?: create("# $title\n\n" + content.substring(offset, end))
            } catch (e: PushFailure) {
                if (e.message != IMA_TOO_LARGE) throw e
                progress.remove("writing")
                if (end - offset <= 128) {
                    progress.put("rejected", true)
                    save(progress)
                    throw e
                }
                limit = (end - offset) / 2
                continue
            }
            if (number == 1) progress.put("first", id)
            offset = end
            progress.put("offset", offset).put("count", number).remove("writing")
            save(progress)
        }
        return progress.getString("first")
    }
}

internal const val IMA_TOO_LARGE = "ima 笔记内容超过限制"

/** 优先在段落边界切分，长行不能把一个 Unicode 字符拆成两半。 */
private fun imaPartEnd(text: String, start: Int, limit: Int): Int {
    val end = minOf(text.length, start + limit)
    if (end == text.length) return end
    for (i in end - 1 downTo start + limit / 2) if (text[i] == '\n') return i + 1
    return if (text[end].isLowSurrogate()) (if (end == start + 1) end + 1 else end - 1) else end
}
