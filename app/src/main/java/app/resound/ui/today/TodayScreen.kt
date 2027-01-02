package app.resound.ui.today

import app.resound.data.DayLineTime
import app.resound.transcribe.RoomTranscriptRepository
import app.resound.transcribe.TranscriptStatus
import kotlinx.coroutines.flow.map
import app.resound.digest.RoomMemoryRepository
import app.resound.ui.envsound.EventSoundIcons
import app.resound.ui.envsound.SoundBadge
import app.resound.ui.items.RenamePersonSheet
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.datetime.toKotlinLocalDate
import androidx.compose.foundation.gestures.detectTapGestures
import app.resound.ui.theme.fade
import app.resound.ui.ScrollTopButton
import app.resound.ui.swipeTabs
import app.resound.ui.things.recent
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.offset
import kotlin.math.roundToInt
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import app.resound.ui.verify.StableBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.CircularProgressIndicator
import android.widget.Toast
import app.resound.capture.CaptureStatsRepository
import app.resound.transcribe.TranscriptRepository
import app.resound.PipelineProgress.Stage
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.resound.capture.CaptureController
import app.resound.capture.CaptureState
import app.resound.digest.DigestSettings
import app.resound.digest.ItemStatus
import app.resound.digest.hasTime
import app.resound.digest.MemoryEvent
import app.resound.digest.MemoryItem
import app.resound.digest.MemoryRepository
import app.resound.ui.context.label
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.transcript.SpeakerLines
import app.resound.ui.transcript.ProgressRing
import app.resound.ui.transcript.runLabel
import app.resound.ui.verify.BreathingWave
import app.resound.ui.verify.DaySwitcher
import app.resound.ui.verify.Dot
import app.resound.ui.verify.RsCard
import app.resound.ui.settings.CustomModelForm
import app.resound.ui.settings.SettingsInput
import app.resound.digest.AndroidDigestSettings
import app.resound.ui.verify.Pill
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.Section
import app.resound.ui.verify.formatClock
import app.resound.ui.verify.springClick
import app.resound.ui.verify.ThemeModePill
import app.resound.ui.theme.ThemeMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** 今天：录音小状态 → 待确认 → 一天的时间线（事件卡片）。点卡片看详情。 */
@Composable
fun TodayScreen(
    capture: CaptureController,
    stats: CaptureStatsRepository,
    transcripts: TranscriptRepository,
    memory: MemoryRepository,
    settings: DigestSettings,
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    bottomPadding: Dp,
) {
    val c = Rs.colors
    var dayOffset by remember { mutableIntStateOf(0) }
    val date = remember(dayOffset) { LocalDate.now().minusDays(dayOffset.toLong()) }
    val events by remember(date) { memory.events(date.toKotlinLocalDate()) }.collectAsStateWithLifecycle(initialValue = null)
    val pending by remember { memory.pendingItems() }.collectAsStateWithLifecycle(initialValue = emptyList())
    // 卡 079：寻物的待确认和待办的放在一起；3 天前的只在寻物页
    val things = remember { app.resound.ui.things.thingRepo() }
    val thingPendingAll by remember { things.pending() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val thingPending = thingPendingAll.filter { it.recent() }
    var openedThingRecord by remember { mutableStateOf<app.resound.things.ThingRecord?>(null) }
    val pendingCount = pending.size + thingPending.size
    val hasKey by settings.hasKey.collectAsStateWithLifecycle()
    val day by remember(date) { stats.dayStats(date) }.collectAsStateWithLifecycle(initialValue = null)
    var opened by remember { mutableStateOf<MemoryEvent?>(null) }
    var openedItem by remember { mutableStateOf<MemoryItem?>(null) }
    val skills = remember { app.resound.ui.skills.skillRepo() }
    val cards by remember(date) { skills.cards(date.toKotlinLocalDate()) }.collectAsStateWithLifecycle(initialValue = emptyList())
    var openedCard by remember { mutableStateOf<app.resound.skills.SkillCard?>(null) }
    var openedImport by remember { mutableStateOf<Long?>(null) }
    var deleting by remember { mutableStateOf<MemoryEvent?>(null) }
    val deleteNow = rememberDeleteEvent(memory)
    // 看事件只取时间，不加载原话正文、说话人和录音路径。预览仓库仍可提供完整的模拟数据。
    val dayLines by remember(transcripts, date) {
        val day = date.toKotlinLocalDate()
        if (transcripts is RoomTranscriptRepository) transcripts.dayLineTimes(day)
        else transcripts.day(day).map { rows ->
            rows.flatMap { row -> row.lines.map { DayLineTime(it.startAt, it.endAt, row.status == TranscriptStatus.Done) } }
        }
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val importing = app.resound.ui.importer.importBannerShown()

    val list = events.orEmpty()
    // 筛选：全部 / 重点 / 有待办 / 会议 / 媒体 / 提到的人；换一天回到全部。筛选时技能卡不显示
    var filter by remember(date) { mutableStateOf<TimelineFilter>(TimelineFilter.All) }
    val filterOptions = remember(list, filter, cards) { timelineFilters(list, filter, cards.count { it.skillId == "meeting" }) }
    var renamePerson by remember(date) { mutableStateOf<TimelineFilter.Person?>(null) }
    var peopleOpen by remember { mutableStateOf(false) }
    var meetingList by remember { mutableStateOf<List<app.resound.skills.SkillCard>?>(null) }
    LaunchedEffect(filterOptions) { if (filterOptions.none { it.first == filter }) filter = TimelineFilter.All }
    val shownEvents = if (filter == TimelineFilter.All) list else list.filter(filter::matches)
    // 时间线按时段分组；技能卡（会议、收工打卡等）按时间插进对应时段，只占一行提示
    val newestFirst = list.size > 1 && list.first().startAt > list.last().startAt
    // 筛选时技能卡不显示；筛“会议”时把会议纪要卡一起显示
    // 当天的事还没读出来时，卡片也先不显示：卡片读得快，否则一打开时间线上会只闪一下会议纪要
    val shownCards = if (events == null) emptyList() else
        when (filter) { TimelineFilter.All -> cards; TimelineFilter.Meeting -> cards.filter { it.skillId == "meeting" }; else -> emptyList() }
    // 导入的录音在时间线上只占一张卡：这段时间整理出的事和它的纪要收进卡里
    val records = if (app.resound.AppGraph.isImportKindsReady) remember(date) { app.resound.AppGraph.importKinds.records(date.toKotlinLocalDate()) }.collectAsStateWithLifecycle(initialValue = emptyList()).value else emptyList()
    // 卡 325：换到哪个筛选，一次导入都只占一张卡；筛选时只留有事件符合的
    val folded = records
    // 卡 324：按原话来源归到导入，不按时间；手机同时录到的事照常单独显示。归属还没读出来的一瞬间先按时间放，免得闪
    val foldedIds = folded.map { it.id }
    val importOf by remember(foldedIds) { app.resound.ui.importer.importEventOwners(foldedIds) }.collectAsStateWithLifecycle(initialValue = null)
    val inImport: (MemoryEvent) -> app.resound.importer.ImportRecord? = { e ->
        val owners = importOf
        if (owners == null) folded.firstOrNull { e.startAt >= it.startAt && e.startAt < it.endAt } else owners[e.id]?.let { id -> folded.firstOrNull { it.id == id } }
    }
    val dayTopics = if (app.resound.AppGraph.isTopicsReady) remember(date) { app.resound.AppGraph.topics.observeDay(date.toKotlinLocalDate()) }
        .collectAsStateWithLifecycle(initialValue = emptyList()).value else emptyList()
    val pendingTopics = if (filter == TimelineFilter.All) dayTopics.filter {
        app.resound.topic.core.TopicProcessingRules.pending(it) && it.eventId == null
    }.map { TimelineEntry.TopicPending(it) } else emptyList()
    val importEntries = folded.map { rec -> TimelineEntry.Import(rec, shownEvents.filter { inImport(it) == rec }) }
        .filter { filter == TimelineFilter.All || it.events.isNotEmpty() }
    // 卡 199：同步文件夹里列出、还没转写的录音（只在“全部”时显示）
    val listedEntries = if (filter == TimelineFilter.All && app.resound.AppGraph.isCallRecordingReady) remember(date) {
        val zone = java.time.ZoneId.systemDefault()
        app.resound.AppGraph.folderRecordings.between(date.atStartOfDay(zone).toInstant().toEpochMilli(), date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
    }.collectAsStateWithLifecycle(initialValue = emptyList()).value.filter { it.state != app.resound.importer.ListedState.Imported }
        .map { TimelineEntry.Listed(it) } else emptyList()
    val entries = (shownEvents.filter { inImport(it) == null }.map { TimelineEntry.Event(it) } +
        shownCards.filter { c -> folded.none { it.cardId == c.id } }.map { TimelineEntry.Card(it) } + importEntries + pendingTopics + listedEntries)
        .let { l -> if (newestFirst) l.sortedByDescending { it.at } else l.sortedBy { it.at } }
    val groups = entries.groupBy { partOfDay(it.at) }.toList()
    // 卡 297（#99）：时间线的另一种看法“原话”——同一天转写好的原话按时段排，不用等整理；换一天、重进首页都回到“事件”
    var wantRaw by remember(date) { mutableStateOf(false) }
    var jumpToPart by remember(date) { mutableStateOf<String?>(null) }
    // 首次切换时等当天原话就绪再换列表，避免空列表把当前位置重置到顶部。
    val rawDay = if (wantRaw) androidx.compose.runtime.key(date) {
        remember(transcripts, date) { transcripts.day(date.toKotlinLocalDate()) }
            .collectAsStateWithLifecycle(initialValue = null).value
    } else null
    val rawMode = rawDay != null
    val segments = rawDay.orEmpty()
    // 只数看的这一天，不把别的日子没整理的算进来；今天已有事件时用不上，不查，省得录音中首页跟着重画
    val waitingCount = if (dayOffset == 0 && list.isNotEmpty()) 0 else remember(date) { memory.waitingLines(date.toKotlinLocalDate()).map { it.size } }
        .collectAsStateWithLifecycle(initialValue = 0).value
    val rawLineCount = remember(dayLines) { dayLines.count { it.done } }
    // 只在看“原话”时才排列表、查整理状态：看“事件”时不多花一点电，录音中原话不断更新也不会让首页跟着重画
    val rawList = if (rawMode) remember(segments, newestFirst) { rawItems(segments, newestFirst) } else emptyList()
    val untranscribed = if (rawMode) app.resound.transcribe.SegmentDigestRules.untranscribed(segments) else 0
    val waitingLines = if (!rawMode) emptySet() else remember(date) { memory.waitingLines(date.toKotlinLocalDate()) }
        .collectAsStateWithLifecycle(initialValue = emptySet()).value
    LaunchedEffect(rawLineCount) { if (rawLineCount == 0) { wantRaw = false; jumpToPart = null } }

    // 多选：换一天就重置；按显示顺序排好的事件 id 用来算“选到这儿”和“全选”的范围（只算筛选出来的）
    val selection = remember(date) { TimelineSelection() }
    val order = remember(entries) { entries.mapNotNull { (it as? TimelineEntry.Event)?.event?.id } }
    // 换筛选时已选的保留，只去掉当天已不存在的
    val allIds = remember(list) { list.map { it.id } }
    LaunchedEffect(allIds) { selection.retain(allIds); if (allIds.isEmpty() && selection.active) selection.exit() }
    val rhythmScope = rememberCoroutineScope()
    androidx.activity.compose.BackHandler(selection.active) { selection.exit() }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    var viewport by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
    val topEdge = 0f
    var bottomEdge by remember { mutableStateOf(Float.MAX_VALUE) }
    // 勾选有变化后又滑动过、且已停下，才浮出“选到这儿”
    var scrolledAt by remember { mutableIntStateOf(-1) }
    LaunchedEffect(listState.isScrollInProgress) { if (listState.isScrollInProgress) scrolledAt = selection.version }
    val reach = if (selection.active && !listState.isScrollInProgress && scrolledAt == selection.version)
        selection.reachTarget(order, maxOf(viewport.top, topEdge), minOf(viewport.bottom, bottomEdge)) else null
    val batchScope = rememberCoroutineScope()
    var batchDeleting by remember { mutableStateOf<List<Long>?>(null) }
    var redoing by remember { mutableStateOf<List<Long>?>(null) }
    var merging by remember { mutableStateOf<List<Long>?>(null) }
    var batchCopying by remember { mutableStateOf<List<MemoryEvent>?>(null) }
    var homeExport by remember { mutableStateOf<Pair<List<Long>, String>?>(null) }
    var copyNote by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(copyNote) { if (copyNote != null) { delay(1800); copyNote = null } }
    var deleteError by remember { mutableStateOf<String?>(null) }
    var deleteProgress by remember { mutableStateOf<Int?>(null) }

    // 屏幕时间：首页显示时读这一天的数据，录音卡、节奏图和事件上在用的 App 共用一份
    val screenHome = app.resound.AppGraph.isScreenTimeReady && app.resound.AppGraph.screenTimeSettings.showOnHome.collectAsStateWithLifecycle().value
    val screenDay = app.resound.ui.screentime.rememberScreenDay(date, active = screenHome)
    var screenOpen by remember { mutableStateOf(false) }
    if (screenOpen) app.resound.ui.screentime.ScreenTimeSheet(date, memory, onOpenEvent = { screenOpen = false; opened = it }) { screenOpen = false }
    app.resound.ui.night.NightSheets()
    var boxTop by remember { mutableStateOf(0f) }
    // 卡 202：夜里记录开着时，今日节奏里画昨晚（和今晚刚开始）的睡眠；还没说话但有睡眠也显示
    val nightRhythm = app.resound.ui.night.rememberNightRhythm(date)
    val rhythm = remember(list, dayLines) { rhythmFromTimes(list, dayLines) }
    val rhythmShown = rhythm != null || nightRhythm?.day != null
    // 时间线标题那一格在列表里的位置（前面几格按是否显示来数），节奏卡片点数字/柱子时滚到这里
    fun pendingIndex() = 2 + (if (rhythmShown) 1 else 0) + (if (importing) 1 else 0)
    fun timelineIndex() = pendingIndex() + (if (pendingCount > 0) 1 else 0)
    // 卡 297：切换“事件 / 原话”时停在同一时段：正看下午的事，切过去落在下午的原话（看到的是时间线上面时不动）
    fun switchTimeline(raw: Boolean) {
        val t = timelineIndex()
        val first = listState.firstVisibleItemIndex
        // 正在看哪个时段：事件视图里标题那项是第一组、后面每项一组；原话视图里标题后面是一串“时段标题 + 对话”
        val part = when {
            first < t -> null
            rawMode -> rawList.getOrNull(first - t - 1)?.part ?: rawList.firstOrNull()?.part
            else -> groups.getOrNull(first - t)?.first
        }
        selection.exit()
        jumpToPart = part
        wantRaw = raw
    }
    LaunchedEffect(date, rawMode, wantRaw, jumpToPart) {
        val part = jumpToPart ?: return@LaunchedEffect
        if (rawMode != wantRaw) return@LaunchedEffect
        val target = if (rawMode) rawList.indexOfFirst { it is RawItem.Header && it.part == part } + 1
            else groups.indexOfFirst { it.first == part }.coerceAtLeast(0)
        listState.scrollToItem(timelineIndex() + target)
        jumpToPart = null
    }
    // 主卡上点了暂停：底部浮一条“已暂停 30 分钟 · 改时长 · 撤销”
    var pausedNote by remember { mutableStateOf<Pair<Int, Long>?>(null) }
    // 议题 #34：按关键词搜原话和事件；预览里没有数据库就不显示按钮
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val recordSearch = remember { (appContext as? app.resound.ResoundApp)?.let { app.resound.search.RecordSearch(it.database) } }
    var searching by remember { mutableStateOf(false) }
    if (searching && recordSearch != null) RecordSearchSheet(recordSearch) { searching = false }
    Box(Modifier.fillMaxSize().background(c.background).onGloballyPositioned { boxTop = it.boundsInRoot().top }) {
    androidx.compose.runtime.CompositionLocalProvider(app.resound.ui.screentime.LocalScreenDay provides screenDay) {
    LazyColumn(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
            .onGloballyPositioned { viewport = it.boundsInRoot() },
        state = listState,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = bottomPadding + 24.dp + if (selection.active) 120.dp else 0.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        // 闪退提示、上手清单和标题放在同一格：不显示时不占位，录音卡紧挨着日期
        item {
            Column {
                Header(date, themeMode, onThemeMode, onSearch = recordSearch?.let { { searching = true } })
                if (dayOffset == 0) {
                    app.resound.ui.settings.CrashNotice(topGap = 20.dp)
                    RestoreSuccessNotice(topGap = 16.dp)
                    UpdatePrompt(topGap = 16.dp)
                    app.resound.ui.official.CreditsNotice(topGap = 12.dp)
                    FoundRecoveryNotice(topGap = 12.dp)
                    BackgroundLimitNotice(topGap = 12.dp)
                    HeldRecordingsNotice(topGap = 12.dp)
                    val captureStatus by capture.status.collectAsStateWithLifecycle()
                    WakeWordNotice(captureStatus.state == CaptureState.Listening || captureStatus.state == CaptureState.Recording, topGap = 12.dp)
                    WhatsNewNotice(topGap = 12.dp)
                    DeepThinkingNotice(topGap = 12.dp)
                    DefaultBackupNotice(topGap = 12.dp)
                    RemoteNoticeCards(topGap = 12.dp)
                    OfficialNoticeCards(topGap = 12.dp)
                    // 卡 219：最近一次重做/合并，关掉任务后也能撤销
                    app.resound.ui.redo.RedoUndoCard(transcribe = false, topGap = 12.dp)
                    ScreenTimePermissionNotice(topGap = 12.dp)
                    PlaybackHintNotice(topGap = 12.dp)
                    // 首次使用：几步设置的清单，做完或关掉就不再出现；只在看今天时显示
                    StartChecklist(capture, hasKey, topGap = 20.dp)
                    app.resound.ui.onboarding.OnboardingTipCard(topGap = 12.dp)
                }
            }
        }
        item {
            OverviewCard(capture, memory, transcripts, hasKey, speechMillis = day?.speechMillis, eventCount = events?.size, pendingCount = pendingCount,
                pastDate = if (dayOffset == 0) null else date, waitingLines = waitingCount,
                onPending = { rhythmScope.launch { listState.animateScrollToItem(pendingIndex()) } },
                onPaused = { pausedNote = it to System.nanoTime() },
                screenMinutes = screenDay?.totalMinutes, onScreen = { screenOpen = true })
        }
        if (rhythmShown) item(key = "rhythm") {
            RhythmCard(rhythm, date, screenByHour = screenDay?.byHour, night = nightRhythm, onScreen = { screenOpen = true },
                onFilter = { f -> filter = f; rhythmScope.launch { listState.animateScrollToItem(timelineIndex()) } },
                onHour = { h ->
                    // 跳到这个小时所在的时段：先回到全部，再滚到那一组
                    filter = TimelineFilter.All
                    val part = partOfDay(date.atTime(h, 30).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
                    val gi = groups.indexOfFirst { it.first == part }
                    rhythmScope.launch { listState.animateScrollToItem(timelineIndex() + maxOf(gi, 0)) }
                },
                onOpen = { opened = it }, onPeople = { peopleOpen = true },
                meetings = cards.filter { it.skillId == "meeting" },
                onMeetings = { m -> if (m.size == 1) openedCard = m.first() else meetingList = m },
                onEnv = { sp ->
                    val zone = ZoneId.systemDefault()
                    filter = TimelineFilter.Env("${sp.tag.title} ${sp.from}–${sp.to + 1} 点",
                        date.atTime(sp.from, 0).atZone(zone).toInstant().toEpochMilli(), date.atTime(sp.to, 0).plusHours(1).atZone(zone).toInstant().toEpochMilli())
                    rhythmScope.launch { listState.animateScrollToItem(timelineIndex()) }
                })
        }
        if (importing) item(key = "import") { app.resound.ui.importer.ImportBanner() }
        if (pendingCount > 0) {
            item {
                Section("待确认", trailing = { Text("$pendingCount 条", style = RsType.caption, color = c.textTertiary) }) {
                    // 待办和寻物按时间混排，新的在前
                    val cardsInRow: List<Any> = (pending.map { it.at to it } + thingPending.map { it.at to it }).sortedByDescending { it.first }.map { it.second }
                    // 小卡片：一屏并排两张（只有 1 张时占半宽），超过两张左右滑
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val cardWidth = (maxWidth - 12.dp) / 2
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(cardsInRow, key = { if (it is MemoryItem) "i${it.id}" else "t${(it as app.resound.things.ThingRecord).id}" }) { card ->
                            if (card is MemoryItem) PendingCard(card, Modifier.width(cardWidth).animateItem(), onOpen = { openedItem = card },
                                onAccept = { memory.setItemStatus(card.id, ItemStatus.Accepted) },
                                onIgnore = { memory.setItemStatus(card.id, ItemStatus.Ignored) })
                            else if (card is app.resound.things.ThingRecord) app.resound.ui.things.ThingPendingCard(card, things,
                                Modifier.width(cardWidth).animateItem()) { openedThingRecord = card }
                        }
                    }
                    }
                }
            }
        }
        item {
            // 标题和第一组放在同一行，间距与“待确认”一致
            Section(when { list.isEmpty() -> "时间线"; filter == TimelineFilter.All -> "时间线 · ${list.size} 件事"; else -> "时间线 · ${shownEvents.size}/${list.size} 件" }, trailing = {
                DaySwitcher(dayOffset, compact = true) { dayOffset = it }
            }, titleContent = if (rawLineCount == 0) null else { {
                TimelineModeSwitch(if (filter == TimelineFilter.All) list.size else shownEvents.size, rawLineCount, rawMode) { raw -> switchTimeline(raw) }
            } }) {
                if (rawMode) {
                    // 还没转完的录音只用一行带过，不占卡片
                    if (untranscribed > 0) Text("另有 $untranscribed 段录音还在转写", style = RsType.caption, color = c.textTertiary,
                        modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
                } else {
                FilterChips(filterOptions, filter, Modifier.padding(bottom = 12.dp)) {
                    filter = it
                    if (it is TimelineFilter.Person && memory is RoomMemoryRepository) renamePerson = it
                }
                if (filter != TimelineFilter.All && shownEvents.isEmpty()) Text("这一天没有“${filter.label}”的事", style = RsType.subhead, color = c.textTertiary,
                    modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))
                groups.firstOrNull()?.let { (part, evs) -> TimelineGroup(part, evs, onOpenCard = { openedCard = it }, onOpenImport = { openedImport = it.id },
                    onStar = { memory.setStarred(it.id, !it.starred) }, onDelete = { deleteNow(it) }, selection = selection, order = order) { opened = it } }
                if (events != null && list.isEmpty() && pendingTopics.isEmpty())
                    EmptyTimeline(waitingCount, onShowRaw = if (rawLineCount > 0) { { switchTimeline(true) } } else null)
                }
            }
        }
        // 原话视图：时段标题和每段对话各占一项，滑到才画、离开就回收，原话再多也只画屏幕上的几张
        if (rawMode) items(rawList, key = { it.key }, contentType = { if (it is RawItem.Header) "rawHeader" else "rawSpan" }) { item ->
            when (item) {
                is RawItem.Header -> RawHeader(item)
                is RawItem.Span -> RawSpanCard(item, waitingLines, list, date, transcripts, memory,
                    onExport = { ids, seg -> homeExport = ids to app.resound.ui.transcript.exportTitle(list, seg.startAt, seg.endAt) }) { opened = it }
            }
        }
        else items(groups.drop(1), key = { it.first }) { (part, evs) ->
            TimelineGroup(part, evs, Modifier.animateItem(), onOpenCard = { openedCard = it }, onOpenImport = { openedImport = it.id },
                onStar = { memory.setStarred(it.id, !it.starred) }, onDelete = { deleteNow(it) }, selection = selection, order = order) { opened = it }
        }
    }
    }
    val chosen = list.filter { it.id in selection.ids }
    app.resound.ui.ScrollToTopOnReselect(listState)
    ScrollTopButton(listState, bottomPadding, lift = if (selection.active) 120.dp else 0.dp)
    SelectBottomBar(selection, order, bottomPadding, onTop = { bottomEdge = it },
        onRedo = { redoing = chosen.map { it.id }; selection.exit() },
        onMerge = { merging = chosen.map { it.id }; selection.exit() },
        onCopy = { batchCopying = list.filter { it.id in selection.ids } },
        onExport = {
            // 选中几件事的录音合成一个文件：先查出它们的录音段，再打开导出面板
            val evs = list.filter { it.id in selection.ids }
            batchScope.launch {
                val ids = evs.flatMap { e -> runCatching { memory.eventLines(e.id).first() }.getOrDefault(emptyList()).map { it.segmentId } }.filter { it > 0 }.distinct()
                homeExport = ids to app.resound.ui.transcript.exportTitle(evs, evs.minOf { it.startAt }, evs.maxOf { it.endAt })
            }
        },
        onDelete = { batchDeleting = list.map { it.id }.filter { it in selection.ids } })
    // 复制完的小提示：底部浮一下就消失
    PauseBar(pausedNote, bottomPadding, capture) { pausedNote = null }
    HomeSnackBar(bottomPadding)
    androidx.compose.animation.AnimatedVisibility(copyNote != null, Modifier.align(Alignment.BottomCenter).padding(bottom = bottomPadding + 24.dp),
        enter = androidx.compose.animation.fadeIn() + androidx.compose.animation.scaleIn(initialScale = 0.8f),
        exit = androidx.compose.animation.fadeOut()) {
        Text(copyNote ?: "", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.onAccent,
            modifier = Modifier.clip(CircleShape).background(c.accent).padding(horizontal = 18.dp, vertical = 10.dp))
    }
    ReachHereChip(reach, selection, boxTop,
        upward = reach != null && order.indexOf(reach) < order.indexOf(selection.anchor)) { selection.rangeTo(it, order) }
    }

    meetingList?.let { m -> MeetingsSheet(m, onOpen = { openedCard = it }) { meetingList = null } }
    openedImport?.let { id -> app.resound.ui.importer.ImportRecordSheet(id, onOpenEvent = { opened = it }) { openedImport = null } }
    renamePerson?.let { person ->
        val anchor = list.firstOrNull(person::matches)
        if (anchor != null && memory is RoomMemoryRepository) RenamePersonSheet(person.name, single = false, onSave = { name, _ ->
            rhythmScope.launch {
                memory.edits.rename(anchor.id, person.name, name, true)
                filter = TimelineFilter.Person(name)
            }
        }) { renamePerson = null }
    }
    if (peopleOpen) PeopleSheet(list, onPick = { name ->
        filter = TimelineFilter.Person(name); rhythmScope.launch { listState.animateScrollToItem(timelineIndex()) }
    }) { peopleOpen = false }
    homeExport?.let { (ids, title) -> app.resound.ui.transcript.ExportSheet(ids, title) { homeExport = null; selection.exit() } }
    redoing?.let { ids -> app.resound.ui.redo.RedoSheet(eventIds = ids) { redoing = null } }
    merging?.let { ids -> app.resound.ui.redo.RedoSheet(eventIds = ids, merge = true) { merging = null } }
    batchCopying?.let { evs -> CopySheet(evs, memory, onDone = { copyNote = it; selection.exit() }) { batchCopying = null } }
    batchDeleting?.let { ids ->
        val phases = if (app.resound.AppGraph.isPrivacyReady)
            (app.resound.AppGraph.privacy as? app.resound.privacy.RoomPrivacyActions)?.eventProgress?.collectAsStateWithLifecycle()?.value else null
        val detail = ids.getOrNull(deleteProgress ?: -1)?.let { phases?.get(it)?.label }
        BatchDeleteSheet(ids.size, deleteProgress, error = deleteError, detail = detail, onConfirm = {
            if (deleteProgress != null) return@BatchDeleteSheet
            deleteError = null
            deleteProgress = 0
            batchScope.launch {
                // 与单条删除走同一条路径（连录音和原话一起删）；一次提交一组，不必每件都排一次队
                val failed = mutableListOf<Long>()
                var cleanupPending = false
                var done = 0
                val privacy = if (app.resound.AppGraph.isPrivacyReady) app.resound.AppGraph.privacy else null
                val batch = privacy as? app.resound.privacy.RoomPrivacyActions
                for (group in ids.chunked(if (batch != null) 50 else 1)) {
                    try {
                        if (batch != null) batch.forgetEvents(group)
                        else checkNotNull(privacy).forgetEvent(group.single())
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                      catch (e: Exception) {
                        failed += group
                        if (e is app.resound.privacy.FileCleanupPending) cleanupPending = true
                    }
                    done += group.size
                    deleteProgress = done
                }
                deleteProgress = null
                if (failed.isEmpty()) { batchDeleting = null; selection.exit() }
                else {
                    batchDeleting = failed
                    deleteError = if (cleanupPending) "部分记录已删除，但录音文件尚未清理，将自动重试。也可点下方按钮重试。"
                        else "${ids.size - failed.size} 件已删除，${failed.size} 件失败，请重试。"
                }
            }
        }) { batchDeleting = null; deleteError = null }
    }

    opened?.let { event -> EventSheet(event, memory) { opened = null } }
    openedCard?.let { card -> app.resound.ui.skills.SkillCardSheet(card, skills) { openedCard = null } }
    deleting?.let { e -> DeleteEventSheet(e, { memory.deleteEvent(e.id) }) { deleting = null } }
    openedThingRecord?.let { r -> app.resound.ui.things.ThingConfirmSheet(r, things) { openedThingRecord = null } }
    openedItem?.let { item ->
        ItemSheet(
            item, memory,
            onOpenEvent = events.orEmpty().firstOrNull { it.id == item.eventId }?.let { e -> { openedItem = null; opened = e } },
        ) { openedItem = null }
    }
}

@Composable
private fun Header(date: LocalDate, themeMode: ThemeMode, onThemeMode: (ThemeMode) -> Unit, onSearch: (() -> Unit)? = null) {
    val c = Rs.colors
    val today = LocalDate.now()
    val label = when (ChronoUnit.DAYS.between(date, today)) {
        0L -> "今天"
        1L -> "昨天"
        2L -> "前天"
        else -> ""
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.Bottom) {
        Column(Modifier.weight(1f)) {
            Text("$label · ${date.format(DateTimeFormatter.ofPattern("EEEE", Locale.CHINA))}", style = RsType.subhead, color = c.textSecondary)
            Spacer(Modifier.height(2.dp))
            Text(date.format(DateTimeFormatter.ofPattern("M月d日")), style = RsType.largeTitle, color = c.text)
        }
        onSearch?.let { SearchButton(it); Spacer(Modifier.width(8.dp)) }
        // 日夜切换：太阳 / 月亮 / 半圆（跟随系统），点一下按顺序切换
        ThemeModePill(themeMode, onThemeMode)
    }
}

/** 这一轮走到哪一步：第几步、做什么、做到第几段。转写段数在 runner 刚开始时可能还没报，先用转写队列的数 */
internal fun stageLine(p: app.resound.PipelineProgress.State, runDone: Int, runTotal: Int): String {
    return when (val stage = p.stage) {
        null -> ""
        Stage.Queued -> "已排队 · ${p.detail ?: "马上开始…"}"
        Stage.Transcribe -> {
            val total = if (p.total > 0) p.total else runTotal
            val done = if (p.total > 0) p.done else runDone
            "正在转写录音" + if (total > 0) " ${minOf(done + 1, total)}/$total 段" else ""
        }
        Stage.Voiceprint -> "正在识别说话人" + if (p.total > 0) " ${minOf(p.done + 1, p.total)}/${p.total} 段" else ""
        Stage.Digest -> stage.title
        Stage.Skills -> "收尾 · ${stage.title}"
    }
}

private const val ELAPSED_REFRESH_MILLIS = 100L

/** 用时显示的当前时刻：前台每秒刷新 10 次，不逐帧重绘。 */
@Composable
private fun rememberElapsedNow(): androidx.compose.runtime.LongState {
    val now = remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) { now.longValue = android.os.SystemClock.elapsedRealtime(); kotlinx.coroutines.delay(ELAPSED_REFRESH_MILLIS) }
        }
    }
    return now
}

