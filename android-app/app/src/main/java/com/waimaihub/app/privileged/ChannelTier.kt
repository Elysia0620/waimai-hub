package com.waimaihub.app.privileged

import android.content.Context
import android.os.Build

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
    val vdSelfTestStatus: String = VD_TEST_UNKNOWN,
    val vdPrimaryEnabled: Boolean = true,
    val effectiveTier: ChannelTier = ChannelTier.TIER0_WEBVIEW
) {
    val canRunVirtualDisplay: Boolean
        get() = hasRoot || wirelessAdbConnected || shizukuAuthorized

    val isFullVirtualDisplayActive: Boolean
        get() = canRunVirtualDisplay &&
            selectedMode != ChannelTier.TIER0_WEBVIEW.id &&
            vdPrimaryEnabled &&
            vdSelfTestStatus != VD_TEST_FAILED

    fun isTierReady(tier: ChannelTier): Boolean = when (tier) {
        // Tier 4 后台自动直采需要 LSPosed 已激活 + 具备任一虚拟屏拉起后端（Root / 无线ADB / Shizuku），防止无后端时挂着 T4 绿标却静默退化到 H5 WebView
        ChannelTier.TIER4_LSPOSED -> lsposedActive && canRunVirtualDisplay
        ChannelTier.TIER3_ROOT_VD -> hasRoot
        ChannelTier.TIER2_WIRELESS_ADB -> wirelessAdbConnected
        ChannelTier.TIER1_SHIZUKU -> shizukuRunning && shizukuAuthorized
        ChannelTier.TIER0_WEBVIEW -> true
    }

    companion object {
        const val MODE_AUTO = "auto"
        const val VD_TEST_UNKNOWN = "unknown"
        const val VD_TEST_PASSED = "passed"
        const val VD_TEST_FAILED = "failed"
    }
}

object ChannelPreferenceStore {
    private const val PREFS = "waimaihub_channel_prefs"
    private const val KEY_MODE = "channel_selected_mode"
    private const val KEY_BOOT_RECOVER = "boot_auto_recover"
    private const val KEY_VD_FALLBACK_MAIN = "vd_fallback_main"
    private const val KEY_VD_PRIMARY_V2 = "vd_primary_pipeline_v2"
    private const val KEY_VD_SELFTEST_STATUS = "vd_selftest_status"
    private const val KEY_VD_SELFTEST_FP = "vd_selftest_fingerprint"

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
     * 全链路虚拟屏优先（搜店 + 进店优先通过后台无头虚拟屏直采官方 App，免 H5 登录；无权限或 ROM 自检失败时自动回落隐身 WebView 兜底）。
     * 默认开启（v1.4.0）：配合 DESTROY_CONTENT_ON_REMOVAL 与安全自检熔断，既免登录又绝不抢前台/假死。
     */
    fun isVirtualDisplayPrimaryEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_VD_PRIMARY_V2, true)
    }

    fun setVirtualDisplayPrimaryEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_VD_PRIMARY_V2, enabled)
            .apply()
    }

    fun isAutoVdOnMenuEnabled(context: Context): Boolean = isVirtualDisplayPrimaryEnabled(context)

    fun setAutoVdOnMenuEnabled(context: Context, enabled: Boolean) = setVirtualDisplayPrimaryEnabled(context, enabled)

    fun getVdSelfTestStatus(context: Context): String {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val fp = sp.getString(KEY_VD_SELFTEST_FP, "").orEmpty()
        if (fp != Build.FINGERPRINT) return ChannelCapabilities.VD_TEST_UNKNOWN
        return sp.getString(KEY_VD_SELFTEST_STATUS, ChannelCapabilities.VD_TEST_UNKNOWN)
            ?: ChannelCapabilities.VD_TEST_UNKNOWN
    }

    fun setVdSelfTestStatus(context: Context, status: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_VD_SELFTEST_FP, Build.FINGERPRINT)
            .putString(KEY_VD_SELFTEST_STATUS, status)
            .apply()
    }
}
