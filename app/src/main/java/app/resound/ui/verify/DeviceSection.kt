package app.resound.ui.verify

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import app.resound.devices.CardStatus
import app.resound.devices.DeviceCards
import app.resound.devices.DeviceState
import app.resound.devices.DeviceStatus
import app.resound.devices.Devices
import app.resound.devices.FoundDevice
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType

/**
 * 0.2.21 专用录音设备：搜索、配对、状态与补传进度、说明卡（支持的设备）开关。
 * 支持实时收音的设备配对后出现在“录音管理 → 录音输入”里，由用户指定使用。
 */
@Composable
fun DeviceSection(devices: Devices, cards: DeviceCards, scanError: kotlinx.coroutines.flow.StateFlow<String?>) {
    val c = Rs.colors
    val context = LocalContext.current
    val rawPaired by devices.devices.collectAsStateWithLifecycle()
    // 管理连接的补传进度来自实际已打开的文件通道，不沿用收音连接的旧状态。
    val paired = rawPaired.map { if (it.backfill != null) it.copy(status = DeviceStatus.Backfilling) else it }
    val found by devices.found.collectAsStateWithLifecycle()
    val error by scanError.collectAsStateWithLifecycle()
    val installed by cards.cards.collectAsStateWithLifecycle()
    val inputs = devices as? app.resound.devices.android.DeviceInputs
    val connected by (inputs?.currentDeviceStates ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String, app.resound.devices.hub.HubDevice>()) }).collectAsStateWithLifecycle()
    val cached by (inputs?.lastDeviceStatus ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String, app.resound.devices.driver.DeviceStatusModel>()) }).collectAsStateWithLifecycle()
    val experiences by (inputs?.deviceExperiences ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String,app.resound.devices.DeviceExperience>()) }).collectAsStateWithLifecycle()
    val discoveredAt by (inputs?.discoverySeenAt ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String,Long>()) }).collectAsStateWithLifecycle()
    val pairingNow by (inputs?.pairingDevices ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptySet<String>()) }).collectAsStateWithLifecycle()
    val checked by (inputs?.checkedDevices ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptySet<String>()) }).collectAsStateWithLifecycle()
    val registered = remember { app.resound.devices.android.DriverCatalog.registered() }
    val plugins = remember { registered.map { it.driver.meta } }
    val filesOnly = remember { registered.filter { !it.liveInput }.map { it.driver.meta.id }.toSet() }
    val syncCards = remember { registered.filter { it.autoSync }.map { it.driver.meta.id }.toSet() }
    val binding by (inputs?.bindSteps ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String, app.resound.devices.android.BindStep>()) }).collectAsStateWithLifecycle()
    val unbound by (inputs?.unboundDevices ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptySet<String>()) }).collectAsStateWithLifecycle()
    val leaving by (inputs?.leavingDevices ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptySet<String>()) }).collectAsStateWithLifecycle()
    val transfers by (inputs?.transferDetails ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String, app.resound.devices.DeviceSyncDetail>()) }).collectAsStateWithLifecycle()
    val syncing by (inputs?.manualSyncStates ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String, app.resound.devices.android.ManualSyncState>()) }).collectAsStateWithLifecycle()
    fun metaFor(cardId: String): app.resound.devices.driver.DriverMeta? = plugins.firstOrNull { it.id == cardId }
        ?: installed.firstOrNull { it.card.id == cardId }?.card?.let { card ->
            app.resound.devices.driver.DriverMeta("card:${card.id}", app.resound.devices.driver.DriverTier.Card,
                if (card.status == CardStatus.Trial) app.resound.devices.driver.Stability.Trial else app.resound.devices.driver.Stability.Stable,
                app.resound.devices.driver.LocalizedText(card.name))
        }
    var scanning by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<String?>(null) }
    var showCards by remember { mutableStateOf(false) }
    // 搜索 30 秒后底层自动停；界面按同样时长收起“搜索中”
    LaunchedEffect(scanning) { if (scanning) { kotlinx.coroutines.delay(30_000); scanning = false } }
    DisposableEffect(Unit) { onDispose { devices.stopScan() } }
    val needed = if (android.os.Build.VERSION.SDK_INT >= 31)
        arrayOf(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
    else arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION)
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r.values.all { it }) { devices.startScan(); scanning = true }
    }
    fun scan() {
        val granted = needed.all { androidx.core.content.ContextCompat.checkSelfPermission(context, it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (granted) { devices.startScan(); scanning = true } else ask.launch(needed)
    }
    val enabledCards = installed.count { it.enabled } + plugins.size
    Section("专用录音设备", trailing = {
        Text(if (scanning) "停止" else "搜索", style = RsType.subhead, color = c.accent,
            modifier = Modifier.springClick { if (scanning) { devices.stopScan(); scanning = false } else scan() })
    }) {
        RsCard(Modifier.animateContentSize(), padding = PaddingValues(vertical = 4.dp)) {
            paired.forEachIndexed { i, d ->
                if (i > 0) Divider64()
                val showSync = d.cardId in filesOnly || (d.cardId in syncCards && syncing[d.address]?.running == true)
                val line = if (!showSync) null else fileDeviceLine(d, d.address in unbound, d.address in leaving,
                    syncing[d.address]?.running == true, transfers[d.address], connected[d.address]?.connection.isLinked())
                PairedRow(d, cached[d.address],experiences[d.address], d.address in checked, line) {
                    if (d.address in unbound) inputs?.startBinding(d.address) else if (d.address !in leaving) detail = d.address
                }
            }
            if (scanning || found.isNotEmpty()) {
                if (paired.isNotEmpty()) Divider64()
                ScanHeader(scanning, found.isEmpty())
                found.filter { f -> paired.none { it.address == f.address } }.forEach { f ->
                    Divider64()
                    FoundRow(f,discoveredAt[f.address],f.address in pairingNow, if (f.cardId in filesOnly) "连接" else "配对") { devices.pair(f) }
                }
            }
            if (paired.isEmpty() && !scanning && found.isEmpty()) {
                Text(if (enabledCards == 0) "还没有打开任何设备类型，先在下面“支持的设备”里打开" else "点右上角“搜索”，打开设备并靠近手机",
                    style = RsType.subhead, color = c.textTertiary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp))
            }
        }
        Column(Modifier.padding(start = 4.dp, end = 4.dp, top = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            error?.let { Text(it, style = RsType.caption, color = c.warning) }
            if (paired.isEmpty() || paired.any { it.cardId !in filesOnly })
                Text("配对后，到「录音管理 → 录音输入」选择优先用这台设备。断开时自动换回手机麦克风。",
                    style = RsType.caption, color = c.textTertiary)
            paired.map { it.cardId }.distinct().filter { it in filesOnly }.mapNotNull { metaFor(it)?.name?.zh }.forEach { name ->
                Text("$name 自己录音，不用在“录音输入”里选。打开涛声时，它在附近就会自动把录音同步过来。",
                    style = RsType.caption, color = c.textTertiary)
            }
            Text(if (showCards) "支持的设备 ⌄" else "支持的设备（已打开 $enabledCards 种）›", style = RsType.subhead, color = c.accent,
                modifier = Modifier.padding(top = 4.dp).springClick { showCards = !showCards })
        }
        AnimatedVisibility(showCards) {
            RsCard(Modifier.padding(top = 8.dp), padding = PaddingValues(vertical = 4.dp)) {
                plugins.forEachIndexed { i, m ->
                    if (i > 0) Divider64()
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Glyph("驱", if (m.stability == app.resound.devices.driver.Stability.Stable) Color(0xFF3F8F6F) else c.warning)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(m.name.zh, style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text)
                                if (m.stability == app.resound.devices.driver.Stability.Trial) { Spacer(Modifier.width(6.dp)); Tag("试用", c.warning) }
                            }
                            Text("社区适配" + (m.maintainer?.let { " · 维护人 $it" } ?: "") + "；搜索到就能配对", style = RsType.caption, color = c.textTertiary)
                        }
                    }
                }
                if (plugins.isNotEmpty() && installed.isNotEmpty()) Divider64()
                installed.forEachIndexed { i, ic ->
                    if (i > 0) Divider64()
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Glyph("型", if (ic.card.status == CardStatus.Verified) Color(0xFF3F8F6F) else c.warning)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(ic.card.name, style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text)
                                if (ic.card.status == CardStatus.Trial) { Spacer(Modifier.width(6.dp)); Tag("试用", c.warning) }
                            }
                            Text(if (ic.card.status == CardStatus.Trial) "还没在真机上验证过，有问题请反馈" else "已在真机上验证",
                                style = RsType.caption, color = c.textTertiary)
                        }
                        app.resound.ui.skills.Toggle(ic.enabled) { cards.setEnabled(ic.card.id, it) }
                    }
                }
                if (installed.isEmpty() && plugins.isEmpty()) Text("暂时没有可用的设备类型", style = RsType.subhead, color = c.textTertiary,
                    modifier = Modifier.padding(16.dp))
            }
        }
    }
    if (showCards && app.resound.AppGraph.isDevicesReady) CaptureTools()
    binding.entries.firstOrNull()?.let { (address, step) ->
        val d = paired.firstOrNull { it.address == address }
        val guide = d?.let { metaFor(it.cardId)?.bindingGuide }
        if (d != null && guide != null) DeviceBindSheet(d.name, guide, step, onRetry = { inputs?.startBinding(address) }) { inputs?.endBinding(address) }
    }
    detail?.let { address ->
        val d = paired.firstOrNull { it.address == address } ?: run { detail = null; return }
        DeviceDetailSheet(d, inputs, metaFor(d.cardId), onForget = { devices.forget(d.address); detail = null }) { detail = null }
    }
}

