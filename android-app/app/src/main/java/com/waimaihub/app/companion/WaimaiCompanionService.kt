package com.waimaihub.app.companion

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.waimaihub.app.engine.PlatformParsers
import com.waimaihub.app.model.PlatformDish
import com.waimaihub.app.model.PlatformShopCandidate
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * 模式 B（官方 App 定向抄价伴侣）：
 * 1. 通过 res/xml/waimai_companion_accessibility.xml 的 android:packageNames 严格白名单，
 *    仅在用户打开美团 / 饿了么 / 淘宝闪购 / 京东官方外卖 App 时由系统触发，不监听任何无关软件；
 * 2. 只做被动只读文本树解析（零网络请求、零 Hook、零风控），节流 >= 420ms 在后台单线程完成，绝不卡顿官方 App；
 * 3. 自动提取当前屏幕上的店名、起送/配送费、满减/红包标签以及商品卡片（菜名 + 规格 + ¥价格），实时写入 OfficialAppCompanionStore。
 */
class WaimaiCompanionService : AccessibilityService() {

    companion object {
        private const val TAG = "WaimaiCompanion"

        @Volatile
        private var activeInstance: WaimaiCompanionService? = null

        private val PLATFORM_TO_PACKAGES = mapOf(
            "meituan" to listOf("com.sankuai.meituan.takeoutnew", "com.sankuai.meituan"),
            "eleme" to listOf("me.ele", "com.taobao.taobao"),
            "jd" to listOf("com.jingdong.app.mall", "com.jingdong.pdj")
        )

        /**
         * 供 VirtualDisplayCollector 在后台虚拟屏每次加载/翻页后主动同步触发一次跨屏抓树，
         * 彻底不依赖目标 App 是否恰好抛出 AccessibilityEvent。
         */
        fun triggerActiveScan(platform: String): Boolean {
            val svc = activeInstance ?: return false
            val pkgs = PLATFORM_TO_PACKAGES[platform] ?: return false
            for (pkg in pkgs) {
                val hit = svc.scanPackageNow(pkg, platform)
                if (hit) return true
            }
            return false
        }

        /**
         * 在目标虚拟屏的原生搜索输入页（如美团 SearchGuideActivity 的 EditText）直接通过无障碍节点写入关键词并点「搜索」，
         * 不依赖软键盘（中文可写、跨屏有效、不弹主屏输入法、零 H5 请求）。
         */
        fun submitNativeSearchOnActiveVd(platform: String, keyword: String): Boolean {
            val svc = activeInstance ?: return false
            val pkgs = PLATFORM_TO_PACKAGES[platform] ?: return false
            for (pkg in pkgs) {
                runCatching { if (svc.submitSearchOnTargetVd(pkg, keyword)) return true }
                    .onFailure { Log.w(TAG, "submitNativeSearchOnActiveVd err pkg=$pkg: ${it.message}") }
            }
            Log.i(TAG, "submitNativeSearchOnActiveVd returned false for kw=$keyword (activeInstance=$activeInstance)")
            return false
        }

        /**
         * 供 Tier 3/2/1（无 LSPosed 的纯虚拟屏模式）主动扫描后台虚拟屏中的官方 App 搜索结果列表。
         */
        fun triggerSearchScan(platform: String, keyword: String): List<PlatformShopCandidate> {
            val svc = activeInstance ?: return emptyList()
            val pkgs = PLATFORM_TO_PACKAGES[platform] ?: return emptyList()
            for (pkg in pkgs) {
                val list = svc.scanSearchPageNow(pkg, platform, keyword)
                if (list.isNotEmpty()) return list
            }
            return emptyList()
        }

        private val PACKAGE_TO_PLATFORM = mapOf(
            "com.sankuai.meituan" to "meituan",
            "com.sankuai.meituan.takeoutnew" to "meituan",
            "me.ele" to "eleme",
            "com.taobao.taobao" to "eleme",
            "com.jingdong.app.mall" to "jd",
            "com.jingdong.pdj" to "jd"
        )

        private val PRICE_RE = Regex("""^[¥￥]\s*(\d{1,4}(?:\.\d{1,2})?)\s*(?:起)?$""")
        private val INLINE_PRICE_RE = Regex("""[¥￥]\s*(\d{1,4}(?:\.\d{1,2})?)""")
        private val MIN_ORDER_RE = Regex("""起送\s*[¥￥]?\s*(\d+(?:\.\d+)?)|[¥￥]?\s*(\d+(?:\.\d+)?)\s*起送""")
        private val DELIVERY_RE = Regex("""(?:配送费?|运费)\s*(?:约)?\s*[¥￥]?\s*(\d+(?:\.\d+)?)""")
        private val SALES_OR_NOISE_RE = Regex(
            """^(月售|已售|好评|评分|点评|距您|距离|约\d+分钟|\d+分钟|选规格|加购|去结算|起送|配送|门店|评价|商家|联系商家|联系客服|商家信息|打电话|点菜|点餐|商品|全部商品|搜索|进店|领券|下单|热销|折扣|招牌|推荐|全部|购物车|已选|合计|预估|包装费|打包费|满\d+减\d+|店铺|超级吃货卡|超级会员|神券|红包|外卖|美团|美团外卖|饿了么|京东|秒送|闪购|自取|拼好饭|返回|分享|收藏|更多|客服|品牌|安心吃|极速退款|准时宝|首页|订单|我的|补查|加载|调分店|全网比价|同款可比|按需加载).*"""
        )

        fun componentName(context: Context): String {
            return ComponentName(context.packageName, WaimaiCompanionService::class.java.name).flattenToString()
        }

        fun isServiceEnabled(context: Context): Boolean {
            return runCatching {
                val enabled = Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
                if (enabled != 1) return false
                val settingValue = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ).orEmpty()
                val full = componentName(context)
                val shortName = "${context.packageName}/.companion.WaimaiCompanionService"
                settingValue.split(':').any { it.equals(full, ignoreCase = true) || it.equals(shortName, ignoreCase = true) }
            }.getOrDefault(false)
        }