/** 当前小步已用多久（换段或换细节步骤即重新计时，显示到 0.01 秒，每秒刷新 10 次），外加步骤里的细节（如本地转写正在“区分说话人 45%”）；离开前台停止 */
@Composable
internal fun StageElapsedText(p: app.resound.PipelineProgress.State, color: Color) {
    val elapsed by rememberElapsedNow()
    val used = app.resound.formatElapsed(elapsed - p.stepSince)
    val detail = p.detail?.takeIf { p.stage != Stage.Queued }
    Text((detail?.let { "$it · " } ?: "") + "这一步已用 $used",
        style = RsType.caption.copy(fontFeatureSettings = "tnum"), color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** 仅让这一行每秒刷新 10 次；离开前台立即停止，后台任务不需要高频计时。 */
@Composable
internal fun DigestElapsedText(progress: app.resound.digest.DigestProgress, color: Color) {
    val elapsed by rememberElapsedNow()
    Text(progress.detail(elapsed), style = RsType.caption.copy(fontFeatureSettings = "tnum"), color = color)
}

/** 只说结果：上次什么时候整理的；刚说的还没整理时加半句“刚说的稍后整理”，不讲句数和等待机制 */
/** [next] 是按时间点整理时的“下次整理 18:00”；按间隔时为空 */
internal fun digestLine(running: Boolean, pending: Int, lastRunAt: Long?, error: String?, hasKey: Boolean, now: Long, next: String? = null): String = when {
    !hasKey -> "填好大模型密钥后，转写出的原话会自动整理成一件件事"
    running -> "正在把原话整理成事件…"
    error != null -> error
    else -> buildString {
        lastRunAt?.let {
            val mins = (now - it) / 60_000
            append(if (mins < 1) "刚整理过" else if (mins < 60) "$mins 分钟前整理过" else "上次整理 ${formatClock(it)}")
        }
        if (next != null) {
            if (isNotEmpty()) append(" · ")
            append(next)
        } else if (pending > 0) {
            if (isNotEmpty()) append(" · ")
            append("刚说的稍后整理")
        }
        if (isEmpty()) append("还没整理过")
    }
}

// ---------- 模型设置 ----------

@Composable
fun ModelCard(settings: DigestSettings, onSaved: () -> Unit) {
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    val presetId by settings.presetId.collectAsStateWithLifecycle()
    val hasKey by settings.hasKey.collectAsStateWithLifecycle()
    var editing by remember(presetId) { mutableStateOf(false) }
    var input by remember(presetId) { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Result<List<app.resound.digest.ModelCheckItem>>?>(null) }

    RsCard(Modifier.animateContentSize(), padding = PaddingValues(horizontal = 20.dp, vertical = 18.dp)) {
        Text("整理用的大模型", style = RsType.body, color = c.text)
        Spacer(Modifier.height(10.dp))
        Row(Modifier.clip(CircleShape).background(c.track).padding(3.dp)) {
            settings.presets.forEach { p ->
                val on = p.id == presetId
                val bg by animateColorAsState(if (on) c.trackThumb else c.trackThumb.copy(alpha = 0f), spring(stiffness = Spring.StiffnessMediumLow), label = "preset")
                Box(Modifier.clip(CircleShape).background(bg).springClick { settings.setPreset(p.id); result = null }.padding(horizontal = 14.dp, vertical = 7.dp)) {
                    Text(p.name, style = RsType.subhead, color = if (on) c.text else c.textSecondary)
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        val advanced=settings as? AndroidDigestSettings
        if(presetId=="custom" && advanced!=null) {
            CustomModelForm(advanced.customEndpoint,advanced.customModel,hasKey,
                "自定义（OpenAI 兼容聊天接口）",advanced::fetchModels,advanced::saveCustomAll)
            if(hasKey) {
                Spacer(Modifier.height(14.dp))
                Pill(if(testing) "检测中" else "检测模型",filled=false) {
                    if(!testing){testing=true;result=null;scope.launch{result=settings.check();testing=false}}
                }
            }
        } else if (hasKey && !editing) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Dot(c.good, 7.dp)
                Spacer(Modifier.width(8.dp))
                Text("密钥已填写", style = RsType.subhead, color = c.textSecondary, modifier = Modifier.weight(1f))
                Pill(if (testing) "检测中" else "检测", filled = false) {
                    if (testing) return@Pill
                    testing = true; result = null
                    scope.launch { result = settings.check(); testing = false }
                }
                Spacer(Modifier.width(8.dp))
                Pill("更换", filled = false) { editing = true }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SettingsInput(input,{input=it.trim()},"粘贴 API Key",Modifier.weight(1f),secret=true)
                Spacer(Modifier.width(10.dp))
                Pill("保存", filled = input.isNotEmpty()) {
                    if (input.isEmpty()) return@Pill
                    settings.saveKey(input)
                    input = ""; editing = false; result = null
                    onSaved()
                }
            }
        }
        if (testing) {
            Spacer(Modifier.height(8.dp))
            Text("正在逐项检测各功能，约需半分钟…", style = RsType.caption, color = c.textSecondary)
        }
        result?.let { r ->
            Spacer(Modifier.height(10.dp))
            val items = r.getOrNull()
            if (items == null) Text(r.exceptionOrNull()?.message ?: "检测没通过", style = RsType.caption, color = c.critical)
            else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { ModelCheckList(items) }
        }
        Spacer(Modifier.height(6.dp))
        if(presetId!="custom") Text("每种服务的密钥分开保存在手机安全区里，不会显示。", style = RsType.caption, color = c.textTertiary)
    }
}

/** 检测结果的一行：圆点（绿=正常，红=有问题，灰=没测）+ 功能名 + 结果 */
@Composable
internal fun ModelCheckRow(item: app.resound.digest.ModelCheckItem) {
    val c = Rs.colors
    // 降级可用（如问问改用程序先查）用提醒色，不算失败
    val color = if (item.degraded) c.warning else when (item.ok) { true -> c.good; false -> c.critical; null -> c.textTertiary }
    Row(verticalAlignment = Alignment.Top) {
        Box(Modifier.padding(top = 5.dp)) { Dot(color, 7.dp) }
        Spacer(Modifier.width(8.dp))
        Column {
            Text(item.feature, style = RsType.subhead, color = c.text)
            Text(item.detail, style = RsType.caption, color = if (item.ok == false) c.critical else c.textSecondary)
        }
    }
}

/** 各项结果 + 只显示一次的“上次实际问答失败”（检测全绿但实战失败时，能看到原因） */
@Composable
internal fun ModelCheckList(items: List<app.resound.digest.ModelCheckItem>) {
    val c = Rs.colors
    items.forEach { ModelCheckRow(it) }
    items.firstNotNullOfOrNull { it.lastAskFailure }?.let { f ->
        val time = java.time.Instant.ofEpochMilli(f.at).atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("M月d日 HH:mm"))
        Text("上次实际问答失败（$time）：${f.reason.human}", style = RsType.caption, color = c.textSecondary)
    }
}

// ---------- 待确认 ----------

@Composable
private fun PendingCard(item: MemoryItem, modifier: Modifier, onOpen: () -> Unit, onAccept: () -> Unit, onIgnore: () -> Unit) {
    val c = Rs.colors
    // 日间浅橙底表示“需要你处理”；夜间不铺色（已在“待确认”区里），和其他卡片一样深灰细边，颜色只留给要紧的日期和“接受”
    RsCard(modifier.springClick(onOpen), padding = PaddingValues(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 12.dp), color = if (c.isDark) null else c.accentSoft) {
        // 放不下时日期换到下一行，不会被挤成一字一行
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
            CategoryChip(item.category, item.kind)
            item.dueAt?.let { Text(friendlyDue(it, item.dueText), style = RsType.caption, color = dueColor(it), maxLines = 1, softWrap = false) }
        }
        Spacer(Modifier.height(8.dp))
        // 固定两行高度，并排的两张卡底部按钮对齐
        Text(item.content, style = RsType.subhead.copy(lineHeight = 19.sp), color = c.text, maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SmallPill("忽略", filled = false, modifier = Modifier.weight(1f), onClick = onIgnore)
            SmallPill(if (item.category == "约定") "记下" else "接受", filled = true, modifier = Modifier.weight(1f), onClick = onAccept)
        }
    }
}

/** 到期日期的颜色：已过期红、今天到期黄；以后的日间橙、夜间灰（夜间颜色只留给要紧的） */
@Composable
private fun dueColor(dueAt: Long): Color {
    val c = Rs.colors
    val due = Instant.ofEpochMilli(dueAt).atZone(ZoneId.systemDefault()).toLocalDate()
    val today = LocalDate.now()
    return when {
        due.isBefore(today) -> c.critical
        due == today -> c.warning
        c.isDark -> c.textSecondary
        else -> c.accent
    }
}

/** 卡片上的小按钮：主要操作实心；次要操作日间白底橙字，夜间只留灰字（降到最低存在感） */
@Composable
internal fun SmallPill(text: String, filled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = Rs.colors
    val bg = when { filled -> c.accent; c.isDark -> Color.Transparent; else -> c.card }
    val fg = when { filled -> c.onAccent; c.isDark -> c.textSecondary; else -> c.accent }
    Box(
        modifier.springClick(onClick).clip(CircleShape).background(bg)
            .padding(horizontal = 16.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = fg) }
}

/** 标题后面的小号分类标签：“待办 2”；颜色按分类取（数量不参与取色） */
@Composable
private fun TitleChip(category: String, count: Int) {
    val color = categoryColor(category)
    Text(if (count > 1) "$category $count" else category,
        style = RsType.caption.copy(fontSize = 11.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium), color = color, maxLines = 1,
        modifier = Modifier.clip(CircleShape).background(color.copy(alpha = 0.14f)).padding(horizontal = 6.dp, vertical = 1.dp))
}

/** 类别小标签；颜色按类别区分 */
@Composable
fun CategoryChip(category: String, kind: String? = null) {
    val color = categoryColor(category)
    Box(Modifier.clip(CircleShape).background(color.copy(alpha = 0.13f)).padding(horizontal = 9.dp, vertical = 3.dp)) {
        Text(if (kind != null && category == "待办") "待办 · $kind" else category, style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = color,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun categoryColor(category: String): Color {
    val c = Rs.colors
    val dark = c.isDark
    return when (category) {
        "待办" -> c.accent
        "约定" -> if (dark) Color(0xFF7FB8B1) else Color(0xFF2E9C93)
        "备忘" -> if (dark) Color(0xFF93A9C4) else Color(0xFF4F86C6)
        "灵感" -> if (dark) Color(0xFFA79CCF) else Color(0xFF7E68C2)
        "关键信息" -> if (dark) Color(0xFFC9909F) else Color(0xFFCC5E82)
        "决定" -> c.good
        else -> if (dark) Color(0xFFB8A684) else Color(0xFFA9803C)
    }
}

/** “明天 14:00”“周三 14:00”“10月30日” */
internal fun friendlyDue(at: Long, text: String?): String {
    val zone = ZoneId.systemDefault()
    val dt = Instant.ofEpochMilli(at).atZone(zone)
    val days = ChronoUnit.DAYS.between(LocalDate.now(zone), dt.toLocalDate())
    val day = when {
        days == 0L -> "今天"
        days == 1L -> "明天"
        days == 2L -> "后天"
        days in 3..6 -> dt.format(DateTimeFormatter.ofPattern("EEE", Locale.CHINA))
        days < 0 -> "已过 ${dt.format(DateTimeFormatter.ofPattern("M月d日"))}"
        else -> dt.format(DateTimeFormatter.ofPattern("M月d日"))
    }
    val hasTime = (text?.length ?: 0) > 10
    return if (hasTime) "$day ${dt.format(DateTimeFormatter.ofPattern("HH:mm"))}" else day
}

// ---------- 时间线 ----------

internal fun partOfDay(at: Long): String = when (Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).hour) {
    in 0..5 -> "凌晨"
    in 6..11 -> "上午"
    in 12..17 -> "下午"
    else -> "晚上"
}

/** 时间线上的一行：一件事，或一张技能卡的提示 */
internal sealed interface TimelineEntry {
    val at: Long
    data class TopicPending(val topic: app.resound.topic.Topic) : TimelineEntry { override val at get() = topic.spans.minOfOrNull { it.startAt } ?: topic.createdAt }
    data class Event(val event: MemoryEvent) : TimelineEntry { override val at get() = event.startAt }
    data class Card(val card: app.resound.skills.SkillCard) : TimelineEntry { override val at get() = card.at }
    /** 卡 077：一份导入的录音（一个或几个文件合成一条），整理出的事收在里面 */
    data class Import(val record: app.resound.importer.ImportRecord, val events: List<MemoryEvent>) : TimelineEntry { override val at get() = record.startAt }
    /** 卡 199：同步文件夹里列出、还没转写的录音 */
    data class Listed(val recording: app.resound.importer.FolderRecording) : TimelineEntry { override val at get() = recording.startAt }
}

/** 一个时段一张卡，组内每件事一行，细线分隔：比一事一卡更轻、更紧凑 */
@Composable
internal fun TimelineGroup(part: String, entries: List<TimelineEntry>, modifier: Modifier = Modifier,
                           onOpenCard: (app.resound.skills.SkillCard) -> Unit = {},
                           onOpenImport: (app.resound.importer.ImportRecord) -> Unit = {},
                           onStar: (MemoryEvent) -> Unit = {}, onDelete: (MemoryEvent) -> Unit = {},
                           /** 首页传入：长按进入多选；其他页不传 */
                           selection: TimelineSelection? = null, order: List<Long> = emptyList(),
                           onOpen: (MemoryEvent) -> Unit) {
    val c = Rs.colors
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val count = entries.sumOf { when (it) { is TimelineEntry.Event -> 1; is TimelineEntry.Import -> it.events.size; else -> 0 }.toInt() }
    // 合并过的事可能跨过中间别的事（和 A 聊着、B 插了几句、又接着聊）：这种标一下“中间有插话”
    val events = entries.mapNotNull { (it as? TimelineEntry.Event)?.event }
    val interrupted = events.filter { e -> events.any { o -> o.id != e.id && o.startAt > e.startAt && o.startAt < e.endAt && o.endAt <= e.endAt } }.map { it.id }.toSet()
    // 卡 207：会议事件旁没有会议速记卡时，下面一行说明原因、可“仍要生成”
    val meetingCards = entries.mapNotNull { (it as? TimelineEntry.Card)?.card }.filter { it.skillId == "meeting" }
    fun hasMinutes(e: MemoryEvent) = meetingCards.any { card -> card.at < e.endAt && (card.endAt ?: card.at) >= e.startAt }
    Column(modifier) {
        Text(if (count > 0) "$part · $count 件" else part, style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.textTertiary,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))
        RsCard(padding = PaddingValues(vertical = 4.dp)) {
            entries.forEachIndexed { i, e ->
                when (e) {
                    // 多选中：点一下勾选/取消，长按 = 选到这条；左右滑暂停，避免误删
                    is TimelineEntry.Event -> { if (selection?.active == true) {
                        val id = e.event.id
                        TimelineLine(e.event, onLongPress = { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress); selection.rangeTo(id, order) },
                            modifier = Modifier.trackRow(selection, id), selected = id in selection.ids, interrupted = id in interrupted) { selection.toggle(id, order) }
                    } else SwipeEvent(e.event, { onStar(e.event) }, { onDelete(e.event) }) { lp ->
                        val start = selection?.let { s -> { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress); s.start(e.event.id) } }
                        TimelineLine(e.event, start ?: lp, interrupted = e.event.id in interrupted) { onOpen(e.event) }
                    }
                    if (selection?.active != true && e.event.scene == "会议" && !e.event.isMedia() && !hasMinutes(e.event)) MeetingMinutesMissing(e.event) }
                    is TimelineEntry.TopicPending -> {
                        val progress by remember(e.topic.id) { app.resound.AppGraph.topics.observeProgress(e.topic.id) }
                            .collectAsStateWithLifecycle(initialValue = app.resound.topic.TopicProgress())
                        app.resound.ui.topic.TopicRecordRow(e.topic, progress,
                            open = { app.resound.ui.topic.TopicUi.openTopic = e.topic.id },
                            retry = { app.resound.ui.topic.TopicUi.openTopic = e.topic.id }, retryLabel = "查看进度")
                    }
                    is TimelineEntry.Card -> CardHintLine(e.card) { onOpenCard(e.card) }
                    is TimelineEntry.Import -> app.resound.ui.importer.ImportLine(e.record, e.events) { onOpenImport(e.record) }
                    is TimelineEntry.Listed -> app.resound.ui.importer.ListedLine(e.recording)
                }
                if (i != entries.lastIndex) Box(Modifier.padding(start = 76.dp, end = 18.dp).fillMaxWidth().height(0.5.dp).background(c.separator))
            }
        }
    }
}

