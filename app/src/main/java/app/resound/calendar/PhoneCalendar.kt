package app.resound.calendar

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CalendarContract
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.resound.todo.CalendarBatchRules
import app.resound.todo.CalendarDraft
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone

/**
 * 卡 296：直接读写手机日历（安卓统一的日历数据库，各品牌的系统日历都用它）。
 * 只往日历里加日程、撤销时删掉自己刚加的；不改用户的其他日程。没有日历权限时，界面退回打开系统新建页的老办法。
 */
object PhoneCalendar {
    val PERMISSIONS = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
    private const val PREFS = "calendar-links"
    private const val KEY_CALENDAR = "calendarId"
    private const val LOCAL_NAME = "涛声"

    fun granted(context: Context) = PERMISSIONS.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** 手机上能写入的日历；近 90 天的日程数用来猜用户真正在用哪个 */
    suspend fun calendars(context: Context): List<CalendarBatchRules.PhoneCalendar> = withContext(Dispatchers.IO) {
        if (!granted(context)) return@withContext emptyList()
        val cr = context.contentResolver
        val since = System.currentTimeMillis() - 90L * 86_400_000L
        val counts = HashMap<Long, Int>()
        runCatching {
            cr.query(CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events.CALENDAR_ID),
                "${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DELETED} = 0", arrayOf("$since"), null)?.use { c ->
                while (c.moveToNext()) c.getLong(0).let { counts[it] = (counts[it] ?: 0) + 1 }
            }
        }
        val out = ArrayList<CalendarBatchRules.PhoneCalendar>()
        runCatching {
            cr.query(CalendarContract.Calendars.CONTENT_URI, arrayOf(
                CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, CalendarContract.Calendars.ACCOUNT_NAME,
                CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.Calendars.IS_PRIMARY, CalendarContract.Calendars.VISIBLE),
                "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ?", arrayOf("${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR}"), null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val (name, account) = CalendarBatchRules.displayName(c.getString(1), c.getString(2))
                    out += CalendarBatchRules.PhoneCalendar(id, name, account,
                        primary = c.getInt(4) == 1, visible = c.getInt(5) == 1,
                        local = c.getString(3) == CalendarContract.ACCOUNT_TYPE_LOCAL, recentEvents = counts[id] ?: 0)
                }
            }
        }
        out
    }

    fun savedCalendarId(context: Context): Long? = prefs(context).getLong(KEY_CALENDAR, -1L).takeIf { it >= 0 }
    fun rememberCalendar(context: Context, id: Long) { prefs(context).edit().putLong(KEY_CALENDAR, id).apply() }

    /** 手机上一个可写的日历都没有时：在本机新建一个“涛声”日历（不跟账号同步） */
    suspend fun createLocal(context: Context): Long? = withContext(Dispatchers.IO) {
        if (!granted(context)) return@withContext null
        val uri = CalendarContract.Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, LOCAL_NAME)
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build()
        val v = ContentValues().apply {
            put(CalendarContract.Calendars.ACCOUNT_NAME, LOCAL_NAME)
            put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(CalendarContract.Calendars.NAME, LOCAL_NAME)
            put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, LOCAL_NAME)
            put(CalendarContract.Calendars.CALENDAR_COLOR, 0xFFF07B2E.toInt())
            put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_OWNER)
            put(CalendarContract.Calendars.OWNER_ACCOUNT, LOCAL_NAME)
            put(CalendarContract.Calendars.VISIBLE, 1)
            put(CalendarContract.Calendars.SYNC_EVENTS, 1)
            put(CalendarContract.Calendars.CALENDAR_TIME_ZONE, java.util.TimeZone.getDefault().id)
        }
        runCatching { context.contentResolver.insert(uri, v)?.let(ContentUris::parseId) }.getOrNull()
    }

    /**
     * 写入一条日程，返回日程编号。写入时出错（结果不确定）先回查一次：同一日历里同标题、同开始时间的已经在了就算成功，不重复写。
     * 默认不设提醒：涛声自己有强提醒，两边一起响会烦。
     */
    suspend fun insert(context: Context, calendarId: Long, draft: CalendarDraft, zone: TimeZone): Long? = withContext(Dispatchers.IO) {
        val t = CalendarBatchRules.providerTimes(draft, zone)
        val v = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            put(CalendarContract.Events.TITLE, draft.title)
            put(CalendarContract.Events.DESCRIPTION, draft.notes)
            put(CalendarContract.Events.DTSTART, t.begin)
            put(CalendarContract.Events.DTEND, t.end)
            put(CalendarContract.Events.ALL_DAY, if (t.allDay) 1 else 0)
            put(CalendarContract.Events.EVENT_TIMEZONE, t.timeZone)
            put(CalendarContract.Events.HAS_ALARM, 0)
        }
        val id = runCatching { context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, v)?.let(ContentUris::parseId) }.getOrNull()
        id ?: findSame(context, calendarId, draft.title, t.begin)
    }

    private fun findSame(context: Context, calendarId: Long, title: String, begin: Long): Long? = runCatching {
        context.contentResolver.query(CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events._ID),
            "${CalendarContract.Events.CALENDAR_ID} = ? AND ${CalendarContract.Events.DTSTART} = ? AND ${CalendarContract.Events.TITLE} = ? AND ${CalendarContract.Events.DELETED} = 0",
            arrayOf("$calendarId", "$begin", title), "${CalendarContract.Events._ID} DESC")?.use { c -> if (c.moveToFirst()) c.getLong(0) else null }
    }.getOrNull()

    /** 撤销：只删涛声自己刚写进去的那几条 */
    suspend fun delete(context: Context, eventIds: Collection<Long>) = withContext(Dispatchers.IO) {
        eventIds.forEach { id -> runCatching { context.contentResolver.delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id), null, null) } }
    }

    /** 这些日程还在不在（用户可能在日历 App 里删了，删了的待办可以重新加） */
    suspend fun alive(context: Context, eventIds: Collection<Long>): Set<Long> = withContext(Dispatchers.IO) {
        if (eventIds.isEmpty() || !granted(context)) return@withContext eventIds.toSet()
        val out = HashSet<Long>()
        eventIds.chunked(200).forEach { chunk ->
            runCatching {
                context.contentResolver.query(CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events._ID),
                    "${CalendarContract.Events._ID} IN (${chunk.joinToString(",")}) AND ${CalendarContract.Events.DELETED} = 0", null, null)?.use { c ->
                    while (c.moveToNext()) out += c.getLong(0)
                }
            }.onFailure { out += chunk }   // 读不出来时按“还在”处理，宁可不重复加
        }
        out
    }

    /** 一段时间里已有的日程（标题、开始时间），用来认出以前一条条加过的 */
    suspend fun existing(context: Context, from: Long, to: Long): List<Pair<String, Long>> = withContext(Dispatchers.IO) {
        if (!granted(context)) return@withContext emptyList()
        runCatching {
            context.contentResolver.query(CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events.TITLE, CalendarContract.Events.DTSTART),
                "${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} < ? AND ${CalendarContract.Events.DELETED} = 0",
                arrayOf("$from", "$to"), null)?.use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0).orEmpty() to c.getLong(1)) }
            }
        }.getOrNull().orEmpty()
    }

    /**
     * 在日历 App 里打开这一条。必须带上开始、结束时间：小米等日历不带时只认日程编号，时间按 0 显示成 1970 年。
     * 时间从日历里现读（用户可能在日历里改过）；这条已被删掉时返回 false。
     */
    fun view(context: Context, eventId: Long): Boolean {
        val times = runCatching {
            context.contentResolver.query(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId),
                arrayOf(CalendarContract.Events.DTSTART, CalendarContract.Events.DTEND, CalendarContract.Events.DELETED), null, null, null)?.use { c ->
                if (c.moveToFirst() && c.getInt(2) == 0) c.getLong(0) to c.getLong(1) else null
            }
        }.getOrNull() ?: return false
        val intent = Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId))
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, times.first)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, times.second)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        calendarApp(context, intent)?.let(intent::setPackage)
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    /**
     * 能打开这条日程的应用里，只留真正的日历 App（也能新建日程的），优先系统默认的日历。
     * WPS、网盘之类也声明能打开这种链接，不指定的话会弹出一长串“打开方式”。找不到就交给系统。
     */
    private fun calendarApp(context: Context, view: Intent): String? = runCatching {
        val pm = context.packageManager
        val viewers = pm.queryIntentActivities(view, 0).map { it.activityInfo.packageName }.toSet()
        val insert = Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
        val calendars = pm.queryIntentActivities(insert, 0).map { it.activityInfo.packageName }.filter { it in viewers }
        val preferred = pm.resolveActivity(insert, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        preferred?.takeIf { it in calendars } ?: calendars.singleOrNull()
            ?: calendars.firstOrNull { it == "com.android.calendar" || it == "com.google.android.calendar" } ?: calendars.firstOrNull()
    }.getOrNull()

    /** 系统设置里本 App 的权限页（日历权限被拒且不再询问时用） */
    fun openAppSettings(context: Context) = runCatching {
        context.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** 写日历、撤销用的作用域：不随面板关闭而取消（面板关了以后还要能点“撤销”） */
    val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate)

    internal fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/**
 * 哪些待办已经由涛声写进了日历：待办编号 → 日程编号。只存本机、不进备份（日程编号换了手机就对不上）。
 * 界面直接读 [all]，加入或撤销后列表上的“已在日历”标记会跟着变。
 */
object CalendarLinks {
    private const val PREFIX = "item."
    private var loaded by mutableStateOf<Map<Long, Long>?>(null)

    fun all(context: Context): Map<Long, Long> = loaded ?: PhoneCalendar.prefs(context).all.mapNotNull { (k, v) ->
        if (!k.startsWith(PREFIX)) null else k.removePrefix(PREFIX).toLongOrNull()?.let { id -> (v as? Long)?.let { id to it } }
    }.toMap().also { loaded = it }

    fun put(context: Context, links: Map<Long, Long>) {
        if (links.isEmpty()) return
        val e = PhoneCalendar.prefs(context).edit()
        links.forEach { (item, event) -> e.putLong(PREFIX + item, event) }
        e.apply()
        loaded = all(context) + links
    }

    fun remove(context: Context, itemIds: Collection<Long>) {
        if (itemIds.isEmpty()) return
        val e = PhoneCalendar.prefs(context).edit()
        itemIds.forEach { e.remove(PREFIX + it) }
        e.apply()
        loaded = all(context) - itemIds.toSet()
    }

    internal fun invalidateAfterRollback() { loaded = null }

    /** 恢复备份后：只清对应记录，保留选过的日历 */
    fun clear(context: Context) {
        val e = PhoneCalendar.prefs(context).edit()
        PhoneCalendar.prefs(context).all.keys.filter { it.startsWith(PREFIX) }.forEach { e.remove(it) }
        check(e.commit())
        loaded = emptyMap()
    }

    /** 日历里已经被删掉的日程：去掉记录，这些待办可以重新加 */
    suspend fun prune(context: Context) {
        val links = all(context)
        val alive = PhoneCalendar.alive(context, links.values)
        remove(context, links.filterValues { it !in alive }.keys)
    }
}
