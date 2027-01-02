package app.resound.ui.today

import app.resound.data.DayLineTime
import kotlinx.datetime.toKotlinLocalDate
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.unit.sp
import app.resound.ui.theme.fade
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.zIndex
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.resound.capture.QuietRule
import app.resound.digest.MemoryEvent
import app.resound.digest.RhythmBaseline
import app.resound.transcribe.TranscriptLine
import app.resound.ui.envsound.drawEnvIcon
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.formatClock
import app.resound.ui.verify.springClick
import java.time.Instant
import java.time.LocalDate
import androidx.compose.animation.core.animateFloat
import java.time.ZoneId

/**
 * 当天节奏：只用数得准的东西——原话句子的时长、事件数、整理里提到的人名、会议场景；不用声纹分“我/别人”。
 * 媒体（电视、视频、外放）不算进说话，只在分布条上用灰色叠在柱子上。
 */
internal data class DayRhythm(
    val speechMinutes: Int,
    val events: Int,
    val people: Int,
    val meetings: Int,
    val meetingMinutes: Int,
    /** 0..23 点每小时的说话秒数 / 媒体秒数 */
    val speechByHour: List<Int>,
    val mediaByHour: List<Int>,
    val firstAt: Long,
    val lastAt: Long,
    /** 实际说话最长的一件事：句子时长之和（不含中间的安静） */
    val longest: Pair<MemoryEvent, Int>?,
    val mediaEvents: Int = 0,
    val withItems: Int = 0,
    val starred: Int = 0,
    val ideas: Int = 0,
)

private fun overlaps(l: DayLineTime, e: MemoryEvent) = l.startAt < e.endAt && l.endAt > e.startAt
private fun minutes(ms: Long) = ((ms + 59_999) / 60_000).toInt()
private fun DayLineTime.ms() = (endAt - startAt).coerceAtLeast(0)

internal fun dayRhythm(events: List<MemoryEvent>, lines: List<TranscriptLine>): DayRhythm? =
    rhythmFromTimes(events, lines.map { DayLineTime(it.startAt, it.endAt, true) })

internal fun rhythmFromTimes(events: List<MemoryEvent>, lines: List<DayLineTime>): DayRhythm? {
    val zone = ZoneId.systemDefault()
    val media = events.filter { it.isMedia() }
    val life = events.filter { !it.isMedia() }
    val (mediaLines, kept) = lines.partition { l -> media.any { overlaps(l, it) } }
    if (kept.isEmpty()) return null
    fun byHour(ls: List<DayLineTime>) = IntArray(24).also { h -> ls.forEach { h[Instant.ofEpochMilli(it.startAt).atZone(zone).hour] += (it.ms() / 1000).toInt() } }.toList()
    val meetings = life.filter { it.scene == "会议" }
    val longest = life.map { e -> e to kept.sumOf { if (overlaps(it, e)) it.ms() else 0L } }.maxByOrNull { it.second }
        ?.takeIf { it.second >= 60_000 }?.let { it.first to minutes(it.second) }
    return DayRhythm(
        speechMinutes = minutes(kept.sumOf { it.ms() }),
        events = life.size,
        people = life.flatMap { it.people }.filter { it != "我" && it.isNotBlank() }.toSet().size,
        meetings = meetings.size,
        meetingMinutes = minutes(kept.filter { l -> meetings.any { overlaps(l, it) } }.sumOf { it.ms() }),
        speechByHour = byHour(kept), mediaByHour = byHour(mediaLines),
        firstAt = kept.minOf { it.startAt }, lastAt = kept.maxOf { it.endAt },
        longest = longest,
        mediaEvents = media.size,
        withItems = life.count(TimelineFilter.HasItems::matches),
        starred = life.count { it.starred },
        ideas = life.sumOf { e -> e.items.count { it.category == "灵感" } },
    )
}

