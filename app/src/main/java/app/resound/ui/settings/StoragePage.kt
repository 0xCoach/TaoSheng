package app.resound.ui.settings

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.AppGraph
import app.resound.storage.*
import app.resound.transcribe.AndroidTranscribeSettings
import app.resound.transcribe.local.LocalBackend
import app.resound.transcribe.TranscribeSource
import app.resound.transcribe.local.LocalEngine
import app.resound.transcribe.local.LocalModels
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class StorageSheet { Cache, Audio, Models, Records, Safety }

/** 卡 376：看占了多少、各是什么、哪些能删。清缓存只动可重新生成的文件 */
@Composable
fun StoragePage(bottomPadding: Dp) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val storage = remember {
        val started = System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime())
        StorageUsage(StorageRoots(context.applicationContext), started)
    }
    var round by remember { mutableIntStateOf(0) }
    var report by remember { mutableStateOf<StorageReport?>(null) }
    var failed by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf<StorageSheet?>(null) }
    var busy by remember { mutableStateOf(false) }
    // 重新统计时保留上次的数字，不闪回“正在统计”
    LaunchedEffect(round) {
        try { report = storage.measure(); failed = false }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { app.resound.diagnostics.FailureNotes.record("ui/settings/StoragePage.kt:measure", e); failed = true }
    }
    fun close() { if (!busy) { sheet = null; round++ } }
    fun clear(action: suspend () -> Long) {
        busy = true
        scope.launch {
            val freed = runCatching { action() }.getOrNull()
            busy = false
            Toast.makeText(context, when { freed == null -> "清理没完成，请稍后再试"; freed == 0L -> "没有可以清理的内容"; else -> "已腾出 ${formatBytes(freed)}" }, Toast.LENGTH_SHORT).show()
            close()
        }
    }

    StorageContent(report, failed, bottomPadding, context.applicationInfo.dataDir,
        onCache = { sheet = StorageSheet.Cache },
        onKind = { kind ->
            sheet = when (kind) {
                StorageKind.Audio -> StorageSheet.Audio.takeIf { AppGraph.isOriginalAudioReady }
                StorageKind.Models -> StorageSheet.Models
                StorageKind.Records -> StorageSheet.Records.takeIf { AppGraph.isPrivacyReady }
                StorageKind.Safety -> StorageSheet.Safety
                else -> null
            }
        })

    val r = report
    when (sheet) {
        StorageSheet.Cache -> RsSheet("清理缓存？", "约 ${formatBytes(r?.get(StorageKind.Cache) ?: 0)}", onDismiss = ::close) {
            Note("只删以后能重新生成的临时文件，不会删录音、文字、模型和设置。一小时内刚分享出去的文件先留着。")
            ActionButton(if (busy) "正在清理…" else "清理", ActionKind.Primary, enabled = !busy) { clear(storage::clearCache) }
            ActionButton("取消", ActionKind.Secondary, enabled = !busy) { close() }
        }
        StorageSheet.Audio -> RsSheet("录音", r?.let { "共占用 ${formatBytes(it[StorageKind.Audio])}，其中包括导入、睡眠和设备归档的录音" }, onDismiss = ::close) {
            app.resound.ui.transcript.OriginalAudioSettings(AppGraph.originalAudio) { close() }
        }
        StorageSheet.Records -> RsSheet("删除文字与记录", r?.let { "占用 ${formatBytes(it[StorageKind.Records])}" }, onDismiss = ::close) {
            Note("时间线、待办、专题、搜索和问问都靠这些文字，删了找不回来。建议先备份。")
            if (AppGraph.isBackupReady) RelatedSetting("先备份一次", SettingsPage.Backup, "backup-now")
            app.resound.ui.today.ForgetSection(startOnRange = true) { close() }
            Note("删掉后空出来的位置会留给新的记录，上面的数字不会马上变小。只想腾空间的话，删录音更有效。")
        }
        StorageSheet.Safety -> RsSheet("安全副本", r?.let { "占用 ${formatBytes(it[StorageKind.Safety])}" }, onDismiss = ::close) {
            Note("更新版本或恢复备份之前，涛声会把原来的数据另存一份，万一出问题能找回。更新前的副本 7 天后自动删除。")
            Note("现在一切正常的话可以删掉，不影响正在用的数据，也不影响你自己设的备份。一小时内刚存的先留着。")
            ActionButton(if (busy) "正在删除…" else "删除安全副本", ActionKind.Danger, enabled = !busy) { clear(storage::clearSafety) }
            ActionButton("取消", ActionKind.Secondary, enabled = !busy) { close() }
        }
        StorageSheet.Models -> RsSheet("离线模型", r?.let { "占用 ${formatBytes(it[StorageKind.Models])}" }, onDismiss = ::close) {
            ModelList()
        }
        null -> Unit
    }
}

