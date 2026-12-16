package app.resound.ui.transcript

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.transcribe.PlaybackMode
import app.resound.transcribe.PlaybackOverride
import app.resound.ui.screentime.AppIcon
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.topic.ChoicePill
import app.resound.ui.verify.springClick
import androidx.compose.ui.text.withStyle

internal val playbackModeTitle = mapOf(PlaybackMode.NoRecord to "不录音", PlaybackMode.Skip to "不转写",
    PlaybackMode.Transcribe to "不整理", PlaybackMode.Digest to "照常记录")
private val modeTitle = playbackModeTitle
/** 从少到多：不录音 → 不转写 → 不整理 → 照常记录；每一档比上一档多做一步 */
private val modeOrder = listOf(PlaybackMode.NoRecord, PlaybackMode.Skip, PlaybackMode.Transcribe, PlaybackMode.Digest)
private val ruleTitle = mapOf(PlaybackOverride.Default to "跟默认", PlaybackOverride.NoRecord to "不录音", PlaybackOverride.Skip to "不转写",
    PlaybackOverride.Transcribe to "不整理", PlaybackOverride.Digest to "照常记录", PlaybackOverride.NotPlayback to "不算外放")
private val ruleOrder = listOf(PlaybackOverride.Default, PlaybackOverride.NoRecord, PlaybackOverride.Skip,
    PlaybackOverride.Transcribe, PlaybackOverride.Digest, PlaybackOverride.NotPlayback)

/** 这一档做到哪一步：录音、转写、整理 */
private fun steps(mode: PlaybackMode) = when (mode) {
    PlaybackMode.NoRecord -> 0; PlaybackMode.Skip -> 1; PlaybackMode.Transcribe -> 2; PlaybackMode.Digest -> 3
}

/**
 * 卡 205 / 285 / 292：手机外放的声音。默认四选一，阶梯式（每档多做一步），选中档下面用“录音 · 转写 · 整理”三格直接显示做到哪一步；
 * 下面按 App 例外，点一行原地展开选项。外放期间的句子在原话里带“外放”，整理时写成“看/听 ×× 时听到”。
 */
