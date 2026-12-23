package app.resound.ui.night

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import app.resound.night.SleepWindow
import app.resound.night.SleepWindowKind
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.AppGraph
import app.resound.envsound.EnvModelState
import app.resound.night.NightSettings
import app.resound.night.PersonalKind
import app.resound.night.QuietOverlap
import app.resound.night.QuietOverlaps
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.topic.ChoicePill
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.RsToggle
import app.resound.ui.verify.springClick

/** 设置里“夜里”那一行的副标题 */
@Composable
fun nightSummary(): String? {
    if (!AppGraph.isNightReady) return null
    val s by AppGraph.night.settings.collectAsStateWithLifecycle()
    return if (s.enabled) "记录睡眠、鼾声、咳嗽和梦话" else "未开启"
}

/**
 * 设置 → 夜里。上面是总开关，中间“怎么记”“早上”“推送”三组，底部说明数据去向。
 * 时间段用胶囊点选，不弹时间选择器。
 */
@Composable
fun NightSettingsPage(bottom: Dp) {
    val c = Rs.colors
    val repo = AppGraph.night
    val s by repo.settings.collectAsStateWithLifecycle()
    // 卡 331：打开夜里记录、打开或改动睡眠时段，新撞上停录时问一次
    var asking by remember { mutableStateOf<List<QuietOverlap>>(emptyList()) }
    fun save(next: NightSettings) {
        val before = currentOverlaps()
        repo.update(next)
        QuietOverlaps.added(before, currentOverlaps()).takeIf { it.isNotEmpty() }?.let { asking = it }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = bottom + 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RsCard {
            NightSwitch("夜里记录", "手机放床头，睡着后自动开始：记下几点睡、几点起，有没有打鼾、咳嗽、说梦话", s.enabled) { save(s.copy(enabled = it)) }
            if (s.enabled && AppGraph.isEnvSoundReady) {
                val model by AppGraph.envSound.model.collectAsStateWithLifecycle()
                when (val m = model) {
                    is EnvModelState.Downloading -> Note("正在下载识别模型 ${(m.progress * 100).toInt()}%")
                    is EnvModelState.Failed -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Note("识别模型下载失败：下好之前夜里只记声音曲线，鼾声、咳嗽先存下来，下好后再识别", Modifier.weight(1f), c.warning)
                        Text("重试 ›", style = RsType.subhead, color = c.accent, modifier = Modifier.springClick { (AppGraph.envSound as? app.resound.envsound.LocalEnvSoundRepository)?.downloadForNight() ?: AppGraph.envSound.downloadModel() })
                    }
                    EnvModelState.NotDownloaded -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Note("还没下载识别模型（约 27 MB，不用打开环境音识别）。下好之前夜里只记声音曲线", Modifier.weight(1f), c.warning)
                        Text("下载 ›", style = RsType.subhead, color = c.accent, modifier = Modifier.springClick { (AppGraph.envSound as? app.resound.envsound.LocalEnvSoundRepository)?.downloadForNight() ?: AppGraph.envSound.downloadModel() })
                    }
                    EnvModelState.Ready -> Unit
                }
            }
        }
        if (!s.enabled) {
            Foot()
            return@Column
        }
        Label("怎么记")
        RsCard {
            NightSwitch("整晚完整识别", "在充电或电量 30% 以上时，整晚每段都认，最准。关掉后夜里先存下声音，充电时再认", s.fullNight) { save(s.copy(fullNight = it)) }
            Line()
            SleepWindowsEditor(s.windows, onAsk = { asking = it }) { windows ->
                val before = currentOverlaps()
                repo.saveWindows(windows).also { error ->
                    if (error == null) QuietOverlaps.added(before, currentOverlaps()).takeIf { it.isNotEmpty() }?.let { asking = it }
                }
            }
            Line()
            NightSwitch("同屋有人", "鼾声、咳嗽分不出是谁的，打开后写成“卧室里的鼾声”", s.sharedRoom) { save(s.copy(sharedRoom = it)) }
            Line()
            NightSwitch("睡前电量提醒", "没充电且电量低于 30% 时提醒一次", s.lowBatteryReminder) { save(s.copy(lowBatteryReminder = it)) }
        }
        Label("早上")
        RsCard {
            NightSwitch("问我记梦", "起床后问一句“要记一下梦吗？”", s.dreamPrompt) { save(s.copy(dreamPrompt = it)) }
            Line()
            NightSwitch("鼾声中断提醒", "最近几晚鼾声中断比较多时，提示一次可以找医生看看", s.breakReminder) { save(s.copy(breakReminder = it)) }
            Line()
            NightSwitch("个人判断", "用你点的“是 / 不是”学会分辨你卧室里的声音，攒够了才启用", s.personalModel) { save(s.copy(personalModel = it)) }
            if (s.personalModel) {
                val status by AppGraph.nightInsights.personal.collectAsStateWithLifecycle(initialValue = emptyList())
                status.forEach { p ->
                    val name = if (p.kind == PersonalKind.Snore) "鼾声" else "咳嗽"
                    val line = when {
                        p.active -> "$name：已启用 · 帮你排除 ${p.excludedCount} 段" + (p.accuracy?.let { " · 准确率 ${(it * 100).toInt()}%" } ?: "")
                        p.yes < 20 || p.no < 10 -> if (p.no < 3 && p.yes >= 10) "$name：误报很少，暂时用不上" else "$name：还在学 · 是 ${p.yes}/20 · 不是 ${p.no}/10"
                        else -> "$name：学够了，但还没比默认规则准，先不启用"
                    }
                    Note(line)
                }
                // 卡 205：清空重学是唯一不可逆的操作，确认一次
                var confirm by remember { mutableStateOf(false) }
                var resetting by remember { mutableStateOf(false) }
                val scope = rememberCoroutineScope()
                if (status.any { it.yes + it.no > 0 }) Text("清空重学", style = RsType.subhead, color = Rs.colors.accent,
                    modifier = Modifier.padding(top = 4.dp, bottom = 4.dp).springClick { confirm = true }.padding(vertical = 6.dp))
                if (confirm) androidx.compose.material3.AlertDialog(
                    onDismissRequest = { confirm = false },
                    containerColor = Rs.colors.card,
                    title = { Text("清空重学？", style = RsType.headline, color = Rs.colors.text) },
                    text = { Text("会忘掉已经学到的分辨方法，从头再学。你点过的“是 / 不是”还在，录音不受影响。", style = RsType.body, color = Rs.colors.textSecondary) },
                    confirmButton = { Text(if (resetting) "正在清空…" else "清空重学", style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = Rs.colors.warning,
                        modifier = Modifier.springClick {
                            if (resetting) return@springClick
                            resetting = true
                            scope.launch { runCatching { AppGraph.nightInsights.resetPersonal() }; resetting = false; confirm = false }
                        }.padding(12.dp)) },
                    dismissButton = { Text("取消", style = RsType.body, color = Rs.colors.textSecondary, modifier = Modifier.springClick { confirm = false }.padding(12.dp)) },
                )
            }
        }
        Label("推送")
        RsCard {
            NightSwitch("推送里包含夜里", "一天的线索开头写“昨晚”，只推文字，录音不上传", s.includeInPush) { save(s.copy(includeInPush = it)) }
            Line()
            NightSwitch("周报", "每周一早上汇总上周作息、一个发现、一个可以试试的办法", s.weeklyReport) { save(s.copy(weeklyReport = it)) }
        }
        RsCard(Modifier.springClick { NightUi.trendOpen = true }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("趋势与周报", style = RsType.body, color = c.text)
                    Spacer(Modifier.height(2.dp))
                    Text("每晚作息、鼾声变化、试试看的对比、给医生的一页", style = RsType.caption, color = c.textSecondary)
                }
                Text("›", style = RsType.headline, color = c.textTertiary)
            }
        }
        Foot()
    }
    if (asking.isNotEmpty()) QuietOverlapDialog(asking, onKeepNight = {
        asking.map { it.rule }.distinctBy { it.id }.forEach { AppGraph.quietSchedule.save(it.copy(enabled = false)) }
        asking = emptyList()
    }, onKeepQuiet = { asking = emptyList() }) { asking = emptyList() }
    // 设置页里也能打开趋势面板
    if (NightUi.trendOpen) NightTrendSheet { NightUi.trendOpen = false }
}