/** “比平时多 30%”：至少 3 天记录才有平时；差别不到 15% 不显示 */
private fun compare(today: Int, usual: Int?): String? {
    if (usual == null || usual <= 0) return null
    // 只在变化很大（多一半或少一半）时给一个小箭头，不写百分比，免得“平时”天数少时比例夸张
    val pct = ((today - usual) * 100f / usual).toInt()
    return when { pct >= 50 -> "↑"; pct <= -50 -> "↓"; else -> null }
}

/** 停录时段（如睡眠）当天落在哪些小时，分布条上用浅底标出 */
private fun quietHours(rules: List<QuietRule>, date: LocalDate): Map<Int, String> = buildMap {
    rules.filter { it.enabled }.forEach { r ->
        val spans = if (r.endMinute <= r.startMinute) listOf(
            (r.startMinute / 60..23).takeIf { kotlinx.datetime.DayOfWeek.valueOf(date.dayOfWeek.name) in r.days },
            (0 until (r.endMinute + 59) / 60).takeIf { kotlinx.datetime.DayOfWeek.valueOf(date.minusDays(1).dayOfWeek.name) in r.days })
        else listOf((r.startMinute / 60 until (r.endMinute + 59) / 60).takeIf { kotlinx.datetime.DayOfWeek.valueOf(date.dayOfWeek.name) in r.days })
        spans.filterNotNull().forEach { span -> span.forEach { putIfAbsent(it, r.name) } }
    }
}

/**
 * 今天页“今日节奏”：说话 · 件事 · 提到几人 · 开会；数字可点（点了筛选时间线）；柱子可点（跳到那个小时）。
 * 说话不到 5 分钟的日子只显示一行。
 */
@Composable
internal fun RhythmCard(rhythm: DayRhythm?, date: LocalDate,
                        onFilter: (TimelineFilter) -> Unit, onHour: (Int) -> Unit, onOpen: (MemoryEvent) -> Unit, onPeople: () -> Unit = {},
                        meetings: List<app.resound.skills.SkillCard> = emptyList(), onMeetings: (List<app.resound.skills.SkillCard>) -> Unit = {},
                        onEnv: (app.resound.envsound.EnvSpan) -> Unit = {},
                        /** 屏幕时间：0..23 点每小时用手机的分钟数；没开屏幕时间或首页不显示时为 null */
                        screenByHour: List<Int>? = null,
                        /** 卡 202：夜里记录开着时，睡着的小时画成夜空紫，下面色带睡眠和手机合成一条 */
                        night: app.resound.ui.night.NightRhythmUi? = null,
                        onScreen: () -> Unit = {}) {
    val c = Rs.colors
    // 还没说话但已经有昨晚的睡眠：照样画图，数字都是 0
    val r = rhythm ?: if (night?.day != null) EmptyRhythm else return
    val base by remember(date) { if (app.resound.AppGraph.isRhythmReady) app.resound.AppGraph.rhythm.baseline(date.toKotlinLocalDate()) else kotlinx.coroutines.flow.flowOf(null) }
        .collectAsStateWithLifecycle(initialValue = null)
    val rules = if (app.resound.AppGraph.isQuietScheduleReady) app.resound.AppGraph.quietSchedule.rules.collectAsStateWithLifecycle().value else emptyList()
    // 待转写的段数上面录音卡已经写了，这里不再重复
    val pending = ""
    // 点标题收起成一行 / 展开；记住上次的选择
    val prefs = androidx.compose.ui.platform.LocalContext.current.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE)
    var collapsed by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(prefs.getBoolean("rhythmCollapsed", false)) }
    RsCard(Modifier.animateContentSize(androidx.compose.animation.core.spring(stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow)),
        padding = PaddingValues(start = 16.dp, end = 10.dp, top = 10.dp, bottom = 6.dp)) {
        val toggle = { collapsed = !collapsed; prefs.edit().putBoolean("rhythmCollapsed", collapsed).apply() }
        Row(Modifier.fillMaxWidth().springClick(toggle), verticalAlignment = Alignment.CenterVertically) {
            Text("今日节奏" + pending, style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.textTertiary)
            // 收起时标题这一行直接带上概要和一条迷你分布，一眼看完
            if (collapsed && r.speechMinutes >= 5) {
                Text("  提到 ${r.people} 人 · 灵感 ${r.ideas} · 待办 ${r.withItems} · 会议 ${meetings.size}", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.text,
                    maxLines = 1, modifier = Modifier.weight(1f))
                MiniBars(r, Modifier.padding(end = 8.dp).size(width = 64.dp, height = 16.dp))
            } else Spacer(Modifier.weight(1f))
            night?.let { app.resound.ui.night.NightChip(it); Spacer(Modifier.size(6.dp)) }
            if (r.speechMinutes >= 5) FoldButton(collapsed)
        }
        if (collapsed && r.speechMinutes >= 5) return@RsCard
        if (r.speechMinutes < 5) {
            Spacer(Modifier.height(4.dp))
            Text("今天说话 ${r.speechMinutes} 分钟 · ${r.events} 件事", style = RsType.subhead, color = c.textSecondary)
            if (night?.day == null) return@RsCard
        } else {
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth().padding(end = 6.dp)) {
            // 说话时长和件数在上面的录音卡里，这里只放它没有的，同一屏每个数字只出现一次
            // 四个都能点，点了筛出对应的事，和下面的筛选胶囊一一对应；为 0 时显示浅灰的 0，位置不变
            Stat("提到", r.people, "人", compare(r.people, base?.people), Modifier.weight(1f)) { if (r.people > 0) onPeople() }
            Stat("灵感", r.ideas, "条", null, Modifier.weight(1f)) { if (r.ideas > 0) onFilter(TimelineFilter.Ideas) }
            Stat("待办", r.withItems, "个", null, Modifier.weight(1f)) { if (r.withItems > 0) onFilter(TimelineFilter.HasItems) }
            // 会议按今天生成的会议纪要卡数：一张卡一场会，比按事件数准
            Stat("会议", meetings.size, "场", null, Modifier.weight(1f)) { if (meetings.isNotEmpty()) onMeetings(meetings) }
        }
        }
        Spacer(Modifier.height(12.dp))
        Box(Modifier.padding(end = 6.dp)) { HourBars(r, date, rules, onHour, onEnv, screenByHour, night?.day, onScreen) }
        if (night != null) Box(Modifier.padding(end = 6.dp)) {
            Column {
                app.resound.ui.night.NightPendingLine(night)
                app.resound.ui.night.NapLines(night)
            }
        }
    }
}