/** 卡 207：会议没出纪要卡——说一句为什么，点“仍要生成”跳过门槛手动出卡 */
@Composable
private fun MeetingMinutesMissing(event: MemoryEvent) {
    val repo = remember { (if (app.resound.AppGraph.isSkillsReady) app.resound.AppGraph.skills else null) as? app.resound.skills.LocalSkillRepository } ?: return
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    val reason by produceState<String?>(null, event.id) { value = runCatching { repo.meetingNothingReason(event.id) }.getOrNull() }
    var busy by remember(event.id) { mutableStateOf(false) }
    var note by remember(event.id) { mutableStateOf<String?>(null) }
    // 还没跑过技能（也没有原因）时不打扰；有原因或刚点过才显示
    val text = note ?: reason?.removePrefix("没出卡：")?.let { "没出纪要：$it" } ?: return
    Row(Modifier.fillMaxWidth().padding(start = 76.dp, end = 18.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = RsType.caption, color = c.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        if (note == null || !busy) Text(if (busy) "生成中…" else "仍要生成", style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = c.accent,
            modifier = Modifier.clip(CircleShape).springClick {
                if (busy) return@springClick
                busy = true; note = "正在生成会议纪要…"
                scope.launch {
                    note = when (val r = runCatching { repo.generateMeetingEvent(event.id) }.getOrElse { app.resound.skills.SkillRunResult.Failed("没生成出来") }) {
                        is app.resound.skills.SkillRunResult.Cards -> null
                        is app.resound.skills.SkillRunResult.Nothing -> "模型觉得不像会议：${r.reason.removePrefix("没出卡：")}"
                        is app.resound.skills.SkillRunResult.Failed -> "没生成出来：${r.reason}"
                    }
                    busy = false
                }
            }.padding(horizontal = 10.dp, vertical = 4.dp))
    }
}

/**
 * 技能卡在时间线上和事件同级：时间列、字号、行距与 [TimelineLine] 一致，文字左缘对齐；
 * 区分只靠两处——标题旁技能色的「技能卡」小胶囊、右侧的技能图标（像列表缩略图）
 */
@Composable
private fun CardHintLine(card: app.resound.skills.SkillCard, onOpen: () -> Unit) {
    val c = Rs.colors
    val ink = app.resound.ui.skills.skillInk(card.icon)
    Row(Modifier.fillMaxWidth().springClick(onOpen).padding(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 12.dp)) {
        Text(formatClock(card.at), style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"), color = c.textSecondary,
            modifier = Modifier.widthIn(min = 58.dp).padding(top = 1.dp))
        // 技能图标放左边紧挨标题，和事件一眼区分开
        Box(Modifier.padding(end = 10.dp)) { app.resound.ui.skills.SkillIcon(card.icon, 30.dp) }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(card.skillName, style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(6.dp))
                Box(Modifier.clip(CircleShape).background(ink.copy(alpha = if (c.isDark) 0.18f else 0.13f)).padding(horizontal = 7.dp, vertical = 1.dp)) {
                    Text("技能卡", style = RsType.caption.copy(fontSize = 11.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium), color = ink, maxLines = 1)
                }
            }
            Spacer(Modifier.height(2.dp))
            Text(card.title, style = RsType.caption.copy(lineHeight = 18.sp), color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun TimelineLine(event: MemoryEvent, onLongPress: (() -> Unit)? = null, modifier: Modifier = Modifier,
                          /** 多选模式下为 true/false 表示是否选中；不在多选为 null */
                          selected: Boolean? = null,
                          /** 这件事的时间里夹着别的事（合并时跨过了插话） */
                          interrupted: Boolean = false, onOpen: () -> Unit) {
    val c = Rs.colors
    val quiet = event.isMedia()
    val selBg by androidx.compose.animation.animateColorAsState(if (selected == true) c.accentSoft.copy(alpha = 0.6f) else Color.Transparent, label = "rowSel")
    // 媒体的事一直保持灰色（多选时也是）；勾选圈不变灰
    val dim = if (quiet) 0.55f else 1f
    Row(
        modifier.fillMaxWidth().background(selBg)
            .then(if (onLongPress != null) Modifier.combinedClickable(onLongClick = onLongPress, onClick = onOpen) else Modifier.springClick(onOpen))
            .padding(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 12.dp),
    ) {
        androidx.compose.animation.AnimatedVisibility(selected != null,
            enter = androidx.compose.animation.expandHorizontally() + androidx.compose.animation.fadeIn(),
            exit = androidx.compose.animation.shrinkHorizontally() + androidx.compose.animation.fadeOut()) {
            Box(Modifier.padding(end = 12.dp, top = 1.dp)) { SelectCircle(selected == true) }
        }
        Text(
            formatClock(event.startAt),
            style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold),
            // 时间只给标星的和刚发生的用橙色，其余灰色：颜色有意义，不满屏橙点
            color = when { quiet -> c.textTertiary; app.resound.home.HomeRules.timeAccent(event.starred, event.endAt, System.currentTimeMillis()) -> c.accent; else -> c.textSecondary },
            modifier = Modifier.widthIn(min = 58.dp).padding(top = 1.dp).alpha(dim),
        )
        Column(Modifier.weight(1f).alpha(dim)) {
            val counts = event.items.groupingBy { it.category }.eachCount()
            // 卡 195：这件事和你打的点重叠就标一个📍（按时间重叠算，打点后马上出现）
            val marked by remember(event.id, event.startAt, event.endAt) {
                if (app.resound.AppGraph.isMarksReady) app.resound.AppGraph.marks.observeDay(event.startAt, event.endAt)
                else kotlinx.coroutines.flow.flowOf(emptyList())
            }.collectAsStateWithLifecycle(initialValue = emptyList())
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (marked.isNotEmpty()) { Text("📍", style = RsType.caption); Spacer(Modifier.width(4.dp)) }
                Text(event.title, style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                // ★ 只给你亲手标的重点；大模型判断的“要紧”用浅色小字，只作参考
                if (event.starred) {
                    Spacer(Modifier.width(6.dp))
                    Text("★", style = RsType.caption, color = c.accent)
                } else if (event.important) {
                    Spacer(Modifier.width(6.dp))
                    Text("要紧", style = RsType.caption, color = c.textTertiary)
                }
                if (event.transcriptEditedAt != null) Text("原话已改", style = RsType.caption, color = c.accent, modifier = Modifier.padding(start = 6.dp))
                if (interrupted) {
                    Spacer(Modifier.width(6.dp))
                    Text("中间有插话", style = RsType.caption, color = c.textTertiary, maxLines = 1)
                }
                // 待办、灵感、约定等标签紧跟标题，一眼看出这件事里有什么；标题太长时先省略标题
                if (counts.isNotEmpty()) {
                    counts.entries.take(2).forEach { (cat, n) -> Spacer(Modifier.width(5.dp)); TitleChip(cat, n) }
                    if (counts.size > 2) Text(" +${counts.size - 2}", style = RsType.caption, color = c.textTertiary, maxLines = 1)
                }
            }
            Spacer(Modifier.height(2.dp))
            // 旧版整理的事可能没有概要：用要点代替，都没有就不留空行
            event.summary.ifBlank { app.resound.digest.core.DigestPrompt.summaryOf(event.points) }.takeIf { it.isNotBlank() }?.let {
                Text(it, style = RsType.caption.copy(lineHeight = 18.sp), color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            EventContextLine(app.resound.ui.context.rememberPlaceDuring(event.startAt, event.endAt)?.label(),
                app.resound.ui.envsound.rememberEventEnv(event), rememberEventInUse(event), Modifier.padding(top = 3.dp))
        }
    }
}

/** 这件事发生时用得最久的 App。只在首页那一天的屏幕时间已读出、且没关这一项时有值。 */
@Composable
private fun rememberEventInUse(event: MemoryEvent): Pair<String, Int>? {
    val day = app.resound.ui.screentime.LocalScreenDay.current ?: return null
    if (!app.resound.AppGraph.isScreenTimeReady) return null
    val on by app.resound.AppGraph.screenTimeSettings.eventInUse.collectAsStateWithLifecycle()
    if (!on) return null
    val use = remember(day, event.startAt, event.endAt) { app.resound.screentime.ScreenTimeView.inUse(day.sessions, event.startAt, event.endAt) } ?: return null
    return use.name to use.minutes
}

/** 最多占这一行剩余宽度的几成；短的按实际宽度 */
private fun Modifier.atMost(fraction: Float) = layout { measurable, constraints ->
    val p = measurable.measure(constraints.copy(minWidth = 0, maxWidth = (constraints.maxWidth * fraction).toInt()))
    layout(p.width, p.height) { p.place(0, 0) }
}

/** 事件底部只用小图标提示环境音，点开事件后显示全部名称。 */
@Composable
internal fun EventContextLine(place: String?, env: List<SoundBadge>, app: Pair<String, Int>?, modifier: Modifier = Modifier) {
    if (place == null && env.isEmpty() && app == null) return
    @Composable fun part(text: String, width: Modifier = Modifier) =
        Text(text, style = RsType.caption, color = Rs.colors.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = width)
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        // 给图标和时长留出位置，应用名只占剩余空间
        val crowded = place != null && env.isNotEmpty() && app != null
        if (place != null) part("📍 $place", Modifier.atMost(when {
            crowded -> 0.34f
            env.isEmpty() && app == null -> 1f
            else -> 0.42f
        }))
        if (env.isNotEmpty()) {
            if (place != null) part(" · ")
            EventSoundIcons(env)
        }
        if (app != null) {
            if (place != null || env.isNotEmpty()) part(" · ")
            part(app.first, if (env.isEmpty()) Modifier.atMost(0.75f) else Modifier.weight(1f, fill = false))
            part(" ${app.second} 分")
        }
    }
}

private fun sceneLine(event: MemoryEvent): String = buildList {
    add(event.scene)
    val mins = ((event.endAt - event.startAt) / 60_000).toInt()
    add(if (mins >= 1) "$mins 分钟" else "不到 1 分钟")
    if (event.people.isNotEmpty()) add(event.people.joinToString("、"))
    event.place?.let { add(it) }
    event.emotion?.takeIf { it != "平静" }?.let { add(it) }
}.joinToString(" · ")

// ---------- 详情 ----------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EventSheet(event: MemoryEvent, memory: MemoryRepository, onClose: () -> Unit) {
    val c = Rs.colors
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val lines by remember(event.id) { memory.eventLines(event.id) }.collectAsStateWithLifecycle(initialValue = emptyList())
    var important by remember(event.id) { mutableStateOf(event.starred) }
    var confirmDelete by remember { mutableStateOf(false) }
    // 编辑后就地显示新内容（打开时拿到的是快照）；恢复原样也就地切回
    var shown by remember(event.id) { mutableStateOf(event) }
    var editing by remember { mutableStateOf(false) }
    var showOriginal by remember { mutableStateOf(false) }
    var exportingEvent by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val edits = (memory as? RoomMemoryRepository)?.edits
    val liveEvent by remember(event.id, memory) {
        val day = Instant.ofEpochMilli(event.startAt).atZone(ZoneId.systemDefault()).toLocalDate()
        memory.events(day.toKotlinLocalDate()).map { events -> events.firstOrNull { it.id == event.id } }
    }.collectAsStateWithLifecycle(initialValue = event)
    val names = liveEvent?.people.orEmpty()
    var rename by remember(event.id) { mutableStateOf<String?>(null) }
    var redo by remember(event.id) { mutableStateOf(false) }
    var openedItem by remember(event.id) { mutableStateOf<MemoryItem?>(null) }
    val editScope = rememberCoroutineScope()
    rename?.let { old -> RenamePersonSheet(old, single = true, onSave = { name, day ->
        editScope.launch { edits?.rename(event.id, old, name, day) }
    }) { rename = null } }
    if (redo) app.resound.ui.redo.RedoSheet(eventIds = listOf(event.id)) { redo = false }
    openedItem?.let { ItemSheet(it, memory, null) { openedItem = null } }
    if (editing) EditEventSheet(shown, onSave = { t, s, pts ->
        memory.editEvent(shown.id, t, s, pts)
        shown = shown.copy(title = t, summary = s, points = pts, editedAt = System.currentTimeMillis(),
            original = shown.original ?: app.resound.digest.EventOriginal(shown.title, shown.summary, shown.points))
    }) { editing = false }
    if (exportingEvent) app.resound.ui.transcript.ExportSheet(lines.map { it.segmentId }.filter { it > 0 }.distinct(),
        app.resound.ui.transcript.exportTitle(listOf(shown), shown.startAt, shown.endAt)) { exportingEvent = false }
    StableBottomSheet(onDismissRequest = onClose, sheetState = sheet, containerColor = c.background, dragHandle = {
        Box(Modifier.padding(vertical = 10.dp).size(width = 36.dp, height = 5.dp).clip(CircleShape).background(c.separator))
    }) {
        var copied by remember { mutableStateOf(false) }
        var choosingCopy by remember { mutableStateOf(false) }
        var savingTodo by remember { mutableStateOf(false) }
        if (savingTodo) app.resound.ui.items.SaveEventAsTodo(event) { savingTodo = false }
        if (choosingCopy) CopySheet(listOf(shown), memory, onDone = { copied = true }) { choosingCopy = false }
        // 文字可长按选中复制
        SelectionContainer {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 36.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${relativeDate(event.startAt)} ${formatClock(event.startAt)} – ${formatClock(event.endAt)} · ${sceneLine(event.copy(people = emptyList()))}", style = RsType.caption,
                    color = c.textSecondary, modifier = Modifier.weight(1f))
                // 整理错了可以自己改标题、摘要、要点；原话不动
                androidx.compose.foundation.text.selection.DisableSelection {
                    // 这件事要跟进：存成待办（内容默认标题，可改、可选时间）
                    if (app.resound.AppGraph.isManualTodosReady) Text("存待办", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent,
                        modifier = Modifier.clip(CircleShape).springClick { savingTodo = true }.padding(horizontal = 10.dp, vertical = 4.dp))
                    Text("编辑", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent,
                        modifier = Modifier.clip(CircleShape).springClick { editing = true }.padding(horizontal = 10.dp, vertical = 4.dp))
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(shown.title, style = RsType.title, color = c.text)
            if (names.isNotEmpty()) {
                androidx.compose.foundation.layout.FlowRow {
                    names.forEach { name -> Text(name, style = RsType.subhead, color = c.accent,
                        modifier = Modifier.springClick { rename = name }.padding(horizontal = 6.dp, vertical = 5.dp)) }
                }
            }
            liveEvent?.transcriptEditedAt?.let { revision ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("原话已改", style = RsType.caption, color = c.textSecondary, modifier = Modifier.weight(1f))
                    ActionChip("重新整理", ChipTone.AccentSoft, Modifier.widthIn(min = 76.dp)) { redo = true }
                    ActionChip("关闭标记", ChipTone.Plain, Modifier.widthIn(min = 76.dp)) { editScope.launch { edits?.dismiss(event.id, revision) } }
                }
            }
            shown.original?.takeIf { shown.editedAt != null }?.let { orig ->
                androidx.compose.foundation.text.selection.DisableSelection {
                    Text(if (showOriginal) "已编辑 · 收起原样" else "已编辑 · 查看原样", style = RsType.caption, color = c.textTertiary,
                        modifier = Modifier.padding(top = 4.dp).springClick { showOriginal = !showOriginal })
                }
                androidx.compose.animation.AnimatedVisibility(showOriginal) {
                    RsCard(Modifier.padding(top = 8.dp), padding = PaddingValues(14.dp), color = c.fill) {
                        Text("整理时原来写的", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.textTertiary)
                        Spacer(Modifier.height(4.dp))
                        Text(orig.title, style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = c.textSecondary)
                        Text(orig.summary, style = RsType.caption, color = c.textSecondary, modifier = Modifier.padding(top = 2.dp))
                        orig.points.forEach { Text("· $it", style = RsType.caption, color = c.textSecondary) }
                        androidx.compose.foundation.text.selection.DisableSelection {
                            Text("恢复原样", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent,
                                modifier = Modifier.padding(top = 8.dp).springClick {
                                    memory.restoreEvent(shown.id)
                                    shown = shown.copy(title = orig.title, summary = orig.summary, points = orig.points, editedAt = null, original = null)
                                    showOriginal = false
                                })
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            if (shown.summary.isNotBlank()) Text(shown.summary, style = RsType.body, color = c.text)
            app.resound.ui.context.EventPlaceLine(shown, Modifier.padding(top = 14.dp))
            app.resound.ui.envsound.EventEnvDetail(shown, Modifier.padding(top = 14.dp))

            // 专题合成的事：要点就是全场重点，下面接完整的章节笔记
            val topic = if (!app.resound.AppGraph.isTopicsReady) null else {
                val day = remember(event.id) { java.time.Instant.ofEpochMilli(event.startAt).atZone(java.time.ZoneId.systemDefault()).toLocalDate() }
                remember(day) { app.resound.AppGraph.topics.observeDay(day.toKotlinLocalDate()) }.collectAsStateWithLifecycle(initialValue = emptyList()).value
                    .firstOrNull { it.eventId == event.id && it.status != app.resound.topic.TopicStatus.Cancelled }
            }
            val skills = remember { app.resound.ui.skills.skillRepo() }
            val topicCard = topic?.cardId?.let { id -> remember(id) { skills.card(id) }.collectAsStateWithLifecycle(initialValue = null).value }
            val chaptered = topicCard?.values?.get(app.resound.topic.core.TopicNotesCard.CHAPTERS)?.items?.isNotEmpty() == true
            if (shown.points.isNotEmpty()) {
                SheetSection(if (chaptered) "重点" else "要点")
                shown.points.forEach { p ->
                    Row(Modifier.padding(vertical = 3.dp)) {
                        Box(Modifier.padding(top = 8.dp, end = 10.dp).size(5.dp).clip(CircleShape).background(c.accent))
                        Text(p, style = RsType.body, color = c.text)
                    }
                }
            }

            if (topicCard != null && chaptered) {
                SheetSection("章节笔记")
                app.resound.ui.skills.TopicChapters(topicCard, app.resound.ui.skills.quoteOpener(onClose))
            }

            val eventItems = liveEvent?.items.orEmpty()
            if (eventItems.isNotEmpty()) {
                SheetSection("提取出的内容")
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    eventItems.forEach { item ->
                        RsCard(Modifier.springClick { openedItem = item }, padding = PaddingValues(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CategoryChip(item.category, item.kind)
                                Spacer(Modifier.weight(1f))
                                item.dueAt?.let { Text(friendlyDue(it, item.dueText), style = RsType.caption, color = c.accent) }
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(item.content, style = RsType.body, color = c.text)
                            val status = when (item.status) {
                                ItemStatus.Pending -> null
                                ItemStatus.Accepted -> "已接受"
                                ItemStatus.Ignored -> "已忽略"
                                ItemStatus.Done -> "已完成"
                            }
                            status?.let { Text(it, style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 4.dp)) }
                        }
                    }
                }
            }

            Spacer(Modifier.height(22.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("原话", style = RsType.section, color = c.textSecondary, modifier = Modifier.weight(1f))
                // 从这件事的第一句一直播到最后一句
                if (lines.isNotEmpty()) androidx.compose.foundation.text.selection.DisableSelection {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("▶ 播放这件事", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent,
                            modifier = Modifier.clip(CircleShape).background(c.accentSoft).springClick {
                                app.resound.ui.transcript.LinePlayer.play(context, lines, 0, app.resound.ui.transcript.PlaySource.Event(shown))
                            }.padding(horizontal = 12.dp, vertical = 6.dp))
                        // 导出这件事的录音：和原话页多选用同一个导出面板
                        Text("导出", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent,
                            modifier = Modifier.clip(CircleShape).background(c.accentSoft).springClick { exportingEvent = true }
                                .padding(horizontal = 12.dp, vertical = 6.dp))
                    }
                }
            }
            // 正在播这件事：就在详情里展开播放器（字幕、进度、倍速）；关掉详情后底部播放条照常收起
            if ((app.resound.ui.transcript.LinePlayer.source as? app.resound.ui.transcript.PlaySource.Event)?.event?.id == shown.id)
                androidx.compose.foundation.text.selection.DisableSelection { app.resound.ui.transcript.InlinePlayer(Modifier.padding(top = 10.dp)) }
            Spacer(Modifier.height(10.dp))
            RsCard(padding = PaddingValues(16.dp)) {
                if (lines.isEmpty()) Text("原话加载中…", style = RsType.subhead, color = c.textTertiary)
                else androidx.compose.runtime.CompositionLocalProvider(app.resound.ui.transcript.LocalPlaySource provides app.resound.ui.transcript.PlaySource.Event(shown)) { SpeakerLines(lines) }
            }

            Spacer(Modifier.height(20.dp))
            // 有隐私接口时删除会连录音和原话一起删；否则只从时间线删掉这件事
            val forget = app.resound.AppGraph.isPrivacyReady
            val scope = rememberCoroutineScope()
            // 四个按钮一行等宽：重点 / 复制 / 问问 / 删除。删除点一下原地变红“确认删除”，再点才删
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionChip(if (important) "取消重点" else "★ 重点", if (important) ChipTone.Accent else ChipTone.AccentSoft, Modifier.weight(1f)) {
                    important = !important
                    memory.setStarred(event.id, important)
                }
                ActionChip(if (copied) "已复制" else "复制", ChipTone.Plain, Modifier.weight(1f)) { choosingCopy = true }
                if (app.resound.AppGraph.isAskReady) ActionChip("问问", ChipTone.Plain, Modifier.weight(1f)) {
                    app.resound.AppGraph.ask.askAbout(
                        app.resound.ask.AskSource("event", event.id, event.startAt, event.title, event.summary),
                        "关于“${event.title}”，还有哪些细节？",
                    )
                    onClose(); app.resound.ui.ShellNav.go(1)
                }
                ActionChip(if (confirmDelete) "确认删除" else "删除", if (confirmDelete) ChipTone.Danger else ChipTone.DangerSoft, Modifier.weight(1f)) {
                    if (!confirmDelete) { confirmDelete = true; return@ActionChip }
                    scope.launch { if (deleteEventWithFeedback(memory, event.id, context)) onClose() }
                }
            }
            if (confirmDelete) Text(if (forget) "删除事件、原话和录音；已确认寻物记录、回顾和问问历史保留。无法恢复。" else "会从时间线里删掉这件事。",
                style = RsType.caption, color = c.critical, modifier = Modifier.padding(top = 6.dp))
            // 专题：这件事是专题合成的就能看纪要；否则可事后设为专题（可连带前后几件）
            if (app.resound.AppGraph.isTopicsReady) androidx.compose.foundation.text.selection.DisableSelection {
                Spacer(Modifier.height(12.dp))
                Text(if (topic != null) "${topic.kind.title}专题 · 查看纪要 ›" else "设为专题（可连带前后几件事合成一件）›",
                    style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent,
                    modifier = Modifier.clip(CircleShape).springClick {
                        if (topic != null) app.resound.ui.topic.TopicUi.openTopic = topic.id else app.resound.ui.topic.TopicUi.creatingFrom = shown
                        onClose()
                    }.padding(vertical = 4.dp))
            }
        }
        }
    }
}

/**
 * 待办详情里“依据的原话”的 ▶：从这句之前约 5 秒开始播，播完接着这件事后面的话；底部播放条带“回到这件事”。
 * 原声已按保留天数清理时变灰并说明，文字照常显示。
 */
@Composable
private fun SourceAudioButton(source: app.resound.transcribe.TranscriptLine, lines: List<app.resound.transcribe.TranscriptLine>, item: MemoryItem, memory: MemoryRepository, lead: Long = 5_000L) {
    val c = Rs.colors
    val context = LocalContext.current
    val event by androidx.compose.runtime.produceState<app.resound.digest.MemoryEvent?>(null, item.eventId) { value = item.eventId?.let { runCatching { memory.eventById(it) }.getOrNull() } }
    // 一件事常跨几段录音，各段按转写完成时间分别到期：这句那段清掉了，同一件事后面的段可能还在
    val avail by androidx.compose.runtime.produceState<Set<Long>?>(null, source.segmentId, lines) {
        val ids = (lines.map { it.segmentId } + source.segmentId).filter { it > 0 }.toSet()
        value = app.resound.ui.transcript.AudioAvailability.of(ids)
    }
    val play: (Int, Long) -> Unit = { from, lead0 -> app.resound.ui.transcript.LinePlayer.play(context, lines, from, event?.let { app.resound.ui.transcript.PlaySource.Event(it) }, leadMillis = lead0) }
    val a = avail
    val firstAvailable = a?.let { set -> lines.indexOfFirst { it.segmentId in set } } ?: -1
    when {
        source.voiceInput != null -> Text("语音输入，没有录音", style = RsType.caption, color = c.textTertiary)
        a == null -> {}
        source.segmentId in a -> PlayChip("▶ 听原声") { play(lines.indexOf(source).coerceAtLeast(0), lead) }
        firstAvailable >= 0 -> Column(horizontalAlignment = Alignment.End) {
            PlayChip("▶ 听这件事") { play(firstAvailable, 0L) }
            Text("这句的录音已清理", style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 2.dp))
        }
        else -> Text(app.resound.ui.transcript.AudioAvailability.goneReason(source.startAt), style = RsType.caption, color = c.textTertiary)
    }
}

@Composable
private fun PlayChip(text: String, onClick: () -> Unit) {
    val c = Rs.colors
    androidx.compose.foundation.text.selection.DisableSelection {
        Text(text, style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent,
            modifier = Modifier.clip(CircleShape).background(c.accentSoft).springClick(onClick).padding(horizontal = 12.dp, vertical = 6.dp))
    }
}

/** 复制用的纯文本：标题、时间、摘要、要点、提取项、原话 */

/** 一条提取项的详情：完整内容、时间、谁来做、依据的原话；可接受/忽略、编辑、删除、跳到所属那件事 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ItemSheet(opened: MemoryItem, memory: MemoryRepository, onOpenEvent: (() -> Unit)?, onClose: () -> Unit) {
    // 调用方没给“查看来源”（如待办页）时，自己按 eventId 取那件事并打开详情
    var ownEvent by remember { mutableStateOf<MemoryEvent?>(null) }
    val sourceEvent by androidx.compose.runtime.produceState<MemoryEvent?>(null, opened.eventId) { value = opened.eventId?.let { runCatching { memory.eventById(it) }.getOrNull() } }
    val openEvent: (() -> Unit)? = onOpenEvent ?: sourceEvent?.let { e -> { ownEvent = e } }
    ownEvent?.let { e -> EventSheet(e, memory) { ownEvent = null } }
    val c = Rs.colors
    val detailScope = rememberCoroutineScope()
    // 跟着数据库走：编辑保存、改状态后，详情里马上是新的时间和内容
    val latest by remember(opened.id) { memory.item(opened.id) }.collectAsStateWithLifecycle(initialValue = opened)
    val item = latest ?: opened
    val eventLines by remember(item.eventId) { item.eventId?.let(memory::eventLines) ?: kotlinx.coroutines.flow.flowOf(emptyList()) }.collectAsStateWithLifecycle(initialValue = null)
    // 没挂事件、或那句还没整理进事件（如导入纪要里提出的待办）：按原话 id 直接取那句和它所在录音段
    val fallback by androidx.compose.runtime.produceState<List<app.resound.transcribe.TranscriptLine>?>(null, item.sourceLineId, eventLines) {
        val id = item.sourceLineId
        value = if (eventLines?.any { it.id == id } == true || id == null) emptyList() else runCatching { memory.sourceLines(id) }.getOrDefault(emptyList())
    }
    val lines = eventLines.orEmpty().takeIf { l -> l.any { it.id == item.sourceLineId } } ?: fallback.orEmpty()
    val linesLoading = eventLines == null || fallback == null
    val source = lines.firstOrNull { it.id == item.sourceLineId }
    val task = item.category in setOf("待办", "约定", "备忘")
    var editing by remember { mutableStateOf(false) }
    // 没定时间时打开强提醒：先进编辑页选时间，强提醒已帮你打开
    var editingStrong by remember { mutableStateOf(false) }
    var deleteArmed by remember(item.id) { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(deleteArmed) { if (deleteArmed) { kotlinx.coroutines.delay(3000); deleteArmed = false } }
    if (editing || editingStrong) app.resound.ui.items.EditItemSheet(item, memory, strongOn = editingStrong) { editing = false; editingStrong = false }
    StableBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = c.background, dragHandle = {
        Box(Modifier.padding(vertical = 10.dp).size(width = 36.dp, height = 5.dp).clip(CircleShape).background(c.separator))
    }) {
        SelectionContainer {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 36.dp)) {
            CategoryChip(item.category, item.kind)
            Spacer(Modifier.height(12.dp))
            Text(item.content, style = RsType.title, color = c.text)
            // 整理时听到后来有句话说明已经做了：给出那句话，让用户一键确认
            item.doneHint?.takeIf { item.status == ItemStatus.Accepted }?.let { hint ->
                Spacer(Modifier.height(16.dp))
                RsCard(padding = PaddingValues(16.dp)) {
                    Text("可能已经做完了", style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = c.good)
                    Spacer(Modifier.height(6.dp))
                    Text("${friendlyDate(hint.at)} 你说：", style = RsType.caption, color = c.textTertiary)
                    Text("“${hint.text}”", style = RsType.body, color = c.text)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ActionChip("是，做完了", ChipTone.Accent, Modifier.weight(1f)) { memory.setItemStatus(item.id, ItemStatus.Done); onClose() }
                        ActionChip("还没", ChipTone.Plain, Modifier.weight(1f)) { memory.dismissDoneHint(item.id) }
                    }
                }
            }
            val facts = buildList {
                item.dueAt?.let { add("时间" to friendlyDue(it, item.dueText)) }
                item.who?.let { add("谁" to it) }
            }
            if (facts.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                RsCard(padding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
                    facts.forEachIndexed { i, (k, v) ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                            Text(k, style = RsType.subhead, color = c.textSecondary, modifier = Modifier.widthIn(min = 56.dp))
                            Text(v, style = RsType.body, color = c.text)
                        }
                        if (i != facts.lastIndex) Box(Modifier.fillMaxWidth().height(0.5.dp).background(c.separator))
                    }
                }
            }
            if (task && item.status != ItemStatus.Ignored && item.status != ItemStatus.Done) {
                Spacer(Modifier.height(12.dp))
                app.resound.ui.items.StrongReminderRow(item.strongReminder && item.hasTime) { on ->
                    when {
                        // 强提醒要具体几点：没定到几点的先去编辑里选
                        on && !item.hasTime -> editingStrong = true
                        else -> {
                            // 要强提醒说明这条要留：待确认的顺手接受（只有接受的才会到点响）
                            if (on && item.status == ItemStatus.Pending) memory.setItemStatus(item.id, ItemStatus.Accepted)
                            memory.setStrongReminder(item.id, on)
                        }
                    }
                }
            }
            if (item.origin != app.resound.digest.ItemOrigin.Digest && item.sourceLineId == null) {
                // 手动或语音添加的没有对应的事和原话，显示当时写的、说的那句
                SheetSection(if (item.origin == app.resound.digest.ItemOrigin.Voice) "语音添加" else "手动添加")
                RsCard(padding = PaddingValues(16.dp)) {
                    Text(friendlyDate(item.at), style = RsType.caption, color = c.textTertiary)
                    item.sourceText?.let {
                        Spacer(Modifier.height(4.dp))
                        Text("“$it”", style = RsType.body, color = c.text)
                    }
                }
            } else {
            SheetSection(if (item.origin != app.resound.digest.ItemOrigin.Digest) (item.sourceText ?: "从时间线存的") else "依据的原话")
            RsCard(padding = PaddingValues(16.dp)) {
                if (source != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(formatClock(source.startAt), style = RsType.caption, color = c.textTertiary, modifier = Modifier.weight(1f))
                        SourceAudioButton(source, lines, item, memory)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text("“${source.text}”", style = RsType.body, color = c.text)
                } else if (!linesLoading && eventLines.orEmpty().isNotEmpty()) {
                    // 找不到具体是哪一句（整理时没标出来，或重新转写后原话换了一批）：给出这件事的原话，可以从头听
                    val all = eventLines.orEmpty()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${formatClock(all.first().startAt)} · 这件事的原话", style = RsType.caption, color = c.textTertiary, modifier = Modifier.weight(1f))
                        SourceAudioButton(all.first(), all, item, memory, lead = 0L)
                    }
                    Spacer(Modifier.height(4.dp))
                    all.take(3).forEach { Text("“${it.text}”", style = RsType.body, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    if (all.size > 3) Text("还有 ${all.size - 3} 句，点“查看来源”看全部", style = RsType.caption, color = c.textTertiary)
                } else Text(if (linesLoading) "原话加载中…" else "没有找到对应的原话（可能已删除）", style = RsType.subhead, color = c.textTertiary)
            }
            // 点了“听原声”：就在详情里展开播放器
            if (app.resound.ui.transcript.LinePlayer.active && app.resound.ui.transcript.LinePlayer.allLines.any { l -> l.id == item.sourceLineId || eventLines.orEmpty().any { it.id == l.id } })
                androidx.compose.foundation.text.selection.DisableSelection { app.resound.ui.transcript.InlinePlayer(Modifier.padding(top = 10.dp)) }
            }
            // 相似的想法被并进来的那几次：各自的时间和内容，可以拆出来
            val merged by remember(item.id) { memory.mergedItems(item.id) }.collectAsStateWithLifecycle(initialValue = emptyList())
            if (merged.isNotEmpty()) {
                SheetSection("还说过 ${merged.size} 次")
                RsCard(padding = PaddingValues(vertical = 4.dp)) {
                    merged.forEachIndexed { i, m ->
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            val sourceId = m.sourceLineId
                            val sources by androidx.compose.runtime.produceState(emptyList<app.resound.transcribe.TranscriptLine>(), sourceId) {
                                value = sourceId?.let { memory.sourceLines(it) }.orEmpty()
                            }
                            Column(Modifier.weight(1f)) {
                                Text(friendlyDate(m.at), style = RsType.caption, color = c.textTertiary)
                                Text(m.content, style = RsType.subhead, color = c.text)
                                val sourceLine = sources.firstOrNull { it.id == sourceId }
                                (sourceLine?.text ?: m.sourceText)?.let { Text("“$it”", style = RsType.caption, color = c.textSecondary) }
                                if (sourceLine != null) SourceAudioButton(sourceLine, sources, m, memory)
                                m.eventId?.let { eventId ->
                                    Text("查看来源事件", style = RsType.caption, color = c.accent,
                                        modifier = Modifier.springClick { detailScope.launch { ownEvent = memory.eventById(eventId) } }
                                            .padding(vertical = 4.dp))
                                }
                            }
                            Text("拆开", style = RsType.caption, color = c.accent,
                                modifier = Modifier.clip(CircleShape).background(c.accentSoft).springClick { memory.unmerge(m.id) }.padding(horizontal = 10.dp, vertical = 4.dp))
                        }
                        if (i != merged.lastIndex) Box(Modifier.padding(start = 16.dp).fillMaxWidth().height(0.5.dp).background(c.separator))
                    }
                }
                Text(if (task) "可以单独拆开一条待办。" else "意思很像的想法会自动并成一条。并错了就点“拆开”，以后不会再并。", style = RsType.caption, color = c.textTertiary,
                    modifier = Modifier.padding(top = 8.dp, start = 4.dp))
            }
            Spacer(Modifier.height(22.dp))
            if (item.status == ItemStatus.Pending) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ActionChip("接受", ChipTone.Accent, Modifier.weight(1f)) { memory.setItemStatus(item.id, ItemStatus.Accepted); onClose() }
                    ActionChip("忽略", ChipTone.Plain, Modifier.weight(1f)) { memory.setItemStatus(item.id, ItemStatus.Ignored); onClose() }
                }
                Spacer(Modifier.height(10.dp))
            }
            // 加到手机日历（卡 296）：已经由涛声加过的，改成“在日历中查看”，不会重复加；
            // 有日历权限时直接写进日历，没有时打开系统日历的新建页；没定日子的先选日子
            if (task && item.status != ItemStatus.Ignored) {
                val ctx = androidx.compose.ui.platform.LocalContext.current
                val eventId = app.resound.calendar.CalendarLinks.all(ctx)[item.id]
                if (eventId != null) ActionChip("📅 在日历中查看", ChipTone.AccentSoft, Modifier.fillMaxWidth()) {
                    // 打不开多半是日历里已删掉：去掉记录，按钮变回“加到手机日历”，可以重新加
                    if (!app.resound.calendar.PhoneCalendar.view(ctx, eventId)) {
                        app.resound.calendar.CalendarLinks.remove(ctx, listOf(item.id))
                        android.widget.Toast.makeText(ctx, "日历里找不到这条了，可以重新加", 0).show()
                    }
                }
                else ActionChip(if (item.dueAt != null) "📅 加到手机日历" else "📅 选日子后加到手机日历", ChipTone.AccentSoft, Modifier.fillMaxWidth()) {
                    app.resound.ui.items.addOneToCalendar(ctx, item)
                }
                Spacer(Modifier.height(10.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ActionChip("编辑", ChipTone.Plain, Modifier.weight(1f)) { editing = true }
                openEvent?.let { ActionChip("查看来源", ChipTone.Plain, Modifier.weight(1f), onClick = it) }
                // 删除：点一下原地变红“确认删除”，3 秒内再点才删
                // 所有类别都能删：别人的话被记成自己的关键信息、知识等，直接删掉
                ActionChip(if (deleteArmed) "确认删除" else "删除", if (deleteArmed) ChipTone.Danger else ChipTone.DangerSoft, Modifier.weight(1f)) {
                    if (deleteArmed) { memory.deleteItem(item.id); onClose() } else deleteArmed = true
                }
            }
            Text("删除只删这一条，那件事和原话都还在。", style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 8.dp, start = 4.dp))
        }
        }
    }
}

private fun friendlyDate(at: Long): String {
    val t = java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault())
    return t.format(java.time.format.DateTimeFormatter.ofPattern("M月d日 HH:mm"))
}

@Composable
private fun SheetSection(title: String) {
    Spacer(Modifier.height(22.dp))
    Text(title, style = RsType.section, color = Rs.colors.textSecondary)
    Spacer(Modifier.height(10.dp))
}

/** 时间线上的一件事：左滑一段标重点、再滑一段存待办；右滑两次删除（见 [SwipeRow]） */
@Composable
internal fun SwipeEvent(event: MemoryEvent, onStar: () -> Unit, onDelete: () -> Unit, content: @Composable (onLongPress: (() -> Unit)?) -> Unit) {
    val phases = if (app.resound.AppGraph.isPrivacyReady)
        (app.resound.AppGraph.privacy as? app.resound.privacy.RoomPrivacyActions)?.eventProgress?.collectAsStateWithLifecycle()?.value else null
    var saving by remember { mutableStateOf(false) }
    val star by androidx.compose.runtime.rememberUpdatedState(onStar)
    SwipeRow(event.id, if (event.starred) "取消重点" else "★ 标重点", {
        val wasStarred = event.starred
        star()
        // 标重点没有确认步骤，给 3 秒撤销
        UndoBar.show(if (wasStarred) "已取消重点" else "已标重点") { star() }
    }, onDelete, second = if (app.resound.AppGraph.isManualTodosReady) "存待办" to { saving = true } else null,
        busyLabel = phases?.get(event.id)?.label) { content(null) }
    if (saving) app.resound.ui.items.SaveEventAsTodo(event) { saving = false }
}

/** 底部浮一条“已标重点 · 撤销”，3 秒后消失（AppShell 里显示） */
object UndoBar {
    var current by mutableStateOf<Pair<String, () -> Unit>?>(null)
        private set
    private var serial = 0
    private var duration = 3000L
    /** 卡 211：按钮文字，默认“撤销”；改原话后是“重新整理” */
    private var action by mutableStateOf("撤销")
    /** [durationMs] 默认 3 秒；夜里标“不是”这类改动给 6 秒 */
    fun show(text: String, durationMs: Long = 3000L, actionLabel: String = "撤销", undo: () -> Unit) {
        duration = durationMs; action = actionLabel; current = text to undo; serial++
    }
    @Composable
    fun Host(bottomPadding: Dp) {
        val c = Rs.colors
        val item = current
        androidx.compose.runtime.LaunchedEffect(item, serial) { if (item != null) { kotlinx.coroutines.delay(duration); current = null } }
        Box(Modifier.fillMaxSize().padding(bottom = bottomPadding + 20.dp), contentAlignment = Alignment.BottomCenter) {
            androidx.compose.animation.AnimatedVisibility(item != null, enter = androidx.compose.animation.fadeIn() + androidx.compose.animation.slideInVertically { it / 2 },
                exit = androidx.compose.animation.fadeOut()) {
                val shown = item ?: return@AnimatedVisibility
                Row(Modifier.clip(CircleShape).background(c.text.fade(0.88f)).padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(shown.first, style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.background)
                    Spacer(Modifier.width(10.dp))
                    Text(action, style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = c.accent,
                        modifier = Modifier.clip(CircleShape).springClick { shown.second(); current = null }.padding(horizontal = 12.dp, vertical = 6.dp))
                }
            }
        }
    }
}

/**
 * 可滑动的一行。左滑：过 36dp 是第一段（橙色，松手做 [leftLabel]）；有 [second] 时再滑过四分之一行是第二段（绿色，松手做第二个动作），
 * 每跨一段震一下（第二段震得重），往回拉退回上一段，拉回线内松手什么都不做。
 * 右滑删除要滑两次：第一次过线行变红、提示“再右滑一次删除”，3 秒内再右滑才删。
 * 自己处理拖动（系统 SwipeToDismissBox 在“触发后弹回”时隔一次才生效）。
 */
@Composable
internal fun SwipeRow(key: Any, leftLabel: String, onLeft: () -> Unit, onDelete: () -> Unit,
                      second: Pair<String, () -> Unit>? = null, busyLabel: String? = null, content: @Composable () -> Unit) {
    val c = Rs.colors
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val view = androidx.compose.ui.platform.LocalView.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    val left by androidx.compose.runtime.rememberUpdatedState(onLeft)
    val delete by androidx.compose.runtime.rememberUpdatedState(onDelete)
    val secondNow by androidx.compose.runtime.rememberUpdatedState(second)
    val busyNow by androidx.compose.runtime.rememberUpdatedState(busyLabel)
    val threshold = with(density) { 72.dp.toPx() }
    // 左滑两段都只要一半距离：36dp 标重点、四分之一行存待办（右滑删除仍是 72dp）
    val leftThreshold = with(density) { 36.dp.toPx() }
    // 手势距离同步累计，回弹动画只负责显示，不能作为下一次拖动的输入。
    var dragOffset by remember(key) { androidx.compose.runtime.mutableFloatStateOf(0f) }
    var dragging by remember(key) { mutableStateOf(false) }
    val offset by androidx.compose.animation.core.animateFloatAsState(dragOffset,
        animationSpec = if (dragging) androidx.compose.animation.core.snap() else spring(dampingRatio = 0.7f), label = "swipeOffset")
    /** 0 = 没过线；1 = 第一段；2 = 第二段（只有左滑有） */
    var stage by remember(key) { mutableIntStateOf(0) }
    // 第一次右滑过线后进入“待删除”，3 秒内再右滑一次才删
    var deleteArmed by remember(key) { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(key, busyLabel) { if (busyLabel != null) deleteArmed = false }
    androidx.compose.runtime.LaunchedEffect(key, deleteArmed) { if (deleteArmed) { kotlinx.coroutines.delay(3000); deleteArmed = false } }
    Box(Modifier.fillMaxWidth()) {
        val dx = offset
        val bg by androidx.compose.animation.animateColorAsState(when {
            dx > 0f -> if (stage > 0) c.critical else c.critical.copy(alpha = 0.55f)
            stage == 2 -> c.good
            stage == 1 -> c.accent
            else -> c.accent.copy(alpha = 0.55f)
        }, androidx.compose.animation.core.tween(120), label = "swipeBg")
        if (dx != 0f) Box(
            Modifier.matchParentSize().background(bg).padding(horizontal = 24.dp),
            contentAlignment = if (dx < 0f) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            val label = when {
                dx > 0f -> if (deleteArmed) "删除" else "标记删除"
                stage == 2 -> second?.first ?: leftLabel
                else -> leftLabel
            }
            // 橙色段用“橙底上的字色”（夜间是深色字）；删除红、待办绿仍配白字
            Text(if (stage > 0) "松手$label" else label, style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold),
                color = if (dx < 0f && stage != 2) c.onAccent else Color.White)
        }
        Box(
            Modifier.offset { androidx.compose.ui.unit.IntOffset(offset.roundToInt(), 0) }
                .background(if (deleteArmed) androidx.compose.ui.graphics.lerp(c.card, c.critical, 0.12f) else c.card)
                .pointerInput(key, threshold, leftThreshold) {
                    detectHorizontalDragGestures(
                        onDragStart = { dragging = true; dragOffset = 0f; stage = 0 },
                        onDragEnd = {
                            val fired = stage
                            val dir = dragOffset
                            stage = 0
                            dragging = false; dragOffset = 0f
                            if (busyNow != null) return@detectHorizontalDragGestures
                            if (dir < 0f && fired == 2) secondNow?.second?.invoke()
                            else if (dir < 0f && fired >= 1) left()
                            if (fired > 0 && dir > 0f) { if (deleteArmed) { deleteArmed = false; delete() } else deleteArmed = true }
                        },
                        onDragCancel = { stage = 0; dragging = false; dragOffset = 0f },
                    ) { change, drag ->
                        change.consume()
                        if (busyNow != null) return@detectHorizontalDragGestures
                        // 左滑文字为空表示只支持右滑删除（记忆按类的条目）
                        val next = (dragOffset + drag).coerceIn(if (leftLabel.isEmpty()) 0f else -size.width * 0.75f, size.width * 0.6f)
                        dragOffset = next
                        val now = when {
                            next < 0f && secondNow != null && -next >= size.width * 0.25f -> 2
                            next < 0f && -next >= leftThreshold -> 1
                            next > 0f && next >= threshold -> 1
                            else -> 0
                        }
                        if (now != stage) {
                            // 跨进第一段轻震、第二段重震；退回时也轻震一下
                            if (now == 2) haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                            else if (now == 1 || stage > 0) view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                            stage = now
                        }
                    }
                },
        ) {
            content()
            if (busyLabel != null || deleteArmed) Text(busyLabel ?: "再右滑一次删除", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.critical,
                modifier = Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 16.dp))
        }
    }
}

