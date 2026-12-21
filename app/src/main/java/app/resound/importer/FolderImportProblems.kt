package app.resound.importer

import android.content.Context

/** 卡 210：文件夹录音点“转写”失败的原因分类与诊断（进问题记录，最近 30 条） */
internal object FolderImportProblems {
    fun reason(e: Exception): String = when (e) {
        is java.io.FileNotFoundException -> if (denied(e)) "手机不允许读取这个录音" else "原文件不在了"
        is SecurityException -> "文件夹需要重新授权"
        is ImportFailure -> e.message ?: "导入失败，可以重试"
        is java.io.IOException -> e.message?.takeIf { it in OWN } ?: "读取失败，可以重试"
        else -> "导入失败，可以重试"
    }

    /** 文件在但打不开时，系统同样抛 FileNotFoundException，只能从系统错误码区分 */
    private fun denied(e: Exception) = listOf("EACCES", "EPERM", "Permission denied").any { e.message.orEmpty().contains(it) }

    /** 涛声自己的副本写不进去 */
    fun storage(e: java.io.IOException): String =
        if (listOf("ENOSPC", "No space left").any { e.message.orEmpty().contains(it) }) "手机空间不足，清理后再试"
        else "涛声没能保存这个录音，可以重试"

    /** 涛声自己写的说明；系统异常文字可能带路径和文件名（含姓名、号码），一律不记 */
    private val OWN = setOf("无法读取文件夹", "文件夹尚未加载完成，请稍后重试", "无法读取录音", "文件仍在写入，稍后重试",
        "文件已不存在", "这个文件里没找到声音", "暂不支持这种格式")

    /** 只记扩展名、原因、异常类别和涛声自己的说明 */
    @Synchronized fun record(context: Context, extension: String, reason: String, e: Exception) {
        runCatching {
            val prefs = context.getSharedPreferences("folder-import-problems", Context.MODE_PRIVATE)
            val lines = prefs.getString("lines", "").orEmpty().lines().filter { it.isNotBlank() }
            val detail = e.message?.takeIf { it in OWN }
            val line = "${System.currentTimeMillis()} ext=${extension.lowercase().take(8)} reason=$reason error=${e.javaClass.simpleName}" + (e.cause?.let { " cause=${it.javaClass.simpleName}" } ?: "") + (detail?.let { " detail=$it" } ?: "")
            prefs.edit().putString("lines", (lines + line).takeLast(30).joinToString("\n")).commit()
        }
    }

    /** 卡 342：选文件夹这一步读不了时给用户看的话；系统异常文字可能带路径，不直接显示 */
    fun folderReason(e: Throwable): String = when {
        e.message == AndroidFolderImports.PERMISSION_ERROR || e is SecurityException -> "手机不允许读取这个文件夹，换一个试试"
        e.message in OWN -> e.message!!
        else -> "读不了这个文件夹，换一个试试"
    }

    /** 选文件夹失败或选到空文件夹：只记文件来自哪个系统组件、是不是内部存储，不记文件夹名 */
    @Synchronized fun recordFolder(context: Context, tree: android.net.Uri, e: Exception?) {
        runCatching {
            val prefs = context.getSharedPreferences("folder-import-problems", Context.MODE_PRIVATE)
            val lines = prefs.getString("lines", "").orEmpty().lines().filter { it.isNotBlank() }
            val internal = runCatching { android.provider.DocumentsContract.getTreeDocumentId(tree).startsWith("primary:") }.getOrDefault(false)
            val line = "${System.currentTimeMillis()} folder from=${tree.authority} internal=$internal " +
                if (e == null) "result=empty" else "reason=${folderReason(e)} error=${e.javaClass.simpleName}" + (e.cause?.let { " cause=${it.javaClass.simpleName}" } ?: "")
            prefs.edit().putString("lines", (lines + line).takeLast(30).joinToString("\n")).commit()
        }
    }

    fun dump(context: Context): String = context.getSharedPreferences("folder-import-problems", Context.MODE_PRIVATE)
        .getString("lines", "").orEmpty().ifBlank { "无" }
}