/** 按当前设置现算，不等状态流更新 */
private fun currentOverlaps(): List<QuietOverlap> = if (!AppGraph.isQuietScheduleReady) emptyList() else
    QuietOverlaps.find(AppGraph.night.settings.value, AppGraph.quietSchedule.rules.value, AppGraph.night.automaticWindow.value)

@Composable
private fun Foot() {
    Text("夜里的录音只存在手机里，推送只带文字。没确认的录音 7 天后删除，确认过的留 90 天，统计一直保留。结果由手机自动统计，仅供参考，不是医疗检查。",
        style = RsType.caption, color = Rs.colors.textTertiary, modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp))
}

/**
 * 卡 208：睡眠时段列表。每条一行“名字 · 开始 – 最晚记到”，右边开关；点一行原地展开改时间。
 * 夜里可选“自动”（按最近两周作息）；午睡默认关；“再加一段”给夜班、补觉用，最多 3 条。
 */
@Composable
private fun SleepWindowsEditor(windows: List<SleepWindow>, onAsk: (List<QuietOverlap>) -> Unit, onSave: (List<SleepWindow>) -> String?) {
    val c = Rs.colors
    val overlaps by AppGraph.night.quietOverlaps.collectAsStateWithLifecycle()
    val auto by AppGraph.night.automaticWindow.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    fun save(next: List<SleepWindow>) { error = onSave(next) }
    Text("睡眠时段", style = RsType.body, color = c.text, modifier = Modifier.padding(top = 10.dp))
    Text("起床后会自动结束，起得早不用改", style = RsType.caption, color = c.textSecondary)
    // 卡 365：总开关开着、时段全关，等于没开，用户却看不出来
    if (windows.none { it.enabled }) Row(verticalAlignment = Alignment.CenterVertically) {
        Note("睡眠时段都关着，现在不会记录", Modifier.weight(1f), c.warning)
        Text("打开夜里 ›", style = RsType.subhead, color = c.accent, modifier = Modifier.springClick {
            save(windows.map { if (it.kind == SleepWindowKind.Night) it.copy(enabled = true) else it })
        }.padding(vertical = 6.dp))
    }
    windows.forEach { w ->
        val shown = if (w.kind == SleepWindowKind.Night && w.auto) auto else w
        val range = "${clockOf(shown.startMinute)} – ${if (shown.endMinute <= shown.startMinute) "次日 " else ""}${clockOf(shown.endMinute)}"
        Column(Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(14.dp)).background(if (open == w.id) c.fill else androidx.compose.ui.graphics.Color.Transparent)) {
            Row(Modifier.fillMaxWidth().springClick { open = if (open == w.id) null else w.id }.padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(w.name, style = RsType.body, color = if (w.enabled) c.text else c.textTertiary)
                    Text(if (w.kind == SleepWindowKind.Night && w.auto) "自动 · $range" else range, style = RsType.caption, color = c.textSecondary)
                    val quieted = overlaps.filter { it.window.id == w.id }
                    if (quieted.isNotEmpty()) Text(windowNote(quieted), style = RsType.caption, color = c.warning,
                        modifier = Modifier.springClick { onAsk(quieted) }.padding(vertical = 4.dp))
                }
                app.resound.ui.verify.RsToggle(w.enabled) { on -> save(windows.map { if (it.id == w.id) it.copy(enabled = on) else it }) }
            }
            androidx.compose.animation.AnimatedVisibility(open == w.id) {
                Column(Modifier.padding(start = 8.dp, end = 8.dp, bottom = 12.dp)) {
                    if (w.kind == SleepWindowKind.Night) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ChoicePill("自动", w.auto, Modifier.weight(1f)) { save(windows.map { if (it.id == w.id) it.copy(auto = true) else it }) }
                        ChoicePill("自己设", !w.auto, Modifier.weight(1f)) {
                            save(windows.map { if (it.id == w.id) it.copy(auto = false, startMinute = shown.startMinute, endMinute = shown.endMinute) else it })
                        }
                    }
                    if (w.kind == SleepWindowKind.Night && w.auto) {
                        Text("按你最近两周的作息：$range。记满 7 晚之前先用 20:00 – 次日 12:00", style = RsType.caption, color = c.textSecondary, modifier = Modifier.padding(top = 8.dp))
                    } else {
                        Text("开始", style = RsType.caption, color = c.textSecondary, modifier = Modifier.padding(top = 8.dp))
                        HalfHours(w.startMinute) { m -> save(windows.map { if (it.id == w.id) it.copy(startMinute = m) else it }) }
                        Text("最晚记到", style = RsType.caption, color = c.textSecondary, modifier = Modifier.padding(top = 8.dp))
                        HalfHours(w.endMinute) { m -> save(windows.map { if (it.id == w.id) it.copy(endMinute = m) else it }) }
                    }
                    if (w.kind == SleepWindowKind.Custom) Text("删掉这一段", style = RsType.subhead, color = c.warning,
                        modifier = Modifier.padding(top = 10.dp).springClick { open = null; save(windows.filterNot { it.id == w.id }) })
                }
            }
        }
    }
    error?.let { Text(it, style = RsType.caption, color = c.warning, modifier = Modifier.padding(top = 6.dp)) }
    if (windows.count { it.kind == SleepWindowKind.Custom } < 3) Text("＋ 再加一段（夜班、白天补觉）", style = RsType.subhead, color = c.accent,
        modifier = Modifier.padding(top = 8.dp).springClick {
            val id = "custom-" + System.currentTimeMillis()
            save(windows + SleepWindow(id, SleepWindowKind.Custom, "补觉 ${windows.count { it.kind == SleepWindowKind.Custom } + 1}", true, false, 8 * 60, 16 * 60))
            open = id
        }.padding(vertical = 6.dp))
}

