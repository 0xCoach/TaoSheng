package app.resound.digest

/**
 * 整理提示词与问问工具里的 App / 节目名读取门控。
 * 卡 292 起拆成两个开关：「整理时带上在用的 App」（屏幕时间页）管前台 App，「整理时带上节目名」（外放声音页）管节目名；关时连查询都不做；基础「外放：手机在外放」仍由 SituationPrompt 按片段外放时长输出。
 */
fun allowAppPlaybackInPrompt(titleEnabled: Boolean, includeAppPlayback: Boolean): Boolean =
    titleEnabled && includeAppPlayback

/** 前台「在用 App」：屏幕时间采集开且隐私开关开才查库。不受地点/环境开关影响。 */
fun allowForegroundAppInPrompt(screenEnabled: Boolean, includeAppPlayback: Boolean): Boolean =
    screenEnabled && includeAppPlayback

fun <T> playbackRecordsForPrompt(
    titleEnabled: Boolean,
    includeAppPlayback: Boolean,
    query: () -> List<T>,
): List<T> = if (allowAppPlaybackInPrompt(titleEnabled, includeAppPlayback)) query() else emptyList()

fun <T> foregroundSessionsForPrompt(
    screenEnabled: Boolean,
    includeAppPlayback: Boolean,
    query: () -> List<T>,
): List<T> = if (allowForegroundAppInPrompt(screenEnabled, includeAppPlayback)) query() else emptyList()