private val EmptyRhythm = DayRhythm(0, 0, 0, 0, 0, List(24) { 0 }, List(24) { 0 }, 0, 0, null)

private fun openNight(d: kotlinx.datetime.LocalDate) { app.resound.ui.night.NightUi.openDate = LocalDate.of(d.year, d.monthNumber, d.dayOfMonth) }

/** 一格数字：数字大、单位小一号灰色，底部对齐；为 0 时数字变浅灰，格式不变 */
@Composable
private fun Stat(label: String, count: Int, unit: String, delta: String?, modifier: Modifier, onClick: () -> Unit) {
    val c = Rs.colors
    // 不裁圆角：圆角会切掉“提”字左下那一点这类贴边的笔画
    // 每格在自己那四分之一里居中，整排和下面铺满的分布图对称
    Column(modifier.springClick(onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(androidx.compose.ui.text.buildAnnotatedString {
            // 为 0 时格式不变（同样大小的数字 + 单位），只把数字调成浅灰，四格看起来是同一套
            withStyle(androidx.compose.ui.text.SpanStyle(color = if (count == 0) c.textTertiary.fade(0.6f) else c.text, fontWeight = FontWeight.SemiBold)) { append("$count") }
            withStyle(androidx.compose.ui.text.SpanStyle(color = c.textTertiary, fontSize = RsType.caption.fontSize, fontWeight = FontWeight.Normal)) { append(" $unit") }
        }, style = RsType.title, maxLines = 1, modifier = Modifier.height(30.dp).wrapContentHeight(Alignment.Bottom))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = RsType.caption, color = c.textTertiary, maxLines = 1)
            delta?.let { Text(" $it", style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = if (it == "↑") c.accent else c.textTertiary, maxLines = 1) }
        }
    }
}

