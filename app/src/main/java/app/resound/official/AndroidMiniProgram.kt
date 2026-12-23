package app.resound.official

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val invalidDeviceNameCharacters = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]")

fun miniProgramDeviceName(): String {
    val manufacturer = Build.MANUFACTURER.orEmpty().trim()
    val model = Build.MODEL.orEmpty().trim()
    val name = if (manufacturer.isEmpty() || model.startsWith("$manufacturer ", ignoreCase = true) ||
        model.equals(manufacturer, ignoreCase = true)) model else "$manufacturer $model"
    return name.replace(invalidDeviceNameCharacters, " ").trim().take(64)
        .trimEnd().trimEnd { it.isHighSurrogate() }.ifBlank { "Android" }
}

suspend fun saveMiniProgramCode(context: Context, code: MiniProgramCode): Boolean = withContext(Dispatchers.IO) {
    val extension = when (code.mime) {
        "image/png" -> "png"
        "image/jpeg" -> "jpg"
        else -> return@withContext false
    }
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "涛声工具箱-${System.currentTimeMillis()}.$extension")
        put(MediaStore.Images.Media.MIME_TYPE, code.mime)
        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/涛声")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val uri = runCatching { resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) }.getOrNull()
        ?: return@withContext false
    runCatching {
        requireNotNull(resolver.openOutputStream(uri)).use { it.write(code.bytes) }
        val published = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
        check(resolver.update(uri, published, null, null) > 0)
    }.onFailure {
        runCatching { resolver.delete(uri, null, null) }
    }.isSuccess
}

fun openWechat(context: Context): Boolean {
    val intent = context.packageManager.getLaunchIntentForPackage("com.tencent.mm") ?: return false
    return runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
}
