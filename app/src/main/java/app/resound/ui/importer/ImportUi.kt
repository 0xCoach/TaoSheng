package app.resound.ui.importer

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.appDisplayName
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.resound.AppGraph
import app.resound.importer.AudioImporter
import app.resound.importer.PendingImport
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.Pill
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.springClick
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 挂在最外层：有等确认的导入（别的 App 分享过来、或在回响里选的文件）就弹确认面板 */
@Composable
fun ImportHost() {
    if (!AppGraph.isImporterReady) return
    val importer = AppGraph.importer
    val pending by importer.pending.collectAsStateWithLifecycle()
    if (pending.isNotEmpty()) ImportSheet(importer, pending)
}

/** 选录音文件（可多选），选完进确认面板。返回打开选择器的函数 */
@Composable
fun rememberAudioPicker(onPicked: () -> Unit = {}): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        onPicked()
        scope.launch {
            val failed = AppGraph.importer.receive(uris).mapNotNull { it.exceptionOrNull()?.message }
            if (failed.isNotEmpty()) Toast.makeText(context, failed.first(), Toast.LENGTH_SHORT).show()
        }
    }
    return { pick.launch(arrayOf("audio/*")) }
}

/** 原话与转写页里的“导入录音”按钮：打开系统文件选择器，可多选 */
@Composable
fun ImportButton() {
    if (!AppGraph.isImporterReady) return
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("harmony-import", 0) }
    val pick = rememberAudioPicker { prefs.edit().putBoolean("picked", true).apply() }
    val container = inHarmonyContainer()
    var guide by remember { mutableStateOf(false) }
    // 卡 342：卓易通里要先找对入口；选成功过一次就不再打断
    Pill("导入录音", filled = false) { if (container && !prefs.getBoolean("picked", false)) guide = true else pick() }
    if (guide) HarmonyPickSheet(onDismiss = { guide = false }) { guide = false; pick() }
}

/** 卡 342：涛声是不是装在鸿蒙的卓易通里 */
@Composable
fun inHarmonyContainer(): Boolean = (LocalContext.current.applicationContext as? app.resound.ResoundApp)?.pipelineDiagnostics?.system ==
    app.resound.scheduling.BackgroundSystem.Type.Container

/** 卓易通有自己的一套存储，手机里的录音在“我的设备（鸿蒙）”下面 */
const val HARMONY_ENTRY = "点左上角的菜单，进入“我的设备（鸿蒙）”，也可能叫 MyHarmonyDevice。"

/** 卡 344：有的手机菜单里没有上面那一项，只能先复制到卓易通读得到的地方 */
const val HARMONY_COPY = "菜单里没有这一项时，先用手机自带的文件管理，把录音复制到“兼容应用数据”里的文件夹，再回来，从菜单里以手机型号命名的那一项进去选。"

@Composable
fun HarmonyPickSheet(onDismiss: () -> Unit, onPick: () -> Unit) {
    val c = Rs.colors
    RsSheet("从鸿蒙手机里选录音", "你在卓易通里用涛声，打开后先看到的可能是卓易通自己的存储，里面没有手机的录音。", onDismiss = onDismiss) {
        listOf(HARMONY_ENTRY, "找到放录音的文件夹。通话录音一般在 Sounds 里的 CallRecord。", "选中录音，可以一次选多个。").forEachIndexed { i, step ->
            Row {
                Text("${i + 1}", style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.accent, modifier = Modifier.width(24.dp))
                Text(step, style = RsType.body, color = c.text, modifier = Modifier.weight(1f))
            }
        }
        Text(HARMONY_COPY, style = RsType.subhead, color = c.textSecondary)
        ActionButton("去选录音", ActionKind.Primary) { onPick() }
    }
}

/** 首页要不要放导入横条：正在导入、导入出错，或导入的录音还没转写完 */
@Composable
fun importBannerShown(): Boolean {
    if (!AppGraph.isImporterReady) return false
    val p by AppGraph.importer.progress.collectAsStateWithLifecycle()
    val left by AppGraph.importer.transcribing.collectAsStateWithLifecycle()
    return p.running || p.queued > 0 || p.error != null || left > 0
}