private fun clockOf(m: Int) = "%d:%02d".format(m / 60, m % 60)

/** 半点选择：一排可横滑的胶囊，选中的滚到看得见 */
@Composable
private fun HalfHours(selected: Int, onPick: (Int) -> Unit) {
    val state = androidx.compose.foundation.lazy.rememberLazyListState(initialFirstVisibleItemIndex = (selected / 30 - 2).coerceAtLeast(0))
    androidx.compose.foundation.lazy.LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
        items(48) { i ->
            val m = i * 30
            ChoicePill(clockOf(m), m == selected, Modifier.width(66.dp)) { onPick(m) }
        }
    }
}

@Composable
private fun Choices(options: List<Int>, selected: Int, onPick: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { m -> ChoicePill("%d:00".format(m / 60), m == selected, Modifier.weight(1f)) { onPick(m) } }
    }
}

@Composable
internal fun NightSwitch(title: String, sub: String, on: Boolean, onChange: (Boolean) -> Unit) {
    val c = Rs.colors
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = RsType.body, color = c.text)
            Spacer(Modifier.height(2.dp))
            Text(sub, style = RsType.caption, color = c.textSecondary)
        }
        Spacer(Modifier.width(12.dp))
        RsToggle(on, onChange)
    }
}

@Composable
private fun Note(text: String, modifier: Modifier = Modifier, color: androidx.compose.ui.graphics.Color = Rs.colors.textTertiary) {
    Text(text, style = RsType.caption, color = color, modifier = modifier.padding(vertical = 4.dp))
}

@Composable
internal fun Line() = Box(Modifier.fillMaxWidth().height(0.5.dp).background(Rs.colors.separator))

@Composable
internal fun Label(text: String) {
    Text(text, style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = Rs.colors.textTertiary,
        modifier = Modifier.padding(start = 4.dp, top = 8.dp))
}