@Composable
private fun Divider64() = Box(Modifier.padding(start = 64.dp).fillMaxWidth().height(0.5.dp).background(Rs.colors.separator))

@Composable
private fun Glyph(text: String, tint: Color) =
    Box(Modifier.size(36.dp).clip(CircleShape).background(tint.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
        Text(text, style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = tint)
    }

@Composable
private fun Tag(text: String, tint: Color) = Text(text, style = RsType.caption, color = tint,
    modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(tint.copy(alpha = 0.13f)).padding(horizontal = 6.dp, vertical = 1.dp))

private fun DeviceState.statusLine(): String = when (status) {
    DeviceStatus.Connecting -> "正在连接"
    DeviceStatus.Live -> "正在收音"
    DeviceStatus.Waiting -> "没连上，靠近手机会自动连"
    DeviceStatus.Backfilling -> backfill?.let { "正在补传 ${it.doneFiles}/${it.files}" } ?: "正在补传"
    DeviceStatus.Disconnected -> "未连接"
}

@Composable
private fun DeviceStatus.tint(): Color = when (this) {
    DeviceStatus.Live -> Rs.colors.good
    DeviceStatus.Backfilling, DeviceStatus.Connecting -> Rs.colors.accent
    DeviceStatus.Waiting -> Rs.colors.warning
    DeviceStatus.Disconnected -> Rs.colors.textTertiary
}

/** 试连成功后蓝牙会断开省电，只写“未连接”会让人以为没配上 */
private const val PAIRED_READY = "已配对，可连接。在「录音管理 → 录音输入」选中后，开始收音时会自动连接。"

/** 只同步文件的设备在列表里的一句话；第二项表示要用户处理 */
internal fun fileDeviceLine(d: DeviceState, unbound: Boolean, leaving: Boolean, syncing: Boolean,
                            transfer: app.resound.devices.DeviceSyncDetail?, linked: Boolean = false): Pair<String, Boolean> = when {
    leaving -> "正在解除绑定…" to false
    unbound -> "已经解绑，点这里重新连接" to true
    syncing -> buildString {
        if (linked) append("已连接 · ")
        append("正在同步")
        if (linked && transfer?.position != null) append(syncPosition(transfer))
    } to false
    linked -> "蓝牙已连接" to false
    d.lastError != null -> d.lastError!! to true
    d.status == DeviceStatus.Connecting -> "正在连接" to false
    else -> "已连接过，打开涛声时会自动同步" to false
}

@Composable
internal fun PairedRow(d: DeviceState, status: app.resound.devices.driver.DeviceStatusModel?, experience: app.resound.devices.DeviceExperience?, checked: Boolean,
                      line: Pair<String, Boolean>?, onClick: () -> Unit) {
    val c = Rs.colors
    Row(Modifier.fillMaxWidth().springClick(onClick).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph("设", d.status.tint())
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(d.name, style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text, maxLines = 1)
            if (line != null) Text(line.first, style = RsType.caption, color = if (line.second) c.warning else c.textTertiary, maxLines = 3)
            else Text(d.lastError ?: PAIRED_READY.takeIf { checked && d.status == DeviceStatus.Disconnected } ?: experience?.activity?.text() ?: d.statusLine(),
                style = RsType.caption, color = if (d.lastError != null) c.warning else c.textTertiary, maxLines = 3)
            d.backfill?.takeIf { it.bytes > 0 }?.let { b ->
                LinearProgressIndicator(progress = { (b.doneBytes.toFloat() / b.bytes).coerceIn(0f, 1f) }, color = c.accent, trackColor = c.accentSoft,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp).height(4.dp).clip(CircleShape))
            }
        }
        val parts = status?.batteries.orEmpty().sortedBy { it.part }
        if (parts.size > 1) Column(horizontalAlignment = Alignment.End) {
            parts.take(2).forEach { p ->
                Text((if (p.part == 1) "" else "盒 ") + (p.percent?.let { "$it%" } ?: "—"), style = RsType.caption,
                    color = if ((p.percent ?: 100) <= 15) c.critical else c.textSecondary)
            }
        } else d.battery?.let { Text("$it%", style = RsType.subhead, color = if (it <= 15) c.critical else c.textSecondary) }
    }
}