/** 导入横条：文件名、进度、排队数；导入完还在转写时显示剩余段数。卡 345：可以全部停止 */
@Composable
fun ImportBanner(modifier: Modifier = Modifier) {
    if (!AppGraph.isImporterReady) return
    val c = Rs.colors
    val importer = AppGraph.importer
    val p by importer.progress.collectAsStateWithLifecycle()
    val left by importer.transcribing.collectAsStateWithLifecycle()
    val importing = p.running || p.queued > 0
    var asking by remember { mutableStateOf(false) }
    AnimatedVisibility(importing || p.error != null || left > 0, modifier, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
        RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(when {
                        p.error != null -> "导入没成功"
                        p.running -> "正在导入 ${p.percent}%"
                        importing -> "正在准备导入"
                        else -> "正在转写导入的录音"
                    }, style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = if (p.error != null) c.critical else c.text)
                    val detail = listOfNotNull(p.fileName.takeIf { p.running || p.error != null }, if (p.queued > 0) "还有 ${p.queued} 个文件" else null,
                        if (left > 0) "$left 段等着转写" else null).joinToString(" · ")
                    if (detail.isNotEmpty()) Text(detail, style = RsType.caption, color = c.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp))
                }
                if (importing || left > 0) {
                    Spacer(Modifier.width(12.dp))
                    Text("全部停止", style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = c.critical,
                        modifier = Modifier.clip(CircleShape).background(c.fill).springClick { asking = true }.padding(horizontal = 14.dp, vertical = 8.dp))
                }
            }
            if (p.error != null) Text(p.error!!, style = RsType.caption, color = c.critical, modifier = Modifier.padding(top = 4.dp))
            else if (p.running) {
                Spacer(Modifier.height(10.dp))
                Box(Modifier.fillMaxWidth().height(5.dp).clip(CircleShape).background(c.fill)) {
                    Box(Modifier.fillMaxWidth(p.percent / 100f).height(5.dp).clip(CircleShape).background(c.accent))
                }
                Text("导入完会马上转写；录音和平时录的一样，按原声保留天数保存", style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
    if (asking) RsSheet("停止导入和转写？", null, onDismiss = { asking = false }) {
        Text("没导入的文件不再导入，没转写的录音停下来，重新打开涛声也不会继续。已经转好的内容会保留，手机里的原文件不动。",
            style = RsType.body, color = c.text)
        Text("停下的录音保留 3 天，期间可以在“原话与转写”里逐段重试。平时录的声音照常转写。", style = RsType.subhead, color = c.textSecondary)
        ActionButton("全部停止", ActionKind.Danger) { importer.stopAll(); asking = false }
        ActionButton("继续导入", ActionKind.Secondary) { asking = false }
    }
}

/** 卡 345：一次选了很多录音时，开始前提醒一句。[count] 个文件、共 [millis] 毫秒；不多则返回 null */
internal fun largeImportHint(count: Int, millis: Long): String? {
    val hours = millis / 3_600_000.0
    if (count < 20 && hours < 3) return null
    val length = if (hours >= 1) "约 ${Math.round(hours)} 小时" else "约 ${maxOf(1, millis / 60_000)} 分钟"
    return "一共 $count 个录音，$length。用手机本机转写会比较久，也费电，建议充电时进行；开始后可以在首页全部停止。"
}

/** 确认面板：每个文件一行，确认开始时间；一次全部开始 */
@Composable
private fun ImportSheet(importer: AudioImporter, pending: List<PendingImport>) {
    val c = Rs.colors
    // 每个文件选定的开始时间；默认用文件里读到或估出的。读不到原始时间的，底层已按导入时间算好
    val starts = remember { mutableStateMapOf<String, Long>() }
    pending.forEach { p -> if (p.id !in starts) starts[p.id] = p.info.suggestedStartAt ?: (System.currentTimeMillis() - p.info.durationMillis) }
    var editing by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current

    RsSheet(
        if (pending.size == 1) "导入这段录音？" else "导入 ${pending.size} 段录音？",
        "会转成原话并整理进时间线。录音按设置里的原声保留天数保存，可以回放。",
        onDismiss = { pending.forEach { importer.discard(it.id) } },
    ) {
        pending.forEach { p ->
            PendingImportCard(p, starts.getValue(p.id), editing == p.id, onEdit = { editing = if (editing == p.id) null else p.id },
                onStart = { at, done -> starts[p.id] = at; if (done) editing = null },
                onDiscard = { importer.discard(p.id); starts.remove(p.id) },
                onOpenOld = { old -> importer.discard(p.id); starts.remove(p.id); app.resound.ui.transcript.PlayerNav.openImport = old })
        }
        // 卡 071：这次用哪种方式转写（只对这次导入生效，不改设置）
        val chooser = if (app.resound.AppGraph.isRedoReady) app.resound.AppGraph.redo.asr else null
        var asr by remember { mutableStateOf(chooser?.lastChoice?.value) }
        if (chooser != null && asr != null) {
            Spacer(Modifier.height(4.dp))
            Text("用哪个转写", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.textSecondary)
            app.resound.ui.redo.AsrChoice(chooser, pending.sumOf { it.info.durationMillis }, asr!!) { asr = it }
        }
        // 卡 077：这段录音是什么——决定怎么区分说话人、生成什么纪要；按线索预选，否则用上次的
        val kinds = if (app.resound.AppGraph.isImportKindsReady) app.resound.AppGraph.importKinds else null
        var kind by remember { mutableStateOf<app.resound.importer.ImportKind?>(null) }
        var reason by remember { mutableStateOf<app.resound.importer.KindReason?>(null) }
        // 时间是估的就不替用户决定合不合：可能合错、排错先后
        val unsure = pending.any { (it.info.startEstimated || it.info.suggestedStartAt == null) && starts[it.id] == it.info.suggestedStartAt }
        var mergeChoice by remember { mutableStateOf<Boolean?>(null) }
        val merge = mergeChoice ?: !unsure
        androidx.compose.runtime.LaunchedEffect(pending.map { it.id }) {
            if (kinds != null && kind == null && pending.isNotEmpty()) {
                // 任一文件有通话线索就按通话预选，否则按第一个文件的建议
                val all = pending.map { runCatching { kinds.suggest(it.id) }.getOrNull() }
                val pick = all.firstOrNull { it?.reason == app.resound.importer.KindReason.CallFolder || it?.reason == app.resound.importer.KindReason.DualChannel } ?: all.firstOrNull()
                kind = pick?.kind ?: app.resound.importer.ImportKind.Meeting; reason = pick?.reason
            }
        }
        if (kinds != null) {
            Spacer(Modifier.height(4.dp))
            Text("这段录音是", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.textSecondary)
            KindChoice(kind) { kind = it; reason = null }
            Text(kind?.let { k -> k.hint + (reason?.let { r -> " · " + reasonText(r) } ?: "") } ?: "正在判断…", style = RsType.caption, color = c.textTertiary)
            // 多个文件：前后接得上（相差 5 分钟内）的合成一条
            if (pending.size > 1) {
                val groups = mergeGroups(pending.map { starts.getValue(it.id) to it.info.durationMillis })
                if (groups < pending.size) Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(if (groups == 1) "这 ${pending.size} 个文件将合成一条" else "将合成 $groups 条", style = RsType.body, color = c.text)
                        Text(if (unsure) "有文件的时间是估的，先核对开始时间再决定要不要合" else "前后相差 5 分钟内的接起来，一份纪要；关掉则每个文件各一条", style = RsType.caption, color = c.textTertiary)
                    }
                    app.resound.ui.skills.Toggle(merge) { mergeChoice = it }
                }
            }
        }
        largeImportHint(pending.size, pending.sumOf { it.info.durationMillis })?.let { Text(it, style = RsType.subhead, color = c.warning) }
        Spacer(Modifier.height(4.dp))
        val official = app.resound.ui.official.rememberOfficialAsrGate()
        ActionButton(if (pending.size == 1) "开始导入" else "全部开始导入", ActionKind.Primary, enabled = kinds == null || kind != null) {
            official.run(asr == app.resound.transcribe.TranscribeSource.OfficialCloud) {
                val chosen = pending.map { starts.getValue(it.id) }
                asr?.let { chooser?.remember(it) }
                // 卡 333：不在今天的，告诉用户放到了哪天，免得在今天的时间线里找不到
                ImportDayLabels.placed(chosen, LocalDate.now(), ZoneId.systemDefault())
                    ?.let { android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_LONG).show() }
                val k = kind
                if (kinds != null && k != null) {
                    if (pending.size == 1) kinds.start(pending[0].id, chosen[0], asr, k)
                    else kinds.startBatch(pending.map { it.id }, chosen, asr, k, merge)
                } else pending.forEachIndexed { i, p -> importer.start(p.id, chosen[i], asr) }
            }
        }
    }
}

