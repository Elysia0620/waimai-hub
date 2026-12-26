package com.waimaihub.app.privileged

import android.content.Context
import android.util.Log
import com.waimaihub.app.companion.CompanionShopSnapshot
import com.waimaihub.app.companion.OfficialAppCompanionStore
import com.waimaihub.app.companion.WaimaiCompanionService
import com.waimaihub.app.deeplink.AppLauncher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class VirtualDisplayCollectResult(
    val success: Boolean,
    val usedDisplayId: Int,
    val usedVirtualDisplay: Boolean,
    val backend: ShellBackend,
    val dishCount: Int,
    val snapshot: CompanionShopSnapshot?,
    val message: String
)

/**
 * 后台虚拟屏自动采集引擎（Tier 3 单 Root / Tier 2 内置无线 ADB / Tier 1 Shizuku 三档共用）：
 * 1. 自动确保 WaimaiCompanionService 无障碍伴侣处于开启状态；
 * 2. 创建临时 1080x2340 虚拟屏 -> am start --display <vdId> 直达目标门店 -> input -d <vdId> swipe 自动翻 3 屏；
 * 3. WaimaiCompanionService 通过 API 30+ getWindowsOnAllDisplays() 静默跨屏抄价入库；
 * 4. 采集完成后立即销毁临时虚拟屏，主屏 displayId=0 全程保持在 WaimaiHub 不受干扰。
 */
object VirtualDisplayCollector {
    private const val TAG = "VirtualDisplayCollector"
    private val collectMutex = Mutex()
    private val DISPLAY_ID_RE = Regex("""mDisplayId=(\d+)""")

