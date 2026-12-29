package app.resound.capture

import android.os.Build
import app.resound.scheduling.BackgroundSystem

/** 后台管理各有一套的品牌；华为、荣耀和卓易通由 [BackgroundSystem] 识别 */
internal enum class PhoneVendor {
    Xiaomi, Oppo, Vivo, Other;

    companion object {
        fun of(manufacturer: String = Build.MANUFACTURER.orEmpty()): PhoneVendor = when (manufacturer.lowercase()) {
            "xiaomi", "redmi", "poco" -> Xiaomi
            "oppo", "oneplus", "realme" -> Oppo
            "vivo", "iqoo" -> Vivo
            else -> Other
        }
    }
}

/**
 * 卡 365：OPPO、vivo 的两项。菜单名随系统版本变，也没有公开的直达页面，
 * 所以只写去哪找、开什么，点开到系统的应用详情页；系统不提供查询，由用户自己确认。
 */
internal fun vendorSetupItems(vendor: PhoneVendor, app: String, done: (String) -> Boolean?): List<SetupItem> = when (vendor) {
    PhoneVendor.Oppo -> listOf(
        SetupItem(VENDOR_BACKGROUND, "允许完全后台行为", "点开后进“耗电管理”，打开“允许完全后台行为”；不同版本叫法略有不同，设置后请手动确认。", done(VENDOR_BACKGROUND)),
        SetupItem(VENDOR_AUTOSTART, "允许自启动", "同一页里打开“允许应用自启动”；找不到就在系统设置里搜“自启动”，再打开${app}。设置后请手动确认。", done(VENDOR_AUTOSTART)))
    PhoneVendor.Vivo -> listOf(
        SetupItem(VENDOR_BACKGROUND, "允许后台高耗电", "系统设置 → 电池 → 后台耗电管理（或“后台高耗电”），允许${app}；不同版本叫法略有不同，设置后请手动确认。", done(VENDOR_BACKGROUND)),
        SetupItem(VENDOR_AUTOSTART, "允许自启动", "在系统设置里搜“自启动”，再打开${app}。设置后请手动确认。", done(VENDOR_AUTOSTART)))
    PhoneVendor.Xiaomi, PhoneVendor.Other -> emptyList()
}

internal const val VENDOR_BACKGROUND = "vendor_background"
internal const val VENDOR_AUTOSTART = "vendor_autostart"

/** 按系统和品牌给“保活”提示换说法；界面只说要做什么 */
internal fun keepAliveText(system: BackgroundSystem.Type?, vendor: PhoneVendor): String = when (system) {
    BackgroundSystem.Type.Container -> "你在卓易通里用涛声，要在鸿蒙设置里给卓易通开放后台权限，才能全天收音、按时整理。"
    BackgroundSystem.Type.Huawei, BackgroundSystem.Type.Honor, BackgroundSystem.Type.Harmony ->
        "华为、荣耀手机要把涛声的“应用启动管理”改成手动、三项全开，才能全天收音、按时整理。"
    BackgroundSystem.Type.Android, null -> when (vendor) {
        PhoneVendor.Oppo -> "OPPO、一加、真我手机要给涛声打开“允许完全后台行为”和“自启动”，减少后台中断。"
        PhoneVendor.Vivo -> "vivo、iQOO 手机要允许涛声“后台高耗电”，再打开“自启动”，减少后台中断。"
        PhoneVendor.Xiaomi -> "请打开“自启动”、把省电策略设为“无限制”，并在最近任务里锁定涛声。清理后台时请保留涛声。"
        PhoneVendor.Other -> "请检查自启动和后台运行权限，减少后台中断。"
    }
}