/**
 * 0～24 点的说话分布：每天位置固定，今天和昨天能直接对上。
 * 说话主色（最多的那个小时更深）、媒体灰色叠在上面、停录时段浅底；数字只标 0·6·12·18·24，3·9·15·21 只画淡刻度。
 * 点柱子跳到那个时段；按住显示“15 点 · 说话 12 分钟”，按住左右滑跟着手指看。
 * 开了环境音识别时，柱子下面一排小图标标出当时的环境（连着几小时相同只画一个），柱顶小圆点是敲门、狗叫这类特别声音。
 */
@Composable
private fun HourBars(r: DayRhythm, date: LocalDate, rules: List<QuietRule>, onHour: (Int) -> Unit, onEnv: (app.resound.envsound.EnvSpan) -> Unit,
                     screen: List<Int>? = null, night: app.resound.night.NightDays.Day? = null, onScreen: () -> Unit = {}) {
    val c = Rs.colors
    val quiet = remember(rules, date) { quietHours(rules, date) }
    val totals = (0..23).map { r.speechByHour[it] + r.mediaByHour[it] }
    val max = (totals.maxOrNull() ?: 1).coerceAtLeast(1)
    val peak = (0..23).maxByOrNull { r.speechByHour[it] } ?: 0
    var hover by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<Int?>(null) }
    // 环境音识别：说话够多、环境也够多的小时才画图标，按住柱子时一起显示时长
    val env = app.resound.ui.envsound.rememberHourSounds(date)
    val spans = remember(env, r) { app.resound.envsound.envSpans(r.speechByHour, env) }
    // 按住某个环境图标：那段的柱子保持原样，其余变淡
    var lit by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<app.resound.envsound.EnvSpan?>(null) }
    // 有特别声音时柱子整体让出顶上一点，放小圆点
    val head = if (env.values.any { it.sounds.isNotEmpty() }) 6.dp else 0.dp
    val barArea = 44.dp - head
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    fun bias(h: Float) = (h / 24f) * 2f - 1f
    Column {
        val width = androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(1) }
        fun hourAt(x: Float) = ((x / width.intValue.coerceAtLeast(1)) * 24).toInt().coerceIn(0, 23)
        Box(Modifier.fillMaxWidth().height(44.dp)) {
        Row(Modifier.fillMaxWidth().height(44.dp)
            .onSizeChanged { width.intValue = it.width }
            .pointerInput(r) {
                detectTapGestures(
                    onTap = { o ->
                        val h = hourAt(o.x)
                        // 睡着的小时打开那一夜；其余照旧跳到时间线
                        val nd = night?.hours?.get(h)?.takeIf { it.asleep }?.date
                        val hs = date.atStartOfDay(java.time.ZoneId.systemDefault()).plusHours(h.toLong()).toInstant().toEpochMilli()
                        if (nd != null && app.resound.ui.night.NightUi.openNapIn(hs, hs + 3_600_000)) Unit
                        else if (nd != null) openNight(nd) else if (totals[h] > 0) onHour(h)
                    },
                    onLongPress = { o -> hover = hourAt(o.x); haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress) },
                    onPress = { tryAwaitRelease(); hover = null },
                )
            }
            .pointerInput(r) {
                detectDragGesturesAfterLongPress(onDragEnd = { hover = null }, onDragCancel = { hover = null }) { change, _ ->
                    val h = hourAt(change.position.x); if (h != hover) hover = h
                }
            },
            horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.Bottom) {
            (0..23).forEach { h ->
                val speech = r.speechByHour[h]; val mediaS = r.mediaByHour[h]; val total = speech + mediaS
                val fade by androidx.compose.animation.core.animateFloatAsState(if (lit?.let { h !in it.from..it.to } == true) 0.3f else 1f, label = "lit")
                Box(Modifier.weight(1f).fillMaxHeight().graphicsLayer { alpha = fade }.clip(RoundedCornerShape(3.dp))
                    .background(if (h in quiet) c.separator.fade(0.35f) else androidx.compose.ui.graphics.Color.Transparent),
                    contentAlignment = Alignment.BottomCenter) {
                    val nh = night?.hours?.get(h)
                    if (nh?.asleep == true) {
                        // 睡着的小时：说话柱本来是空的，改画夜里——矮柱表示在睡，鼾声越多越高越深
                        val snore = (nh.snoreMinutes / 60f).coerceIn(0f, 1f)
                        val nightH = barArea * (0.18f + 0.82f * snore)
                        Box(Modifier.fillMaxWidth().height(nightH).clip(RoundedCornerShape(2.dp))
                            .background(androidx.compose.ui.graphics.lerp(app.resound.ui.night.SleepColor, app.resound.ui.night.SnoreColor, (snore * 2f).coerceAtMost(1f))
                                .copy(alpha = if (h == hover) 1f else 0.85f)))
                        if (nh.talk) Box(Modifier.padding(bottom = nightH + 2.dp).size(4.dp).clip(androidx.compose.foundation.shape.CircleShape).background(c.good))
                    } else {
                    val barH = if (total == 0) barArea * 0.06f else barArea * (total / max.toFloat()).coerceIn(0.12f, 1f)
                    if (total == 0) Box(Modifier.fillMaxWidth().height(barH).clip(RoundedCornerShape(2.dp)).background(c.separator))
                    else Column(Modifier.fillMaxWidth().height(barH)) {
                        if (mediaS > 0) Box(Modifier.fillMaxWidth().weight(mediaS.toFloat()).clip(RoundedCornerShape(topStart = 2.dp, topEnd = 2.dp)).background(c.textTertiary.fade(0.45f)))
                        if (speech > 0) Box(Modifier.fillMaxWidth().weight(speech.toFloat()).clip(RoundedCornerShape(2.dp))
                            .background(if (h == peak || h == hover || lit != null) c.accent else c.accent.copy(alpha = 0.35f)))
                    }
                    if (env[h]?.sounds?.isNotEmpty() == true)
                        Box(Modifier.padding(bottom = barH + 2.dp).size(4.dp).clip(androidx.compose.foundation.shape.CircleShape).background(c.accent))
                    }
                }
            }
        }
        // 按住柱子：详情用胶囊浮在柱子上方（手指在下面，不会挡住）
        hover?.let { h ->
            val talk = (r.speechByHour[h] + 59) / 60; val media = (r.mediaByHour[h] + 59) / 60
            Box(Modifier.align(androidx.compose.ui.BiasAlignment(bias(h + 0.5f).coerceIn(-0.72f, 0.72f), -1f))
                .offset(y = (-34).dp).zIndex(2f)
                .shadow(if (c.isDark) 0.dp else 8.dp, androidx.compose.foundation.shape.CircleShape, ambientColor = c.shadow, spotColor = c.shadow)
                .clip(androidx.compose.foundation.shape.CircleShape).background(c.accent).padding(horizontal = 12.dp, vertical = 5.dp)) {
                val nh = night?.hours?.get(h)?.takeIf { it.sleepMinutes > 0 }
                Text("$h 点 · " + (if (nh != null) "睡着 ${nh.sleepMinutes} 分钟" + (if (nh.snoreMinutes > 0) " · 鼾声 ${nh.snoreMinutes} 分钟" else "") + (if (nh.talk) " · 有梦话" else "") + (if (talk > 0) " · 说话 $talk 分钟" else "")
                    else if (talk > 0) "说话 $talk 分钟" else "没有说话") + (if (media > 0) " · 媒体 $media 分钟" else "") + (quiet[h]?.let { " · $it" } ?: "") +
                    envHint(h, spans, env).joinToString("") { " · $it" } +
                    (screen?.getOrNull(h)?.takeIf { it > 0 }?.let { " · 手机 $it 分钟" } ?: ""),
                    style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = c.onAccent, maxLines = 1)
            }
        }
        // 按住环境图标：说这一段是什么、几点到几点、合计多久
        lit?.let { s ->
            Box(Modifier.align(androidx.compose.ui.BiasAlignment(bias((s.from + s.to + 1) / 2f).coerceIn(-0.72f, 0.72f), -1f))
                .offset(y = (-34).dp).zIndex(2f)
                .shadow(if (c.isDark) 0.dp else 8.dp, androidx.compose.foundation.shape.CircleShape, ambientColor = c.shadow, spotColor = c.shadow)
                .clip(androidx.compose.foundation.shape.CircleShape).background(c.accent).padding(horizontal = 12.dp, vertical = 5.dp)) {
                Text("${s.tag.title} · ${s.from}–${s.to + 1} 点 · 约 ${(s.ms + 59_999) / 60_000} 分钟",
                    style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = c.onAccent, maxLines = 1)
            }
        }
        // 看今天时，现在的位置画一条细竖线：右边是还没到的时间，不是漏录
        if (date == LocalDate.now()) {
            val now = java.time.LocalTime.now()
            Box(Modifier.align(androidx.compose.ui.BiasAlignment(bias(now.hour + now.minute / 60f), 0f)).size(width = 1.5.dp, height = 44.dp)
                .background(c.accent.copy(alpha = 0.6f)))
        }
        }
        if (spans.isNotEmpty()) EnvIcons(spans, lit, { lit = it }, onEnv)
        // 屏幕时间：柱子下面一条细色带，每小时一格，手机用得越多颜色越深；和上面的说话柱共用时间轴，按住柱子时一起报分钟数
        if (night != null) NightPhoneBand(date, screen, night, hover, onScreen)
        else if (screen != null) {
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth().height(6.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                (0..23).forEach { h ->
                    val m = screen.getOrElse(h) { 0 }
                    Box(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(2.dp))
                        .background(if (m == 0) c.separator.fade(0.5f) else phoneTint(c).copy(alpha = if (h == hover) 1f else 0.2f + 0.8f * (m / 30f).coerceIn(0f, 1f))))
                }
            }
        }
        // 刻度：3·9·15·21 淡竖线，0·6·12·18·24 写数字
        Box(Modifier.fillMaxWidth().height(4.dp)) {
            listOf(3, 9, 15, 21).forEach { h ->
                Box(Modifier.align(androidx.compose.ui.BiasAlignment(bias(h.toFloat()), -1f)).size(width = 1.dp, height = 4.dp).background(c.separator))
            }
        }
        Box(Modifier.fillMaxWidth().height(16.dp)) {
            listOf(0, 6, 12, 18, 24).forEach { t ->
                Text("$t", style = RsType.caption.copy(fontSize = 11.sp, lineHeight = 14.sp), color = c.textTertiary, maxLines = 1,
                    modifier = Modifier.align(androidx.compose.ui.BiasAlignment(bias(t.toFloat()), 0f)))
            }
        }
        quiet.values.firstOrNull()?.let { name ->
            Text("浅底为停录时段（$name）", style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 2.dp))
        }
    }
}

