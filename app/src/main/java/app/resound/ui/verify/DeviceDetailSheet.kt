package app.resound.ui.verify

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.resound.AppGraph
import app.resound.capture.CaptureState
import app.resound.devices.text
import app.resound.devices.DeviceState
import app.resound.devices.DeviceStatus
import app.resound.devices.android.DeviceInputs
import app.resound.devices.driver.*
import app.resound.devices.hub.DisableReason
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * 卡 144：设备详情。内容全部按驱动声明的能力生成，不出现任何品牌判断。
 * 读数来自上次成功读取的快照（标注读取时间）；控制按钮等设备确认后才更新显示。
 */
@Composable
internal fun DeviceDetailSheet(d: DeviceState, inputs: DeviceInputs?, meta: DriverMeta?, onForget: () -> Unit, onDismiss: () -> Unit) {
    val experiences by (inputs?.deviceExperiences ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String,app.resound.devices.DeviceExperience>()) }).collectAsStateWithLifecycle()
    RsSheet(d.name, deviceSubtitle(d, meta,experiences[d.address]), onDismiss = onDismiss, fixedHeight = true) {
        DeviceDetailBody(d, inputs, meta, onForget)
    }
}

/** 详情内容；预览 / 截图时可直接给读数和能力 */
@Composable
internal fun DeviceDetailBody(d: DeviceState, inputs: DeviceInputs?, meta: DriverMeta?, onForget: () -> Unit,
                              previewStatus: DeviceStatusModel? = null, previewInfo: LiveInfo? = null) {
    val c = Rs.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manualStates by (inputs?.manualSyncStates ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String, app.resound.devices.android.ManualSyncState>()) }).collectAsStateWithLifecycle()
    val manual = manualStates[d.address]
    val cached by (inputs?.lastDeviceStatus ?: remember { kotlinx.coroutines.flow.MutableStateFlow<Map<String, DeviceStatusModel>>(emptyMap()) }).collectAsStateWithLifecycle()
    val connected by (inputs?.currentDeviceStates ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String,app.resound.devices.hub.HubDevice>()) }).collectAsStateWithLifecycle()
    val experiences by (inputs?.deviceExperiences ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String,app.resound.devices.DeviceExperience>()) }).collectAsStateWithLifecycle()
    val transfers by (inputs?.transferDetails ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String,app.resound.devices.DeviceSyncDetail>()) }).collectAsStateWithLifecycle()
    val networks by (inputs?.fileNetworkStates ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String,LocalFileNetworkStatus>()) }).collectAsStateWithLifecycle()
    var readingNow by remember { mutableStateOf(System.currentTimeMillis()) }
    var showNetworkDiagnostic by remember { mutableStateOf(false) }
    LaunchedEffect(d.address) { while (true) { kotlinx.coroutines.delay(30_000); readingNow = System.currentTimeMillis() } }
    var live by remember { mutableStateOf(previewInfo) }
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var confirmForget by remember { mutableStateOf(false) }
    var selectableFiles by remember { mutableStateOf<List<RecordingFile>?>(null) }
    var selectedFiles by remember { mutableStateOf<Set<String>>(emptySet()) }
    var cardFiles by remember { mutableStateOf<DeviceFileList?>(null) }
    var pendingOff by remember { mutableStateOf<LightMode?>(null) }
    var disabled by remember { mutableStateOf(inputs?.disabledReason(d.address)) }
    val traits = remember(meta?.id) { app.resound.devices.android.DriverCatalog.registered().firstOrNull { it.driver.meta.id == meta?.id } }
    val syncCard = traits?.autoSync == true
    val separate = traits?.separateLiveAndFiles == true
    val preferred by (inputs?.preferredInput ?: remember { kotlinx.coroutines.flow.MutableStateFlow<String?>(null) }).collectAsStateWithLifecycle()
    val usingCard = separate && preferred == DeviceInputs.deviceKey(d.address)
    var pendingFiles by remember(d.address) { mutableStateOf<(() -> Unit)?>(null) }
    fun fileAction(action: () -> Unit) {
        if (usingCard) pendingFiles = action else action()
    }
    val linked = connected[d.address]?.connection.isLinked()
    val syncing = manual?.running == true
    val status = connected[d.address]?.status ?: live?.status ?: cached[d.address] ?: previewStatus
    val prefs = remember { context.getSharedPreferences("device-ui", android.content.Context.MODE_PRIVATE) }

    fun run(label: String, files: Boolean = false, block: suspend (DriverConnection) -> Unit) {
        val target = inputs ?: return
        if (busy != null || manual?.running == true) return
        scope.launch {
            busy = label; error = null; notice = null
            try {
                if (files) target.withFileDevice(d.address, block)
                else target.withDevice(d.address, action = block)
            }
            catch (e: CancellationException) { throw e }
            catch (e: DeviceException) { error = e.code.text() }
            catch (_: Exception) { error = "操作没有完成，稍后再试" }
            finally { busy = null }
        }
    }
    fun load() = run("正在读取设备…") { conn ->
        runCatching { if (Capability.Battery in conn.capabilities || Capability.Storage in conn.capabilities) conn.controls.refresh() }
        val light = if (Capability.Light in conn.capabilities || Capability.AndroidOnlyLight in conn.capabilities)
            runCatching { conn.controls.lightModes() }.getOrDefault(emptyList()) else emptyList()
        val settings = runCatching { conn.settings?.schema() }.getOrNull().orEmpty()
        live = LiveInfo(conn.capabilities, light, live?.lightId, settings, conn.status.value)
    }
    // 已经连着（正在收音或补传）时顺手读一次，不额外占用设备；没连着就等用户点“读取”
    LaunchedEffect(d.address, d.status,connected[d.address]?.connection) {
        if (!separate && live == null && (d.status == DeviceStatus.Live || d.status == DeviceStatus.Backfilling ||
                connected[d.address]?.connection == app.resound.devices.hub.ConnectionState.Connected)) load()
    }
    fun deleteFiles(files: List<RecordingFile>) {
        val target = inputs ?: return
        if (busy != null || manual?.running == true) return
        scope.launch {
            var done = 0
            busy = "正在删除 1/${files.size}…"; error = null; notice = null
            try {
                target.deleteRecordings(d.address, files) { done++; busy = "正在删除 ${(done + 1).coerceAtMost(files.size)}/${files.size}…" }
                notice = if (done == files.size) "已从卡里删除 $done 段录音" else "已删除 $done 段，另外 ${files.size - done} 段在卡里已经变了，没有动"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                error = (if (done > 0) "已删除 $done 段，后面的没有删。" else "没有删掉。") + when ((e as? DeviceException)?.code) {
                    ErrorCode.VendorError -> "这款卡没接受删除，请到它原来的 App 里删"
                    ErrorCode.ProtocolError -> "删完核对时，卡里的录音列表对不上，已经停下。请先到它原来的 App 里看一下"
                    null -> "请稍后再试"
                    else -> e.code.text()
                }
            } finally { busy = null }
        }
    }
    fun setLight(mode: LightMode) = run("正在设置灯光…") { conn ->
        val actual = conn.controls.setLight(mode.id)
        live = live?.copy(lightId = actual.id)
        notice = "设备已确认：${actual.name.zh}"
    }
    fun saveSetting(item: SettingItem, value: SettingValue) = run("正在保存…") { conn ->
        val actual = conn.settings?.set(item.key,value) ?: throw DeviceException(ErrorCode.Unsupported)
        live = live?.copy(settings = live!!.settings.map { if(it.key == item.key) it.copy(value = actual) else it })
    }
    var pendingWifi by remember { mutableStateOf<Pair<SettingItem,SettingValue>?>(null) }
    val wifiPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val pending = pendingWifi;pendingWifi = null
        if (granted && pending != null) saveSetting(pending.first,pending.second)
        else error = "未授予附近 Wi-Fi 权限，仍可使用蓝牙补传"
    }

    Box(Modifier.fillMaxWidth()) {
        Column(Modifier.animateContentSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (disabled != null) {
                Notice("这台设备的驱动已停用", if (disabled == DisableReason.FaultLimit) "短时间内连续出错，已自动停用，免得反复连接耗电。" else "你停用了它。", c.warning)
                ActionButton("重新启用", ActionKind.Primary) { inputs?.enableDriver(d.address); disabled = null; notice = "已重新启用，下次收音时会重新连接" }
            }
            d.lastError?.takeIf { disabled == null }?.let { Text(it, style = RsType.subhead, color = c.warning) }
            if (syncCard && linked && syncing) {
                Text("已连接 · 正在同步录音", style = RsType.subhead, color = c.good)
            } else experiences[d.address]?.activity?.let { activity ->
                Text(activity.text(),style = RsType.subhead,color = c.textSecondary)
                if (separate && activity == app.resound.devices.DeviceActivity.WaitingForRecording)
                    Text("设备已暂停或停止，请用卡上的按键恢复录音。",style = RsType.caption,color = c.textTertiary)
                else if (activity == app.resound.devices.DeviceActivity.WaitingForRecording)
                    Text("请用设备按键开始，或在下方点“开始”。设备暂停不会因重连而自动解除。",style = RsType.caption,color = c.textTertiary)
            }

            // 读数
            val parts = status?.batteries.orEmpty()
            if (parts.isNotEmpty() || status?.storage != null || status?.recording != null) {
                RsCard(padding = PaddingValues(vertical = 4.dp)) {
                    parts.sortedBy { it.part }.forEachIndexed { i, part ->
                        if (i > 0) Line()
                        Reading(partName(part), batteryText(part), part.readAtMillis,
                            tint = part.percent?.let { if (it <= 15) c.critical else c.text } ?: c.textTertiary)
                    }
                    status?.storage?.let { s ->
                        if (parts.isNotEmpty()) Line()
                        Reading("存储", storageText(s), null, tint = if ((s.freeBytes ?: Long.MAX_VALUE) < 200L shl 20) c.critical else c.text)
                    }
                    status?.recording?.let { r ->
                        if (parts.isNotEmpty() || status.storage != null) Line()
                        Reading("设备录音", when (r) { RecordingState.Recording -> "正在录音"; RecordingState.Paused -> "已暂停"; RecordingState.Stopped -> "已停止" }, null,
                            tint = if (r == RecordingState.Recording) c.good else c.textSecondary)
                    }
                }
                if (!linked && previewStatus == null)
                    Text("显示最近成功读取的状态；当前没有保持蓝牙连接，请刷新后再判断。", style = RsType.caption, color = c.textSecondary)
                if (parts.any { app.resound.devices.deviceReadingFreshness(it.readAtMillis,readingNow) == app.resound.devices.DeviceReadingFreshness.Stale })
                    Text("部分电量读数已超过2分钟，请刷新后再判断；断开时保留的值不代表在线。",style = RsType.caption,color = c.warning)
                if (parts.any { it.part == 2 }) Text("充电盒读数由录音设备转报，接电或取出后可能延迟更新。", style = RsType.caption, color = c.textTertiary)
            } else if (inputs != null) {
                Text("还没读过这台设备的电量和状态。", style = RsType.subhead, color = c.textTertiary)
            }
            if (syncCard && (syncing || usingCard)) {
                if (inputs != null && AppGraph.isInputsReady && AppGraph.isDevicesReady) {
                    val capture by AppGraph.capture.status.collectAsStateWithLifecycle()
                    val input by AppGraph.inputs.status.collectAsStateWithLifecycle()
                    Text(syncInputText(capture.state, input.using.name), style = RsType.subhead, color = c.textSecondary)
                }
            } else if (inputs != null || previewInfo != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Pill(if (!linked && live == null) "连接并读取" else "刷新", filled = !linked && live == null) { load() }
                    busy?.let { Text(it, style = RsType.caption, color = c.textTertiary) }
                }
            }
            error?.let { Text(it, style = RsType.subhead, color = c.critical) }
            notice?.let { Text(it, style = RsType.subhead, color = c.good) }

            val info = live
            // 录音控制
            if (info != null && Capability.Record in info.capabilities) {
                Group("设备录音") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pill("开始", filled = info.status.recording != RecordingState.Recording) {
                            run("正在开始…") { conn -> val s = conn.controls.setRecording(RecordingState.Recording); live = live?.copy(status = live!!.status.copy(recording = s)); notice = "设备已确认开始录音" }
                        }
                        Pill("暂停", filled = info.status.recording == RecordingState.Recording) {
                            run("正在暂停…") { conn -> val s = conn.controls.setRecording(RecordingState.Paused); live = live?.copy(status = live!!.status.copy(recording = s)); notice = "设备已确认暂停" }
                        }
                    }
                    Text("这是设备自己的录音开关。要让涛声用它收音，请到「录音管理 → 录音输入」选择。", style = RsType.caption, color = c.textTertiary)
                }
            }
            // 灯光
            if (info != null && info.lights.size > 1) {
                Group("指示灯") {
                    Capsules(info.lights.map { it.name.zh }, info.lights.indexOfFirst { it.id == info.lightId }) { i ->
                        val mode = info.lights[i]
                        if (mode.kind == LightKind.Off && !prefs.getBoolean("lightOffWarned", false)) pendingOff = mode else setLight(mode)
                    }
                    AnimatedVisibility(pendingOff != null) {
                        Column(Modifier.clip(RoundedCornerShape(12.dp)).background(c.warning.copy(alpha = 0.1f)).padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("灯灭后，旁人看不出设备在录音。录别人说话前，请遵守当地关于录音告知的规定。", style = RsType.subhead, color = c.text)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Pill("知道了，关灯", filled = true) { prefs.edit().putBoolean("lightOffWarned", true).apply(); pendingOff?.let(::setLight); pendingOff = null }
                                Pill("取消", filled = false) { pendingOff = null }
                            }
                        }
                    }
                    if (Capability.AndroidOnlyLight in info.capabilities)
                        Text("灯光控制只在安卓上可用。", style = RsType.caption, color = c.textTertiary)
                }
            }
            // 设置项（按设备声明自动生成）
            if (info != null && info.settings.isNotEmpty()) {
                Group("设备设置") {
                    RsCard(padding = PaddingValues(vertical = 4.dp)) {
                        info.settings.forEachIndexed { i, item ->
                            if (i > 0) Line()
                            SettingRow(item) { value ->
                                val permission = if (android.os.Build.VERSION.SDK_INT >= 33) android.Manifest.permission.NEARBY_WIFI_DEVICES else android.Manifest.permission.ACCESS_FINE_LOCATION
                                if (item.key == "fastTransfer" && value == SettingValue.Bool(true) &&
                                    androidx.core.content.ContextCompat.checkSelfPermission(context,permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                    pendingWifi = item to value;wifiPermission.launch(permission)
                                } else saveSetting(item,value)
                            }
                        }
                    }
                }
            }
            // 离线录音
            if ((inputs != null || previewInfo != null) && meta?.tier == DriverTier.Plugin && (info == null || Capability.Files in info.capabilities)) {
                if (traits?.pickFiles != false) ActionButton(if (syncCard) "卡里的录音" else "选择离线录音",ActionKind.Secondary,enabled = busy == null && manual?.running != true) {
                    fileAction { run("正在读取文件列表…", files = true) { conn ->
                        if (syncCard) {
                            val files = (conn.files ?: throw DeviceException(ErrorCode.Unsupported))
                            val listed = files.list().sortedByDescending { it.start.epochMillis }
                            cardFiles = DeviceFileList(listed, inputs?.syncedRecordings(d.address, listed).orEmpty(), files.caps.delete)
                            return@run
                        }
                        conn.controls.refresh()
                        if (conn.status.value.recording != RecordingState.Stopped) throw DeviceException(ErrorCode.StateConflict)
                        selectedFiles = emptySet()
                        selectableFiles = conn.files?.list()?.sortedByDescending { it.start.epochMillis }
                            ?: throw DeviceException(ErrorCode.Unsupported)
                    } }
                }
                ActionButton(if (syncCard) { if (manual?.running == true) "正在同步…" else "立即同步" } else if (manual?.running == true) "正在检查…" else "立即检查离线录音",
                    if (syncCard) ActionKind.Primary else ActionKind.Secondary, enabled = busy == null && manual?.running != true) {
                    error = null; notice = null
                    fileAction { inputs?.startSyncDevice(d.address) }
                }
                if (manual?.running == true) {
                    Text(if (syncCard) "离开这个页面会继续同步。离得太远断开了，回到附近会接着传。" else "离开此页面会继续补传；暂停后可按已保存的进度继续。", style = RsType.caption, color = c.textSecondary)
                    ActionButton(if (manual.pausing) "正在暂停…" else if (syncCard) "暂停同步" else "暂停补传", ActionKind.Secondary, enabled = !manual.pausing) { inputs?.pauseSyncDevice(d.address) }
                } else (manual?.errorCode?.text() ?: manual?.message)?.let { Text(it, style = RsType.caption,
                    color = if (manual?.errorCode != null) c.warning else c.textSecondary) }
            }
            transfers[d.address]?.let { DeviceSyncDetailView(it, syncCard) }
            networks[d.address]?.let { network ->
                val message = when (network.phase) {
                    LocalFileNetworkPhase.Idle -> null
                    LocalFileNetworkPhase.OpeningHotspot -> "正在开启设备热点，准备交接蓝牙连接"
                    LocalFileNetworkPhase.Joining -> "请在系统弹窗确认连接设备热点 ${network.ssid.orEmpty()}"
                    LocalFileNetworkPhase.Connecting -> "设备热点已接入，正在建立加密快传通道"
                    LocalFileNetworkPhase.Transferring -> "当前使用设备 Wi-Fi 快传；其他联网不切到设备热点"
                    LocalFileNetworkPhase.Finished -> "设备快传连接已释放"
                    LocalFileNetworkPhase.Failed -> {
                        val reason = when(network.failure) {
                            LocalFileNetworkFailure.PermissionDenied -> "附近 Wi-Fi 权限未授予"
                            LocalFileNetworkFailure.JoinUnavailable -> "系统未能接入设备热点"
                            LocalFileNetworkFailure.JoinTimeout -> "等待系统连接设备热点超时"
                            LocalFileNetworkFailure.NetworkLost -> "设备热点连接已断开"
                            LocalFileNetworkFailure.TlsPeer -> "设备 TLS 或证书连接未通过"
                            LocalFileNetworkFailure.SocketTimeout -> "建立设备快传通道超时"
                            LocalFileNetworkFailure.SocketFailed -> "设备快传通道连接失败"
                            LocalFileNetworkFailure.Cancelled -> "本次设备热点连接已取消"
                            null -> "快传未完成"
                        }
                        "$reason；进度已保留，可继续使用蓝牙"
                    }
                }
                message?.let { Text(it,style = RsType.caption,color = c.textSecondary) }
                val diagnostic=network.diagnostic
                if(network.phase == LocalFileNetworkPhase.Failed && diagnostic != null) {
                    Pill(if(showNetworkDiagnostic) "收起快传诊断" else "查看快传诊断",filled = false) { showNetworkDiagnostic = !showNetworkDiagnostic }
                    if(showNetworkDiagnostic) Text(diagnostic,style = RsType.caption,color = c.textTertiary)
                }
            }
            d.backfill?.takeIf { transfers[d.address] == null }?.let { b ->
                Text("补传任务：${b.doneFiles}/${b.files} 项", style = RsType.subhead, color = c.text)
                Text("已接收 ${formatBytes(b.doneBytes)} / ${formatBytes(b.bytes)}；同一文件的多个缺口分别计数。", style = RsType.caption, color = c.textSecondary)
                if (b.bytes > 0) LinearProgressIndicator(progress = { (b.doneBytes.toFloat() / b.bytes).coerceIn(0f, 1f) }, color = c.accent,
                    trackColor = c.accentSoft, modifier = Modifier.fillMaxWidth().clip(CircleShape))
            }
            experiences[d.address]?.let { DeviceEventView(it) }
            if (inputs != null && meta?.tier == DriverTier.Plugin && traits?.archive != false) DeviceArchiveSection(d.address,inputs,status,busy == null && manual?.running != true)
            meta?.let { m ->
                if (m.stability == Stability.Trial) Text(
                    "试用：这款设备由${if (m.tier == DriverTier.Plugin) "社区" else "公开资料"}适配" + (m.maintainer?.let { "，维护人 $it" } ?: "") + "，可能有不稳定的地方，有问题请反馈。",
                    style = RsType.caption, color = c.textTertiary)
            }
            Text(when {
                separate -> "在「录音管理 → 录音输入」选“优先用 ${d.name}”，再开启涛声收音。卡上也会保存录音。结束实时收音后自动尝试同步。想提前取回录音，点“立即同步”。更早的录音可在“卡里的录音”里选择，涛声不会自动删除原件。"
                syncCard -> "它自己录音，不用在“录音输入”里选。打开涛声时，它在附近就会自动同步。"
                else -> "要用它录音，到「录音管理 → 录音输入」里选它。"
            }, style = RsType.caption, color = c.textTertiary)
            ActionButton(if (confirmForget) "确定忘记？再点一次" else "忘记这台设备", ActionKind.Danger, enabled = manual?.running != true) {
                if (!confirmForget) { confirmForget = true; return@ActionButton }
                onForget()
            }
            Text(if (meta?.bindingGuide != null) "忘记时会先解除绑定。它不在身边时只删除本机记录，之后要在设备上解绑才能连别的 App。"
                else "忘记后不再自动连接；系统蓝牙里的配对不受影响。", style = RsType.caption, color = c.textTertiary)
        }
    }
    cardFiles?.let { list ->
        DeviceFilesDialog(list, if (app.resound.AppGraph.isOriginalAudioReady) app.resound.AppGraph.originalAudio.retentionDays.value else null,
            onSync = { ids -> cardFiles = null; fileAction { inputs?.startSyncDevice(d.address, ids) } },
            onDelete = { files -> cardFiles = null; fileAction { deleteFiles(files) } }, onDismiss = { cardFiles = null })
    }
    pendingFiles?.let { action ->
        AlertDialog(onDismissRequest = { pendingFiles = null }, title = { Text("暂用手机麦克风？") },
            text = { Text("操作卡里的文件时，涛声会先切回手机麦克风。操作结束后自动尝试恢复录音卡收音。") },
            confirmButton = { TextButton(onClick = { pendingFiles = null; action() }) { Text("继续") } },
            dismissButton = { TextButton(onClick = { pendingFiles = null }) { Text("取消") } })
    }
    selectableFiles?.let { files ->
        AlertDialog(onDismissRequest = { selectableFiles = null },title = { Text("选择离线录音") },
            text = {
                Column {
                    Text("只补传勾选的已保存文件，其余历史队列保留。已选 ${selectedFiles.size} 条。")
                    if (selectedFiles.sumOf { it.encodeToByteArray().size } > 6000) Text("本次选择较多，请分批补传。")
                    LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        items(files,key = { it.id }) { file ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = file.id in selectedFiles,onCheckedChange = { checked ->
                                    selectedFiles = if(checked) selectedFiles+file.id else selectedFiles-file.id
                                })
                                val started = file.start.epochMillis?.let { android.text.format.DateFormat.format("MM-dd HH:mm",it) } ?: "时间未知"
                                Text("$started · ${(file.durationMillis ?: 0)/1000} 秒" + (file.bytes?.let { " · ${formatBytes(it)}" } ?: ""))
                            }
                        }
                    }
                }
            },confirmButton = {
                TextButton(enabled = selectedFiles.isNotEmpty() && selectedFiles.sumOf { it.encodeToByteArray().size } <= 6000,onClick = {
                    inputs?.startSyncDevice(d.address,selectedFiles.toSet());selectableFiles = null
                }) { Text("补传所选") }
            },dismissButton = { TextButton(onClick = { selectableFiles = null }) { Text("取消") } })
    }
}