@Composable
private fun ScanHeader(scanning: Boolean, empty: Boolean) {
    val c = Rs.colors
    val pulse by rememberInfiniteTransition(label = "scan").animateFloat(0.3f, 1f, infiniteRepeatable(tween(800), RepeatMode.Reverse), label = "a")
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).alpha(if (scanning) pulse else 1f).clip(CircleShape).background(if (scanning) c.accent else c.textTertiary))
        Spacer(Modifier.width(10.dp))
        Text(when { scanning && empty -> "正在搜索附近的设备…"; scanning -> "正在搜索，找到这些："; else -> "找到这些：" },
            style = RsType.subhead, color = c.textSecondary)
    }
}

@Composable
private fun FoundRow(f: FoundDevice, seenAt: Long?, pairing: Boolean, action: String, onPair: () -> Unit) {
    val c = Rs.colors
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph("新", c.accent)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(f.name, style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text, maxLines = 1)
                if (f.trial) { Spacer(Modifier.width(6.dp)); Tag("试用", c.warning) }
            }
            f.rssi?.let { Text(if (it > -60) "就在旁边" else if (it > -80) "附近" else "有点远", style = RsType.caption, color = c.textTertiary) }
            agoText(seenAt)?.let { Text("最近发现：$it；可见不代表可以连接",style = RsType.caption,color = c.textTertiary) }
        }
        Pill(if (pairing) "${action}中" else action, filled = !pairing) { if (!pairing) onPair() }
    }
}