/** 按住柱子时的环境说明：够画图标的才说时长，特别声音照说 */
private fun envHint(h: Int, spans: List<app.resound.envsound.EnvSpan>, env: Map<Int, app.resound.envsound.HourSound>): List<String> =
    listOfNotNull(spans.firstOrNull { h in it.from..it.to }?.let { s -> "${s.tag.title}约 ${((env[h]?.tagMs?.get(s.tag) ?: 0L) + 59_999) / 60_000} 分钟" }) +
        env[h]?.sounds.orEmpty().map { "有${it.title}" }

/**
 * 柱子下面一排环境图标：每段在起始那根柱子下面画一个，跨几小时就往右拖一道淡线到最后一根。
 * 点图标筛出这段时间的事；按住让这段的柱子亮、其余变淡，并弹出说明。
 */
@Composable
private fun EnvIcons(spans: List<app.resound.envsound.EnvSpan>, lit: app.resound.envsound.EnvSpan?,
                     onLit: (app.resound.envsound.EnvSpan?) -> Unit, onPick: (app.resound.envsound.EnvSpan) -> Unit) {
    val c = Rs.colors
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    var width by androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(1) }
    // 图标比一根柱子宽，点到旁边一格也算
    fun spanAt(x: Float): app.resound.envsound.EnvSpan? {
        val h = ((x / width.coerceAtLeast(1)) * 24).toInt().coerceIn(0, 23)
        return spans.filter { h in it.from - 1..it.to + 1 }.minByOrNull { if (h in it.from..it.to) 0 else 1 }
    }
    androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().padding(top = 3.dp).height(13.dp)
        .onSizeChanged { width = it.width }
        .pointerInput(spans) {
            detectTapGestures(
                onTap = { o -> spanAt(o.x)?.let(onPick) },
                onLongPress = { o -> spanAt(o.x)?.let { onLit(it); haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress) } },
                onPress = { tryAwaitRelease(); onLit(null) },
            )
        }) {
        // 和上面柱子同样的排法：24 格，格间 2dp
        val gap = 2.dp.toPx(); val w = (size.width - gap * 23) / 24
        fun cx(h: Int) = h * (w + gap) + w / 2
        val side = 11.dp.toPx(); val y = size.height / 2
        spans.forEach { s ->
            val color = if (s == lit) c.accent else c.textTertiary
            val x = cx(s.from).coerceIn(side / 2, size.width - side / 2)
            if (s.to > s.from) drawLine(color.copy(alpha = if (s == lit) 0.8f else 0.35f), androidx.compose.ui.geometry.Offset(x + side / 2 + 2.dp.toPx(), y),
                androidx.compose.ui.geometry.Offset(cx(s.to) + w / 2, y), 1.5.dp.toPx(), androidx.compose.ui.graphics.StrokeCap.Round)
            drawEnvIcon(s.tag, color, androidx.compose.ui.geometry.Offset(x, y), side)
        }
    }
}


