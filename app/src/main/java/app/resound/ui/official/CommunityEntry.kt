package app.resound.ui.official

import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.resound.official.Community
import app.resound.official.OfficialService
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.springClick
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 购买页底部一行普通入口，样式与“有兑换码？去兑换”一致，不用强调色。 */
@Composable
internal fun QuietRow(text: String, open: Boolean? = null, onClick: () -> Unit) {
    val c = Rs.colors
    val turn by animateFloatAsState(if (open == true) 90f else 0f, label = "rowChevron")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).springClick(onClick).padding(vertical = 10.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = RsType.subhead, color = c.textSecondary, modifier = Modifier.weight(1f))
        Text("›", style = RsType.headline, color = c.textTertiary, modifier = Modifier.rotate(turn))
    }
}

/**
 * 内测社群入口：默认折叠成一行，点开才显示公众号二维码。
 * 同一台手机扫不了自己屏幕上的码，所以给“保存二维码”，再去微信扫一扫从相册选。
 */
@Composable
internal fun CommunityEntry(community: Community, service: OfficialService) {
    val c = Rs.colors
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    // 每次进页面都从配置的默认状态开始，不记住上次点开过
    var open by remember(community) { mutableStateOf(!community.collapsed) }
    var bytes by remember(community.imagePath) { mutableStateOf(community.imagePath?.let { AssetCache.memory(it) }) }
    var failed by remember(community.imagePath) { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    // 进页面就在后台取（先读本地缓存），点开时通常已经好了
    LaunchedEffect(community.imagePath, attempt) {
        val path = community.imagePath ?: return@LaunchedEffect
        if (bytes != null) return@LaunchedEffect
        failed = false
        bytes = try { AssetCache.get(context, path) { service.asset(path) } }
            catch (e: CancellationException) { throw e } catch (_: Exception) { failed = true; null }
    }
    val image = remember(bytes) { bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }

    Column {
        QuietRow(community.rowTitle, open) { open = !open }
        AnimatedVisibility(open) {
            Column(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (community.body.isNotBlank()) Text(community.body, style = RsType.body, color = c.text, textAlign = TextAlign.Center)
                if (community.imagePath != null) {
                    Box(Modifier.padding(top = 12.dp).size(184.dp).clip(RoundedCornerShape(14.dp)).background(Color.White),
                        contentAlignment = Alignment.Center) {
                        when {
                            image != null -> Image(image, contentDescription = "公众号二维码", modifier = Modifier.fillMaxSize().padding(8.dp))
                            failed -> Text("二维码没加载出来，点这里重试", style = RsType.caption, color = Color(0xFF666666), textAlign = TextAlign.Center,
                                modifier = Modifier.padding(16.dp).springClick { failed = false; attempt++ })
                            else -> Text("加载中…", style = RsType.caption, color = Color(0xFF999999))
                        }
                    }
                }
                Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    bytes?.let { data -> Pill("保存二维码", false) {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { saveToGallery(context, data, community.accountName) }
                            Toast.makeText(context, if (ok) "已保存到相册" else "没保存成功，可以截屏代替", Toast.LENGTH_SHORT).show()
                        }
                    } }
                    if (community.keyword.isNotBlank()) Pill("复制「${community.keyword}」", false) {
                        clipboard.setText(AnnotatedString(community.keyword))
                        Toast.makeText(context, "已复制，关注后发给公众号", Toast.LENGTH_SHORT).show()
                    }
                    Pill("打开微信", false) { openWeChat(context) }
                }
                if (community.scanHint.isNotBlank())
                    Text(community.scanHint, style = RsType.caption, color = c.textTertiary, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 10.dp))
                if (community.accountName.isNotBlank())
                    Text("复制公众号名称", style = RsType.caption, color = c.accent, modifier = Modifier.padding(top = 4.dp).springClick {
                        clipboard.setText(AnnotatedString(community.accountName))
                        Toast.makeText(context, "已复制「${community.accountName}」，可在微信里搜索", Toast.LENGTH_SHORT).show()
                    }.padding(6.dp))
            }
        }
    }
}

/**
 * 官方图片缓存：资源编号是内容哈希，同号即同图，存下来就不用再下载。
 * 内存一份（本次运行），磁盘一份（cacheDir/official-assets，系统空间紧张时可清）。
 */
internal object AssetCache {
    private val mem = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    private fun key(path: String) = path.substringAfterLast('/')
    fun memory(path: String): ByteArray? = mem[key(path)]
    suspend fun get(context: Context, path: String, fetch: suspend () -> ByteArray): ByteArray {
        val k = key(path)
        mem[k]?.let { return it }
        val file = java.io.File(context.cacheDir, "official-assets/$k")
        withContext(Dispatchers.IO) { file.takeIf { it.isFile && it.length() > 0 }?.readBytes() }?.let { mem[k] = it; return it }
        val data = fetch()
        mem[k] = data
        withContext(Dispatchers.IO) {
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = java.io.File(file.parentFile, "$k.tmp")
                tmp.writeBytes(data); tmp.renameTo(file)
            }
        }
        return data
    }
}

private fun openWeChat(context: Context) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("weixin://")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "没有找到微信", Toast.LENGTH_SHORT).show()
    }
}

/** 存进相册“图片/涛声”，按文件头判断格式；失败返回 false */
internal fun saveToGallery(context: Context, data: ByteArray, name: String): Boolean {
    val (mime, ext) = imageType(data) ?: return false
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "${name.ifBlank { "二维码" }}-${System.currentTimeMillis()}.$ext")
        put(MediaStore.Images.Media.MIME_TYPE, mime)
        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/涛声")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
    return try {
        resolver.openOutputStream(uri)?.use { it.write(data) } ?: error("无法写入")
        resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        true
    } catch (_: Exception) {
        resolver.delete(uri, null, null); false
    }
}

/** 只认 PNG、JPEG、WebP 的文件头 */
internal fun imageType(data: ByteArray): Pair<String, String>? = when {
    data.size > 8 && data[0] == 0x89.toByte() && data[1] == 'P'.code.toByte() && data[2] == 'N'.code.toByte() -> "image/png" to "png"
    data.size > 3 && data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte() && data[2] == 0xFF.toByte() -> "image/jpeg" to "jpg"
    data.size > 12 && String(data, 0, 4, Charsets.US_ASCII) == "RIFF" && String(data, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp" to "webp"
    else -> null
}