/** 一个待导入的文件：名字、时长、开始时间；时间是估的、或已经导入过就提醒 */
@Composable
internal fun PendingImportCard(p: PendingImport, start: Long, editing: Boolean, onEdit: () -> Unit, onStart: (Long, Boolean) -> Unit,
                               onDiscard: () -> Unit, onOpenOld: (Long) -> Unit) {
    val c = Rs.colors
    RsCard(color = c.fill, padding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(p.info.displayName, style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("时长 ${duration(p.info.durationMillis)}", style = RsType.caption, color = c.textTertiary)
            }
            Text("不要", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.textSecondary,
                modifier = Modifier.clip(CircleShape).background(c.card).springClick(onDiscard)
                    .padding(horizontal = 12.dp, vertical = 6.dp))
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("开始于", style = RsType.caption, color = c.textTertiary)
            Spacer(Modifier.width(8.dp))
            Text(when_(start), style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = c.accent,
                modifier = Modifier.clip(CircleShape).background(c.accentSoft).springClick(onEdit)
                    .padding(horizontal = 12.dp, vertical = 6.dp))
        }
        // 改过时间的不再提醒。卡 336：文件里什么时间都读不到时，按导入时间算
        if ((p.info.importTime || p.info.suggestedStartAt == null) && (start == p.info.suggestedStartAt || p.info.suggestedStartAt == null))
            Text("读不到原始时间，按导入时间算", style = RsType.caption, color = c.warning, modifier = Modifier.padding(top = 6.dp))
        else if (p.info.startEstimated && start == p.info.suggestedStartAt)
            Text("文件里没有录制时间，这是估的，请确认", style = RsType.caption, color = c.warning, modifier = Modifier.padding(top = 6.dp))
        if (p.alreadyImported) Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("这个文件导入过了，再导会多出一份", style = RsType.caption, color = c.warning, modifier = Modifier.weight(1f))
            p.existingRecordId?.let { old ->
                Text("看原来的", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.accent,
                    modifier = Modifier.clip(CircleShape).springClick { onOpenOld(old) }.padding(horizontal = 8.dp, vertical = 4.dp))
            }
        }
        AnimatedVisibility(editing) { StartEditor(start, onDay = { onStart(it, false) }) { onStart(it, true) } }
    }
}