internal data class LiveInfo(
    val capabilities: Set<Capability>,
    val lights: List<LightMode>,
    val lightId: Int?,
    val settings: List<SettingItem>,
    val status: DeviceStatusModel,
)

internal fun syncInputText(state: CaptureState, input: String): String = when (state) {
    CaptureState.Listening, CaptureState.Recording -> "涛声正在用${input}收音"
    CaptureState.Paused -> "涛声收音已暂停"
    CaptureState.MicBusy -> "麦克风被占用，涛声正在等待恢复收音"
    CaptureState.NoPermission -> "缺少权限，涛声未收音"
    CaptureState.Stopped -> "涛声未开启收音"
}

internal fun deviceSubtitle(d: DeviceState, meta: DriverMeta?, experience: app.resound.devices.DeviceExperience? = null): String = buildString {
    append(experience?.activity?.text() ?: when (d.status) {
        DeviceStatus.Connecting -> "正在连接"
        DeviceStatus.Live -> "正在收音"
        DeviceStatus.Waiting -> "没连上，靠近手机会自动连"
        DeviceStatus.Backfilling -> "正在补传"
        DeviceStatus.Disconnected -> "未连接"
    })
    meta?.name?.zh?.takeIf { it != d.name }?.let { append(" · ").append(it) }
}