    suspend fun collectShopInBackground(
        context: Context,
        backend: ShellBackend,
        platform: String,
        shopName: String,
        shopId: String? = null,
        deepLink: String? = null,
        swipePages: Int = 3,
        lsposedActive: Boolean = false
    ): VirtualDisplayCollectResult = collectMutex.withLock {
        withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            ensureCompanionEnabled(appCtx, backend)

            val prevOverlay = PrivilegedShell.runWithBackend(
                backend,
                "settings get global overlay_display_devices",
                timeoutMs = 4000L
            ).output.trim().takeIf { it.isNotBlank() && it != "null" }

            var createdOverlay = false
            var targetDisplayId = findSecondaryDisplayId(backend)
            if (targetDisplayId == null) {
                val createRes = PrivilegedShell.runWithBackend(
                    backend,
                    "settings put global overlay_display_devices 1080x2340/420",
                    timeoutMs = 5000L
                )
                if (createRes.isSuccess) {
                    createdOverlay = true
                    repeat(6) {
                        delay(350L)
                        targetDisplayId = findSecondaryDisplayId(backend)
                        if (targetDisplayId != null) return@repeat
                    }
                }
            }

            val useVirtual = targetDisplayId != null
            val displayId = targetDisplayId ?: if (ChannelPreferenceStore.isVdFallbackMainEnabled(appCtx)) {
                0
            } else {
                return@withContext VirtualDisplayCollectResult(
                    success = false,
                    usedDisplayId = -1,
                    usedVirtualDisplay = false,
                    backend = backend,
                    dishCount = 0,
                    snapshot = null,
                    message = "当前系统未能创建后台虚拟屏"
                )
            }

            val beforeCount = OfficialAppCompanionStore.findMatchingShop(platform, shopName)?.dishes?.size ?: 0
            OfficialAppCompanionStore.setActiveRelay(platform, shopName, shopId)

            try {
                val launched = launchTargetOnDisplay(appCtx, backend, displayId, platform, shopId, deepLink)
                if (!launched) {
                    return@withContext VirtualDisplayCollectResult(
                        success = false,
                        usedDisplayId = displayId,
                        usedVirtualDisplay = useVirtual,
                        backend = backend,
                        dishCount = 0,
                        snapshot = null,
                        message = "未能拉起官方客户端，请确认已安装对应外卖 App"
                    )
                }

                // 防止部分 OEM ROM 将目标任务抢到主屏 display=0：强制把 WaimaiHub 稳留在主屏
                if (useVirtual) {
                    delay(250L)
                    PrivilegedShell.runWithBackend(
                        backend,
                        "am start --display 0 -f 0x20000000 -n ${appCtx.packageName}/.MainActivity >/dev/null 2>&1 || true",
                        timeoutMs = 3000L
                    )
                }

                // 等待门店页首屏渲染：若 LSPosed 已激活，提前检测到全量 JSON 入库即免划屏秒返回；同时主动触发一次跨屏抓树
                var fastLspCaptured = false
                repeat(6) { idx ->
                    delay(450L)
                    if (idx >= 3) {
                        WaimaiCompanionService.triggerActiveScan(platform)
                    }
                    if (lsposedActive) {
                        val curCnt = OfficialAppCompanionStore.findMatchingShop(platform, shopName)?.dishes?.size ?: 0
                        if (curCnt >= beforeCount + 8) {
                            fastLspCaptured = true
                            return@repeat
                        }
                    }
                }
                // 后台自动翻页，每屏停顿并主动调用 WaimaiCompanionService.triggerActiveScan 跨屏读取，不依赖系统事件是否触发
                if (!fastLspCaptured) {
                    repeat(swipePages.coerceIn(1, 5)) {
                        PrivilegedShell.runWithBackend(
                            backend,
                            "input -d $displayId swipe 540 1760 540 760 320",
                            timeoutMs = 4500L
                        )
                        delay(1150L)
                        WaimaiCompanionService.triggerActiveScan(platform)
                    }
                }

                // 若降级到主屏执行，采集完毕立刻切回 WaimaiHub
                if (!useVirtual) {
                    PrivilegedShell.runWithBackend(
                        backend,
                        "am start -n ${appCtx.packageName}/.MainActivity",
                        timeoutMs = 4000L
                    )
                }

                val snap = OfficialAppCompanionStore.findMatchingShop(platform, shopName)
                val totalCount = snap?.dishes?.size ?: 0
                val gained = (totalCount - beforeCount).coerceAtLeast(0)
                val modeDesc = if (useVirtual) "后台虚拟屏(display=$displayId)" else "主屏自动代滑"
                VirtualDisplayCollectResult(
                    success = totalCount > 0,
                    usedDisplayId = displayId,
                    usedVirtualDisplay = useVirtual,
                    backend = backend,
                    dishCount = totalCount,
                    snapshot = snap,
                    message = if (totalCount > 0) {
                        "$modeDesc 采集完成：共 $totalCount 道菜（新增 $gained 道）"
                    } else {
                        "$modeDesc 已翻页，暂未提取到新商品，可确认官方 App 已登录并进入门店页"
                    }
                )
            } finally {
                if (createdOverlay) {
                    val restoreCmd = if (prevOverlay != null) {
                        "settings put global overlay_display_devices '$prevOverlay'"
                    } else {
                        "settings delete global overlay_display_devices"
                    }
                    PrivilegedShell.runWithBackend(backend, restoreCmd, timeoutMs = 4000L)
                }
            }
        }
    }

    private fun ensureCompanionEnabled(context: Context, backend: ShellBackend) {
        if (WaimaiCompanionService.isServiceEnabled(context)) return
        val comp = WaimaiCompanionService.componentName(context)
        val cmd = """
            cur=${'$'}(settings get secure enabled_accessibility_services 2>/dev/null)
            if [ "${'$'}cur" = "null" ] || [ -z "${'$'}cur" ]; then
              next="$comp"
            else
              case ":${'$'}cur:" in
                *":$comp:"*) next="${'$'}cur" ;;
                *) next="${'$'}cur:$comp" ;;
              esac
            fi
            settings put secure enabled_accessibility_services "${'$'}next"
            settings put secure accessibility_enabled 1
        """.trimIndent()
        PrivilegedShell.runWithBackend(backend, cmd, timeoutMs = 5000L)
    }

    private fun findSecondaryDisplayId(backend: ShellBackend): Int? {
        val out = PrivilegedShell.runWithBackend(
            backend,
            "dumpsys display | grep -E 'mDisplayId=' | head -n 30",
            timeoutMs = 4000L
        ).output
        return DISPLAY_ID_RE.findAll(out)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .filter { it > 0 }
            .maxOrNull()
    }

    private fun launchTargetOnDisplay(
        context: Context,
        backend: ShellBackend,
        displayId: Int,
        platform: String,
        shopId: String?,
        deepLink: String?
    ): Boolean {
        val preferredPkg = when (platform) {
            "meituan" -> listOf("com.sankuai.meituan.takeoutnew", "com.sankuai.meituan")
            "eleme" -> listOf("me.ele")
            "jd" -> listOf("com.jingdong.app.mall", "com.jingdong.pdj")
            else -> emptyList()
        }.firstOrNull { pkg ->
            runCatching { context.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)
        }

        val pkgFlag = if (!preferredPkg.isNullOrBlank()) "-p $preferredPkg " else ""
        val links = AppLauncher.buildShopDeepLinks(platform, shopId, deepLink)
        for (link in links) {
            val safeLink = link.replace("'", "'\\''")
            // 使用 --display + --windowingMode 1 + NEW_TASK|MULTIPLE_TASK(0x18000000)，绝不复用主屏任务、绝不使用 monkey 抢前台
            val res = PrivilegedShell.runWithBackend(
                backend,
                "am start --display $displayId --windowingMode 1 -f 0x18000000 $pkgFlag-a android.intent.action.VIEW -d '$safeLink'",
                timeoutMs = 5000L
            )
            if (res.isSuccess &&
                !res.output.contains("Error:", ignoreCase = true) &&
                !res.output.contains("unable to resolve", ignoreCase = true)
            ) {
                Log.i(TAG, "Launched $platform deepLink on display=$displayId (pkg=$preferredPkg)")
                return true
            }
        }
        return false
    }
}