/** 四种类型的胶囊：会议 / 培训 / 通话·访谈 / 普通 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun KindChoice(selected: app.resound.importer.ImportKind?, onSelect: (app.resound.importer.ImportKind) -> Unit) {
    val c = Rs.colors
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        app.resound.importer.ImportKind.entries.forEach { k ->
            val on = k == selected
            val bg by animateColorAsState(if (on) c.selected else c.card, spring(stiffness = Spring.StiffnessMediumLow), label = "kind")
            Text(k.title, style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = if (on) c.onSelected else c.textSecondary,
                modifier = Modifier.clip(CircleShape).background(bg).springClick { onSelect(k) }.padding(horizontal = 14.dp, vertical = 8.dp))
        }
    }
}

private fun reasonText(r: app.resound.importer.KindReason) = when (r) {
    app.resound.importer.KindReason.CallFolder -> "看起来是通话录音"
    app.resound.importer.KindReason.DualChannel -> "左右声道分开，按声道分人更快更准"
    app.resound.importer.KindReason.LastUsed -> "上次选的"
    app.resound.importer.KindReason.Default -> ""
}.let { it }

/** 按开始时间排好后，前后相差 5 分钟内的算一组，返回组数（只用于提示，实际合并由底层按录制时间做） */
private fun mergeGroups(files: List<Pair<Long, Long>>): Int {
    val sorted = files.sortedBy { it.first }
    var groups = 0; var end = Long.MIN_VALUE
    for ((start, dur) in sorted) { if (end == Long.MIN_VALUE || start - end > 5 * 60_000L) groups++; end = maxOf(end, start + dur) }
    return groups
}