private fun partName(p: BatteryPart) = p.name?.zh ?: when (p.part) { 1 -> "设备电量"; 2 -> "充电盒电量"; else -> "电池 ${p.part}" }

private fun batteryText(p: BatteryPart) = buildString {
    append(p.percent?.let { "$it%" } ?: "未知")
    when (p.charging) { true -> append(" · 充电中"); false -> Unit; null -> Unit }
}

private fun storageText(s: StorageInfo): String {
    fun gb(b: Long) = if (b >= 1L shl 30) String.format(java.util.Locale.US, "%.1f GB", b / (1L shl 30).toDouble()) else "${b shr 20} MB"
    val free = s.freeBytes; val total = s.totalBytes
    return when {
        free != null && total != null -> "剩余 ${gb(free)} / 共 ${gb(total)}"
        free != null -> "剩余 ${gb(free)}"
        else -> "未知"
    }
}

/** 读取时间：刚刚 / x 分钟前 / x 小时前 / x 天前；没有时间不显示 */
internal fun agoText(at: Long?): String? {
    at ?: return null
    val m = (System.currentTimeMillis() - at) / 60_000
    return when { m < 1 -> "刚刚"; m < 60 -> "$m 分钟前"; m < 24 * 60 -> "${m / 60} 小时前"; else -> "${m / 1440} 天前" }
}

