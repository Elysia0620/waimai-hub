package com.waimaihub.app.privileged

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.waimaihub.app.companion.WaimaiCompanionService
import com.waimaihub.app.xposed.XposedStatusBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 五档权限自动检测与通道择优中枢：
 * 自动模式按 Tier 4 (LSPosed) > Tier 3 (单 Root 虚拟屏) > Tier 2 (内置无线 ADB 虚拟屏) > Tier 1 (Shizuku 虚拟屏) > Tier 0 (WebView 兜底) 择优；
 * 同时支持用户在设置页手动锁定任意档位。
 */
object ChannelCapabilityManager {
    private val _capabilities = MutableStateFlow(ChannelCapabilities())
    val capabilities: StateFlow<ChannelCapabilities> = _capabilities.asStateFlow()
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val silentAdbConnecting = AtomicBoolean(false)
    private val silentVdTesting = AtomicBoolean(false)
    @Volatile
    private var lastAutoBootstrapAt: Long = 0L
    @Volatile
    private var lastSilentAdbAttemptAt: Long = 0L

    fun init(context: Context) {
        val appCtx = context.applicationContext
        WirelessAdbManager.init(appCtx)
        ShizukuShellBridge.init(appCtx)
        triggerSilentWirelessAdbReconnect(appCtx)
    }