/** 卡 144 开发者工具：记录设备与手机之间的蓝牙通信（录包），供贡献者做回放测试 */
@Composable
private fun CaptureTools() {
    val c = Rs.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val platform = app.resound.AppGraph.devicePlatform
    var enabled by remember { mutableStateOf(platform.captureEnabled) }
    var files by remember { mutableStateOf(emptyList<app.resound.devices.android.DeviceCaptureFile>()) }
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(tick, enabled) { files = runCatching { platform.listCaptures() }.getOrDefault(emptyList()) }
    Column(Modifier.padding(start = 4.dp, end = 4.dp, top = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("开发者", style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = c.textSecondary)
    }
    RsCard(Modifier.padding(top = 8.dp), padding = PaddingValues(vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("记录蓝牙通信", style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text)
                Text("给适配设备的开发者用；重新连接设备后生效。录下的内容可能含声音，分享前请自己确认。", style = RsType.caption, color = c.textTertiary)
            }
            app.resound.ui.skills.Toggle(enabled) { platform.captureEnabled = it; enabled = it }
        }
        files.forEach { f ->
            Divider64()
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(f.name, style = RsType.subhead, color = c.text, maxLines = 1)
                    Text((if (f.active) "正在记录 · " else "") + "${(f.bytes + 1023) / 1024} KB · ${agoText(f.modifiedAtMillis)}", style = RsType.caption, color = c.textTertiary)
                }
                Pill("分享", filled = false) {
                    scope.launch {
                        runCatching {
                            val file = platform.exportCapture(f.name)
                            val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".files", file)
                            context.startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND)
                                .setType("text/plain").putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION), "分享录包"))
                        }
                    }
                }
                if (!f.active) {
                    Spacer(Modifier.width(8.dp))
                    Pill("删除", filled = false) { scope.launch { runCatching { platform.deleteCapture(f.name) }; tick++ } }
                }
            }
        }
    }
}