@Composable
private fun Line() = Box(Modifier.padding(start = 16.dp).fillMaxWidth().height(0.5.dp).background(Rs.colors.separator))

@Composable
private fun Reading(label: String, value: String, at: Long?, tint: Color) {
    val c = Rs.colors
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = RsType.body, color = c.textSecondary, modifier = Modifier.weight(1f))
        Column(horizontalAlignment = Alignment.End) {
            Text(value, style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = tint)
            agoText(at)?.let { Text(it, style = RsType.caption, color = c.textTertiary) }
        }
    }
}

@Composable
private fun Group(title: String, content: @Composable ColumnScope.() -> Unit) =
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = Rs.colors.text)
        content()
    }

@Composable
private fun Notice(title: String, body: String, tint: Color) =
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(tint.copy(alpha = 0.1f)).padding(12.dp)) {
        Text(title, style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = tint)
        Text(body, style = RsType.caption, color = Rs.colors.textSecondary)
    }

/** 胶囊单选 */
@Composable
internal fun Capsules(names: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        names.forEachIndexed { i, n -> Pill(n, filled = i == selected) { onSelect(i) } }
    }
}

@Composable
private fun SettingRow(item: SettingItem, onChange: (SettingValue) -> Unit) {
    val c = Rs.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(item.label.zh, style = RsType.body, color = c.text, modifier = Modifier.weight(1f))
            when (item.kind) {
                SettingKind.Switch -> app.resound.ui.skills.Toggle((item.value as? SettingValue.Bool)?.value == true) { onChange(SettingValue.Bool(it)) }
                SettingKind.ReadOnly -> Text(item.value.display(item), style = RsType.body, color = c.textSecondary,
                    modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.End)
                SettingKind.Number -> {
                    val v = (item.value as? SettingValue.Num)?.value
                    val step = item.step ?: 1.0
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Pill("−", filled = false) { v?.let { onChange(SettingValue.Num((it - step).coerceAtLeast(item.min ?: Double.NEGATIVE_INFINITY))) } }
                        Text(item.value.display(item), style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text)
                        Pill("+", filled = false) { v?.let { onChange(SettingValue.Num((it + step).coerceAtMost(item.max ?: Double.POSITIVE_INFINITY))) } }
                    }
                }
                SettingKind.Choice -> Unit
            }
        }
        if (item.kind == SettingKind.Choice) {
            val current = (item.value as? SettingValue.Choice)?.id
            Capsules(item.options.map { it.label.zh }, item.options.indexOfFirst { it.id == current }) { i -> onChange(SettingValue.Choice(item.options[i].id)) }
        }
    }
}

private fun SettingValue?.display(item: SettingItem): String = when (this) {
    null -> "未知"
    is SettingValue.Bool -> if (value) "开" else "关"
    is SettingValue.Num -> (if (value == Math.floor(value)) value.toLong().toString() else value.toString()) + (item.unit?.let { " $it" } ?: "")
    is SettingValue.Choice -> item.options.firstOrNull { it.id == id }?.label?.zh ?: "未知"
    is SettingValue.Text -> value
}