    private fun triggerSilentWirelessAdbReconnect(appCtx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastSilentAdbAttemptAt < 12_000L) return
        if (!WirelessAdbManager.hasSavedIdentity(appCtx) || WirelessAdbManager.isConnected()) return
        if (!silentAdbConnecting.compareAndSet(false, true)) return
        lastSilentAdbAttemptAt = now
        bgScope.launch {
            try {
                val (hasRoot, _) = PrivilegedShell.detectRoot(forceRefresh = false)
                if (!hasRoot && !WirelessAdbManager.isConnected()) {
                    val ok = WirelessAdbManager.tryAutoConnectBlocking(appCtx, timeoutMs = 3200L)
                    if (ok) {
                        WirelessAdbManager.runPostConnectBootstrap(appCtx)
                        refresh(appCtx, forceRootProbe = false)
                    }
                }
            } finally {
                silentAdbConnecting.set(false)
            }
        }
    }

    suspend fun refresh(context: Context, forceRootProbe: Boolean = false): ChannelCapabilities {
        val appCtx = context.applicationContext
        return withContext(Dispatchers.IO) {
            val lsposedActive = XposedStatusBridge.isModuleActive()
            var (hasRoot, rootInfo) = PrivilegedShell.detectRoot(forceRefresh = forceRootProbe)
            // 若检测到 LSPosed 已激活但当前缓存为无 Root，主动强制探测一次 su 以拉起 KernelSU/Magisk 授权框，避免卡在“有 LSPosed 却无虚拟屏后端”
            if (lsposedActive && !hasRoot && !forceRootProbe) {
                val retry = PrivilegedShell.detectRoot(forceRefresh = true)
                hasRoot = retry.first
                rootInfo = retry.second
            }
            val lsposedLastPushAt = XposedStatusBridge.lastPushTimestampMs()
            val adbPaired = WirelessAdbManager.hasSavedIdentity(appCtx)
            val adbConnected = WirelessAdbManager.isConnected()
            if (!hasRoot && adbPaired && !adbConnected) {
                triggerSilentWirelessAdbReconnect(appCtx)
            }
            val adbEndpoint = WirelessAdbManager.connectedEndpoint()
            val shizukuInstalled = ShizukuShellBridge.isInstalled(appCtx)
            val shizukuRunning = ShizukuShellBridge.isBinderAlive()
            val shizukuAuthorized = shizukuRunning && ShizukuShellBridge.hasPermission()
            var companionEnabled = WaimaiCompanionService.isServiceEnabled(appCtx)
            var wssGranted = ContextCompat.checkSelfPermission(
                appCtx,
                Manifest.permission.WRITE_SECURE_SETTINGS
            ) == PackageManager.PERMISSION_GRANTED

            // 具备 Root / 无线 ADB / Shizuku 任一特权通道时，自动静默开启无障碍伴侣并补齐 WRITE_SECURE_SETTINGS，无需用户再手动点「Root一键开启」
            val bootstrapBackend = when {
                hasRoot -> ShellBackend.ROOT
                adbConnected -> ShellBackend.WIRELESS_ADB
                shizukuRunning && shizukuAuthorized -> ShellBackend.SHIZUKU
                else -> null
            }
            val now = System.currentTimeMillis()
            if (bootstrapBackend != null && (!companionEnabled || !wssGranted) && (now - lastAutoBootstrapAt > 20_000L)) {
                lastAutoBootstrapAt = now
                if (!wssGranted) {
                    BootRecoveryReceiver.ensureSelfWriteSecureSettings(appCtx, bootstrapBackend)
                    wssGranted = ContextCompat.checkSelfPermission(
                        appCtx,
                        Manifest.permission.WRITE_SECURE_SETTINGS
                    ) == PackageManager.PERMISSION_GRANTED
                }
                if (!companionEnabled) {
                    enableCompanionWithBackend(appCtx, bootstrapBackend)
                    companionEnabled = WaimaiCompanionService.isServiceEnabled(appCtx)
                }
            }

            val selectedMode = ChannelPreferenceStore.getSelectedMode(appCtx)
            val bootRecover = ChannelPreferenceStore.isBootAutoRecoverEnabled(appCtx)
            val vdPrimary = ChannelPreferenceStore.isVirtualDisplayPrimaryEnabled(appCtx)
            val vdTestStatus = ChannelPreferenceStore.getVdSelfTestStatus(appCtx)
            if (bootstrapBackend != null && vdPrimary && vdTestStatus == ChannelCapabilities.VD_TEST_UNKNOWN) {
                if (silentVdTesting.compareAndSet(false, true)) {
                    bgScope.launch {
                        try {
                            VirtualDisplayCollector.runSafetySelfTest(appCtx, bootstrapBackend)
                            refresh(appCtx, forceRootProbe = false)
                        } finally {
                            silentVdTesting.set(false)
                        }
                    }
                }
            }

            val draft = ChannelCapabilities(
                hasRoot = hasRoot,
                rootInfo = rootInfo,
                lsposedActive = lsposedActive,
                lsposedLastPushAt = lsposedLastPushAt,
                wirelessAdbPaired = adbPaired,
                wirelessAdbConnected = adbConnected,
                wirelessAdbEndpoint = adbEndpoint,
                shizukuInstalled = shizukuInstalled,
                shizukuRunning = shizukuRunning,
                shizukuAuthorized = shizukuAuthorized,
                companionEnabled = companionEnabled,
                writeSecureSettingsGranted = wssGranted,
                selectedMode = selectedMode,
                bootAutoRecover = bootRecover,
                vdSelfTestStatus = vdTestStatus,
                vdPrimaryEnabled = vdPrimary
            )
            val effective = resolveEffectiveTier(draft)
            val finalCaps = draft.copy(effectiveTier = effective)
            _capabilities.value = finalCaps
            finalCaps
        }
    }

    fun resolveEffectiveTier(caps: ChannelCapabilities): ChannelTier {
        if (caps.selectedMode != ChannelCapabilities.MODE_AUTO) {
            val locked = ChannelTier.fromId(caps.selectedMode)
            if (locked != null && caps.isTierReady(locked)) {
                return locked
            }
        }
        return when {
            caps.lsposedActive && caps.canRunVirtualDisplay -> ChannelTier.TIER4_LSPOSED
            caps.hasRoot -> ChannelTier.TIER3_ROOT_VD
            caps.wirelessAdbConnected -> ChannelTier.TIER2_WIRELESS_ADB
            caps.shizukuRunning && caps.shizukuAuthorized -> ChannelTier.TIER1_SHIZUKU
            else -> ChannelTier.TIER0_WEBVIEW
        }
    }

    /**
     * 解析当前用于执行后台虚拟屏任务的特权 Shell 后端（单 Root / 内置无线 ADB / Shizuku 共享）。
     */
    fun resolvePreferredShellBackend(caps: ChannelCapabilities = _capabilities.value): ShellBackend? {
        return when (caps.selectedMode) {
            ChannelTier.TIER3_ROOT_VD.id -> if (caps.hasRoot) ShellBackend.ROOT else null
            ChannelTier.TIER2_WIRELESS_ADB.id -> if (caps.wirelessAdbConnected) ShellBackend.WIRELESS_ADB else null
            ChannelTier.TIER1_SHIZUKU.id -> if (caps.shizukuRunning && caps.shizukuAuthorized) ShellBackend.SHIZUKU else null
            ChannelTier.TIER0_WEBVIEW.id -> null
            else -> when {
                caps.hasRoot -> ShellBackend.ROOT
                caps.wirelessAdbConnected -> ShellBackend.WIRELESS_ADB
                caps.shizukuRunning && caps.shizukuAuthorized -> ShellBackend.SHIZUKU
                else -> null
            }
        }
    }

    private fun enableCompanionWithBackend(context: Context, backend: ShellBackend) {
        val comp = WaimaiCompanionService.componentName(context)
        PrivilegedShell.enableAccessibilityComponent(backend, comp, timeoutMs = 5000L)
        runCatching { Thread.sleep(260L) }
    }
}
