package com.waimaihub.app.privileged

import android.content.Context
import android.util.Log
import com.waimaihub.app.companion.CompanionShopSnapshot
import com.waimaihub.app.companion.OfficialAppCompanionStore
import com.waimaihub.app.companion.WaimaiCompanionService
import com.waimaihub.app.deeplink.AppLauncher
import com.waimaihub.app.model.PlatformShopCandidate
import com.waimaihub.app.xposed.XposedStatusBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class VirtualDisplayCollectResult(
    val success: Boolean,
    val usedDisplayId: Int,
    val usedVirtualDisplay: Boolean,
    val backend: ShellBackend,
    val dishCount: Int,
    val snapshot: CompanionShopSnapshot?,
    val message: String
)

data class VirtualDisplaySearchResult(
    val success: Boolean,
    val usedDisplayId: Int,
    val backend: ShellBackend,
    val candidates: List<PlatformShopCandidate>,
    val source: String,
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
    private val selfTestMutex = Mutex()
    private val platformMutexes = ConcurrentHashMap<String, Mutex>()
    // 最多允许 2 路离屏虚拟屏受控并发：既消灭三平台 30~50s 串行排队，又保护 Android 12-15 / HyperOS SurfaceFlinger 显存与无障碍窗口树稳定
    private val vdConcurrencySemaphore = Semaphore(2)
    private val sessionSeq = AtomicLong(1L)
    private val VD_ID_RE = Regex("""VD_ID=(\d+)""")

    private fun platformMutex(platform: String): Mutex {
        return platformMutexes.computeIfAbsent(platform) { Mutex() }
    }

    private class HeadlessSession(
        val displayId: Int,
        private val onClose: () -> Unit
    ) {
        fun close() = runCatching { onClose() }
    }

    /**
     * 2 秒安全自检：创建空无头虚拟屏并确认主屏 Display 0 仍保持 ON 状态，通过后即允许全链路虚拟屏优先；
     * 若 ROM 不支持或触发异常，自动标记失败并无感回落 WebView 兜底。
     */
    suspend fun runSafetySelfTest(context: Context, backend: ShellBackend): Boolean = selfTestMutex.withLock {
        withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            val session = startHeadlessDisplay(appCtx, backend, maxLifeSec = 4, tag = "selftest")
            if (session == null || session.displayId <= 0) {
                ChannelPreferenceStore.setVdSelfTestStatus(appCtx, ChannelCapabilities.VD_TEST_FAILED)
                return@withContext false
            }
            var ok = false
            try {
                delay(350L)
                val stateOut = PrivilegedShell.runWithBackend(
                    backend,
                    "dumpsys display | grep -m 4 -E 'Display State=|mScreenState=|mState='",
                    timeoutMs = 2500L
                ).output
                // Fail-closed：必须确认主屏仍处于 ON 状态，空输出不盲判通过
                ok = stateOut.isNotBlank() && stateOut.contains("ON", ignoreCase = true)
            } finally {
                session.close()
            }
            ChannelPreferenceStore.setVdSelfTestStatus(
                appCtx,
                if (ok) ChannelCapabilities.VD_TEST_PASSED else ChannelCapabilities.VD_TEST_FAILED
            )
            Log.i(TAG, "Headless VD self-test result=$ok (displayId=${session.displayId})")
            ok
        }
    }

    /**
     * 全链路后台无头虚拟屏搜店（Tier 4 LSPosed 直读 JSON 优先，Tier 3/2/1 无障碍伴侣扫卡片兜底）：
     * 直接复用官方 App 自身已登录态，无需在 WaimaiHub 外部再登一遍 H5！
     */
    suspend fun searchPlatformInBackground(
        context: Context,
        backend: ShellBackend,
        platform: String,
        keyword: String,
        lsposedActive: Boolean = false,
        lat: Double = 0.0,
        lng: Double = 0.0
    ): VirtualDisplaySearchResult = platformMutex(platform).withLock {
        vdConcurrencySemaphore.withPermit {
            withContext(Dispatchers.IO) {
                val appCtx = context.applicationContext
                if (!AppLauncher.isOfficialAppInstalled(appCtx, platform)) {
                    return@withContext VirtualDisplaySearchResult(
                        success = false,
                        usedDisplayId = -1,
                        backend = backend,
                        candidates = emptyList(),
                        source = "none",
                        message = "未安装官方客户端"
                    )
                }
                ensureCompanionEnabled(appCtx, backend)
                if (lat != 0.0 || lng != 0.0) {
                    XposedStatusBridge.updateCurrentGeo(appCtx, lat, lng)
                    if (platform == "jd") {
                        XposedStatusBridge.ensureJdGeoResolved(appCtx, lat, lng)
                    }
                }

                val session = startHeadlessDisplay(appCtx, backend, maxLifeSec = 20, tag = "s_$platform")
            if (session == null || session.displayId <= 0) {
                return@withContext VirtualDisplaySearchResult(
                    success = false,
                    usedDisplayId = -1,
                    backend = backend,
                    candidates = emptyList(),
                    source = "none",
                    message = "当前系统暂不支持无头虚拟屏"
                )
            }

            val displayId = session.displayId
            val sinceMs = System.currentTimeMillis()
            OfficialAppCompanionStore.setActiveSearch(platform, keyword, displayId)

            try {
                val links = AppLauncher.buildSearchDeepLinks(platform, keyword, lat, lng)
                val launched = launchLinksOnDisplay(appCtx, backend, displayId, platform, links)
                if (!launched) {
                    return@withContext VirtualDisplaySearchResult(
                        success = false,
                        usedDisplayId = displayId,
                        backend = backend,
                        candidates = emptyList(),
                        source = "none",
                        message = "未能拉起官方搜索页"
                    )
                }

                // 防跳板抢主屏：仅当主屏 Display #0 确实被外卖官方 App 意外顶占时才拉回 WaimaiHub；若用户主动切去桌面/微信则绝不打扰
                delay(420L)
                recoverMainDisplayIfHijacked(appCtx, backend)

                var resultList: List<PlatformShopCandidate> = emptyList()
                var source = "none"
                val maxWaitMs = when {
                    lsposedActive && platform == "jd" -> 9500L
                    lsposedActive && platform == "meituan" -> 9600L
                    lsposedActive -> 7800L
                    else -> 5400L
                }
                val deadline = System.currentTimeMillis() + maxWaitMs
                var a11yTried = false
                var mtNativeSubmitAttempts = 0
                var mtSubmitSucceeded = false

                while (System.currentTimeMillis() < deadline) {
                    // 美团原生 /takeout/poi/search 落在 SearchGuideActivity，需在副屏原生 EditText 写入关键词并触发搜索（全程 0 H5、不弹输入法）
                    if (platform == "meituan") {
                        val elapsedBefore = System.currentTimeMillis() - sinceMs
                        val shouldSubmit = when {
                            mtNativeSubmitAttempts == 0 && elapsedBefore >= 1900L -> true
                            !mtSubmitSucceeded && mtNativeSubmitAttempts == 1 && elapsedBefore >= 3600L -> true
                            mtNativeSubmitAttempts < 2 && elapsedBefore >= 6200L && resultList.isEmpty() -> true
                            else -> false
                        }
                        if (shouldSubmit) {
                            mtNativeSubmitAttempts++
                            val ok = runCatching {
                                WaimaiCompanionService.submitNativeSearchOnActiveVd(platform, keyword)
                            }.getOrDefault(false)
                            if (ok) mtSubmitSucceeded = true
                        }
                    }
                    val lspBatch = OfficialAppCompanionStore.getSearchCandidatesSince(platform, sinceMs)
                    if (lspBatch != null && lspBatch.candidates.isNotEmpty()) {
                        resultList = lspBatch.candidates
                        source = lspBatch.source
                        delay(260L)
                        // 若短时间内还有更完整批次，取最新一批
                        OfficialAppCompanionStore.getSearchCandidatesSince(platform, sinceMs)?.let { latest ->
                            if (latest.candidates.size >= resultList.size) {
                                resultList = latest.candidates
                                source = latest.source
                            }
                        }
                        break
                    }
                    val elapsed = System.currentTimeMillis() - sinceMs
                    if ((!lsposedActive && elapsed >= 2600L) || (lsposedActive && elapsed >= 3800L && !a11yTried)) {
                        a11yTried = true
                        val a11yList = WaimaiCompanionService.triggerSearchScan(platform, keyword)
                        if (a11yList.isNotEmpty()) {
                            resultList = a11yList
                            source = "accessibility"
                            if (!lsposedActive) break
                        }
                    }
                    delay(320L)
                }

                VirtualDisplaySearchResult(
                    success = resultList.isNotEmpty(),
                    usedDisplayId = displayId,
                    backend = backend,
                    candidates = resultList,
                    source = source,
                    message = if (resultList.isNotEmpty()) {
                        "无头虚拟屏($source)搜到 ${resultList.size} 家门店"
                    } else {
                        "无头虚拟屏暂未截获门店列表"
                    }
                )
            } finally {
                OfficialAppCompanionStore.clearActiveSearch(platform)
                session.close()
                delay(180L)
                recoverMainDisplayIfHijacked(appCtx, backend)
            }
            }
        }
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
        lsposedActive: Boolean = false,
        lat: Double = 0.0,
        lng: Double = 0.0
    ): VirtualDisplayCollectResult = platformMutex(platform).withLock {
        vdConcurrencySemaphore.withPermit {
            withContext(Dispatchers.IO) {
                val appCtx = context.applicationContext
                ensureCompanionEnabled(appCtx, backend)
                if (lat != 0.0 || lng != 0.0) {
                    XposedStatusBridge.updateCurrentGeo(appCtx, lat, lng)
                    if (platform == "jd") {
                        XposedStatusBridge.ensureJdGeoResolved(appCtx, lat, lng)
                    }
                }

                val maxLife = if (platform == "meituan") 28 else 22
                val session = startHeadlessDisplay(appCtx, backend, maxLifeSec = maxLife, tag = "m_$platform")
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
                val relayToken = OfficialAppCompanionStore.setActiveRelay(platform, shopName, shopId, displayId)

            try {
                val launched = launchTargetOnDisplay(
                    context = appCtx,
                    backend = backend,
                    displayId = displayId,
                    platform = platform,
                    shopId = shopId,
                    venderId = venderId,
                    shopUrl = shopUrl,
                    deepLink = deepLink,
                    lat = lat,
                    lng = lng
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

                // 立即检查主屏 displayId=0 是否被目标外卖 App 跳板意外顶占
                delay(450L)
                recoverMainDisplayIfHijacked(appCtx, backend)

                // 等待门店页首屏渲染与 LSPosed 直读流稳定（美团原生为分页下发，首屏落稳后进入滑动补拉；京东等自动分类步进收齐多批 prodlist_batch）
                var fastLspCaptured = false
                val targetWaitMs = when {
                    lsposedActive && platform == "jd" -> 10500L
                    lsposedActive && platform == "meituan" -> 3600L
                    lsposedActive -> 4500L
                    else -> 2800L
                }
                val waitDeadline = System.currentTimeMillis() + targetWaitMs
                var lastDishCnt = beforeCount
                var lastChangeAt = System.currentTimeMillis()
                var pollIdx = 0
                while (System.currentTimeMillis() < waitDeadline) {
                    delay(450L)
                    pollIdx++
                    if (pollIdx >= 3) {
                        WaimaiCompanionService.triggerActiveScan(platform)
                    }
                    val curCnt = OfficialAppCompanionStore.findMatchingShop(platform, shopName)?.dishes?.size ?: 0
                    if (curCnt > lastDishCnt) {
                        lastDishCnt = curCnt
                        lastChangeAt = System.currentTimeMillis()
                    }
                    if (lsposedActive) {
                        val quietMs = System.currentTimeMillis() - lastChangeAt
                        if (platform == "meituan") {
                            // 美团原生 v9/poi/food 按页懒加载：若一次性已收齐 >=65 道则免滑；否则首屏落稳后立刻跳出等待去滑页收后续批次
                            if (curCnt >= 65 && quietMs >= 1000L) {
                                fastLspCaptured = true
                                break
                            }
                            if (curCnt >= beforeCount + 6 && quietMs >= 900L) {
                                break
                            }
                        } else {
                            val enoughForFastExit = when (platform) {
                                "jd" -> curCnt >= 55 || (curCnt >= 24 && quietMs >= 1800L)
                                else -> curCnt >= beforeCount + 12 && quietMs >= 1100L
                            }
                            if (enoughForFastExit) {
                                fastLspCaptured = true
                                break
                            }
                        }
                    }
                }
                if (lsposedActive && !fastLspCaptured && platform != "meituan") {
                    val curCnt = OfficialAppCompanionStore.findMatchingShop(platform, shopName)?.dishes?.size ?: 0
                    if (curCnt >= beforeCount + 8) fastLspCaptured = true
                }

                if (!fastLspCaptured) {
                    var noGainStreak = 0
                    val pages = swipePages.coerceIn(1, 6)
                    for (pageIdx in 0 until pages) {
                        val preSwipeCnt = OfficialAppCompanionStore.findMatchingShop(platform, shopName)?.dishes?.size ?: 0
                        PrivilegedShell.runWithBackend(
                            backend,
                            "input -d $displayId swipe 360 1220 360 480 300",
                            timeoutMs = 4500L
                        )
                        delay(1100L)
                        WaimaiCompanionService.triggerActiveScan(platform)
                        val postSwipeCnt = OfficialAppCompanionStore.findMatchingShop(platform, shopName)?.dishes?.size ?: 0
                        if (postSwipeCnt > preSwipeCnt) {
                            noGainStreak = 0
                        } else {
                            noGainStreak++
                            if (noGainStreak >= 2 && postSwipeCnt >= 12) break
                        }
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
                OfficialAppCompanionStore.clearActiveRelay(platform, relayToken)
                session.close()
                recoverMainDisplayIfHijacked(appCtx, backend)
            }
            }
        }
    }

    /**
     * 启动 100% 不可见无头离屏虚拟屏守护进程（轻量 720x1600/280dpi ImageReader Surface，零悬浮窗，独立 PID 文件隔离）。
     */
    private fun startHeadlessDisplay(
        context: Context,
        backend: ShellBackend,
        maxLifeSec: Int = 22,
        tag: String = "vd"
    ): HeadlessSession? {
        val apkPath = runCatching { context.applicationInfo.sourceDir }.getOrNull().orEmpty()
        if (apkPath.isBlank()) return null

        val safeLife = maxLifeSec.coerceIn(3, 45)
        val appProcBin = "\$(command -v app_process64 >/dev/null 2>&1 && echo app_process64 || echo app_process)"
        val daemonCmd = "CLASSPATH='$apkPath' $appProcBin / com.waimaihub.app.privileged.HeadlessDisplayDaemon 720 1600 280 $safeLife"
        val sessionKey = "${tag.filter { it.isLetterOrDigit() || it == '_' }}_${sessionSeq.incrementAndGet()}"

        return when (backend) {
            ShellBackend.ROOT -> startRootHeadlessProcess(daemonCmd)
            ShellBackend.WIRELESS_ADB, ShellBackend.SHIZUKU -> startShellDetachedHeadless(backend, daemonCmd, sessionKey)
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
                // 持续异步排空守护进程后续 stdout/stderr，防止框架层日志打满 64KB 管道导致守护进程写阻塞无法响应 STOP
                Thread({
                    runCatching {
                        while (reader.readLine() != null) {
                            // drain
                        }
                    }
                }, "vd-root-drain-$foundId").apply {
                    isDaemon = true
                    start()
                }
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

    private fun startShellDetachedHeadless(
        backend: ShellBackend,
        daemonCmd: String,
        sessionKey: String
    ): HeadlessSession? {
        val logFile = "/data/local/tmp/waimaihub_vd_$sessionKey.log"
        val pidFile = "/data/local/tmp/waimaihub_vd_$sessionKey.pid"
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

    private val TAKEOUT_TARGET_PKGS = listOf(
        "com.sankuai.meituan",
        "me.ele",
        "com.taobao.taobao",
        "com.jingdong.app.mall",
        "com.jingdong.pdj"
    )

    /**
     * 精准检测主屏 Display #0 的栈顶是否被目标外卖官方 App 意外跳板抢占：
     * - 避免 `-m 6` 在双路虚拟屏并发时被副屏 Activity 占满而截断主屏信息；
     * - 若用户主动切到了系统桌面或微信等其他应用（主屏并非被外卖 App 抢占），绝不执行 am start 强拽用户回 WaimaiHub。
     */
    private fun recoverMainDisplayIfHijacked(context: Context, backend: ShellBackend) {
        val out = PrivilegedShell.runWithBackend(
            backend,
            "dumpsys activity activities | grep -E 'Display #[0-9]+|topResumedActivity=|ResumedActivity:'",
            timeoutMs = 2500L
        ).output
        if (out.isBlank()) return
        var currentDisplay = -1
        var mainTopLine = ""
        for (rawLine in out.lineSequence()) {
            val line = rawLine.trim()
            val dispMatch = Regex("""Display #(\d+)""").find(line)
            if (dispMatch != null) {
                currentDisplay = dispMatch.groupValues[1].toIntOrNull() ?: -1
                continue
            }
            if ((currentDisplay == 0 || currentDisplay == -1) &&
                (line.contains("topResumedActivity=") || line.contains("ResumedActivity:"))
            ) {
                if (mainTopLine.isEmpty()) {
                    mainTopLine = line
                }
                if (currentDisplay == 0) break
            }
        }
        val hijackedByTakeout = mainTopLine.isNotBlank() &&
            !mainTopLine.contains(context.packageName) &&
            TAKEOUT_TARGET_PKGS.any { mainTopLine.contains(it) }
        if (hijackedByTakeout) {
            PrivilegedShell.runWithBackend(
                backend,
                "am start --display 0 -f 0x20000000 -n ${context.packageName}/.MainActivity >/dev/null 2>&1 || true",
                timeoutMs = 2500L
            )
        }
    }

    private fun ensureCompanionEnabled(context: Context, backend: ShellBackend) {
        if (WaimaiCompanionService.isServiceEnabled(context)) return
        val comp = WaimaiCompanionService.componentName(context)
        PrivilegedShell.enableAccessibilityComponent(backend, comp, timeoutMs = 5000L)
    }

    private fun launchTargetOnDisplay(
        context: Context,
        backend: ShellBackend,
        displayId: Int,
        platform: String,
        shopId: String?,
        venderId: String?,
        shopUrl: String?,
        deepLink: String?,
        lat: Double = 0.0,
        lng: Double = 0.0
    ): Boolean {
        val links = AppLauncher.buildShopDeepLinks(
            platform = platform,
            shopId = shopId,
            deepLink = deepLink,
            venderId = venderId,
            shopUrl = shopUrl,
            lat = lat,
            lng = lng
        )
        return launchLinksOnDisplay(context, backend, displayId, platform, links)
    }

    private fun launchLinksOnDisplay(
        context: Context,
        backend: ShellBackend,
        displayId: Int,
        platform: String,
        links: List<String>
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
                Log.i(TAG, "Launched $platform link on headless display=$displayId (pkg=$preferredPkg)")
                return true
            }
        }
        return false
    }
}
