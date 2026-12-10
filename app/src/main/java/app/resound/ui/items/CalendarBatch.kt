package app.resound.ui.items

import android.app.DatePickerDialog
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.resound.calendar.CalendarLinks
import app.resound.calendar.PhoneCalendar
import app.resound.digest.MemoryItem
import app.resound.todo.CalendarBatchRules
import app.resound.todo.CalendarDraft
import app.resound.todo.CalendarDraftRules
import app.resound.todo.TodoAgendaRules
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.today.UndoBar
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.springClick
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toKotlinLocalDate

/**
 * 卡 296：待办批量加入手机日历。多选栏的“加入日历”和周视图的“排进日历”都打开这个面板。
 * 用户只做一件事：看一眼清单，点“加入 N 条”。写到哪个日历由涛声挑（可改），没定日子的可以当场定，跳过的写明原因；
 * 加完能一键撤销。只往日历里加，之后待办再改，日历里那条不跟着变。
 */
@Composable
internal fun CalendarBatchSheet(items: List<MemoryItem>, title: String, subtitle: String?, onAdded: () -> Unit = {}, onDismiss: () -> Unit) {
    val c = Rs.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val zone = remember { TimeZone.currentSystemDefault() }
    val now = remember { System.currentTimeMillis() }
    var granted by remember { mutableStateOf(PhoneCalendar.granted(context)) }
    var denied by remember { mutableStateOf(false) }
    var calendars by remember { mutableStateOf<List<CalendarBatchRules.PhoneCalendar>?>(null) }
    var chosen by remember { mutableStateOf<CalendarBatchRules.PhoneCalendar?>(null) }
    var pickerOpen by remember { mutableStateOf(false) }
    var maybeAdded by remember { mutableStateOf(emptySet<Long>()) }
    var picked by remember { mutableStateOf(emptyMap<Long, LocalDate>()) }
    // 用户手动改过勾选的条目（相对默认值取反），默认：能加的都勾、“可能已加过”的不勾
    var flipped by remember { mutableStateOf(emptySet<Long>()) }
    var skippedOpen by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = PhoneCalendar.granted(context); denied = !granted
    }
    LaunchedEffect(Unit) { if (!granted) ask.launch(PhoneCalendar.PERMISSIONS) }
    val links = CalendarLinks.all(context)
    val plan = remember(items, links, picked) { CalendarBatchRules.plan(items, links.keys, now, zone, picked) }
    LaunchedEffect(granted) {
        if (!granted) return@LaunchedEffect
        CalendarLinks.prune(context)
        val list = PhoneCalendar.calendars(context)
        calendars = list; chosen = CalendarBatchRules.pickCalendar(list, PhoneCalendar.savedCalendarId(context))
        // 认出以前一条条加过的：日历里同标题、同开始时间
        val drafts = CalendarBatchRules.plan(items, CalendarLinks.all(context).keys, now, zone).mapNotNull { it.draft }
        if (drafts.isNotEmpty()) {
            val times = drafts.map { CalendarBatchRules.providerTimes(it, zone) }
            val existing = PhoneCalendar.existing(context, times.minOf { it.begin } - 86_400_000L, times.maxOf { it.end } + 86_400_000L)
            maybeAdded = CalendarBatchRules.plan(items, CalendarLinks.all(context).keys, now, zone)
                .filter { e -> e.draft != null && CalendarBatchRules.looksAdded(e.draft!!, zone, existing) }.map { it.item.id }.toSet()
        }
    }
    val addable = plan.filter { it.draft != null }
    fun checked(id: Long) = (id !in maybeAdded) xor (id in flipped)
    val count = addable.count { checked(it.item.id) }
    val skipped = plan.filter { it.skip != null }
    // 没有能直接加的、但有没定日子的：直接展开，让人当场定日子，不用再点一下
    LaunchedEffect(Unit) { if (addable.isEmpty() && skipped.any { it.skip == CalendarBatchRules.Skip.NoDate }) skippedOpen = true }

    RsSheet(title, subtitle, onDismiss = onDismiss, fixedHeight = addable.size + skipped.size > 6) {
        when {
            !granted -> PermissionCard(denied, onAsk = { if (denied) PhoneCalendar.openAppSettings(context) else ask.launch(PhoneCalendar.PERMISSIONS) })
            calendars?.isEmpty() == true -> NoCalendarCard {
                scope.launch {
                    val id = PhoneCalendar.createLocal(context)
                    if (id == null) Toast.makeText(context, "新建日历没成功，可以在日历 App 里新建一个再试", Toast.LENGTH_SHORT).show()
                    val list = PhoneCalendar.calendars(context); calendars = list
                    chosen = list.firstOrNull { it.id == id } ?: CalendarBatchRules.pickCalendar(list, null)
                }
            }
            else -> chosen?.let { cal ->
                TargetRow(cal, pickerOpen) { pickerOpen = !pickerOpen }
                AnimatedVisibility(pickerOpen, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                    Column(Modifier.clip(RoundedCornerShape(18.dp)).background(c.card)) {
                        calendars.orEmpty().forEach { option ->
                            Row(Modifier.fillMaxWidth().springClick { chosen = option; pickerOpen = false }.padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(option.name, style = RsType.body, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(listOfNotNull(option.account.takeIf { it.isNotBlank() && it != option.name }, if (option.local) "只在本机" else null).joinToString(" · ").ifBlank { " " },
                                        style = RsType.caption, color = c.textTertiary, maxLines = 1)
                                }
                                if (option.id == cal.id) Text("✓", style = RsType.body.copy(fontWeight = FontWeight.Bold), color = c.accent)
                            }
                        }
                    }
                }
            }
        }

        if (addable.isEmpty()) Text(when {
            skipped.isEmpty() -> "没有可以加的待办。"
            skipped.any { it.skip == CalendarBatchRules.Skip.NoDate } -> "没定日子的，定个日子就能加进日历。"
            else -> "这些待办都不用加，原因见下面。"
        }, style = RsType.subhead, color = c.textSecondary)
        addable.groupBy { it.draft!!.let { d -> d.day ?: TodoAgendaRules.day(d.begin, zone) } }.forEach { (day, entries) ->
            Text(dayHeader(day), style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = c.textSecondary, modifier = Modifier.padding(start = 4.dp, top = 4.dp))
            Column(Modifier.clip(RoundedCornerShape(18.dp)).background(c.card)) {
                entries.forEach { e ->
                    CheckRow(e.item.content, timeText(e.draft!!), if (e.item.id in maybeAdded) "可能已加过" else null, checked(e.item.id)) {
                        flipped = if (e.item.id in flipped) flipped - e.item.id else flipped + e.item.id
                    }
                }
            }
        }

        if (skipped.isNotEmpty()) {
            val arrow by animateFloatAsState(if (skippedOpen) 180f else 0f, label = "calSkipArrow")
            Row(Modifier.fillMaxWidth().springClick { skippedOpen = !skippedOpen }.padding(start = 4.dp, top = 4.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("另有 ${skipped.size} 条不加：" + skipped.groupingBy { it.skip!! }.eachCount().entries.joinToString(" · ") { "${it.value} 条${it.key.label}" },
                    style = RsType.caption, color = c.textTertiary, modifier = Modifier.weight(1f))
                Text("⌄", style = RsType.subhead, color = c.textTertiary, modifier = Modifier.rotate(arrow))
            }
            AnimatedVisibility(skippedOpen, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                Column(Modifier.clip(RoundedCornerShape(18.dp)).background(c.card)) {
                    skipped.forEach { e ->
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(e.item.content, style = RsType.body, color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(e.skip!!.label, style = RsType.caption, color = c.textTertiary)
                            }
                            // 没定日子的当场定一个，定了就进上面的清单并勾上
                            if (e.skip == CalendarBatchRules.Skip.NoDate) {
                                Spacer(Modifier.width(10.dp))
                                Text("定个日子", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent,
                                    modifier = Modifier.clip(CircleShape).background(c.accentSoft).springClick {
                                        pickDay(context) { d -> picked = picked + (e.item.id to d) }
                                    }.padding(horizontal = 12.dp, vertical = 6.dp))
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.width(1.dp))
        val cal = chosen
        ActionButton(if (adding) "正在加入…" else if (count > 0) "加入 $count 条" else "加入", ActionKind.Primary,
            enabled = granted && cal != null && count > 0 && !adding) {
            if (cal == null) return@ActionButton
            adding = true
            val chosenEntries = addable.filter { checked(it.item.id) }
            PhoneCalendar.scope.launch {
                PhoneCalendar.rememberCalendar(context, cal.id)
                val added = LinkedHashMap<Long, Long>()
                chosenEntries.forEach { e -> PhoneCalendar.insert(context, cal.id, e.draft!!, zone)?.let { added[e.item.id] = it } }
                CalendarLinks.put(context, added)
                adding = false
                onAdded(); onDismiss()
                announce(context, added, chosenEntries.size - added.size, cal.name)
            }
        }
        Text("只往日历里加：之后在涛声里改时间、完成或删除，日历里那条不跟着变。", style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(start = 4.dp))
    }
}

/** 加完的回应：一条可撤销的提示；撤销只删刚加的那几条 */
private fun announce(context: Context, added: Map<Long, Long>, failed: Int, calendar: String) {
    if (added.isEmpty()) { Toast.makeText(context, "没有加上，可以稍后再试", Toast.LENGTH_SHORT).show(); return }
    val text = buildString {
        append(if (added.size == 1) "已加到「$calendar」" else "已加入 ${added.size} 条日程")
        if (failed > 0) append(" · $failed 条没成功")
    }
    UndoBar.show(text, 6000L) {
        PhoneCalendar.scope.launch { PhoneCalendar.delete(context, added.values); CalendarLinks.remove(context, added.keys) }
    }
}

/**
 * 单条加入（待办详情、新建待办时“同时加到手机日历”）：有日历权限就直接写进日历并记下，之后不会重复加；
 * 没权限时照旧打开系统日历的新建页。没定日子的先选日子。
 */
internal fun addOneToCalendar(context: Context, item: MemoryItem) {
    if (!PhoneCalendar.granted(context)) { SystemCalendar.add(context, item); return }
    val zone = TimeZone.currentSystemDefault()
    fun write(draft: CalendarDraft) = PhoneCalendar.scope.launch {
        val list = PhoneCalendar.calendars(context)
        val cal = CalendarBatchRules.pickCalendar(list, PhoneCalendar.savedCalendarId(context))
        if (cal == null) { SystemCalendar.open(context, draft); return@launch }
        val id = PhoneCalendar.insert(context, cal.id, draft, zone)
        if (id == null) { SystemCalendar.open(context, draft); return@launch }
        // 新建待办时还没有编号（0）：不记对应关系，日历里同标题同时间的那条以后会被认成“可能已加过”
        if (item.id > 0) CalendarLinks.put(context, mapOf(item.id to id))
        announce(context, mapOf(item.id to id), 0, cal.name)
    }
    CalendarDraftRules.from(item, zone)?.let { write(it); return }
    pickDay(context) { d -> write(CalendarDraftRules.forDay(item, d, zone)) }
}

/** 新建待办确认卡上的草稿：转成一条临时条目再走同一套 */
internal fun addOneToCalendar(context: Context, draft: app.resound.digest.TodoDraft) = addOneToCalendar(context,
    MemoryItem(0, null, draft.category, draft.kind, draft.content, draft.dueText, draft.dueAt, draft.who, app.resound.digest.ItemStatus.Accepted, null))

private fun pickDay(context: Context, onPick: (LocalDate) -> Unit) {
    val today = java.time.LocalDate.now()
    DatePickerDialog(context, { _, y, m, d -> onPick(java.time.LocalDate.of(y, m + 1, d).toKotlinLocalDate()) },
        today.year, today.monthValue - 1, today.dayOfMonth).apply { setTitle("加到哪一天"); datePicker.minDate = System.currentTimeMillis() - 1000 }.show()
}

/** 面板里的日期标题：今天 · 11月19日 周四 */
private fun dayHeader(d: LocalDate): String {
    val today = java.time.LocalDate.now().toKotlinLocalDate()
    val date = TodoAgendaRules.dayCaption(d, today).substringBefore(" · ")
    return when ((d.toEpochDays() - today.toEpochDays()).toLong()) { 0L -> "今天 · $date"; 1L -> "明天 · $date"; else -> date }
}

private fun timeText(d: CalendarDraft): String =
    if (d.allDay) "全天" else java.time.Instant.ofEpochMilli(d.begin).atZone(java.time.ZoneId.systemDefault()).toLocalTime()
        .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))

@Composable
private fun CheckRow(text: String, time: String, note: String?, checked: Boolean, onToggle: () -> Unit) {
    val c = Rs.colors
    val fill by animateColorAsState(if (checked) c.accent else Color.Transparent, label = "calCheck")
    Row(Modifier.fillMaxWidth().springClick(onToggle).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(22.dp).clip(CircleShape).background(fill).then(if (checked) Modifier else Modifier.border(1.5.dp, c.textTertiary, CircleShape)),
            contentAlignment = Alignment.Center) {
            if (checked) Text("✓", style = RsType.caption.copy(fontWeight = FontWeight.Bold), color = c.onAccent)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(text, style = RsType.body, color = if (checked) c.text else c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            note?.let { Text(it, style = RsType.caption, color = c.warning) }
        }
        Spacer(Modifier.width(10.dp))
        Text(time, style = RsType.caption, color = c.textTertiary)
    }
}

@Composable
private fun TargetRow(cal: CalendarBatchRules.PhoneCalendar, open: Boolean, onClick: () -> Unit) {
    val c = Rs.colors
    val arrow by animateFloatAsState(if (open) 180f else 0f, label = "calTargetArrow")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.card).springClick(onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("加到", style = RsType.subhead, color = c.textSecondary)
        Text(cal.name + (if (cal.account.isNotBlank() && cal.account != cal.name) " · ${cal.account}" else ""), style = RsType.subhead.copy(fontWeight = FontWeight.Medium),
            color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Text("⌄", style = RsType.subhead, color = c.textTertiary, modifier = Modifier.rotate(arrow))
    }
}

@Composable
private fun PermissionCard(denied: Boolean, onAsk: () -> Unit) {
    val c = Rs.colors
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.card).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("要写进你的日历，需要日历权限", style = RsType.body.copy(fontWeight = FontWeight.Medium), color = c.text)
        Text("用来列出手机上的日历、写入这些日程，并认出已经加过的，避免重复。日历内容不会离开手机。", style = RsType.caption, color = c.textSecondary)
        if (denied) Text("没有拿到权限时，也可以在待办详情里一条条加到日历。", style = RsType.caption, color = c.textTertiary)
        Text(if (denied) "去系统设置打开" else "允许访问日历", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent,
            modifier = Modifier.clip(CircleShape).background(c.accentSoft).springClick(onAsk).padding(horizontal = 14.dp, vertical = 7.dp))
    }
}

@Composable
private fun NoCalendarCard(onCreate: () -> Unit) {
    val c = Rs.colors
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.card).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("手机上还没有能写入的日历", style = RsType.body.copy(fontWeight = FontWeight.Medium), color = c.text)
        Text("可以在日历 App 里登录账号；或者在本机新建一个“涛声”日历（不跟账号同步）。", style = RsType.caption, color = c.textSecondary)
        Text("新建“涛声”日历", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent,
            modifier = Modifier.clip(CircleShape).background(c.accentSoft).springClick(onCreate).padding(horizontal = 14.dp, vertical = 7.dp))
    }
}
