package app.resound.ui

import kotlinx.coroutines.flow.MutableStateFlow

/** 页面里要求切到另一个底栏页（如“就这个问问”跳到问问）。0 今天 · 1 问问 · 2 记忆 · 3 待办 · 4 设置 */
object ShellNav {
    val request = MutableStateFlow<Pair<Int, Long>?>(null)
    fun go(tab: Int) { request.value = tab to System.nanoTime() }

    /** 从别的页直接打开设置里的某个子页（如首页上手清单） */
    val settingsPage = MutableStateFlow<SettingsRequest?>(null)
    /** 从设置子页里跳到另一子页时，记下来源，返回时回到来源页；从其他底栏页跳来的，返回设置首页 */
    fun openSettings(page: app.resound.ui.settings.SettingsPage) {
        settingsPage.value = SettingsRequest(page, visibleSettingsPage?.takeIf { it != page }); go(4)
    }
    data class SettingsRequest(val page: app.resound.ui.settings.SettingsPage, val back: app.resound.ui.settings.SettingsPage?)
    /** 设置页正显示的子页；设置页不在屏幕上时为 null（由 SettingsScreen 维护） */
    internal var visibleSettingsPage: app.resound.ui.settings.SettingsPage? = null

    /** 搜索结果点每日回顾：切到记忆页并打开那天的回顾（MainActivity 接收后清空） */
    val reviewRequest = MutableStateFlow<java.time.LocalDate?>(null)
    fun openReview(day: java.time.LocalDate) { reviewRequest.value = day }

    /** 通知栏“删最近 10 分钟”：回到今天页并打开聆听面板的删除确认 */
    val forgetRecent = MutableStateFlow(false)
}