/** 收起/展开：淡色小圆钮，里面一个细箭头，切换时转半圈 */
@Composable
private fun FoldButton(collapsed: Boolean) {
    val c = Rs.colors
    val turn by androidx.compose.animation.core.animateFloatAsState(if (collapsed) 0f else 180f,
        androidx.compose.animation.core.spring(dampingRatio = 0.6f, stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow), label = "fold")
    Box(Modifier.size(24.dp).clip(androidx.compose.foundation.shape.CircleShape).background(c.accentSoft), contentAlignment = Alignment.Center) {
        androidx.compose.foundation.Canvas(Modifier.size(10.dp).graphicsLayer { rotationZ = turn }) {
            val w = size.width; val h = size.height
            val path = androidx.compose.ui.graphics.Path().apply { moveTo(w * 0.15f, h * 0.35f); lineTo(w * 0.5f, h * 0.7f); lineTo(w * 0.85f, h * 0.35f) }
            drawPath(path, c.accent, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.8.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round,
                join = androidx.compose.ui.graphics.StrokeJoin.Round))
        }
    }
}

/** 收起时标题行里的迷你分布：24 根细柱，最多的那根用主色 */
@Composable
private fun MiniBars(r: DayRhythm, modifier: Modifier) {
    val c = Rs.colors
    val totals = (0..23).map { r.speechByHour[it] }
    val max = (totals.maxOrNull() ?: 1).coerceAtLeast(1)
    val peak = totals.indexOf(totals.max())
    androidx.compose.foundation.Canvas(modifier) {
        val gap = 1.dp.toPx(); val w = (size.width - gap * 23) / 24
        totals.forEachIndexed { h, v ->
            val bh = if (v == 0) size.height * 0.08f else size.height * (v / max.toFloat()).coerceIn(0.15f, 1f)
            drawRoundRect(if (h == peak) c.accent else c.accent.copy(alpha = 0.35f),
                topLeft = androidx.compose.ui.geometry.Offset(h * (w + gap), size.height - bh), size = androidx.compose.ui.geometry.Size(w, bh),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(w / 2))
        }
    }
}