/** 删除一件事：有隐私接口时连录音和原话一起删（和详情里的“删除”一致） */
@Composable
internal fun rememberDeleteEvent(memory: MemoryRepository): (MemoryEvent) -> Unit {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    return remember(memory, context) {
        { e: MemoryEvent -> scope.launch { deleteEventWithFeedback(memory, e.id, context) }; Unit }
    }
}

private suspend fun deleteEventWithFeedback(memory: MemoryRepository, id: Long, context: android.content.Context): Boolean {
    return try {
        if (app.resound.AppGraph.isPrivacyReady) app.resound.AppGraph.privacy.forgetEvent(id) else memory.deleteEvent(id)
        true
    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
      catch (e: Exception) {
        android.widget.Toast.makeText(context,
            if (e is app.resound.privacy.FileCleanupPending) e.message else "删除失败，请重试。",
            android.widget.Toast.LENGTH_LONG).show()
        false
    }
}

private enum class ChipTone { Accent, AccentSoft, Plain, Danger, DangerSoft }

/** 详情里一行等宽的小按钮 */
@Composable
private fun ActionChip(text: String, tone: ChipTone, modifier: Modifier, onClick: () -> Unit) {
    val c = Rs.colors
    val (bg, fg) = when (tone) {
        ChipTone.Accent -> c.accent to c.onAccent
        ChipTone.AccentSoft -> c.accentSoft to c.accent
        ChipTone.Plain -> c.card to c.text
        ChipTone.Danger -> c.critical to Color.White
        ChipTone.DangerSoft -> c.critical.copy(alpha = 0.08f) to c.critical
    }
    val animated by androidx.compose.animation.animateColorAsState(bg, label = "chip")
    Box(modifier.springClick(onClick).clip(CircleShape).background(animated).padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
        Text(text, style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = fg, maxLines = 1)
    }
}

/** 删除一件事前确认 */
@Composable
internal fun DeleteEventSheet(event: MemoryEvent, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    app.resound.ui.verify.RsSheet("删除“${event.title}”？", "只删这件事和从中提取的条目，原话还在原话页里。", onDismiss = onDismiss) {
        app.resound.ui.verify.ActionButton("删除", app.resound.ui.verify.ActionKind.Danger) { onConfirm(); onDismiss() }
        app.resound.ui.verify.ActionButton("取消", app.resound.ui.verify.ActionKind.Secondary) { onDismiss() }
    }
}