@Composable
private fun ModelList() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = AppGraph.transcribeSettings as? AndroidTranscribeSettings
    var round by remember { mutableIntStateOf(0) }
    var asking by remember { mutableStateOf<LocalBackend?>(null) }
    if (settings != null) {
        val source by settings.source.collectAsStateWithLifecycle()
        val models by produceState<Map<LocalBackend, Pair<Long, ModelRemoval>>?>(null, round, source) {
            value = withContext(Dispatchers.IO) {
                val ready = LocalBackend.entries.filterTo(mutableSetOf()) { settings.modelReady(it) }
                val chosen = LocalEngine.choose(settings.localFacts())
                ready.associateWith { LocalModelStorage.size(context, it) to LocalModelStorage.removal(it, ready, chosen, source == TranscribeSource.Local) }
            }
        }
        ModelRows(models, asking, onAsk = { asking = it }) { backend ->
            asking = null
            scope.launch {
                val ok = runCatching { LocalModelStorage.delete(context, backend) }.getOrDefault(false)
                Toast.makeText(context, if (ok) "已删除，需要时可以重新下载" else "没删掉，请稍后再试", Toast.LENGTH_SHORT).show()
                round++
            }
        }
        RelatedSetting("重新下载、换转写方式", SettingsPage.Transcript)
    }
    Note("区分说话人、环境声音和搜索用的模型比较小，一直保留。")
}

@Composable
internal fun ModelRows(models: Map<LocalBackend, Pair<Long, ModelRemoval>>?, asking: LocalBackend?, onAsk: (LocalBackend) -> Unit, onDelete: (LocalBackend) -> Unit) {
    val c = Rs.colors
    when {
        models == null -> Note("正在查看…")
        models.isEmpty() -> Note("还没下载本机转写模型")
        else -> models.forEach { (backend, info) ->
            val (bytes, removal) = info
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("本机转写模型 · ${backend.name.uppercase()}", style = RsType.body, color = c.text)
                    Text(formatBytes(bytes) + " · " + removal.line(), style = RsType.caption, color = c.textSecondary)
                }
                if (removal != ModelRemoval.Blocked) {
                    Spacer(Modifier.width(12.dp))
                    Text(if (asking == backend) "确定删除" else "删除", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.critical,
                        modifier = Modifier.springClick { if (asking == backend) onDelete(backend) else onAsk(backend) }
                            .clip(CircleShape).background(c.critical.copy(alpha = 0.1f)).padding(horizontal = 14.dp, vertical = 8.dp))
                }
            }
        }
    }
}

private fun ModelRemoval.line() = when (this) {
    ModelRemoval.Spare -> "备用，另一个出问题时用它"
    ModelRemoval.Switches -> "正在用。删掉后改用另一个"
    ModelRemoval.LastBackup -> "云端转写失败时靠它。删掉后，失败的录音要等云端恢复"
    ModelRemoval.Blocked -> "正在用它转写，不能删。先换成别的转写方式"
}

@Composable
private fun Note(text: String) = Text(text, style = RsType.caption, color = Rs.colors.textSecondary)

