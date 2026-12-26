package com.waimaihub.app.privileged

import android.content.Context

enum class ChannelTier(
    val level: Int,
    val id: String,
    val title: String,
    val shortBadge: String,
    val summary: String
) {
    TIER4_LSPOSED(
        level = 4,
        id = "lsposed",
        title = "Tier 4 · LSPosed 旗舰直读",
        shortBadge = "T4·LSPosed",
        summary = "0 划屏、0 风控，直接截取官方 App 明文菜单 JSON"
    ),
    TIER3_ROOT_VD(
        level = 3,
        id = "root_vd",
        title = "Tier 3 · 单 Root 后台虚拟屏",
        shortBadge = "T3·Root虚拟屏",
        summary = "su 后台离屏自动翻页抄价，主屏无感不打断"
    ),
    TIER2_WIRELESS_ADB(
        level = 2,
        id = "wireless_adb",
        title = "Tier 2 · 内置无线 ADB 虚拟屏",
        shortBadge = "T2·内置无线ADB",
        summary = "免 Root、免装 Shizuku，App 内配对直连后台虚拟屏"
    ),
    TIER1_SHIZUKU(
        level = 1,
        id = "shizuku",
        title = "Tier 1 · Shizuku 虚拟屏",
        shortBadge = "T1·Shizuku",
        summary = "免 Root，通过 Shizuku 复用后台虚拟屏自动抄价"
    ),
    TIER0_WEBVIEW(
        level = 0,
        id = "webview",
        title = "Tier 0 · 零权限隐身兜底",
        shortBadge = "T0·零权限兜底",
        summary = "低频隐身 WebView + 30 分钟磁盘缓存 + 无障碍手动伴侣"
    );

    companion object {
        fun fromId(id: String?): ChannelTier? = entries.firstOrNull { it.id == id }
    }
}

data class ChannelCapabilities(
    val hasRoot: Boolean = false,
    val rootInfo: String = "",
    val lsposedActive: Boolean = false,
    val lsposedLastPushAt: Long = 0L,
    val wirelessAdbPaired: Boolean = false,
    val wirelessAdbConnected: Boolean = false,
    val wirelessAdbEndpoint: String = "",
    val shizukuInstalled: Boolean = false,
    val shizukuRunning: Boolean = false,
    val shizukuAuthorized: Boolean = false,
    val companionEnabled: Boolean = false,
    val writeSecureSettingsGranted: Boolean = false,
    val selectedMode: String = MODE_AUTO,
    val bootAutoRecover: Boolean = true,
    val effectiveTier: ChannelTier = ChannelTier.TIER0_WEBVIEW
) {
    val canRunVirtualDisplay: Boolean
        get() = hasRoot || wirelessAdbConnected || shizukuAuthorized

    fun isTierReady(tier: ChannelTier): Boolean = when (tier) {
        ChannelTier.TIER4_LSPOSED -> lsposedActive
        ChannelTier.TIER3_ROOT_VD -> hasRoot
        ChannelTier.TIER2_WIRELESS_ADB -> wirelessAdbConnected
        ChannelTier.TIER1_SHIZUKU -> shizukuRunning && shizukuAuthorized
        ChannelTier.TIER0_WEBVIEW -> true
    }

    companion object {
        const val MODE_AUTO = "auto"
    }
}

object ChannelPreferenceStore {
    private const val PREFS = "waimaihub_channel_prefs"
    private const val KEY_MODE = "channel_selected_mode"
    private const val KEY_BOOT_RECOVER = "boot_auto_recover"
    private const val KEY_VD_FALLBACK_MAIN = "vd_fallback_main"
    private const val KEY_AUTO_VD_ON_MENU = "auto_vd_on_menu"

    fun getSelectedMode(context: Context): String {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MODE, ChannelCapabilities.MODE_AUTO)
            ?: ChannelCapabilities.MODE_AUTO
    }

    fun setSelectedMode(context: Context, mode: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, mode)
            .apply()
    }

    fun isBootAutoRecoverEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_BOOT_RECOVER, true)
    }

    fun setBootAutoRecoverEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_BOOT_RECOVER, enabled)
            .apply()
    }

    fun isVdFallbackMainEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_VD_FALLBACK_MAIN, false)
    }

    /**
     * 进店自动启动后台无头虚拟屏（默认关闭以防部分第三方魔改 ROM 电源管理冲突；用户可在五档通道中心手动开启，或仅在点「官方App抄价」时按需触发）。
     */
    fun isAutoVdOnMenuEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_VD_ON_MENU, false)
    }

    fun setAutoVdOnMenuEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_VD_ON_MENU, enabled)
            .apply()
    }
}