@Composable
internal fun PlaybackSkipCard() {
    val settings = remember { runCatching { app.resound.AppGraph.playbackSettings }.getOrNull() } ?: return
    val prefs by settings.preferences.collectAsStateWithLifecycle()
    val c = Rs.colors
    Text("外放时怎么处理", style = RsType.body, color = c.text)
    Text("手机用扬声器放视频、音乐时，麦克风会录到这些声音。只有「不录音」会暂停麦克风，其余三档都会录下来",
        style = RsType.caption, color = c.textSecondary)
    Spacer(Modifier.height(12.dp))
    StepTable(modeOrder, { modeTitle.getValue(it) }, ::steps, prefs.mode) { settings.setDefault(it); userConfigured() }
    Text(
        when (prefs.mode) {
            PlaybackMode.NoRecord -> "外放时麦克风暂停，停播两秒后接着录；外放期间身边有人说话也不会录下来"
            PlaybackMode.Skip -> "录音保留，可以回听，不转成文字；原话页里可以单段选择转写"
            PlaybackMode.Transcribe -> "转成原话，标成“外放”；不进事件和回顾"
            PlaybackMode.Digest -> "和其他声音一样处理；视频里的话标成“外放”，不会当成你说的"
        },
        style = RsType.caption, color = c.textSecondary, modifier = Modifier.padding(top = 10.dp),
    )

    // 列表：自己加的和设过的（都存着，全部列出）+ 最近两周外放过的（录音服务记录的扬声器外放，加上旧的媒体会话记录）
    val context = androidx.compose.ui.platform.LocalContext.current
    val appsRepo = remember { app.resound.AppGraph.takeIf { it.isPlaybackAppsReady }?.playbackApps }
    val played by produceState(emptyList<Pair<String, String>>()) {
        val now = System.currentTimeMillis()
        val speaker = runCatching { appsRepo?.recentSpeakerApps() }.getOrNull().orEmpty().map { it.pkg to it.name }
        val sessions = runCatching { app.resound.AppGraph.screenTimeReader?.sessions(now - 14 * 86_400_000L, now)?.devicePlayback }.getOrNull().orEmpty()
        val byTime = sessions.groupBy { it.pkg }.map { (pkg, rows) -> Triple(pkg, rows.first().name, rows.sumOf { it.until - it.from }) }.sortedByDescending { it.third }
        val names = (byTime.associate { it.first to it.second } + speaker.toMap())
        value = (speaker.map { it.first } + byTime.map { it.first }).distinct().take(12).map { it to (names[it] ?: it.substringAfterLast('.')) }
    }
    // 自己加的 App 可能从没外放过，名字向系统查
    val labels = remember(prefs.apps.keys) { runCatching { app.resound.screentime.appLabels(context, prefs.apps.keys) }.getOrDefault(emptyMap()) }
    val playedNames = played.toMap()
    val shown = prefs.apps.keys.map { it to (labels[it] ?: playedNames[it] ?: it.substringAfterLast('.')) } + played.filter { it.first !in prefs.apps }
    var open by remember { mutableStateOf<String?>(null) }
    if (shown.isEmpty() && appsRepo == null) return
    Spacer(Modifier.height(18.dp))
    Text("按 App 单独设置", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.textSecondary)
    shown.forEach { (pkg, name) ->
        val rule = prefs.apps[pkg] ?: PlaybackOverride.Default
        Column(Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(12.dp))
            .background(if (open == pkg) c.fill else androidx.compose.ui.graphics.Color.Transparent)) {
            Row(Modifier.fillMaxWidth().springClick { open = if (open == pkg) null else pkg }.padding(horizontal = 6.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                AppIcon(pkg, name, 24)
                Spacer(Modifier.width(10.dp))
                Text(name, style = RsType.body, color = c.text, modifier = Modifier.weight(1f), maxLines = 1)
                Text(if (rule == PlaybackOverride.Default) "跟默认 · ${modeTitle.getValue(prefs.mode)}" else ruleTitle.getValue(rule),
                    style = RsType.subhead, color = if (rule == PlaybackOverride.Default) c.textTertiary else c.accent)
            }
            AnimatedVisibility(open == pkg) {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(start = 6.dp, end = 6.dp, bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ruleOrder.forEach { r ->
                        ChoicePill(ruleTitle.getValue(r), rule == r, Modifier.width(80.dp)) {
                            settings.setApp(pkg, r); userConfigured(); open = null
                        }
                    }
                    // 最近外放过的会自动列出，移除了也还在，所以只给自己加的
                    if (pkg in prefs.apps && pkg !in playedNames) Text("移除", style = RsType.subhead, color = c.textTertiary,
                        modifier = Modifier.align(Alignment.CenterVertically).springClick { settings.removeApp(pkg); open = null }.padding(horizontal = 12.dp, vertical = 8.dp))
                }
            }
        }
    }
    if (appsRepo != null) AddAppRow(appsRepo, exclude = shown.map { it.first }.toSet()) { pkg, _ ->
        settings.setApp(pkg, PlaybackOverride.Default); userConfigured(); open = pkg
    }
    Text("刷视频多的 App 可以单独设成「不录音」；「不算外放」用于某个 App 总被误当成在外放",
        style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 6.dp))
}