/** 屏幕时间的颜色：沉稳的灰蓝，和说话的橙色分开，夜间略亮 */
internal fun phoneTint(c: app.resound.ui.theme.RsColors) =
    if (c.isDark) androidx.compose.ui.graphics.Color(0xFF8FA8DA) else androidx.compose.ui.graphics.Color(0xFF6B8AC9)


/**
 * 睡眠和手机合成一条色带：手机按小时一格（越深用得越多），睡眠是连续的夜空紫（鼾声更深），
 * 半夜醒来那段切成灰蓝。睡着时不会用手机，两样正好互补。看着 6dp，能点的范围上下放宽。
 * 点紫色段打开那一夜，点灰蓝段打开屏幕使用详情。正在记的那一夜末端轻轻闪。
 */
@Composable
private fun NightPhoneBand(date: LocalDate, screen: List<Int>?, night: app.resound.night.NightDays.Day, hover: Int?, onScreen: () -> Unit) {
    val c = Rs.colors
    val zone = ZoneId.systemDefault()
    val dayStart = remember(date) { date.atStartOfDay(zone).toInstant().toEpochMilli() }
    val dayEnd = remember(date) { date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() }
    val phone = phoneTint(c); val empty = c.separator.fade(0.5f)
    val sleep = app.resound.ui.night.SleepColor; val snore = app.resound.ui.night.SnoreColor
    val live = night.parts.any { it.live }
    // 只有正在记的那一夜才闪；不在记时不建无限动画，免得亮屏时每帧白白重画
    val pulse = if (live) androidx.compose.animation.core.rememberInfiniteTransition(label = "nightLive").animateFloat(0.45f, 1f,
        androidx.compose.animation.core.infiniteRepeatable<Float>(androidx.compose.animation.core.tween(1100), androidx.compose.animation.core.RepeatMode.Reverse), label = "pulse") else null
    androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(14.dp).pointerInput(night, screen) {
        detectTapGestures { o ->
            val at = dayStart + ((o.x / size.width) * (dayEnd - dayStart)).toLong()
            val nd = night.nightAt(at)
            if (nd != null && app.resound.ui.night.NightUi.openNapIn(at, at + 1)) Unit
            else if (nd != null) openNight(nd)
            else if ((screen?.getOrNull(((o.x / size.width) * 24).toInt().coerceIn(0, 23)) ?: 0) > 0) onScreen()
        }
    }) {
        val w = size.width; val top = 4.dp.toPx(); val bh = 6.dp.toPx(); val gap = 2.dp.toPx()
        val cell = (w - gap * 23) / 24
        val r = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx())
        for (h in 0..23) {
            val m = screen?.getOrElse(h) { 0 } ?: 0
            val color = if (m == 0) empty else phone.copy(alpha = if (h == hover) 1f else 0.2f + 0.8f * (m / 30f).coerceIn(0f, 1f))
            drawRoundRect(color, androidx.compose.ui.geometry.Offset(h * (cell + gap), top), androidx.compose.ui.geometry.Size(cell, bh), r)
        }
        fun x(t: Long) = ((t - dayStart).toFloat() / (dayEnd - dayStart) * w).coerceIn(0f, w)
        val last = night.parts.filter { it.live }.maxOfOrNull { it.end }
        night.parts.forEach { p ->
            val a = x(p.start); val b = maxOf(x(p.end), a + 1.5f)
            val base = when (p.kind) {
                app.resound.night.NightDays.Kind.Sleep -> sleep
                app.resound.night.NightDays.Kind.Snore -> snore
                app.resound.night.NightDays.Kind.Awake -> phone
            }
            val alpha = if (live && p.live && p.end == last) pulse?.value ?: 1f else 1f
            drawRect(base.copy(alpha = base.alpha * alpha), androidx.compose.ui.geometry.Offset(a, top), androidx.compose.ui.geometry.Size(b - a, bh))
        }
    }
}