        fun openAccessibilitySettings(context: Context) {
            runCatching {
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        }

        /**
         * Root 设备一键开启无障碍服务（静默追加到 enabled_accessibility_services，不覆盖已有服务）；
         * 非 Root 设备自动返回 false，由 UI 引导跳转系统无障碍设置页手动开启。
         */
        fun tryEnableViaRoot(context: Context): Boolean {
            if (isServiceEnabled(context)) return true
            val comp = componentName(context)
            return runCatching {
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
                val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
                proc.waitFor()
                Thread.sleep(280L)
                isServiceEnabled(context)
            }.getOrDefault(false)
        }
    }

    private data class TextNode(
        val text: String,
        val bounds: Rect,
        val viewId: String,
        val depth: Int
    )

    private data class Quad(
        val displayId: Int,
        val area: Int,
        val triple: Triple<AccessibilityNodeInfo, Int, Int>
    )

    private val worker = Executors.newSingleThreadExecutor()
    @Volatile
    private var lastScanAt: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        OfficialAppCompanionStore.init(applicationContext)
        Log.i(TAG, "WaimaiCompanionService connected (strict package whitelist + multi-display)")
    }

    internal fun scanPackageNow(pkg: String, platform: String): Boolean {
        val (root, winWidth, winHeight) = resolveTargetRootAcrossDisplays(pkg) ?: return false
        val screenWidth = winWidth.coerceAtLeast(720)
        val screenHeight = winHeight.coerceAtLeast(1200)
        val nodes = ArrayList<TextNode>(180)
        try {
            collectVisibleTexts(root, 0, nodes)
        } catch (t: Throwable) {
            Log.w(TAG, "scanPackageNow collectVisibleTexts error: ${t.message}")
            return false
        } finally {
            runCatching { root.recycle() }
        }
        if (nodes.size < 4) return false
        return runCatching {
            parseAndRecord(pkg, platform, nodes, screenWidth, screenHeight)
            true
        }.getOrDefault(false)
    }

    internal fun scanSearchPageNow(pkg: String, platform: String, keyword: String): List<PlatformShopCandidate> {
        val (root, winWidth, winHeight) = resolveTargetRootAcrossDisplays(pkg) ?: return emptyList()
        val screenHeight = winHeight.coerceAtLeast(1200)
        val nodes = ArrayList<TextNode>(220)
        try {
            collectVisibleTexts(root, 0, nodes)
        } catch (t: Throwable) {
            Log.w(TAG, "scanSearchPageNow collectVisibleTexts error: ${t.message}")
            return emptyList()
        } finally {
            runCatching { root.recycle() }
        }
        if (nodes.size < 4) return emptyList()

        val kwClean = keyword.trim()
        val kwNorm = PlatformParsers.normalizeShopKey(kwClean)
        val bodyTop = (screenHeight * 0.12f).toInt()
        val bodyBottom = (screenHeight * 0.94f).toInt()
        val bodyNodes = nodes.filter { it.bounds.top in bodyTop..bodyBottom }
        val anchorNodes = bodyNodes.filter { n ->
            n.text.contains("起送") || n.text.contains("配送") || n.text.contains("月售")
        }
        val found = LinkedHashMap<String, PlatformShopCandidate>()
        for (anchor in anchorNodes) {
            val titleCand = bodyNodes.filter { cand ->
                cand !== anchor &&
                    cand.bounds.bottom <= anchor.bounds.top + 24 &&
                    anchor.bounds.top - cand.bounds.top <= 240 &&
                    cand.text.length in 2..32 &&
                    !PRICE_RE.matches(cand.text) &&
                    !INLINE_PRICE_RE.containsMatchIn(cand.text) &&
                    !SALES_OR_NOISE_RE.matches(cand.text) &&
                    !cand.text.contains("起送") &&
                    !cand.text.contains("配送") &&
                    !cand.text.contains("月售") &&
                    !cand.text.all { it.isDigit() || it == '.' }
            }.sortedWith(
                compareByDescending<TextNode> { cand ->
                    var score = 0
                    if (kwClean.isNotBlank() && cand.text.contains(kwClean, ignoreCase = true)) score += 60
                    val cn = PlatformParsers.normalizeShopKey(cand.text)
                    if (kwNorm.isNotBlank() && cn.contains(kwNorm)) score += 40
                    if (cand.text.contains("(") || cand.text.contains("（") || cand.text.contains("店")) score += 20
                    score
                }.thenBy { anchor.bounds.top - it.bounds.top }
            ).firstOrNull() ?: continue

            val shopName = titleCand.text.trim()
            val normKey = PlatformParsers.normalizeShopKey(shopName).ifBlank { shopName.lowercase() }
            if (found.containsKey(normKey)) continue

            // 收集同一张卡片（anchor 附近上下 140px）内的起送/配送/距离/满减信息
            val cardNodes = bodyNodes.filter { n ->
                n.bounds.top >= titleCand.bounds.top - 10 && n.bounds.bottom <= anchor.bounds.bottom + 150
            }
            var minOrder = 0.0
            var delivFee = 0.0
            var distMeters: Double? = null
            val promos = mutableListOf<String>()
            for (cn in cardNodes) {
                val t = cn.text
                if (minOrder == 0.0) {
                    MIN_ORDER_RE.find(t)?.let { m ->
                        val v = (m.groupValues[1].ifBlank { m.groupValues[2] }).toDoubleOrNull()
                        if (v != null && v in 1.0..200.0) minOrder = v
                    }
                }
                if (delivFee == 0.0 && !t.contains("免配送") && !t.contains("0元配送")) {
                    DELIVERY_RE.find(t)?.let { m ->
                        val v = m.groupValues[1].toDoubleOrNull()
                        if (v != null && v in 0.0..50.0) delivFee = v
                    }
                }
                if (distMeters == null) {
                    distMeters = PlatformParsers.parseDistanceMeters(t)
                }
                if (t.length <= 18 && (t.contains("满") && t.contains("减") || t.contains("神券") || t.contains("红包"))) {
                    promos.add(t)
                }
            }
            val joinedP = promos.joinToString(" ")
            found[normKey] = PlatformShopCandidate(
                platform = platform,
                shopId = "cmp_${platform}_${shortHash(normKey)}",
                shopName = shopName,
                distanceMeters = distMeters,
                deliveryTimeText = "虚拟屏采集",
                minOrderPrice = minOrder,
                baseDeliveryFee = delivFee,
                originalDeliveryFee = delivFee,
                promoTags = (listOf("虚拟屏伴侣") + promos).distinct().take(6),
                fullReductions = PlatformParsers.parseFullReductionsFromText(joinedP),
                coupons = PlatformParsers.parseCouponsFromText(joinedP)
            )
            if (found.size >= 8) break
        }
        val result = found.values.toList()
        if (result.isNotEmpty()) {
            OfficialAppCompanionStore.recordSearchCandidates(platform, keyword, result, "accessibility")
        }
        return result
    }

    private fun submitSearchOnTargetVd(pkg: String, keyword: String): Boolean {
        val (root, _, screenHeight) = resolveTargetRootAcrossDisplays(pkg) ?: return false
        val allNodes = ArrayList<AccessibilityNodeInfo>(160)
        val extraNodes = ArrayList<AccessibilityNodeInfo>(8)
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || allNodes.size >= 160) return
            allNodes.add(n)
            for (i in 0 until n.childCount) {
                walk(runCatching { n.getChild(i) }.getOrNull())
            }
        }
        try {
            walk(root)
            val editNode = allNodes.filter { n ->
                val cn = n.className?.toString().orEmpty()
                (n.isEditable || cn.contains("EditText")) && n.isEnabled
            }.maxByOrNull { n ->
                val r = Rect(); n.getBoundsInScreen(r)
                r.width().coerceAtLeast(0) * (if (r.top < screenHeight * 0.3) 2 else 1)
            } ?: return false

            editNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            editNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, keyword)
            }
            var setOk = editNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (!setOk) {
                // 自定义 EditText 拒绝 SET_TEXT 时回退剪贴板 + ACTION_PASTE：
                // 必须先回读校验剪贴板确实写入了 keyword 才允许执行 ACTION_PASTE，防止 Android 10+ 后台写剪贴板失败导致误贴用户原剪贴板隐私内容
                val cm = runCatching {
                    getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                }.getOrNull()
                val prevClip = runCatching { cm?.primaryClip }.getOrNull()
                val clipVerified = runCatching {
                    if (cm == null) return@runCatching false
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("kw", keyword))
                    val after = cm.primaryClip?.getItemAt(0)?.text?.toString()
                    after == keyword
                }.getOrDefault(false)
                if (clipVerified) {
                    setOk = editNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                    runCatching {
                        if (prevClip != null) cm?.setPrimaryClip(prevClip)
                        else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) cm?.clearPrimaryClip()
                    }
                }
            }

            // 优先点击搜索页右上/输入框右侧的「搜索」按钮，其次回退 ACTION_IME_ENTER
            val clickBtn = allNodes.firstOrNull { n ->
                val t = (n.text?.toString() ?: n.contentDescription?.toString() ?: "").trim()
                val r = Rect(); n.getBoundsInScreen(r)
                t in setOf("搜索", "搜一下", "Search") && r.top in 0..(screenHeight * 0.22).toInt() && n.isEnabled
            }
            var btnClicked = false
            if (clickBtn != null) {
                var target: AccessibilityNodeInfo? = clickBtn
                repeat(3) {
                    if (target?.isClickable == true) return@repeat
                    val p = runCatching { target?.parent }.getOrNull()
                    if (p != null) extraNodes.add(p)
                    target = p
                }
                val ok = (if (target?.isClickable == true) target else clickBtn).performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (ok) btnClicked = true
            }
            val imeOk = if (!btnClicked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                editNode.performAction(0x1020034) // ACTION_IME_ENTER
            } else false
            Log.i(TAG, "submitNativeSearch kw=$keyword edit=${editNode.className} setOk=$setOk btnClick=$btnClicked ime=$imeOk")
            return setOk && (btnClicked || imeOk)
        } finally {
            for (n in extraNodes) runCatching { n.recycle() }
            if (allNodes.isEmpty()) {
                runCatching { root.recycle() }
            } else {
                for (n in allNodes) runCatching { n.recycle() }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        val platform = PACKAGE_TO_PLATFORM[pkg] ?: return
        val now = System.currentTimeMillis()
        if (now - lastScanAt < 800L) return
        lastScanAt = now

        // 严禁在无障碍主线程执行 getRoot/getChild/collectVisibleTexts（跨进程 Binder 阻塞调用）：
        // 目标 App 主线程忙时会与服务端互等触发系统 a11y 超时断开，导致服务每几秒重连一次。
        worker.execute {
            runCatching {
                scanPackageNow(pkg, platform)
            }.onFailure {
                Log.w(TAG, "bg scanPackageNow error: ${it.message}")
            }
        }
    }

    /**
     * API 30+ 跨屏窗口解析：优先从后台虚拟屏（displayId > 0）提取目标外卖 App 的 AccessibilityWindowInfo，
     * 其次匹配主屏窗口，确保主屏停留在 WaimaiHub 时仍可静默读取后台虚拟屏内容。
     */
    private fun resolveTargetRootAcrossDisplays(pkg: String): Triple<AccessibilityNodeInfo, Int, Int>? {
        val defaultW = resources.displayMetrics.widthPixels.coerceAtLeast(720)
        val defaultH = resources.displayMetrics.heightPixels.coerceAtLeast(1200)
        val platform = PACKAGE_TO_PLATFORM[pkg].orEmpty()
        val targetVdId = if (platform.isNotBlank()) OfficialAppCompanionStore.getActiveVdDisplayId(platform) else null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val allDisplays = runCatching { windowsOnAllDisplays }.getOrNull()
            if (allDisplays != null && allDisplays.size() > 0) {
                // 收集目标包名的全部应用窗口，按面积降序选主窗口（避免选到弹窗/悬浮小窗），回收未选中的 root 防泄漏
                val candidates = ArrayList<Quad>(8)
                for (idx in 0 until allDisplays.size()) {
                    val displayId = allDisplays.keyAt(idx)
                    val winList = allDisplays.valueAt(idx) ?: continue
                    for (win in winList) {
                        if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                        val winRoot = runCatching { win.root }.getOrNull() ?: continue
                        val rootPkg = winRoot.packageName?.toString()
                        if (rootPkg != pkg) {
                            runCatching { winRoot.recycle() }
                            continue
                        }
                        val rect = Rect()
                        win.getBoundsInScreen(rect)
                        val area = rect.width().coerceAtLeast(0) * rect.height().coerceAtLeast(0)
                        val w = if (rect.width() >= 400) rect.width() else defaultW
                        val h = if (rect.height() >= 600) rect.height() else defaultH
                        candidates.add(Quad(displayId, area, Triple(winRoot, w, h)))
                    }
                }

                val chosen: Quad? = when {
                    targetVdId != null -> {
                        // 虚拟屏采集期间：只认目标虚拟屏上的窗口，绝不回落主屏 Display 0（防止把用户主屏页面串进伴侣库）
                        candidates.filter { it.displayId == targetVdId }.maxByOrNull { it.area }
                    }
                    else -> {
                        candidates.filter { it.displayId > 0 }.maxByOrNull { it.area }
                            ?: candidates.filter { it.displayId == 0 }.maxByOrNull { it.area }
                    }
                }

                for (c in candidates) {
                    if (c !== chosen) runCatching { c.triple.first.recycle() }
                }
                return chosen?.triple
            }
        }

        if (targetVdId != null) return null
        val fallback = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        val fallbackPkg = fallback.packageName?.toString().orEmpty()
        // 严禁误抓 WaimaiHub 自身或其他非目标 App 的窗口！
        if (fallbackPkg != pkg || fallbackPkg == applicationContext.packageName) {
            runCatching { fallback.recycle() }
            return null
        }
        return Triple(fallback, defaultW, defaultH)
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        super.onDestroy()
        if (activeInstance === this) activeInstance = null
        runCatching { worker.shutdownNow() }
    }

    private fun collectVisibleTexts(node: AccessibilityNodeInfo?, depth: Int, out: MutableList<TextNode>) {
        if (node == null || depth > 28 || out.size >= 450) return
        if (!node.isVisibleToUser) return

        val rawText = (node.text?.toString()?.takeIf { it.isNotBlank() }
            ?: node.contentDescription?.toString()?.takeIf { it.isNotBlank() })
            ?.replace('\n', ' ')
            ?.replace(Regex("""\s+"""), " ")
            ?.trim()

        if (!rawText.isNullOrBlank() && rawText.length <= 90) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                out.add(
                    TextNode(
                        text = rawText,
                        bounds = rect,
                        viewId = node.viewIdResourceName.orEmpty(),
                        depth = depth
                    )
                )
            }
        }

        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= 450) break
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            try {
                collectVisibleTexts(child, depth + 1, out)
            } finally {
                runCatching { child.recycle() }
            }
        }
    }

    private fun parseAndRecord(
        pkg: String,
        platform: String,
        nodes: List<TextNode>,
        screenWidth: Int,
        screenHeight: Int
    ) {
        // 仅在看起来像外卖店铺/商品页时才入库（防止把 WaimaiHub 自身、美团酒店/电影/团购、淘宝/京东普通网购页误当外卖）
        val allJoined = nodes.joinToString(" ") { it.text }
        if (allJoined.contains("自动算满减、配送费与神券") ||
            allJoined.contains("全网比价") ||
            allJoined.contains("请先选菜加入比价单") ||
            allJoined.contains("同款可比")
        ) {
            return
        }
        val hasCoreTakeoutCue = allJoined.contains("起送") || allJoined.contains("配送") ||
            allJoined.contains("月售") || allJoined.contains("选规格") ||
            allJoined.contains("点菜") || allJoined.contains("去结算") || allJoined.contains("打包费")
        val looksLikeTakeoutPage = when {
            pkg == "com.sankuai.meituan.takeoutnew" -> hasCoreTakeoutCue || allJoined.contains("评价") || allJoined.contains("商家")
            platform == "meituan" -> hasCoreTakeoutCue && !allJoined.contains("入住") && !allJoined.contains("离店") && !allJoined.contains("选座")
            platform == "eleme" -> hasCoreTakeoutCue
            platform == "jd" -> hasCoreTakeoutCue || allJoined.contains("秒送") || allJoined.contains("小时达")
            else -> false
        }
        if (!looksLikeTakeoutPage) return

        // 1. 解析店头信息（起送、配送、满减、红包、店名）
        var minOrder: Double? = null
        var deliveryFee: Double? = null
        val promoTags = mutableListOf<String>()

        for (n in nodes) {
            val t = n.text
            if (minOrder == null) {
                MIN_ORDER_RE.find(t)?.let { m ->
                    val num = (m.groupValues[1].ifBlank { m.groupValues[2] }).toDoubleOrNull()
                    if (num != null && num in 1.0..200.0) minOrder = num
                }
            }
            if (deliveryFee == null) {
                if (t.contains("免配送") || t.contains("0元配送") || t.contains("免运费")) {
                    deliveryFee = 0.0
                } else {
                    DELIVERY_RE.find(t)?.let { m ->
                        val num = m.groupValues[1].toDoubleOrNull()
                        if (num != null && num in 0.0..50.0) deliveryFee = num
                    }
                }
            }
            if (t.length <= 20 && (t.contains("减") || t.contains("红包") || t.contains("神券") || t.contains("满") || t.contains("免配送"))) {
                promoTags.add(t)
            }
        }

        val fullReductions = PlatformParsers.parseFullReductionsFromText(promoTags.joinToString(" "))
        val coupons = PlatformParsers.parseCouponsFromText(promoTags.joinToString(" "))
        val detectedShopName = detectShopTitle(nodes, screenHeight)

        // 2. 解析屏幕中部的商品卡片（跳过顶部状态/店头区与底部购物车结算条）
        val bodyTop = (screenHeight * 0.14f).toInt()
        val bodyBottom = (screenHeight * 0.87f).toInt()
        val bodyNodes = nodes.filter { it.bounds.top >= bodyTop && it.bounds.bottom <= bodyBottom }

        // 找出带 ¥ 价格的节点
        val priceNodes = bodyNodes.mapNotNull { n ->
            val p = extractStandalonePrice(n.text) ?: return@mapNotNull null
            if (p <= 0.5 || p > 500.0) return@mapNotNull null
            // 排除右侧明显是划线原价（同行左侧已有更低现价）
            n to p
        }

        val dishes = LinkedHashMap<String, PlatformDish>()
        for ((pNode, price) in priceNodes) {
            // 如果同一行左侧紧挨着一个更低价格，当前节点大概率是划线原价，跳过
            val hasCheaperLeft = priceNodes.any { (other, op) ->
                other !== pNode &&
                    abs(other.bounds.centerY() - pNode.bounds.centerY()) <= 36 &&
                    other.bounds.right <= pNode.bounds.left + 12 &&
                    op < price
            }
            if (hasCheaperLeft) continue

            // 在价格节点上方 ~240px 且水平对齐/偏左的邻近文本中寻找菜名
            val candidatesAbove = bodyNodes.filter { cand ->
                cand !== pNode &&
                    cand.bounds.bottom <= pNode.bounds.top + 28 &&
                    pNode.bounds.top - cand.bounds.top <= 260 &&
                    cand.bounds.left >= pNode.bounds.left - (screenWidth * 0.32f).toInt() &&
                    cand.bounds.left <= pNode.bounds.right + (screenWidth * 0.25f).toInt() &&
                    isLikelyDishTitle(cand.text)
            }.sortedWith(
                compareBy<TextNode> { it.bounds.top }
                    .thenBy { abs(it.bounds.left - pNode.bounds.left) }
            )

            val titleNode = candidatesAbove.firstOrNull() ?: continue
            val cleanName = titleNode.text.trim()
            if (cleanName.length < 2) continue

            // 查找标题下方与价格上方之间的规格/描述行
            val descText = bodyNodes
                .filter { cand ->
                    cand !== titleNode && cand !== pNode &&
                        cand.bounds.top >= titleNode.bounds.bottom - 10 &&
                        cand.bounds.bottom <= pNode.bounds.top + 20 &&
                        abs(cand.bounds.left - titleNode.bounds.left) <= (screenWidth * 0.28f).toInt() &&
                        !PRICE_RE.matches(cand.text)
                }
                .joinToString(" ") { it.text }

            val specLabel = PlatformParsers.extractSpecLabel("$cleanName $descText")
            val skuId = "cmp_${platform}_${shortHash("${cleanName}_${specLabel}_${price}")}"
            val dishKey = "${cleanName.lowercase()}_$specLabel"
            if (!dishes.containsKey(dishKey)) {
                dishes[dishKey] = PlatformDish(
                    platform = platform,
                    skuId = skuId,
                    name = cleanName,
                    category = "官方App收录",
                    price = price,
                    originalPrice = price,
                    packageFee = 0.0,
                    inStock = true,
                    specLabel = specLabel,
                    rawSpec = descText.take(40),
                    hasMultiSpec = descText.contains("选规格")
                )
            }
        }

        if (dishes.isEmpty() && detectedShopName.isNullOrBlank()) return

        OfficialAppCompanionStore.recordObservedPage(
            platform = platform,
            detectedShopName = detectedShopName,
            minOrderPrice = minOrder,
            baseDeliveryFee = deliveryFee,
            promoTags = promoTags.distinct().take(8),
            fullReductions = fullReductions,
            coupons = coupons,
            observedDishes = dishes.values.toList()
        )
    }

    private fun detectShopTitle(nodes: List<TextNode>, screenHeight: Int): String? {
        val headerLimit = (screenHeight * 0.34f).toInt()
        val headerNodes = nodes
            .filter { it.bounds.top in 40..headerLimit && it.bounds.height() >= 28 }
            .filter { n ->
                val t = n.text.trim()
                t.length in 2..28 &&
                    !PRICE_RE.matches(t) &&
                    !INLINE_PRICE_RE.containsMatchIn(t) &&
                    !SALES_OR_NOISE_RE.matches(t) &&
                    !t.contains("搜索") &&
                    !t.contains("输入") &&
                    !t.contains("分钟") &&
                    !t.contains("km") &&
                    !t.contains("米") &&
                    !t.all { it.isDigit() || it == '.' || it == ':' }
            }
            .sortedWith(
                compareByDescending<TextNode> {
                    var score = 0
                    if (it.viewId.contains("title", true) || it.viewId.contains("shop", true) || it.viewId.contains("poi", true) || it.viewId.contains("store", true)) score += 35
                    if (it.text.contains("(") || it.text.contains("（") || it.text.contains("店")) score += 25
                    if (it.bounds.height() >= 48) score += 20
                    score
                }.thenBy { it.bounds.top }
            )
        return headerNodes.firstOrNull()?.text?.trim()
    }

    private fun extractStandalonePrice(text: String): Double? {
        val t = text.trim()
        PRICE_RE.find(t)?.let { return it.groupValues[1].toDoubleOrNull() }
        if (t.length <= 12 && (t.startsWith("¥") || t.startsWith("￥"))) {
            return INLINE_PRICE_RE.find(t)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        }
        return null
    }

    private fun isLikelyDishTitle(text: String): Boolean {
        val t = text.trim()
        if (t.length !in 2..36) return false
        if (PRICE_RE.matches(t) || t.startsWith("¥") || t.startsWith("￥")) return false
        if (SALES_OR_NOISE_RE.matches(t)) return false
        if (t.all { it.isDigit() || it == '.' || it == '%' || it == '+' || it == '-' }) return false
        if (t.endsWith("折") || t.endsWith("起") || t.contains("起送") || t.contains("配送费")) return false
        if (t.startsWith("约") && (t.contains("克") || t.contains("ml", true))) return false
        return true
    }

    private fun shortHash(raw: String): String {
        val md = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return md.take(6).joinToString("") { "%02x".format(it) }
    }
}