/** 改开始时间：日期（今天/昨天/前天/其他日期）+ 时分滚轮（24 小时制） */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun StartEditor(start: Long, /** 点日期就生效（导入确认页）；为空则等点“用这个时间” */ onDay: ((Long) -> Unit)? = null, onChange: (Long) -> Unit) {
    val c = Rs.colors
    val zone = ZoneId.systemDefault()
    val at = Instant.ofEpochMilli(start).atZone(zone)
    val today = LocalDate.now()
    var time by remember { mutableStateOf(LocalTime.of(at.hour, at.minute)) }
    var day by remember { mutableStateOf(at.toLocalDate()) }
    fun picked() = day.atTime(time).atZone(zone).toInstant().toEpochMilli()
    fun choose(d: LocalDate) { day = d; onDay?.invoke(picked()) }
    val context = LocalContext.current
    Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            (0L..2L).forEach { back ->
                val d = today.minusDays(back)
                val on = d == day
                val bg by animateColorAsState(if (on) c.selected else c.card, spring(stiffness = Spring.StiffnessMediumLow), label = "importDay")
                Text(listOf("今天", "昨天", "前天")[back.toInt()],
                    style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = if (on) c.onSelected else c.textSecondary,
                    modifier = Modifier.clip(CircleShape).background(bg).springClick { choose(d) }.padding(horizontal = 12.dp, vertical = 7.dp))
            }
            // 更早的用系统日期选择器
            val older = day.isBefore(today.minusDays(2))
            Text(if (older) day.format(DateTimeFormatter.ofPattern("yyyy年M月d日")) else "其他日期", style = RsType.caption.copy(fontWeight = FontWeight.Medium),
                color = if (older) c.onSelected else c.textSecondary,
                modifier = Modifier.clip(CircleShape).background(if (older) c.selected else c.card).springClick {
                    android.app.DatePickerDialog(context, { _, y, m, d -> choose(LocalDate.of(y, m + 1, d)) }, day.year, day.monthValue - 1, day.dayOfMonth)
                        .apply { datePicker.maxDate = System.currentTimeMillis() }.show()
                }.padding(horizontal = 12.dp, vertical = 7.dp))
        }
        app.resound.ui.verify.WheelTimePicker(at.hour, at.minute, { h, m -> time = LocalTime.of(h, m) })
        Pill("用这个时间", filled = true) { onChange(picked()) }
    }
}

internal fun startLabel(at: Long): String = when_(at)

private fun when_(at: Long): String = ImportDayLabels.start(at, LocalDate.now(), ZoneId.systemDefault())

private fun duration(ms: Long): String {
    val s = ms / 1000
    return when { s < 60 -> "${s} 秒"; s < 3600 -> "${s / 60} 分 ${s % 60} 秒"; else -> "${s / 3600} 小时 ${s % 3600 / 60} 分" }
}