private data class KindLook(val kind: StorageKind, val title: String, val sub: String, val color: Color, val open: Boolean = true)

private val LOOKS = listOf(
    KindLook(StorageKind.Audio, "录音", "改保留天数，或按时间清除；文字会留下", Color(0xFFF07B2E)),
    KindLook(StorageKind.Models, "离线模型", "不用的可以删，需要时再下载", Color(0xFF5B5BD6)),
    KindLook(StorageKind.Records, "文字与记录", "时间线、待办、专题都在这里", Color(0xFF3B82C4)),
    KindLook(StorageKind.Safety, "安全副本", "更新、恢复之前自动存的一份", Color(0xFF34A853)),
    KindLook(StorageKind.Cache, "缓存", "可以放心清理的临时文件", Color(0xFFE0A030)),
    KindLook(StorageKind.Other, "其他", "声纹样本、同步进度等，涛声要用", Color(0xFF8E8E93), open = false),
)

@Composable
internal fun StorageContent(report: StorageReport?, failed: Boolean, bottomPadding: Dp, place: String, onCache: () -> Unit, onKind: (StorageKind) -> Unit) {
    val c = Rs.colors
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding + 24.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)) {
        RsCard {
            Text("涛声占用", style = RsType.subhead, color = c.textSecondary)
            Text(report?.let { formatBytes(it.total) } ?: if (failed) "没统计出来" else "正在统计…", style = RsType.largeTitle, color = c.text)
            Text(report?.let { "手机还剩 ${formatBytes(it.free)}" } ?: if (failed) "请返回后再打开试试" else "录音多时要等几秒", style = RsType.caption, color = c.textTertiary)
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth().height(12.dp).clip(CircleShape).background(c.track), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                if (report != null && report.total > 0) LOOKS.forEach { look ->
                    val share = report[look.kind].toFloat() / report.total
                    // 不到 1% 的画出来也看不见
                    if (share >= 0.01f) Box(Modifier.weight(share).fillMaxHeight().background(look.color))
                }
            }
        }
        RsCard(padding = PaddingValues(vertical = 2.dp)) {
            LOOKS.forEachIndexed { i, look ->
                if (i > 0) Box(Modifier.padding(start = 38.dp).fillMaxWidth().height(0.5.dp).background(c.separator))
                val bytes = report?.get(look.kind)
                val cache = look.kind == StorageKind.Cache
                val enabled = look.open && bytes != null && (bytes > 0 || look.kind == StorageKind.Audio)
                Row((if (cache) Modifier.settingsAnchor("storage-cache") else Modifier).fillMaxWidth()
                    .then(if (enabled) Modifier.springClick { if (cache) onCache() else onKind(look.kind) } else Modifier)
                    .padding(horizontal = 16.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                    Dot(look.color, 10.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(look.title, style = RsType.body, color = c.text)
                        Text(look.sub, style = RsType.caption, color = c.textTertiary)
                    }
                    Text(bytes?.let(::formatBytes) ?: "", style = RsType.subhead, color = c.textSecondary, maxLines = 1, modifier = Modifier.padding(start = 12.dp))
                    if (cache && enabled) Text("清理", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent, modifier = Modifier.padding(start = 12.dp))
                    else Text("›", style = RsType.headline.copy(fontWeight = FontWeight.Normal), color = if (enabled) c.textTertiary else Color.Transparent, modifier = Modifier.padding(start = 8.dp))
                }
            }
        }
        Section("存储位置", Modifier.settingsAnchor("storage-place")) {
            RsCard {
                Text("数据存在涛声自己的目录里，其他应用看不到。卸载涛声会一起删除，换手机前请先备份。", style = RsType.subhead, color = c.text)
                Text(place, style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 6.dp))
                Spacer(Modifier.height(6.dp))
                RelatedSettings("另外存到哪里，在这里看和改", listOf(SettingsPage.Backup, SettingsPage.Push))
            }
        }
    }
}
