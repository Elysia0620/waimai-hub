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
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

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
 * 真·无头后台虚拟屏自动采集引擎（Tier 4/3/2/1 共用）：
 * 1. 彻底移除可见悬浮窗 overlay_display_devices 与会抢前台的 monkey / 主屏降级；
 * 2. 通过 HeadlessDisplayDaemon (app_process64 + ImageReader Surface + OWN_DISPLAY_GROUP) 创建 100% 不可见离屏虚拟屏；
 * 3. 若设备 ROM 阻止创建无头虚拟屏，直接安全返回 false，绝不弹出任何前台窗口打扰用户；
 * 4. 配合 WaimaiXposedEntry 的 displayId>0 跳板锁定 + WaimaiCompanionService.triggerActiveScan，
 *    全程静默采集，结束后立即销毁虚拟屏。
 */
object VirtualDisplayCollector {
    private const val TAG = "VirtualDisplayCollector"
    private val collectMutex = Mutex()
    private val VD_ID_RE = Regex("""VD_ID=(\d+)""")

    private class HeadlessSession(
        val displayId: Int,
        private val onClose: () -> Unit
    ) {
        fun close() = runCatching { onClose() }
    }

    suspend fun collectShopInBackground(
        context: Context,
        backend: ShellBackend,
        platform: String,
        shopName: String,
        shopId: String? = null,
        venderId: String? = null,
        shopUrl: String? = null,
        deepLink: String? = null,
        swipePages: Int = 3,
        lsposedActive: Boolean = false
    ): VirtualDisplayCollectResult = collectMutex.withLock {
        withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            ensureCompanionEnabled(appCtx, backend)

            val session = startHeadlessDisplay(appCtx, backend)
            if (session == null || session.displayId <= 0) {
                return@withContext VirtualDisplayCollectResult(
                    success = false,
                    usedDisplayId = -1,
                    usedVirtualDisplay = false,
                    backend = backend,
                    dishCount = 0,
                    snapshot = null,
                    message = "当前系统暂不支持无头离屏虚拟屏（已跳过，绝不抢占主屏）"
                )
            }

            val displayId = session.displayId
            val beforeCount = OfficialAppCompanionStore.findMatchingShop(platform, shopName)?.dishes?.size ?: 0
            OfficialAppCompanionStore.setActiveRelay(platform, shopName, shopId)

            try {
                val launched = launchTargetOnDisplay(
                    context = appCtx,
                    backend = backend,
                    displayId = displayId,
                    platform = platform,
                    shopId = shopId,
                    venderId = venderId,
                    shopUrl = shopUrl,
                    deepLink = deepLink
                )
                if (!launched) {
                    return@withContext VirtualDisplayCollectResult(
                        success = false,
                        usedDisplayId = displayId,
                        usedVirtualDisplay = true,
                        backend = backend,
                        dishCount = 0,
                        snapshot = null,
                        message = "未能解析该平台官方门店 DeepLink"
                    )
                }

                // 立即检查主屏 displayId=0 是否被目标 App 跳板抢占，若被抢占第一时间无感切回 WaimaiHub 并中止翻页
                delay(450L)
                if (!isWaimaiHubForegroundOnMain(appCtx, backend)) {
                    PrivilegedShell.runWithBackend(
                        backend,
                        "am start --display 0 -f 0x20000000 -n ${appCtx.packageName}/.MainActivity >/dev/null 2>&1 || true",
                        timeoutMs = 2500L
                    )
                }

                // 等待门店页首屏渲染：若 LSPosed 已直读入库全量 JSON 菜品，直接免划屏秒返回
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

                if (!fastLspCaptured) {
                    repeat(swipePages.coerceIn(1, 4)) {
                        PrivilegedShell.runWithBackend(
                            backend,
                            "input -d $displayId swipe 540 1760 540 760 320",
                            timeoutMs = 4500L
                        )
                        delay(1100L)
                        WaimaiCompanionService.triggerActiveScan(platform)
                    }
                }

                val snap = OfficialAppCompanionStore.findMatchingShop(platform, shopName)
                val totalCount = snap?.dishes?.size ?: 0
                val gained = (totalCount - beforeCount).coerceAtLeast(0)
                VirtualDisplayCollectResult(
                    success = totalCount > 0,
                    usedDisplayId = displayId,
                    usedVirtualDisplay = true,
                    backend = backend,
                    dishCount = totalCount,
                    snapshot = snap,
                    message = if (totalCount > 0) {
                        "无头虚拟屏(display=$displayId)采集完成：共 $totalCount 道菜（新增 $gained 道）"
                    } else {
                        "无头虚拟屏(display=$displayId)暂未提取到新商品"
                    }
                )
            } finally {
                session.close()
                // 清理完毕后若目标 App 仍在后台副屏遗留进程，不动主屏焦点
                if (!isWaimaiHubForegroundOnMain(appCtx, backend)) {
                    PrivilegedShell.runWithBackend(
                        backend,
                        "am start --display 0 -f 0x20000000 -n ${appCtx.packageName}/.MainActivity >/dev/null 2>&1 || true",
                        timeoutMs = 2500L
                    )
                }
            }
        }
    }

    /**
     * 启动 100% 不可见无头离屏虚拟屏守护进程（ImageReader Surface，零悬浮窗）。
     */
    private fun startHeadlessDisplay(context: Context, backend: ShellBackend): HeadlessSession? {
        val apkPath = runCatching { context.applicationInfo.sourceDir }.getOrNull().orEmpty()
        if (apkPath.isBlank()) return null

        val daemonCmd = "CLASSPATH='$apkPath' app_process64 / com.waimaihub.app.privileged.HeadlessDisplayDaemon 1080 2340 420 28"

        return when (backend) {
            ShellBackend.ROOT -> startRootHeadlessProcess(daemonCmd)
            ShellBackend.WIRELESS_ADB, ShellBackend.SHIZUKU -> startShellDetachedHeadless(backend, daemonCmd)
        }
    }

    private fun startRootHeadlessProcess(daemonCmd: String): HeadlessSession? {
        return runCatching {
            val proc = ProcessBuilder("su", "-c", daemonCmd)
                .redirectErrorStream(true)
                .start()
            val reader = BufferedReader(InputStreamReader(proc.inputStream))
            val deadline = System.currentTimeMillis() + 3800L
            var foundId = -1
            while (System.currentTimeMillis() < deadline) {
                if (reader.ready()) {
                    val line = reader.readLine() ?: break
                    Log.d(TAG, "HeadlessDaemon: $line")
                    val parsedId = VD_ID_RE.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    if (parsedId != null) {
                        foundId = parsedId
                        break
                    }
                    if (line.startsWith("VD_ERR=")) break
                } else if (!proc.isAlive) {
                    break
                } else {
                    Thread.sleep(80L)
                }
            }
            if (foundId > 0) {
                HeadlessSession(foundId) {
                    runCatching {
                        proc.outputStream.write("STOP\n".toByteArray())
                        proc.outputStream.flush()
                    }
                    if (!proc.waitFor(900L, TimeUnit.MILLISECONDS)) {
                        proc.destroyForcibly()
                    }
                }
            } else {
                proc.destroyForcibly()
                null
            }
        }.getOrNull()
    }

    private fun startShellDetachedHeadless(backend: ShellBackend, daemonCmd: String): HeadlessSession? {
        val logFile = "/data/local/tmp/waimaihub_vd.log"
        val pidFile = "/data/local/tmp/waimaihub_vd.pid"
        val launchCmd = "rm -f $logFile $pidFile; ( $daemonCmd >$logFile 2>&1 & echo \$! >$pidFile ); sleep 1; cat $logFile"
        val res = PrivilegedShell.runWithBackend(backend, launchCmd, timeoutMs = 5000L)
        var foundId = VD_ID_RE.find(res.output)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
        if (foundId <= 0) {
            repeat(4) {
                Thread.sleep(350L)
                val poll = PrivilegedShell.runWithBackend(backend, "cat $logFile 2>/dev/null", timeoutMs = 2500L).output
                foundId = VD_ID_RE.find(poll)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
                if (foundId > 0 || poll.contains("VD_ERR=")) return@repeat
            }
        }
        return if (foundId > 0) {
            HeadlessSession(foundId) {
                PrivilegedShell.runWithBackend(
                    backend,
                    "if [ -f $pidFile ]; then kill \$(cat $pidFile) 2>/dev/null; fi; rm -f $logFile $pidFile",
                    timeoutMs = 3000L
                )
            }
        } else {
            PrivilegedShell.runWithBackend(
                backend,
                "if [ -f $pidFile ]; then kill \$(cat $pidFile) 2>/dev/null; fi; rm -f $logFile $pidFile",
                timeoutMs = 2500L
            )
            null
        }
    }

    private fun isWaimaiHubForegroundOnMain(context: Context, backend: ShellBackend): Boolean {
        val out = PrivilegedShell.runWithBackend(
            backend,
            "dumpsys activity activities | grep -m 3 'topResumedActivity\\|mResumedActivity'",
            timeoutMs = 2500L
        ).output
        if (out.isBlank()) return true
        return out.contains(context.packageName)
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

    private fun launchTargetOnDisplay(
        context: Context,
        backend: ShellBackend,
        displayId: Int,
        platform: String,
        shopId: String?,
        venderId: String?,
        shopUrl: String?,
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
        val links = AppLauncher.buildShopDeepLinks(
            platform = platform,
            shopId = shopId,
            deepLink = deepLink,
            venderId = venderId,
            shopUrl = shopUrl
        )
        for (link in links) {
            val safeLink = link.replace("'", "'\\''")
            val res = PrivilegedShell.runWithBackend(
                backend,
                "am start --display $displayId --windowingMode 1 -f 0x18000000 $pkgFlag-a android.intent.action.VIEW -d '$safeLink'",
                timeoutMs = 5000L
            )
            if (res.isSuccess &&
                !res.output.contains("Error:", ignoreCase = true) &&
                !res.output.contains("unable to resolve", ignoreCase = true)
            ) {
                Log.i(TAG, "Launched $platform deepLink on headless display=$displayId (pkg=$preferredPkg)")
                return true
            }
        }
        return false
    }
}