/** “添加 App”：展开后列出手机上的 App（按最近常用排在前），可搜名字；点一个加进上面的列表并直接展开它的选项 */
@Composable
private fun AddAppRow(repo: app.resound.capture.PlaybackAppRepository, exclude: Set<String>, onPick: (String, String) -> Unit) {
    val c = Rs.colors
    var expanded by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val all by produceState<List<app.resound.capture.PlaybackApp>?>(null, expanded) {
        if (expanded && value == null) value = runCatching { repo.launchableApps() }.getOrDefault(emptyList())
    }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(12.dp)).springClick { expanded = !expanded; query = "" }
        .padding(horizontal = 6.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (expanded) "收起" else "＋ 添加 App", style = RsType.body, color = c.accent)
    }
    AnimatedVisibility(expanded) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.fill).padding(10.dp)) {
            androidx.compose.foundation.text.BasicTextField(query, { query = it }, singleLine = true,
                textStyle = RsType.body.copy(color = c.text),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(c.accent),
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(c.card).padding(horizontal = 12.dp, vertical = 10.dp),
                decorationBox = { inner ->
                    Box { if (query.isEmpty()) Text("搜索 App 名字", style = RsType.body, color = c.textTertiary); inner() }
                })
            val list = all
            when {
                list == null -> Text("正在读取…", style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(8.dp))
                else -> {
                    val q = query.trim()
                    val hits = list.filter { it.pkg !in exclude && (q.isEmpty() || it.name.contains(q, ignoreCase = true)) }
                    if (hits.isEmpty()) Text("没有找到", style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(8.dp))
                    // 列表可能上百个，限高内滚动
                    androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp).padding(top = 6.dp)) {
                        items(hits.size, key = { hits[it].pkg }) { i ->
                            val a = hits[i]
                            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).springClick { onPick(a.pkg, a.name); expanded = false }
                                .padding(horizontal = 6.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                AppIcon(a.pkg, a.name, 24)
                                Spacer(Modifier.width(10.dp))
                                Text(a.name, style = RsType.body, color = c.text, maxLines = 1)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 分档对比表，表本身就是选择器（外放声音、环境声音共用）：每行一档，三列“录音 / 转写 / 整理”打勾；点一行选中。
 * 阶梯一眼可见：每往下一档多做一步。
 */
@Composable
internal fun <T> StepTable(options: List<T>, title: (T) -> String, steps: (T) -> Int, selected: T, onSelect: (T) -> Unit) {
    val c = Rs.colors
    // 大字体时列宽和表头只放大到 1.3 倍，给左边档位名留出位置；表头用小字，不截断
    val fs = androidx.compose.ui.platform.LocalDensity.current.fontScale
    val capped = minOf(fs, 1.3f)
    val cell = Modifier.width(48.dp * capped)
    val head = RsType.caption.copy(fontSize = RsType.caption.fontSize * (capped / fs))
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            listOf("录音", "转写", "整理").forEach {
                Text(it, style = head, color = c.textTertiary, modifier = cell, softWrap = false,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center, maxLines = 1)
            }
        }
        options.forEach { m ->
            val on = m == selected
            val bg by androidx.compose.animation.animateColorAsState(if (on) c.accentSoft else androidx.compose.ui.graphics.Color.Transparent, label = "modeRow")
            val edge by androidx.compose.animation.animateColorAsState(if (on) c.accent else androidx.compose.ui.graphics.Color.Transparent, label = "modeEdge")
            Row(Modifier.fillMaxWidth().padding(top = 4.dp).clip(RoundedCornerShape(12.dp)).background(bg)
                .border(1.5.dp, edge, RoundedCornerShape(12.dp)).springClick { onSelect(m) }
                .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(title(m), style = RsType.body.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal),
                    color = if (on) c.text else c.textSecondary, modifier = Modifier.weight(1f), maxLines = 1)
                repeat(3) { i ->
                    val done = i < steps(m)
                    Text(if (done) "✓" else "–", style = RsType.body.copy(fontWeight = if (done) FontWeight.SemiBold else FontWeight.Normal),
                        color = if (done) (if (on) c.accent else c.textSecondary) else c.textTertiary, modifier = cell,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
            }
        }
    }
}

/** 设置首页“外放声音”一行的小字 */
@Composable
internal fun playbackSummary(): String {
    val settings = remember { runCatching { app.resound.AppGraph.playbackSettings }.getOrNull() } ?: return ""
    val prefs by settings.preferences.collectAsStateWithLifecycle()
    val base = when (prefs.mode) {
        PlaybackMode.NoRecord -> "外放时不录"; PlaybackMode.Skip -> "录音，不转写"
        PlaybackMode.Transcribe -> "转写，不整理"; PlaybackMode.Digest -> "照常记录"
    }
    val exceptions = prefs.apps.count { it.value != PlaybackOverride.Default }
    return if (exceptions > 0) "$base · $exceptions 个 App 例外" else base
}

/** 用户自己改过外放设置，说明已经知道可以调，首页外放提醒不再出现 */
private fun userConfigured() {
    if (app.resound.AppGraph.isPlaybackHintsReady) app.resound.AppGraph.playbackHints.turnOff()
}
