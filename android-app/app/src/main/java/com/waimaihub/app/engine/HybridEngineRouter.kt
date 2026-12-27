package com.waimaihub.app.engine

import android.util.Log
import com.waimaihub.app.companion.OfficialAppCompanionStore
import com.waimaihub.app.deeplink.AppLauncher
import com.waimaihub.app.model.*
import com.waimaihub.app.privileged.ChannelCapabilityManager
import com.waimaihub.app.privileged.ChannelPreferenceStore
import com.waimaihub.app.privileged.ChannelTier
import com.waimaihub.app.privileged.VirtualDisplayCollector
import com.waimaihub.app.webview.OffscreenWebViewPool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.waimaihub.app.webview.CapturedApiEvent
import java.util.Collections
import java.util.IdentityHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.round

/**
 * 手机本机实采引擎：
 * 1. 直接复用手机内置三平台已登录 WebView 并发抓真实门店、菜单、配送费、满减与神券；
 * 2. 支持杯型/规格拆解与 DeepSeek API 智能语义对齐（无 Key 自动降级到规格感知规则引擎）；
 * 3. 全网比价前自动静默补查缺失平台的选中菜品，避免「未匹配商品」与大小杯混比。
 */
class LocalWebViewEngine(
    private val pool: OffscreenWebViewPool,
    val deepSeekAligner: DeepSeekAligner? = null
) : CompareEngine {
    override val engineLabel: String = "手机本机实采"

    private val tag = "LocalWebViewEngine"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private data class CachedPlatformMenu(
        val dishes: List<PlatformDish>,
        val notes: List<String>,
        val timestamp: Long
    )

    private data class CachedSearch(
        val response: ShopSearchResponse,
        val timestamp: Long
    )

    data class CompanionMergeResult(
        val shop: AggregatedShop,
        val menu: MenuResponse,
        val syncedPlatforms: Map<String, Int>
    )

    private val shopCache = ConcurrentHashMap<String, PlatformShopCandidate>()
    private val menuPlatformCache = ConcurrentHashMap<String, CachedPlatformMenu>()
    private val searchCache = ConcurrentHashMap<String, CachedSearch>()
    private val diskCache = LocalDiskCache(pool.appContext)
    // 美团按需懒加载尚未展开的分类（shopId -> List<Pair<tagId, tagName>>）
    private val incompleteMeituanTags = ConcurrentHashMap<String, List<Pair<String, String>>>()
    // 平台触发硬风控/合规校验后记录保护性冷却，避免后台继续连刷激怒风控；用户在浮层完成验证后立即解除
    private val platformRiskCooldownUntil = ConcurrentHashMap<String, Long>()
    private val lastMenuByPlatform = ConcurrentHashMap<String, MutableList<PlatformDish>>()
    @Volatile
    private var lastShopName: String = ""

    private val searchCacheTtlMs = 3 * 60 * 1000L
    private val menuCacheTtlMs = 5 * 60 * 1000L
    private val riskCooldownMs = 3 * 60 * 1000L
    private val jdCode601Regex = Regex("""["']code["']\s*:\s*["']?601["']?""")
    private val mtVerifyUrlRegex = Regex("""https?://verify\.meituan\.com[^\s"'\\]+""", RegexOption.IGNORE_CASE)
    private val eleVerifyUrlRegex = Regex("""["']url["']\s*:\s*["'](https?:[^"']+)["']""", RegexOption.IGNORE_CASE)

    private fun extractVerifyUrlFromBody(platform: String, body: String): String? {
        if (body.isBlank()) return null
        return when (platform) {
            "meituan" -> mtVerifyUrlRegex.find(body)?.value?.replace("\\u0026", "&")?.replace("\\/", "/")
            "eleme" -> eleVerifyUrlRegex.find(body)?.groupValues?.getOrNull(1)
                ?.replace("\\u0026", "&")?.replace("\\/", "/")
            else -> null
        }
    }

    /**
     * 仅解除指定平台的冷却与该平台菜单缓存，绝不清掉其他两个正常平台的搜索/菜单缓存！
     */
    fun clearPlatformRiskCooldown(platform: String) {
        platformRiskCooldownUntil.remove(platform)
        pool.clearPendingVerifyUrl(platform)
        val prefix = "$platform:"
        menuPlatformCache.keys.filter { it.startsWith(prefix) }.forEach { menuPlatformCache.remove(it) }
    }

    fun registerShopCandidates(shop: AggregatedShop) {
        shop.platforms.forEach { (p, cand) ->
            shopCache[cacheKey(p, cand.shopId)] = cand
        }
    }

    fun getIncompleteMeituanTags(shopId: String): Map<String, String> {
        return incompleteMeituanTags[shopId]?.associate { it.second to it.first }.orEmpty()
    }

    fun getDiskCacheCount(): Int = diskCache.countEntries()

    fun clearAllDiskCache() {
        diskCache.clearAll()
        searchCache.clear()
        menuPlatformCache.clear()
        incompleteMeituanTags.clear()
    }

    private fun mergeCompanionIntoPlatformDishes(
        platform: String,
        shopName: String,
        baseDishes: List<PlatformDish>,
        cKey: String,
        notes: MutableList<String>
    ): List<PlatformDish> {
        val safeCopy = baseDishes.toList()
        if (shopName.isBlank()) return safeCopy
        val snap = OfficialAppCompanionStore.findMatchingShop(platform, shopName) ?: return safeCopy
        if (snap.dishes.isEmpty()) return safeCopy
        val merged = LinkedHashMap<String, PlatformDish>()
        safeCopy.forEach { d -> merged["${d.name.trim().lowercase()}_${d.specLabel}"] = d }
        var added = 0
        snap.dishes.forEach { d ->
            val k = "${d.name.trim().lowercase()}_${d.specLabel}"
            if (!merged.containsKey(k)) {
                merged[k] = d
                added++
            }
        }
        val curShop = shopCache[cKey]
        if (curShop != null) {
            val mergedFr = (curShop.fullReductions + snap.fullReductions).distinctBy { "${it.threshold}_${it.discount}" }.sortedBy { it.threshold }
            val mergedCp = (curShop.coupons + snap.coupons).distinctBy { "${it.threshold}_${it.discount}" }
            val mergedTags = (curShop.promoTags + snap.promoTags).distinct().take(8)
            shopCache[cKey] = curShop.copy(
                minOrderPrice = curShop.minOrderPrice.takeIf { it > 0.0 } ?: snap.minOrderPrice,
                baseDeliveryFee = if (curShop.baseDeliveryFee > 0.0) curShop.baseDeliveryFee else snap.baseDeliveryFee,
                fullReductions = mergedFr,
                coupons = mergedCp,
                promoTags = mergedTags
            )
        }
        if (added > 0 || baseDishes.isEmpty()) {
            notes.add("${platformCn(platform)}已同步官方 App 伴侣收录（+${if (added > 0) added else snap.dishes.size} 项，0风控）")
        }
        return merged.values.toList()
    }

    /**
     * 当设备具备后台虚拟屏能力（Tier 4 LSPosed / Tier 3 Root / Tier 2 内置无线 ADB / Tier 1 Shizuku）时，
     * 进店菜单拉取直接全量走后台虚拟屏采集官方 App（0 H5 请求、0 H5 风控），不再触碰 Web 端菜单接口。
     */
    private suspend fun tryFetchPlatformMenuViaVirtualDisplay(
        platform: String,
        sid: String,
        cKey: String,
        shopName: String,
        cached: PlatformShopCandidate,
        pNotes: MutableList<String>
    ): Pair<Boolean, List<PlatformDish>> {
        val caps = ChannelCapabilityManager.capabilities.value
        val backend = ChannelCapabilityManager.resolvePreferredShellBackend(caps) ?: return false to emptyList()
        val isLsp = caps.effectiveTier == ChannelTier.TIER4_LSPOSED

        // 0. 若伴侣 / LSPosed 仓库内已有该门店最新收录（>=10 道），零延迟直接复用
        val existingSnap = OfficialAppCompanionStore.findMatchingShop(platform, shopName)
        val minCachedForShortcut = if (platform == "jd") 20 else 10
        if (existingSnap != null && existingSnap.fullMenu && existingSnap.dishes.size >= minCachedForShortcut) {
            val note = "${platformCn(platform)}命中 LSPosed/官方伴侣缓存（${existingSnap.dishes.size} 项，0风控）"
            pNotes.add(note)
            return true to existingSnap.dishes
        }

        // 全链路虚拟屏优先开启且通过 ROM 安全自检时，自动拉起后台无头虚拟屏（Tier 0 或关闭/自检失败则回落 WebView 兜底）
        if (!caps.isFullVirtualDisplayActive || !AppLauncher.isOfficialAppInstalled(pool.appContext, platform)) {
            return false to emptyList()
        }

        val res = VirtualDisplayCollector.collectShopInBackground(
            context = pool.appContext,
            backend = backend,
            platform = platform,
            shopName = shopName,
            shopId = sid,
            venderId = cached.venderId,
            shopUrl = cached.shopUrl,
            deepLink = cached.deepLink,
            swipePages = if (platform == "meituan") 6 else if (isLsp) 2 else 3,
            lsposedActive = isLsp,
            lat = pool.currentLat,
            lng = pool.currentLng
        )
        val snap = res.snapshot ?: OfficialAppCompanionStore.findMatchingShop(platform, shopName)
        if (snap != null && snap.dishes.size >= 3) {
            val mergedFr = (cached.fullReductions + snap.fullReductions)
                .distinctBy { "${it.threshold}_${it.discount}" }
                .sortedBy { it.threshold }
            val mergedCp = (cached.coupons + snap.coupons)
                .distinctBy { "${it.threshold}_${it.discount}" }
            val mergedTags = (cached.promoTags + snap.promoTags).distinct().take(8)
            val updatedShop = cached.copy(
                minOrderPrice = snap.minOrderPrice.takeIf { it > 0.0 } ?: cached.minOrderPrice,
                baseDeliveryFee = if (snap.baseDeliveryFee > 0.0 || cached.baseDeliveryFee == 0.0) snap.baseDeliveryFee else cached.baseDeliveryFee,
                fullReductions = mergedFr,
                coupons = mergedCp,
                promoTags = mergedTags
            )
            shopCache[cKey] = updatedShop
            val label = if (isLsp) "LSPosed+无头虚拟屏" else "${caps.effectiveTier.shortBadge}无头虚拟屏"
            val isCacheableFull = snap.fullMenu || (platform != "jd" && snap.dishes.size >= 15)
            val note = if (isCacheableFull) {
                "${platformCn(platform)}已通过 $label 采集（${snap.dishes.size} 项，0 H5风控）"
            } else {
                "${platformCn(platform)}暂用搜索预览/部分菜品展示（${snap.dishes.size} 项，未锁缓存，点刷新可重采全量）"
            }
            pNotes.add(note)
            if (isCacheableFull) {
                menuPlatformCache[cKey] = CachedPlatformMenu(snap.dishes, listOf(note), System.currentTimeMillis())
                withContext(Dispatchers.IO) {
                    diskCache.putPlatformMenu(cKey, snap.dishes, listOf(note), updatedShop)
                }
            }
            return true to snap.dishes
        }
        if (platform == "meituan" && isVirtualDisplayPrimaryForPlatform("meituan")) {
            // 美团全程锁定官方 App 虚拟屏：绝不自动回落 H5 菜单接口（openh5/v2/poi/food 高频调用是 Yoda 验证码的主要来源）
            val fallbackDishes = snap?.dishes?.takeIf { it.isNotEmpty() } ?: cached.previewDishes
            pNotes.add("美团官方App虚拟屏本轮暂未收齐，已保留当前 ${fallbackDishes.size} 道菜品（全程虚拟屏、0 H5请求，可点刷新重采）")
            return true to fallbackDishes
        }
        if (isInRiskCooldown(platform)) {
            pNotes.add("${platformCn(platform)}处于 H5 冷却期，已保留已有菜品（可进官方 App 滑看秒同步）")
            return true to (snap?.dishes?.ifEmpty { cached.previewDishes } ?: cached.previewDishes)
        }
        // 无头虚拟屏暂未抓到足够商品时，无缝回落低频隐身 WebView 补齐完整菜单，避免空白或残缺菜单
        return false to emptyList()
    }

    fun isInRiskCooldown(platform: String): Boolean {
        val until = platformRiskCooldownUntil[platform] ?: return false
        return System.currentTimeMillis() < until
    }

    fun isVirtualDisplayPrimaryForPlatform(platform: String): Boolean {
        val caps = ChannelCapabilityManager.capabilities.value
        val backend = ChannelCapabilityManager.resolvePreferredShellBackend(caps) ?: return false
        return caps.isFullVirtualDisplayActive && AppLauncher.isOfficialAppInstalled(pool.appContext, platform)
    }

    /**
     * 通过后台无头虚拟屏直采官方 App 搜索门店列表（免 H5 登录、0 滑块）；
     * 若虚拟屏暂未返回结果，外层可无缝按需回落至低频隐身 WebView 兜底。
     */
    private suspend fun trySearchPlatformViaVirtualDisplay(
        platform: String,
        keyword: String
    ): Pair<Boolean, List<PlatformShopCandidate>> {
        val caps = ChannelCapabilityManager.capabilities.value
        val backend = ChannelCapabilityManager.resolvePreferredShellBackend(caps) ?: return false to emptyList()
        if (!caps.isFullVirtualDisplayActive || !AppLauncher.isOfficialAppInstalled(pool.appContext, platform)) {
            return false to emptyList()
        }
        val isLsp = caps.effectiveTier == ChannelTier.TIER4_LSPOSED
        val res = VirtualDisplayCollector.searchPlatformInBackground(
            context = pool.appContext,
            backend = backend,
            platform = platform,
            keyword = keyword,
            lsposedActive = isLsp,
            lat = pool.currentLat,
            lng = pool.currentLng
        )
        return true to res.candidates
    }

    /**
     * 快速查询三平台账号与验证健康状态，驱动首页状态灯：
     * - 具备虚拟屏权限且已安装官方 App 时，直接显示「官方免登」，无需用户在 WaimaiHub 重复登录 H5；
     * - 无虚拟屏权限（Tier 0）或关闭虚拟屏时，保留原有 WebView 登录/验证状态检测。
     */
    fun getPlatformAuthStates(): Map<String, PlatformAuthState> {
        return listOf("meituan", "eleme", "jd").associateWith { p ->
            when {
                isVirtualDisplayPrimaryForPlatform(p) -> PlatformAuthState.VIRTUAL_DISPLAY_READY
                isInRiskCooldown(p) -> PlatformAuthState.COOLDOWN
                !pool.getPendingVerifyUrl(p).isNullOrBlank() -> PlatformAuthState.NEED_VERIFY
                !pool.hasLoginCookie(p) -> PlatformAuthState.NEED_LOGIN
                else -> PlatformAuthState.LOGGED_IN
            }
        }
    }

    private fun markRiskCooldown(platform: String) {
        platformRiskCooldownUntil[platform] = System.currentTimeMillis() + riskCooldownMs
    }

    private fun cacheKey(platform: String, shopId: String) = "$platform:$shopId"

    private fun jsEscape(input: String): String {
        return input
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\"", "\\\"")
            .replace("\n", " ")
            .replace("\r", " ")
    }

    private fun urlEncode(input: String): String = URLEncoder.encode(input, "UTF-8")

    private fun platformCn(code: String): String = when (code) {
        "meituan" -> "美团"
        "eleme" -> "饿了么"
        "jd" -> "京东"
        else -> code
    }

    override suspend fun searchShops(keyword: String, location: GeoLocation): ShopSearchResponse {
        return searchShopsStreaming(keyword, location) { _, _ -> }
    }

    /**
     * 流式并发搜店：任一平台抓完立刻在 Dispatchers.Default 聚合并回调上屏，
     * 不再因为某一家慢或 AI 对齐拖慢整体感知速度；采集结束自动休眠后台 WebView 释放 GPU/CPU。
     */
    suspend fun searchShopsStreaming(
        keyword: String,
        location: GeoLocation,
        enabledPlatforms: Set<String> = setOf("meituan", "eleme", "jd"),
        forceRefresh: Boolean = false,
        onPartial: (ShopSearchResponse, Map<String, PlatformStageStatus>) -> Unit
    ): ShopSearchResponse {
        val kw = keyword.trim()
        if (kw.isBlank()) {
            return ShopSearchResponse(elapsedMs = 0, shops = emptyList(), errors = mapOf("all" to "请输入店铺名称"))
        }
        val activeSet = enabledPlatforms.ifEmpty { setOf("meituan", "eleme", "jd") }
        val t0 = System.currentTimeMillis()
        val sKey = "${kw.lowercase()}|${"%.3f".format(location.lat)}|${"%.3f".format(location.lng)}|${activeSet.sorted().joinToString(",")}"
        val memSearch = if (!forceRefresh) searchCache[sKey]?.takeIf { (t0 - it.timestamp) < searchCacheTtlMs && it.response.shops.isNotEmpty() }?.response else null
        val diskSearch = if (!forceRefresh && memSearch == null) withContext(Dispatchers.IO) { diskCache.getSearch(sKey) } else null
        val cachedHit = memSearch ?: diskSearch
        if (cachedHit != null) {
            cachedHit.platformCandidates.forEach { (p, list) ->
                list.forEach { shopCache[cacheKey(p, it.shopId)] = it }
            }
            val doneStages = listOf("meituan", "eleme", "jd").associateWith { p ->
                if (p !in activeSet) {
                    PlatformStageStatus(p, "已关闭", done = true, isWarning = false, count = 0)
                } else {
                    val cnt = cachedHit.platformCandidates[p]?.size ?: 0
                    val hasWarn = cachedHit.platformHints.containsKey(p) || cachedHit.errors.containsKey(p)
                    PlatformStageStatus(
                        p,
                        if (cnt > 0) "缓存·${cnt}店" else if (hasWarn) "待处理" else "0店",
                        done = true,
                        isWarning = hasWarn && cnt == 0,
                        count = cnt
                    )
                }
            }
            val hit = cachedHit.copy(elapsedMs = 1L)
            onPartial(hit, doneStages)
            return hit
        }
        pool.updateLocation(location.lat, location.lng)

        val companionCandidates = OfficialAppCompanionStore.findMatchingCandidatesForKeyword(kw)
        val errors = ConcurrentHashMap<String, String>()
        val hints = ConcurrentHashMap<String, String>()
        val byPlatform = ConcurrentHashMap<String, List<PlatformShopCandidate>>()
        val stages = ConcurrentHashMap<String, PlatformStageStatus>().apply {
            listOf("meituan", "eleme", "jd").forEach { p ->
                put(
                    p,
                    if (p in activeSet) PlatformStageStatus(p, "采集中", done = false)
                    else PlatformStageStatus(p, "已关闭", done = true, isWarning = false, count = 0)
                )
            }
        }
        val emitMutex = Mutex()

        suspend fun emitIncremental() {
            val snapPlatforms = byPlatform.toMap()
            val snapHints = hints.toMap()
            val snapErrors = errors.toMap()
            val snapStages = stages.toMap()
            val aggregated = withContext(Dispatchers.Default) {
                PlatformParsers.aggregateShops(snapPlatforms, kw)
            }
            val partialResp = ShopSearchResponse(
                elapsedMs = System.currentTimeMillis() - t0,
                shops = aggregated,
                errors = snapErrors,
                platformHints = snapHints,
                platformCandidates = snapPlatforms
            )
            emitMutex.withLock {
                withContext(Dispatchers.Main) {
                    onPartial(partialResp, snapStages)
                }
            }
        }

        withContext(Dispatchers.Main) {
            onPartial(
                ShopSearchResponse(elapsedMs = 0L, shops = emptyList()),
                stages.toMap()
            )
        }

        try {
            coroutineScope {
                val mtJob = async {
                    if ("meituan" !in activeSet) {
                        val cmp = companionCandidates["meituan"].orEmpty()
                        if (cmp.isNotEmpty()) {
                            byPlatform["meituan"] = cmp
                            cmp.forEach { shopCache[cacheKey("meituan", it.shopId)] = it }
                            stages["meituan"] = PlatformStageStatus("meituan", "官方App·${cmp.size}店", done = true, count = cmp.size)
                            emitIncremental()
                        }
                        return@async
                    }
                    runCatching {
                        val (usedVd, vdShops) = trySearchPlatformViaVirtualDisplay("meituan", kw)
                        when {
                            usedVd && vdShops.isNotEmpty() -> vdShops to null
                            usedVd && !pool.hasLoginCookie("meituan") ->
                                emptyList<PlatformShopCandidate>() to "美团虚拟屏暂未截获门店，请确认美团 App 已登录且定位开启（或关闭虚拟屏走 WebView）"
                            usedVd ->
                                emptyList<PlatformShopCandidate>() to "美团官方App虚拟屏本轮未截获门店，未自动回落网页请求（可稍后重试）"
                            else -> searchMeituan(kw)
                        }
                    }
                        .onSuccess { (rawList, hint) ->
                            val cmp = companionCandidates["meituan"].orEmpty()
                            val list = if (rawList.isNotEmpty()) rawList else cmp
                            byPlatform["meituan"] = list
                            list.forEach { shopCache[cacheKey("meituan", it.shopId)] = it }
                            if (rawList.isEmpty() && cmp.isNotEmpty()) {
                                stages["meituan"] = PlatformStageStatus("meituan", "官方App·${cmp.size}店", done = true, count = cmp.size)
                            } else {
                                if (!hint.isNullOrBlank()) {
                                    hints["meituan"] = hint
                                } else if (list.isEmpty()) {
                                    hints["meituan"] = "美团暂未返回门店，可点上方『美团』检查登录或用官方 App 抄价"
                                }
                                val warn = !hint.isNullOrBlank() && list.isEmpty()
                                val lbl = when {
                                    list.isNotEmpty() -> "${list.size}店"
                                    hint?.contains("登录") == true -> "未登录"
                                    hint?.contains("验证") == true || hint?.contains("冷却") == true -> "需验证"
                                    else -> "0店"
                                }
                                stages["meituan"] = PlatformStageStatus("meituan", lbl, done = true, isWarning = warn, count = list.size)
                            }
                        }
                        .onFailure {
                            Log.w(tag, "meituan search failed", it)
                            val cmp = companionCandidates["meituan"].orEmpty()
                            if (cmp.isNotEmpty()) {
                                byPlatform["meituan"] = cmp
                                cmp.forEach { c -> shopCache[cacheKey("meituan", c.shopId)] = c }
                                stages["meituan"] = PlatformStageStatus("meituan", "官方App·${cmp.size}店", done = true, count = cmp.size)
                            } else {
                                errors["meituan"] = it.message ?: "美团检索超时"
                                stages["meituan"] = PlatformStageStatus("meituan", "超时", done = true, isWarning = true)
                            }
                        }
                    pool.scheduleIdleSleep("meituan", 2600L)
                    emitIncremental()
                }

                val eleJob = async {
                    if ("eleme" !in activeSet) {
                        val cmp = companionCandidates["eleme"].orEmpty()
                        if (cmp.isNotEmpty()) {
                            byPlatform["eleme"] = cmp
                            cmp.forEach { shopCache[cacheKey("eleme", it.shopId)] = it }
                            stages["eleme"] = PlatformStageStatus("eleme", "官方App·${cmp.size}店", done = true, count = cmp.size)
                            emitIncremental()
                        }
                        return@async
                    }
                    delay(150L)
                    runCatching {
                        val (usedVd, vdShops) = trySearchPlatformViaVirtualDisplay("eleme", kw)
                        when {
                            usedVd && vdShops.isNotEmpty() -> vdShops to null
                            usedVd && !pool.hasLoginCookie("eleme") ->
                                emptyList<PlatformShopCandidate>() to "饿了么虚拟屏暂未截获门店，请确认饿了么 App 已登录且定位开启（或关闭虚拟屏走 WebView）"
                            else -> searchEleme(kw, location)
                        }
                    }
                        .onSuccess { (rawList, hint) ->
                            val cmp = companionCandidates["eleme"].orEmpty()
                            val list = if (rawList.isNotEmpty()) rawList else cmp
                            byPlatform["eleme"] = list
                            list.forEach { shopCache[cacheKey("eleme", it.shopId)] = it }
                            if (rawList.isEmpty() && cmp.isNotEmpty()) {
                                stages["eleme"] = PlatformStageStatus("eleme", "官方App·${cmp.size}店", done = true, count = cmp.size)
                            } else {
                                if (!hint.isNullOrBlank()) {
                                    hints["eleme"] = hint
                                } else if (list.isEmpty()) {
                                    hints["eleme"] = "饿了么暂未抽出门店，可点上方『饿了么』检查页面或用官方 App 抄价"
                                }
                                val warn = !hint.isNullOrBlank() && list.isEmpty()
                                val lbl = when {
                                    list.isNotEmpty() -> "${list.size}店"
                                    hint?.contains("登录") == true -> "未登录"
                                    hint?.contains("验证") == true || hint?.contains("冷却") == true -> "需验证"
                                    else -> "0店"
                                }
                                stages["eleme"] = PlatformStageStatus("eleme", lbl, done = true, isWarning = warn, count = list.size)
                            }
                        }
                        .onFailure {
                            Log.w(tag, "eleme search failed", it)
                            val cmp = companionCandidates["eleme"].orEmpty()
                            if (cmp.isNotEmpty()) {
                                byPlatform["eleme"] = cmp
                                cmp.forEach { c -> shopCache[cacheKey("eleme", c.shopId)] = c }
                                stages["eleme"] = PlatformStageStatus("eleme", "官方App·${cmp.size}店", done = true, count = cmp.size)
                            } else {
                                errors["eleme"] = it.message ?: "饿了么检索超时"
                                stages["eleme"] = PlatformStageStatus("eleme", "超时", done = true, isWarning = true)
                            }
                        }
                    pool.scheduleIdleSleep("eleme", 2600L)
                    emitIncremental()
                }

                val jdJob = async {
                    if ("jd" !in activeSet) {
                        val cmp = companionCandidates["jd"].orEmpty()
                        if (cmp.isNotEmpty()) {
                            byPlatform["jd"] = cmp
                            cmp.forEach { shopCache[cacheKey("jd", it.shopId)] = it }
                            stages["jd"] = PlatformStageStatus("jd", "官方App·${cmp.size}店", done = true, count = cmp.size)
                            emitIncremental()
                        }
                        return@async
                    }
                    delay(300L)
                    runCatching {
                        val (usedVd, vdShops) = trySearchPlatformViaVirtualDisplay("jd", kw)
                        val userNotInBeijing = !location.address.contains("北京") && !(location.lat in 39.4..40.6 && location.lng in 115.7..117.2)
                        val looksLikeBeijingFallback = userNotInBeijing && vdShops.isNotEmpty() &&
                            vdShops.none { it.shopName.contains(kw, ignoreCase = true) } &&
                            vdShops.count { it.shopName.contains("北京") || it.shopName.contains("朝阳") || it.shopName.contains("三里屯") } >= 2
                        when {
                            usedVd && vdShops.isNotEmpty() && !looksLikeBeijingFallback -> vdShops to null
                            usedVd && looksLikeBeijingFallback ->
                                emptyList<PlatformShopCandidate>() to "京东当前返回北京默认门店（定位未同步到当前位置），请点「重搜」或检查京东秒送收货地址"
                            usedVd && !pool.hasLoginCookie("jd") ->
                                emptyList<PlatformShopCandidate>() to "京东虚拟屏暂未截获门店，请确认京东 App 已登录并允许 LSPosed 作用域（或关闭虚拟屏走 WebView）"
                            else -> searchJd(kw)
                        }
                    }
                        .onSuccess { (rawList, hint) ->
                            val cmp = companionCandidates["jd"].orEmpty()
                            val list = if (rawList.isNotEmpty()) rawList else cmp
                            byPlatform["jd"] = list
                            list.forEach { shopCache[cacheKey("jd", it.shopId)] = it }
                            if (rawList.isEmpty() && cmp.isNotEmpty()) {
                                stages["jd"] = PlatformStageStatus("jd", "官方App·${cmp.size}店", done = true, count = cmp.size)
                            } else {
                                if (!hint.isNullOrBlank()) {
                                    hints["jd"] = hint
                                } else if (list.isEmpty()) {
                                    hints["jd"] = "京东附近未找到该店，可点上方『京东』切换收货地址或用官方 App 抄价"
                                }
                                val warn = !hint.isNullOrBlank() && list.isEmpty()
                                val lbl = when {
                                    list.isNotEmpty() -> "${list.size}店"
                                    hint?.contains("登录") == true -> "未登录"
                                    hint?.contains("验证") == true || hint?.contains("冷却") == true -> "需验证"
                                    else -> "0店"
                                }
                                stages["jd"] = PlatformStageStatus("jd", lbl, done = true, isWarning = warn, count = list.size)
                            }
                        }
                        .onFailure {
                            Log.w(tag, "jd search failed", it)
                            val cmp = companionCandidates["jd"].orEmpty()
                            if (cmp.isNotEmpty()) {
                                byPlatform["jd"] = cmp
                                cmp.forEach { c -> shopCache[cacheKey("jd", c.shopId)] = c }
                                stages["jd"] = PlatformStageStatus("jd", "官方App·${cmp.size}店", done = true, count = cmp.size)
                            } else {
                                errors["jd"] = it.message ?: "京东检索超时"
                                stages["jd"] = PlatformStageStatus("jd", "超时", done = true, isWarning = true)
                            }
                        }
                    pool.scheduleIdleSleep("jd", 2600L)
                    emitIncremental()
                }

                mtJob.await()
                eleJob.await()
                jdJob.await()
            }
        } finally {
            pool.scheduleIdleSleepAll(2600L)
        }

        val aggregated = aggregateAndOptionallyAiAlignShops(kw, byPlatform)

        val resp = ShopSearchResponse(
            elapsedMs = System.currentTimeMillis() - t0,
            shops = aggregated,
            errors = errors.toMap(),
            platformHints = hints.toMap(),
            platformCandidates = byPlatform.toMap()
        )
        val allEnabledFound = activeSet.all { !byPlatform[it].isNullOrEmpty() }
        if (aggregated.isNotEmpty() && allEnabledFound && errors.isEmpty() && hints.values.none {
                it.contains("验证") || it.contains("限流") || it.contains("风控") ||
                    it.contains("尚未登录") || it.contains("暂未截获") || it.contains("未找到") || it.contains("默认门店")
            }
        ) {
            searchCache[sKey] = CachedSearch(resp, System.currentTimeMillis())
            withContext(Dispatchers.IO) { diskCache.putSearch(sKey, resp) }
        }
        withContext(Dispatchers.Main) {
            onPartial(resp, stages.toMap())
        }
        return resp
    }

    private suspend fun aggregateAndOptionallyAiAlignShops(
        kw: String,
        byPlatform: Map<String, List<PlatformShopCandidate>>
    ): List<AggregatedShop> {
        val ruleAggregated = withContext(Dispatchers.Default) {
            PlatformParsers.aggregateShops(byPlatform, kw)
        }
        val activePlatCount = byPlatform.values.count { it.isNotEmpty() }
        // 仅在 >=2 平台存在同一品牌尚未归并的分店时才调用 AI 门店对齐（并限制 10s 硬超时），避免无意义拖慢搜店速度
        val unmergedBrandPlats = mutableMapOf<String, MutableSet<String>>()
        ruleAggregated.filter { it.matchedCount < activePlatCount }.forEach { grp ->
            grp.platforms.forEach { (p, cand) ->
                val b = PlatformParsers.extractShopBrandAndBranch(cand.shopName, kw).brand
                if (b.isNotBlank()) {
                    unmergedBrandPlats.getOrPut(b) { mutableSetOf() }.add(p)
                }
            }
        }
        val hasMergeableSameBrand = activePlatCount >= 2 && unmergedBrandPlats.values.any { it.size >= 2 }
        return if (hasMergeableSameBrand && deepSeekAligner?.loadConfig()?.isReady == true) {
            val aiShops = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                deepSeekAligner.alignShops(kw, byPlatform)
            }
            if (aiShops != null && aiShops.first.isNotEmpty()) aiShops.first else ruleAggregated
        } else {
            ruleAggregated
        }
    }

    /**
     * 单平台精准补搜：用户完成某一家平台的登录或滑块验证返回后，只重查这一家（并优先复用刚在验证页自动加载出的 API 数据），
     * 完整保留另外两家正常平台的门店结果，彻底杜绝「验证一家、重刷三家导致另两家也掉进验证码」的死循环。
     */
    suspend fun retryPlatformSearch(
        platform: String,
        keyword: String,
        location: GeoLocation,
        previous: ShopSearchResponse?,
        reuseRecentSince: Long = 0L,
        enabledPlatforms: Set<String> = setOf("meituan", "eleme", "jd")
    ): ShopSearchResponse {
        val kw = keyword.trim()
        if (kw.isBlank() || previous == null) {
            return searchShopsStreaming(kw, location, enabledPlatforms = enabledPlatforms) { _, _ -> }
        }
        val t0 = System.currentTimeMillis()
        pool.updateLocation(location.lat, location.lng)

        val byPlatform = LinkedHashMap<String, List<PlatformShopCandidate>>(previous.platformCandidates)
        val hints = LinkedHashMap<String, String>(previous.platformHints)
        val errors = LinkedHashMap<String, String>(previous.errors)
        hints.remove(platform)
        errors.remove(platform)

        runCatching {
            when (platform) {
                "meituan" -> searchMeituan(kw, reuseRecentSince)
                "eleme" -> searchEleme(kw, location, reuseRecentSince)
                "jd" -> searchJd(kw, reuseRecentSince)
                else -> emptyList<PlatformShopCandidate>() to null
            }
        }.onSuccess { (list, hint) ->
            byPlatform[platform] = list
            list.forEach { shopCache[cacheKey(platform, it.shopId)] = it }
            if (!hint.isNullOrBlank()) {
                hints[platform] = hint
            } else if (list.isEmpty()) {
                hints[platform] = "${platformCn(platform)}暂未返回门店，可点上方『${platformCn(platform)}』检查定位"
            }
        }.onFailure {
            Log.w(tag, "$platform single retry failed", it)
            errors[platform] = it.message ?: "${platformCn(platform)}检索超时"
        }

        val aggregated = aggregateAndOptionallyAiAlignShops(kw, byPlatform)
        val resp = ShopSearchResponse(
            elapsedMs = System.currentTimeMillis() - t0,
            shops = aggregated,
            errors = errors.toMap(),
            platformHints = hints.toMap(),
            platformCandidates = byPlatform.toMap()
        )
        val activeSet = enabledPlatforms.ifEmpty { setOf("meituan", "eleme", "jd") }
        val sKey = "${kw.lowercase()}|${"%.3f".format(location.lat)}|${"%.3f".format(location.lng)}|${activeSet.sorted().joinToString(",")}"
        val allEnabledFound = activeSet.all { !byPlatform[it].isNullOrEmpty() }
        if (aggregated.isNotEmpty() && allEnabledFound && errors.isEmpty() && hints.values.none {
                it.contains("验证") || it.contains("限流") || it.contains("风控") ||
                    it.contains("尚未登录") || it.contains("暂未截获") || it.contains("未找到") || it.contains("默认门店")
            }
        ) {
            searchCache[sKey] = CachedSearch(resp, System.currentTimeMillis())
            withContext(Dispatchers.IO) { diskCache.putSearch(sKey, resp) }
        }
        return resp
    }

    private suspend fun searchMeituan(keyword: String, reuseRecentSince: Long = 0L): Pair<List<PlatformShopCandidate>, String?> {
        if (isInRiskCooldown("meituan")) {
            return emptyList<PlatformShopCandidate>() to "美团处于安全验证冷却保护中，请点「去验证」完成验证后即自动恢复"
        }
        // 若用户刚在验证浮层滑完滑块，页面自动回跳并已抓到 globalpage 有效响应，直接零导航复用！
        if (reuseRecentSince > 0L) {
            val recent = pool.findRecentApi("meituan", reuseRecentSince) { ev ->
                ev.url.contains("openh5/search/globalpage", ignoreCase = true) && !ev.body.contains("verify.meituan.com")
            }
            if (recent != null) {
                val parsed = PlatformParsers.parseMeituanSearch(recent.body)
                if (parsed.isNotEmpty()) {
                    pool.clearPendingVerifyUrl("meituan")
                    return parsed to null
                }
            }
        }
        val since = System.currentTimeMillis()
        val enc = urlEncode(keyword)
        val searchUrl = "https://h5.waimai.meituan.com/waimai/mindex/searchresults" +
            "?queryType=12002&keyword=$enc&entranceId=0&qwTypeId=11002&mode=search"
        pool.navigate("meituan", searchUrl)
        val ev = pool.awaitNextApi("meituan", since, 3800L) { url ->
            url.contains("openh5/search/globalpage", ignoreCase = true)
        }
        if (ev != null) {
            if (ev.body.contains("verify.meituan.com")) {
                pool.setPendingVerifyUrl("meituan", extractVerifyUrlFromBody("meituan", ev.body))
                markRiskCooldown("meituan")
                return emptyList<PlatformShopCandidate>() to "美团需要安全滑块验证，点「去验证」完成验证后返回即可单独恢复美团"
            }
            val fromApi = withContext(Dispatchers.Default) { PlatformParsers.parseMeituanSearch(ev.body) }
            if (fromApi.isNotEmpty()) {
                pool.clearPendingVerifyUrl("meituan")
                return fromApi to null
            }
        }
        if (pool.isLoginPage("meituan")) {
            return emptyList<PlatformShopCandidate>() to "美团尚未登录，点「去登录」完成后即可同步美团价格"
        }
        if (pool.isRiskPage("meituan")) {
            markRiskCooldown("meituan")
            return emptyList<PlatformShopCandidate>() to "美团需要安全滑块验证，点「去验证」完成验证后返回即可单独恢复美团"
        }
        val safeKw = jsEscape(keyword)
        repeat(5) { attempt ->
            val rawDom = pool.evalJs("meituan", "window.__waimaiExtractMeituanSearch('$safeKw')")
            val fromDom = PlatformParsers.parseMeituanDomSearch(rawDom)
            if (fromDom.isNotEmpty()) {
                pool.clearPendingVerifyUrl("meituan")
                return fromDom to null
            }
            if (pool.isRiskPage("meituan")) {
                markRiskCooldown("meituan")
                return emptyList<PlatformShopCandidate>() to "美团需要安全滑块验证，点「去验证」完成验证后返回即可单独恢复美团"
            }
            delay(if (attempt == 0) 900L else 800L)
        }
        return emptyList<PlatformShopCandidate>() to null
    }

    private suspend fun searchEleme(keyword: String, location: GeoLocation, reuseRecentSince: Long = 0L): Pair<List<PlatformShopCandidate>, String?> {
        if (isInRiskCooldown("eleme")) {
            return emptyList<PlatformShopCandidate>() to "饿了么处于安全验证冷却保护中，请点「去验证」完成验证后即自动恢复"
        }
        if (reuseRecentSince > 0L) {
            val recent = pool.findRecentApi("eleme", reuseRecentSince) { ev ->
                ev.url.contains("elemetinyapprecommend.recommend", ignoreCase = true) &&
                    ev.body.contains("\"restaurant\"") &&
                    !ev.body.contains("rgv587_flag")
            }
            if (recent != null) {
                val parsed = PlatformParsers.parseElemeMtopSearch(recent.body)
                if (parsed.isNotEmpty()) {
                    pool.clearPendingVerifyUrl("eleme")
                    return parsed to null
                }
            }
        }
        val since = System.currentTimeMillis()
        val enc = urlEncode(keyword)
        val referEnc = urlEncode("直接搜索")
        val resultUrl = "https://h5.ele.me/minisearch/result?from=mobile.default" +
            "&__locLat=${location.lat}&__locLng=${location.lng}" +
            "&entry_code=0&keyword=$enc&refer=$referEnc"
        pool.navigate("eleme", resultUrl)
        val ev = pool.awaitNextApiEvent("eleme", since, 9000L) { captured ->
            captured.url.contains("elemetinyapprecommend.recommend", ignoreCase = true) &&
                (captured.body.contains("\"restaurant\"") || captured.body.contains("rgv587_flag") || captured.body.contains("FAIL_SYS_USER_VALIDATE"))
        }
        if (ev != null) {
            if (ev.body.contains("rgv587_flag") || ev.body.contains("FAIL_SYS_USER_VALIDATE")) {
                pool.setPendingVerifyUrl("eleme", extractVerifyUrlFromBody("eleme", ev.body))
                markRiskCooldown("eleme")
                return emptyList<PlatformShopCandidate>() to "饿了么需要安全滑块验证，点「去验证」完成验证后返回即可单独恢复饿了么"
            }
            val fromMtop = withContext(Dispatchers.Default) { PlatformParsers.parseElemeMtopSearch(ev.body) }
            if (fromMtop.isNotEmpty()) {
                pool.clearPendingVerifyUrl("eleme")
                return fromMtop to null
            }
        }
        if (pool.isLoginPage("eleme")) {
            return emptyList<PlatformShopCandidate>() to "饿了么尚未登录，点「去登录」完成后即可同步饿了么价格"
        }
        if (pool.isRiskPage("eleme")) {
            markRiskCooldown("eleme")
            return emptyList<PlatformShopCandidate>() to "饿了么需要安全滑块验证，点「去验证」完成验证后返回即可单独恢复饿了么"
        }
        val safeKw = jsEscape(keyword)
        val rawDom = pool.evalJs("eleme", "window.__waimaiExtractElemeSearch('$safeKw')")
        return PlatformParsers.parseElemeDomSearch(rawDom) to null
    }

    private suspend fun isJdRiskPage(): Boolean = pool.isRiskPage("jd")
    private suspend fun isJdLoginPage(): Boolean = pool.isLoginPage("jd")

    private suspend fun searchJd(keyword: String, reuseRecentSince: Long = 0L): Pair<List<PlatformShopCandidate>, String?> {
        val riskHint = "京东需要安全滑块验证，点「去验证」完成拼图后返回即可单独同步京东价格"
        val loginHint = "京东尚未登录，点「去登录」登录京东账号后即可同步京东价格"
        val hasCookie = pool.hasLoginCookie("jd")

        if (!hasCookie && isJdLoginPage()) {
            return emptyList<PlatformShopCandidate>() to loginHint
        }
        if (!hasCookie) {
            // 未持有 pt_key/pt_pin 时绝不误给 3 分钟风控冷却，也无需空等 risk_handler -> plogin 重定向
            if (isJdRiskPage()) return emptyList<PlatformShopCandidate>() to loginHint
        }
        if (isInRiskCooldown("jd")) {
            val coolMsg = if (!hasCookie || isJdLoginPage()) loginHint else "京东处于安全校验冷却中，点「去验证」完成验证后即自动解锁"
            return emptyList<PlatformShopCandidate>() to coolMsg
        }
        if (hasCookie && isJdRiskPage()) {
            markRiskCooldown("jd")
            return emptyList<PlatformShopCandidate>() to riskHint
        }

        if (reuseRecentSince > 0L) {
            val recent = pool.findRecentApi("jd", reuseRecentSince) { ev ->
                ev.url.contains("search_lbsChannelSearch", ignoreCase = true)
            }
            if (recent != null) {
                val (parsed, baseH) = PlatformParsers.parseJdSearch(recent.body)
                if (parsed.isNotEmpty()) {
                    pool.clearPendingVerifyUrl("jd")
                    return parsed to baseH
                }
            }
        }

        val since = System.currentTimeMillis()
        val enc = urlEncode(keyword)
        val searchUrl = "https://hour.jd.com/mscenter/mssearch/result" +
            "?keyword=$enc&extParams=%7B%22hourlyGoChannelStyle%22%3A%221%22%7D"
        pool.navigate("jd", searchUrl)

        // 并发等待搜索响应与登录/风控跳转；若未登录且途径 risk_handler，等待跳转稳定至 plogin，绝不误判为风控滑块
        val ev = coroutineScope {
            val def = async {
                pool.awaitNextApi("jd", since, 9000L) { url ->
                    url.contains("search_lbsChannelSearch", ignoreCase = true)
                }
            }
            var waited = 0L
            while (def.isActive && waited < 9000L) {
                delay(350L)
                waited += 350L
                if (isJdLoginPage()) {
                    def.cancel()
                    break
                }
                if (isJdRiskPage()) {
                    if (!pool.hasLoginCookie("jd")) {
                        // 给 1.2s 让 risk_handler 自动 302 落到 plogin，再中止等待
                        delay(1200L)
                        def.cancel()
                        break
                    } else {
                        // 已登录态遇到 risk_handler，先观察 1.2s 确认是否自动通过或跳 plogin
                        delay(1200L)
                        if (isJdLoginPage() || isJdRiskPage()) {
                            def.cancel()
                            break
                        }
                    }
                }
            }
            if (def.isCancelled) null else runCatching { def.await() }.getOrNull()
        }

        val (shops, baseHint) = if (ev != null) {
            withContext(Dispatchers.Default) { PlatformParsers.parseJdSearch(ev.body) }
        } else {
            emptyList<PlatformShopCandidate>() to null
        }

        // 只要 search_lbsChannelSearch 已经成功返回真实门店，绝不因页面附属登录弹窗或延迟跳 plogin 而丢弃结果并误报未登录！
        if (shops.isNotEmpty()) {
            pool.clearPendingVerifyUrl("jd")
            return shops to baseHint
        }

        if (isJdLoginPage()) {
            return emptyList<PlatformShopCandidate>() to loginHint
        }
        if (isJdRiskPage()) {
            if (!pool.hasLoginCookie("jd")) {
                return emptyList<PlatformShopCandidate>() to loginHint
            }
            markRiskCooldown("jd")
            return emptyList<PlatformShopCandidate>() to riskHint
        }

        if (shops.isEmpty() && baseHint.isNullOrBlank()) {
            if (!pool.hasLoginCookie("jd")) {
                return emptyList<PlatformShopCandidate>() to loginHint
            }
            delay(850L)
            if (isJdLoginPage()) {
                return emptyList<PlatformShopCandidate>() to loginHint
            }
            if (isJdRiskPage()) {
                markRiskCooldown("jd")
                return emptyList<PlatformShopCandidate>() to riskHint
            }
        }

        val inspectRaw = runCatching { pool.evalJs("jd", "window.__waimaiInspectJdPage()") }.getOrDefault("")
        val inspectObj = runCatching {
            val unwrapped = PlatformParsers.unquoteJsString(inspectRaw)
            json.parseToJsonElement(unwrapped).jsonObject
        }.getOrNull()
        val jdAddr = inspectObj?.get("address")?.jsonPrimitive?.contentOrNull?.trim()
        val jdLoginRequired = inspectObj?.get("loginRequired")?.jsonPrimitive?.booleanOrNull == true
        val jdRiskBlocked = inspectObj?.get("riskBlocked")?.jsonPrimitive?.booleanOrNull == true
        val jdRiskReason = inspectObj?.get("riskReason")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

        if (shops.isEmpty() && (jdLoginRequired || !pool.hasLoginCookie("jd"))) {
            return shops to loginHint
        }
        if (jdRiskBlocked) {
            markRiskCooldown("jd")
            return shops to "京东需要安全滑块验证（${jdRiskReason.ifBlank { "合规安全校验" }}）：点「去验证」完成验证后点「完成并返回」即可单独解锁"
        }
        if (baseHint != null && (baseHint.contains("601") || baseHint.contains("安全限流"))) {
            markRiskCooldown("jd")
        }

        val isDefaultBeijingMismatch = !jdAddr.isNullOrBlank() &&
            (jdAddr.contains("朝阳公园") || jdAddr.contains("朝阳") || jdAddr.contains("北京")) &&
            !(pool.currentLat in 39.4..41.1 && pool.currentLng in 115.4..117.5)

        val hint = buildString {
            if (!baseHint.isNullOrBlank()) append(baseHint)
            if (isDefaultBeijingMismatch) {
                if (isNotEmpty()) append("；")
                append("京东当前地址: $jdAddr（点「去处理」可切回本地收货地址）")
            } else if (shops.isEmpty() && baseHint.isNullOrBlank() && !jdAddr.isNullOrBlank()) {
                append("京东附近暂未搜到该店（当前地址: $jdAddr，可点「去处理」确认地址或登录态）")
            }
        }.ifBlank { null }

        return shops to hint
    }

    private suspend fun unifyWithOptionalAi(
        shopName: String,
        menusByPlatform: Map<String, List<PlatformDish>>,
        notes: MutableList<String>
    ): List<UnifiedMenuItem> {
        val aligner = deepSeekAligner
        if (aligner != null && aligner.loadConfig().isReady) {
            val aiRes = aligner.alignMenus(shopName, menusByPlatform)
            if (aiRes != null) {
                notes.add(aiRes.second)
                return aiRes.first
            } else {
                notes.add("DeepSeek 调用超时或受限，已自动回退本地同规格对齐")
            }
        }
        return withContext(Dispatchers.Default) { PlatformParsers.unifyMenus(menusByPlatform) }
    }

    override suspend fun fetchMenu(shopIds: Map<String, String>, location: GeoLocation): MenuResponse {
        return fetchMenu(shopIds, location, forceRefresh = false)
    }

    suspend fun fetchMenu(
        shopIds: Map<String, String>,
        location: GeoLocation,
        forceRefresh: Boolean,
        targetPlatforms: Set<String>? = null,
        reuseRecentSince: Long = 0L,
        onPartial: ((MenuResponse, Map<String, PlatformStageStatus>, Boolean) -> Unit)? = null
    ): MenuResponse {
        data class MenuPart(val platform: String, val dishes: List<PlatformDish>, val notes: List<String>, val fromCache: Boolean = false)

        val now = System.currentTimeMillis()
        if (forceRefresh) {
            shopIds.forEach { (p, sid) ->
                if (targetPlatforms == null || p in targetPlatforms) {
                    val ck = cacheKey(p, sid)
                    menuPlatformCache.remove(ck)
                    diskCache.removePlatformMenu(ck)
                }
            }
        }

        val shopNameHint = listOf("meituan", "eleme", "jd")
            .mapNotNull { p -> shopIds[p]?.let { sid -> shopCache[cacheKey(p, sid)]?.shopName } }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()

        val liveMenus = ConcurrentHashMap<String, List<PlatformDish>>()
        val liveNotes = ConcurrentHashMap<String, List<String>>()
        val liveStages = ConcurrentHashMap<String, PlatformStageStatus>()
        val emitMutex = Mutex()

        // 0ms 秒开：先加载内存缓存、30 分钟本地磁盘缓存或热销预览菜，零白屏干等
        listOf("meituan", "eleme", "jd").forEach { p ->
            val sid = shopIds[p]
            if (sid != null) {
                val cKey = cacheKey(p, sid)
                val skipFetch = targetPlatforms != null && p !in targetPlatforms
                val mem = if (!forceRefresh || skipFetch) menuPlatformCache[cKey]?.takeIf { skipFetch || now - it.timestamp < menuCacheTtlMs } else null
                val disk = if (mem == null && (!forceRefresh || skipFetch)) diskCache.getPlatformMenu(cKey) else null
                val cached = shopCache[cKey]
                when {
                    sid.startsWith("cmp_") -> {
                        val cmpDishes = cached?.previewDishes.orEmpty().ifEmpty {
                            OfficialAppCompanionStore.findMatchingShop(p, shopNameHint)?.dishes.orEmpty()
                        }
                        if (cmpDishes.isNotEmpty()) liveMenus[p] = cmpDishes
                        liveStages[p] = PlatformStageStatus(p, "官方App·${cmpDishes.size}道", done = true, count = cmpDishes.size)
                    }
                    mem != null -> {
                        liveMenus[p] = mem.dishes
                        liveStages[p] = PlatformStageStatus(p, "${mem.dishes.size}道", done = true, count = mem.dishes.size)
                    }
                    disk != null -> {
                        liveMenus[p] = disk.dishes
                        liveStages[p] = PlatformStageStatus(p, "缓存·${disk.dishes.size}道", done = true, count = disk.dishes.size)
                    }
                    skipFetch && !lastMenuByPlatform[p].isNullOrEmpty() -> {
                        val prev = lastMenuByPlatform[p]!!.toList()
                        liveMenus[p] = prev
                        liveStages[p] = PlatformStageStatus(p, "${prev.size}道", done = true, count = prev.size)
                    }
                    else -> {
                        if (cached != null && cached.previewDishes.isNotEmpty()) {
                            liveMenus[p] = cached.previewDishes
                        }
                        liveStages[p] = PlatformStageStatus(p, "拉取中", done = false)
                    }
                }
            }
        }

        suspend fun emitProgressive(aiStageNote: String? = null, isFinal: Boolean = false) {
            val cb = onPartial ?: return
            val menuSnap = liveMenus.mapValues { it.value.toList() }.filterValues { it.isNotEmpty() }
            val noteSnap = buildList {
                listOf("meituan", "eleme", "jd").forEach { p -> liveNotes[p]?.let { addAll(it) } }
                if (!aiStageNote.isNullOrBlank()) add(aiStageNote)
            }
            val stageSnap = liveStages.toMap()
            val unifiedNow = if (menuSnap.isNotEmpty()) {
                withContext(Dispatchers.Default) { PlatformParsers.unifyMenus(menuSnap) }
            } else {
                emptyList()
            }
            emitMutex.withLock {
                withContext(Dispatchers.Main) {
                    cb(MenuResponse(items = unifiedNow, fromCache = false, notes = noteSnap), stageSnap, isFinal)
                }
            }
        }

        if (onPartial != null) {
            emitProgressive(isFinal = false)
        }

        // 三家平台并发拉取整店菜单（每完成一家立刻增量回调上屏，支持仅补拉指定单平台，其余平台秒读本地缓存绝不重复请求防风控）
        val parts = try {
            coroutineScope {
            val mtDef = async {
                val pNotes = mutableListOf<String>()
                val sid = shopIds["meituan"]
                val mtList = mutableListOf<PlatformDish>()
                var hitCache = false
                if (sid != null) {
                    val cKey = cacheKey("meituan", sid)
                    val skipFetch = targetPlatforms != null && "meituan" !in targetPlatforms
                    val mem = if (!forceRefresh || skipFetch) menuPlatformCache[cKey]?.takeIf { skipFetch || now - it.timestamp < menuCacheTtlMs } else null
                    val disk = if (mem == null && (!forceRefresh || skipFetch)) withContext(Dispatchers.IO) { diskCache.getPlatformMenu(cKey) } else null
                    val cached = shopCache[cKey]
                    val mtShopName = cached?.shopName?.ifBlank { shopNameHint } ?: shopNameHint
                    if (sid.startsWith("cmp_")) {
                        val cmpDishes = cached?.previewDishes.orEmpty().ifEmpty {
                            OfficialAppCompanionStore.findMatchingShop("meituan", mtShopName)?.dishes.orEmpty()
                        }
                        mtList.addAll(cmpDishes)
                        pNotes.add("美团使用官方 App 伴侣收录（${cmpDishes.size} 项，0风控）")
                        hitCache = true
                    } else if (skipFetch && mem == null && disk == null && !lastMenuByPlatform["meituan"].isNullOrEmpty()) {
                        mtList.addAll(lastMenuByPlatform["meituan"]!!)
                        hitCache = true
                    } else if (mem != null) {
                        mtList.addAll(mem.dishes)
                        if (!skipFetch) pNotes.add("美团菜单命中本地缓存（${mem.dishes.size} 项，零请求）")
                        hitCache = true
                    } else if (disk != null) {
                        mtList.addAll(disk.dishes)
                        disk.updatedShop?.let { shopCache[cKey] = it }
                        if (disk.incompleteTags.isNotEmpty()) {
                            incompleteMeituanTags[sid] = disk.incompleteTags.map { it.tagId to it.tagName }
                        } else {
                            incompleteMeituanTags.remove(sid)
                        }
                        menuPlatformCache[cKey] = CachedPlatformMenu(disk.dishes, disk.notes, disk.timestamp)
                        if (!skipFetch) pNotes.add("美团菜单命中 30 分钟磁盘缓存（${disk.dishes.size} 项，零请求）")
                        hitCache = true
                    } else if (cached != null) {
                        mtList.addAll(cached.previewDishes)
                        val (usedVdMt, vdMtDishes) = tryFetchPlatformMenuViaVirtualDisplay("meituan", sid, cKey, mtShopName, cached, pNotes)
                        if (usedVdMt) {
                            if (vdMtDishes.isNotEmpty()) {
                                mtList.clear()
                                mtList.addAll(vdMtDishes)
                            }
                            incompleteMeituanTags.remove(sid)
                        } else if (isVirtualDisplayPrimaryForPlatform("meituan")) {
                            pNotes.add("美团官方App虚拟屏本轮暂未收齐，已保留预览/伴侣菜品（已停用自动 H5 菜单补拉防验证码）")
                        } else if (isInRiskCooldown("meituan") || pool.isRiskPage("meituan")) {
                            markRiskCooldown("meituan")
                            pNotes.add("美团需要安全滑块验证：点「去美团验证」或切「官方App抄价（0风控）」即可补齐美团菜单")
                        } else {
                            // 必须在美团 menu 页上下文调 openh5/v2/poi/food，避免在 searchresults 页上收到 code=1
                            val targetMenuUrl = cached.shopUrl?.takeIf { it.contains("/waimai/mindex/menu") }
                                ?: "https://h5.waimai.meituan.com/waimai/mindex/menu?mtShopId=-100&poi_id_str=${urlEncode(sid)}"
                            val curMtUrl = runCatching { pool.getCurrentUrl("meituan") }.getOrDefault("")
                            val alreadyOnMenu = curMtUrl.contains("/waimai/mindex/menu") && curMtUrl.contains(sid)
                            if (!alreadyOnMenu) {
                                pool.navigate("meituan", targetMenuUrl)
                                var waited = 0L
                                while (waited < 3600L) {
                                    delay(350L)
                                    waited += 350L
                                    if (pool.isRiskPage("meituan") || pool.isLoginPage("meituan")) break
                                    val ready = runCatching { pool.evalJs("meituan", "Boolean(window.H5guard)") }.getOrDefault("false")
                                    if (ready.contains("true")) break
                                }
                            } else {
                                delay(250L)
                            }
                            val wmPoiNum = cached.venderId?.takeIf { it.isNotBlank() && it.all(Char::isDigit) } ?: "-100"
                            // 智能温柔补全：首屏少于 45 道时自动慢速补拉最多 6 个主分类（550~850ms 间隔，真实 tag_type，遇风控立刻停手）
                            val payload = """{"poiIdStr":"${jsEscape(sid)}","wmPoiId":"${jsEscape(wmPoiNum)}","lat":${location.lat},"lng":${location.lng},"lazyMode":false}"""

                            var full: PlatformParsers.FullMenuParseResult? = null
                            var failReason = ""
                            var mtRiskHit = false
                            var mtLoginHit = false
                            if (pool.isLoginPage("meituan")) {
                                mtLoginHit = true
                                failReason = "美团尚未登录"
                            } else if (pool.isRiskPage("meituan")) {
                                mtRiskHit = true
                            } else {
                                repeat(2) { attempt ->
                                    if (!mtRiskHit && !mtLoginHit && (full == null || full!!.dishes.isEmpty())) {
                                        if (attempt > 0) {
                                            if (pool.isRiskPage("meituan")) {
                                                mtRiskHit = true
                                                return@repeat
                                            }
                                            if (pool.isLoginPage("meituan")) {
                                                mtLoginHit = true
                                                return@repeat
                                            }
                                            delay(900L)
                                        }
                                        val raw = runCatching {
                                            pool.invokeAction("meituan", "fetchMeituanFullMenu", payload, 22000L)
                                        }.getOrElse { e ->
                                            failReason = e.message ?: "调用超时"
                                            null
                                        }
                                        if (raw != null && (raw.contains("verify.meituan.com") || raw.contains("yoda") || raw.contains("\"riskHit\":true") || raw.contains("risk_blocked"))) {
                                            extractVerifyUrlFromBody("meituan", raw)?.let { pool.setPendingVerifyUrl("meituan", it) }
                                            mtRiskHit = true
                                        }
                                        if (raw != null && (raw.contains("\"loginHit\":true") || raw.contains("login_required"))) {
                                            mtLoginHit = true
                                        }
                                        if (!mtLoginHit && raw != null) {
                                            val parsed = runCatching {
                                                withContext(Dispatchers.Default) { PlatformParsers.parseMeituanFullMenu(raw) }
                                            }.getOrNull()
                                            if (parsed != null && parsed.dishes.isNotEmpty()) {
                                                full = parsed
                                            } else if (!mtRiskHit) {
                                                failReason = parsed?.notes?.firstOrNull() ?: failReason.ifBlank { "整店菜单响应为空" }
                                            }
                                        }
                                    }
                                }
                            }

                            val okFull = full
                            if (okFull != null && okFull.dishes.isNotEmpty()) {
                                mtList.clear()
                                mtList.addAll(okFull.dishes)
                                pNotes.addAll(okFull.notes)
                                if (mtRiskHit) {
                                    pNotes.add("美团部分后续分类触发限流，已保留已抓取的 ${okFull.dishes.size} 项商品")
                                } else {
                                    pool.clearPendingVerifyUrl("meituan")
                                }
                                val joinedPoiDiscounts = okFull.poiDiscountTexts.joinToString(" ")
                                val extraFr = PlatformParsers.parseFullReductionsFromText(joinedPoiDiscounts)
                                val extraCp = PlatformParsers.parseCouponsFromText(joinedPoiDiscounts)
                                val mergedFr = (cached.fullReductions + extraFr).distinctBy { "${it.threshold}_${it.discount}" }.sortedBy { it.threshold }
                                val mergedCp = (cached.coupons + extraCp).distinctBy { "${it.threshold}_${it.discount}" }
                                val mergedTags = (cached.promoTags + okFull.poiDiscountTexts.filter { it.length <= 18 }).distinct().take(8)
                                val updatedShop = cached.copy(
                                    minOrderPrice = okFull.poiMinOrder?.takeIf { v -> v > 0 } ?: cached.minOrderPrice,
                                    baseDeliveryFee = okFull.poiShippingFee ?: cached.baseDeliveryFee,
                                    originalDeliveryFee = maxOf(cached.originalDeliveryFee, okFull.poiShippingFee ?: cached.baseDeliveryFee),
                                    fullReductions = mergedFr,
                                    coupons = mergedCp,
                                    promoTags = mergedTags
                                )
                                shopCache[cKey] = updatedShop
                                menuPlatformCache[cKey] = CachedPlatformMenu(okFull.dishes, okFull.notes, System.currentTimeMillis())
                                if (okFull.incompleteTags.isNotEmpty()) {
                                    incompleteMeituanTags[sid] = okFull.incompleteTags
                                } else {
                                    incompleteMeituanTags.remove(sid)
                                }
                                withContext(Dispatchers.IO) {
                                    diskCache.putPlatformMenu(cKey, okFull.dishes, okFull.notes, updatedShop, okFull.incompleteTags)
                                }
                            } else if (mtLoginHit || pool.isLoginPage("meituan")) {
                                pNotes.add("美团尚未登录：点「去美团登录」或「官方App抄价」即可单独补拉美团菜单")
                            } else if (mtRiskHit || pool.isRiskPage("meituan")) {
                                markRiskCooldown("meituan")
                                pNotes.add("美团需要安全滑块验证：点「去美团验证」或切「官方App抄价（0风控）」即可补齐美团菜单")
                            } else {
                                pNotes.add("美团整店菜单暂未完整返回（$failReason），已先用预览热销菜兜底；可点「官方App抄价」零风控补齐")
                            }
                        }
                    }
                    if (!sid.startsWith("cmp_")) {
                        val mergedMt = mergeCompanionIntoPlatformDishes("meituan", mtShopName, mtList, cKey, pNotes)
                        if (mergedMt !== mtList) {
                            mtList.clear()
                            mtList.addAll(mergedMt)
                        }
                    }
                    if (mtList.isNotEmpty()) liveMenus["meituan"] = mtList.toList()
                    liveNotes["meituan"] = pNotes.toList()
                    val mtWarn = pNotes.any { it.contains("验证") || it.contains("尚未登录") || it.contains("暂未完整") }
                    liveStages["meituan"] = PlatformStageStatus(
                        platform = "meituan",
                        label = when {
                            pNotes.any { it.contains("尚未登录") } -> "未登录"
                            pNotes.any { it.contains("滑块验证") } -> "需验证"
                            mtList.isNotEmpty() -> "${mtList.size}道"
                            else -> "0道"
                        },
                        done = true,
                        isWarning = mtWarn,
                        count = mtList.size
                    )
                    pool.scheduleIdleSleep("meituan", 2600L)
                    if (!hitCache) emitProgressive(isFinal = false)
                }
                MenuPart("meituan", mtList, pNotes, hitCache)
            }

            val eleDef = async {
                val pNotes = mutableListOf<String>()
                val sid = shopIds["eleme"]
                val eleList = mutableListOf<PlatformDish>()
                var hitCache = false
                if (sid != null) {
                    val cKey = cacheKey("eleme", sid)
                    val skipFetch = targetPlatforms != null && "eleme" !in targetPlatforms
                    val mem = if (!forceRefresh || skipFetch) menuPlatformCache[cKey]?.takeIf { skipFetch || now - it.timestamp < menuCacheTtlMs } else null
                    val disk = if (mem == null && (!forceRefresh || skipFetch)) withContext(Dispatchers.IO) { diskCache.getPlatformMenu(cKey) } else null
                    val cached = shopCache[cKey]
                    val eleShopName = cached?.shopName?.ifBlank { shopNameHint } ?: shopNameHint
                    if (sid.startsWith("cmp_")) {
                        val cmpDishes = cached?.previewDishes.orEmpty().ifEmpty {
                            OfficialAppCompanionStore.findMatchingShop("eleme", eleShopName)?.dishes.orEmpty()
                        }
                        eleList.addAll(cmpDishes)
                        pNotes.add("饿了么使用官方 App 伴侣收录（${cmpDishes.size} 项，0风控）")
                        hitCache = true
                    } else if (skipFetch && mem == null && disk == null && !lastMenuByPlatform["eleme"].isNullOrEmpty()) {
                        eleList.addAll(lastMenuByPlatform["eleme"]!!)
                        hitCache = true
                    } else if (mem != null) {
                        eleList.addAll(mem.dishes)
                        if (!skipFetch) pNotes.add("饿了么菜单命中本地缓存（${mem.dishes.size} 项，零请求）")
                        hitCache = true
                    } else if (disk != null) {
                        eleList.addAll(disk.dishes)
                        disk.updatedShop?.let { shopCache[cKey] = it }
                        menuPlatformCache[cKey] = CachedPlatformMenu(disk.dishes, disk.notes, disk.timestamp)
                        if (!skipFetch) pNotes.add("饿了么菜单命中 30 分钟磁盘缓存（${disk.dishes.size} 项，零请求）")
                        hitCache = true
                    } else if (cached != null) {
                        eleList.addAll(cached.previewDishes)
                        val (usedVdEle, vdEleDishes) = tryFetchPlatformMenuViaVirtualDisplay("eleme", sid, cKey, eleShopName, cached, pNotes)
                        if (usedVdEle) {
                            if (vdEleDishes.isNotEmpty()) {
                                eleList.clear()
                                eleList.addAll(vdEleDishes)
                            }
                        } else if (isInRiskCooldown("eleme") || pool.isRiskPage("eleme")) {
                            markRiskCooldown("eleme")
                            pNotes.add("饿了么需要安全滑块验证：点「去饿了么验证」完成滑块后点「完成并返回」即可单独补拉饿了么菜单")
                        } else {
                            val since = System.currentTimeMillis()
                            // 若用户刚在验证浮层通过滑块并自动加载了门店 body，直接零导航复用！
                            var ev = if (reuseRecentSince > 0L) {
                                pool.findRecentApi("eleme", reuseRecentSince) { e ->
                                    e.url.contains("store.detail.body.query.v2", ignoreCase = true) &&
                                        !e.body.contains("rgv587_flag")
                                }
                            } else null
                            if (ev == null) {
                                val storeUrl = if (cached.shopUrl?.startsWith("https://h5.ele.me/") == true) {
                                    cached.shopUrl!!
                                } else {
                                    "https://h5.ele.me/2021001185671035/pages/ele-takeout-index/ele-takeout-index?shopId=${urlEncode(sid)}"
                                }
                                pool.navigate("eleme", storeUrl)
                                ev = pool.awaitNextApi("eleme", since, 13000L) { u ->
                                    u.contains("store.detail.body.query.v2", ignoreCase = true)
                                }
                            }
                            val eleRiskBody = ev != null && (ev.body.contains("rgv587_flag") || ev.body.contains("FAIL_SYS_USER_VALIDATE"))
                            if (eleRiskBody && ev != null) {
                                extractVerifyUrlFromBody("eleme", ev.body)?.let { pool.setPendingVerifyUrl("eleme", it) }
                            }
                            val parsed = if (eleRiskBody) null else ev?.let { e ->
                                runCatching {
                                    withContext(Dispatchers.Default) { PlatformParsers.parseElemeStoreMenu(e.body) }
                                }.getOrNull()
                            }
                            if (parsed != null && parsed.dishes.isNotEmpty()) {
                                pool.clearPendingVerifyUrl("eleme")
                                eleList.clear()
                                eleList.addAll(parsed.dishes)
                                pNotes.addAll(parsed.notes)
                                // 同步解析已随进店到达的 store.detail.head.query.v2，合并饿了么店头满减（如 25减5、28减10）与红包
                                val headSince = if (reuseRecentSince > 0L) minOf(since, reuseRecentSince) - 2000L else since - 2000L
                                val headEv = pool.findRecentApi("eleme", headSince) { e ->
                                    e.url.contains("store.detail.head.query.v2", ignoreCase = true)
                                } ?: pool.awaitNextApi("eleme", headSince, 1200L) { u ->
                                    u.contains("store.detail.head.query.v2", ignoreCase = true)
                                }
                                if (headEv != null) {
                                    val headPromo = runCatching {
                                        withContext(Dispatchers.Default) { PlatformParsers.parseElemeStoreHead(headEv.body) }
                                    }.getOrNull()
                                    if (headPromo != null) {
                                        val curShop = shopCache[cKey] ?: cached
                                        val mergedFr = (curShop.fullReductions + headPromo.fullReductions)
                                            .distinctBy { "${it.threshold}_${it.discount}" }
                                            .sortedBy { it.threshold }
                                        val mergedCp = (curShop.coupons + headPromo.coupons)
                                            .distinctBy { "${it.threshold}_${it.discount}" }
                                        val mergedTags = (curShop.promoTags + headPromo.promoTags).distinct().take(8)
                                        shopCache[cKey] = curShop.copy(
                                            fullReductions = mergedFr,
                                            coupons = mergedCp,
                                            promoTags = mergedTags,
                                            minOrderPrice = headPromo.minOrderPrice?.takeIf { it > 0 } ?: curShop.minOrderPrice,
                                            baseDeliveryFee = headPromo.baseDeliveryFee ?: curShop.baseDeliveryFee
                                        )
                                    }
                                }
                                menuPlatformCache[cKey] = CachedPlatformMenu(parsed.dishes, parsed.notes, System.currentTimeMillis())
                                withContext(Dispatchers.IO) {
                                    diskCache.putPlatformMenu(cKey, parsed.dishes, parsed.notes, shopCache[cKey])
                                }
                            } else if (eleRiskBody || pool.isRiskPage("eleme")) {
                                markRiskCooldown("eleme")
                                pNotes.add("饿了么需要安全滑块验证：点「去饿了么验证」或切「官方App抄价（0风控）」即可补齐饿了么菜单")
                            } else {
                                pNotes.add("饿了么整店菜单暂未完整返回，已先用预览热销菜兜底；可点「官方App抄价」零风控补齐")
                            }
                        }
                    }
                    if (!sid.startsWith("cmp_")) {
                        val mergedEle = mergeCompanionIntoPlatformDishes("eleme", eleShopName, eleList, cKey, pNotes)
                        if (mergedEle !== eleList) {
                            eleList.clear()
                            eleList.addAll(mergedEle)
                        }
                    }
                    if (eleList.isNotEmpty()) liveMenus["eleme"] = eleList.toList()
                    liveNotes["eleme"] = pNotes.toList()
                    val eleWarn = pNotes.any { it.contains("验证") || it.contains("尚未登录") || it.contains("暂未完整") }
                    liveStages["eleme"] = PlatformStageStatus(
                        platform = "eleme",
                        label = when {
                            pNotes.any { it.contains("滑块验证") } -> "需验证"
                            eleList.isNotEmpty() -> "${eleList.size}道"
                            else -> "0道"
                        },
                        done = true,
                        isWarning = eleWarn,
                        count = eleList.size
                    )
                    pool.scheduleIdleSleep("eleme", 2600L)
                    if (!hitCache) emitProgressive(isFinal = false)
                }
                MenuPart("eleme", eleList, pNotes, hitCache)
            }

            val jdDef = async {
                val pNotes = mutableListOf<String>()
                val sid = shopIds["jd"]
                var jdList = emptyList<PlatformDish>()
                var hitCache = false
                if (sid != null) {
                    val cKey = cacheKey("jd", sid)
                    val skipFetch = targetPlatforms != null && "jd" !in targetPlatforms
                    val mem = if (!forceRefresh || skipFetch) menuPlatformCache[cKey]?.takeIf { skipFetch || now - it.timestamp < menuCacheTtlMs } else null
                    val disk = if (mem == null && (!forceRefresh || skipFetch)) withContext(Dispatchers.IO) { diskCache.getPlatformMenu(cKey) } else null
                    val cached = shopCache[cKey]
                    val jdShopName = cached?.shopName?.ifBlank { shopNameHint } ?: shopNameHint
                    if (sid.startsWith("cmp_")) {
                        jdList = cached?.previewDishes.orEmpty().ifEmpty {
                            OfficialAppCompanionStore.findMatchingShop("jd", jdShopName)?.dishes.orEmpty()
                        }
                        pNotes.add("京东使用官方 App 伴侣收录（${jdList.size} 项，0风控）")
                        hitCache = true
                    } else if (skipFetch && mem == null && disk == null && !lastMenuByPlatform["jd"].isNullOrEmpty()) {
                        jdList = lastMenuByPlatform["jd"]!!.toList()
                        hitCache = true
                    } else if (mem != null) {
                        jdList = mem.dishes
                        if (!skipFetch) pNotes.add("京东菜单命中本地缓存（${mem.dishes.size} 项，免重复进店防风控）")
                        hitCache = true
                    } else if (disk != null) {
                        jdList = disk.dishes
                        disk.updatedShop?.let { shopCache[cKey] = it }
                        menuPlatformCache[cKey] = CachedPlatformMenu(disk.dishes, disk.notes, disk.timestamp)
                        if (!skipFetch) pNotes.add("京东菜单命中 30 分钟磁盘缓存（${disk.dishes.size} 项，零请求）")
                        hitCache = true
                    } else if (cached != null) {
                        jdList = cached.previewDishes
                        val (usedVdJd, vdJdDishes) = tryFetchPlatformMenuViaVirtualDisplay("jd", sid, cKey, jdShopName, cached, pNotes)
                        if (usedVdJd) {
                            if (vdJdDishes.isNotEmpty()) jdList = vdJdDishes
                        } else if (!pool.hasLoginCookie("jd") || isJdLoginPage()) {
                            pNotes.add("京东尚未登录：点「去京东登录」登录后返回即可单独补拉京东菜单")
                        } else if (isInRiskCooldown("jd") || isJdRiskPage()) {
                            markRiskCooldown("jd")
                            pNotes.add("京东需要安全滑块验证：点「去京东验证」完成拼图后返回即可单独补拉京东菜单")
                        } else {
                            val fullJdMap = LinkedHashMap<String, PlatformDish>()
                            var blocked601 = false
                            val storeUrl = cached.shopUrl
                            if (!storeUrl.isNullOrBlank()) {
                                val since = System.currentTimeMillis()
                                val curJdUrl = runCatching { pool.getCurrentUrl("jd") }.getOrDefault("")
                                if (curJdUrl.contains("storeId=$sid")) {
                                    pool.reload("jd")
                                } else {
                                    pool.navigate("jd", storeUrl)
                                }
                                val processed = Collections.newSetFromMap(IdentityHashMap<CapturedApiEvent, Boolean>())
                                val deadline = System.currentTimeMillis() + 13500L
                                var jdCatStep = 1
                                var emptyAdvanceStreak = 0

                                // 批次收集 + 温柔点选京东秒送门店左侧后续分类（最多 8 步），配合 recentEvents 防丢包缓存，拿到完整门店菜单
                                while (System.currentTimeMillis() < deadline && !blocked601) {
                                    val rem = deadline - System.currentTimeMillis()
                                    val waitMs = if (fullJdMap.isEmpty()) minOf(rem, 4200L) else minOf(rem, 1100L)
                                    if (waitMs <= 0L) break
                                    val ev = pool.awaitNextApiEvent("jd", since, waitMs) { e ->
                                        e !in processed &&
                                            (e.url.contains("shop_bpaas_prodlist", ignoreCase = true) ||
                                                e.url.contains("getShopMainFloor", ignoreCase = true) ||
                                                e.url.contains("shop_bpaas_popup_storeCoupon", ignoreCase = true))
                                    }
                                    if (ev == null) {
                                        if (fullJdMap.size < 85 && jdCatStep <= 8 && emptyAdvanceStreak < 3) {
                                            val advRes = runCatching {
                                                pool.evalJs("jd", "window.__waimaiAdvanceJdCategories($jdCatStep)")
                                            }.getOrDefault("")
                                            Log.d(tag, "JD advance step=$jdCatStep dishes=${fullJdMap.size} res=${advRes.take(120)}")
                                            jdCatStep++
                                            emptyAdvanceStreak++
                                            continue
                                        }
                                        break
                                    }
                                    processed.add(ev)
                                    emptyAdvanceStreak = 0

                                    if (ev.url.contains("shop_bpaas_prodlist", ignoreCase = true) ||
                                        ev.url.contains("getShopMainFloor", ignoreCase = true)
                                    ) {
                                        if (jdCode601Regex.containsMatchIn(ev.body)) blocked601 = true
                                        val beforeSize = fullJdMap.size
                                        val parsed = runCatching {
                                            withContext(Dispatchers.Default) { PlatformParsers.parseJdStoreProdList(ev.body) }
                                        }.getOrDefault(emptyList())
                                        parsed.forEach { d -> fullJdMap[d.skuId] = d }
                                        Log.d(tag, "JD parsed ${ev.url.substringAfter("functionId=").take(28)} -> +${fullJdMap.size - beforeSize} (total=${fullJdMap.size}, rawLen=${ev.body.length})")
                                    } else {
                                        val extraCoupons = withContext(Dispatchers.Default) {
                                            PlatformParsers.parseJdStoreCoupons(ev.body)
                                        }
                                        if (extraCoupons.isNotEmpty()) {
                                            val cur = shopCache[cKey] ?: cached
                                            val merged = (cur.coupons + extraCoupons).distinctBy { "${it.threshold}_${it.discount}" }
                                            shopCache[cKey] = cur.copy(coupons = merged)
                                        }
                                    }
                                }
                            }

                            val fullDishes = fullJdMap.values.toList()
                            if (fullDishes.isNotEmpty()) {
                                val seenNames = fullDishes.map { "${it.name}_${it.specLabel}" }.toMutableSet()
                                val extra = cached.previewDishes.filter { seenNames.add("${it.name}_${it.specLabel}") }
                                jdList = fullDishes + extra
                                val jdNote = "京东已汇总 ${jdList.size} 件商品（多批次与预览合并）"
                                pNotes.add(jdNote)
                                menuPlatformCache[cKey] = CachedPlatformMenu(jdList, listOf(jdNote), System.currentTimeMillis())
                                withContext(Dispatchers.IO) {
                                    diskCache.putPlatformMenu(cKey, jdList, listOf(jdNote), shopCache[cKey])
                                }
                            } else if (isJdLoginPage()) {
                                pNotes.add("京东尚未登录：点「去登录」或「官方App抄价」即可补拉京东菜单")
                            } else if (isJdRiskPage()) {
                                markRiskCooldown("jd")
                                pNotes.add("京东需要安全滑块验证：点「去验证」或切「官方App抄价（0风控）」即可补拉京东菜单")
                            } else if (blocked601) {
                                markRiskCooldown("jd")
                                pNotes.add("京东菜单接口当前返回 601（限流），已暂停重复请求防加重风控；可点「官方App抄价」零风控同步")
                            } else {
                                pNotes.add("京东暂未抓到完整门店菜单，已用预览商品；可点「官方App抄价」零风控补齐")
                            }
                        }
                    }
                    if (!sid.startsWith("cmp_")) {
                        jdList = mergeCompanionIntoPlatformDishes("jd", jdShopName, jdList, cKey, pNotes)
                    }
                    if (jdList.isNotEmpty()) liveMenus["jd"] = jdList
                    liveNotes["jd"] = pNotes.toList()
                    val jdWarn = pNotes.any { it.contains("验证") || it.contains("尚未登录") || it.contains("601") || it.contains("暂未抓到") }
                    liveStages["jd"] = PlatformStageStatus(
                        platform = "jd",
                        label = when {
                            pNotes.any { it.contains("尚未登录") } -> "未登录"
                            pNotes.any { it.contains("滑块验证") } -> "需验证"
                            jdList.isNotEmpty() -> "${jdList.size}道"
                            else -> "0道"
                        },
                        done = true,
                        isWarning = jdWarn,
                        count = jdList.size
                    )
                    pool.scheduleIdleSleep("jd", 2600L)
                    if (!hitCache) emitProgressive(isFinal = false)
                }
                MenuPart("jd", jdList, pNotes, hitCache)
            }

            listOf(mtDef.await(), eleDef.await(), jdDef.await())
            }
        } finally {
            pool.scheduleIdleSleepAll(2600L)
        }

        val allFromCache = parts.filter { shopIds[it.platform] != null }.let { active ->
            active.isNotEmpty() && active.all { it.fromCache }
        }

        val menusByPlatform = mutableMapOf<String, MutableList<PlatformDish>>()
        parts.forEach { part ->
            if (part.dishes.isNotEmpty()) menusByPlatform[part.platform] = part.dishes.toMutableList()
        }
        val notes = parts.flatMap { it.notes }.toMutableList()
        var resolvedShopName = ""
        for (p in listOf("meituan", "eleme", "jd")) {
            val sid = shopIds[p]
            val nm = if (sid != null) shopCache[cacheKey(p, sid)]?.shopName else null
            if (!nm.isNullOrBlank()) {
                resolvedShopName = nm
                break
            }
        }

        lastShopName = resolvedShopName
        lastMenuByPlatform.clear()
        menusByPlatform.forEach { (p, list) ->
            lastMenuByPlatform[p] = list.toMutableList()
        }

        // 先把规则对齐后的完整菜单立刻上屏（可立即选菜加购），若开启 DeepSeek 再无阻塞精排刷新
        val needAi = menusByPlatform.size >= 2 && deepSeekAligner?.loadConfig()?.isReady == true
        if (needAi && onPartial != null) {
            emitProgressive(aiStageNote = "DeepSeek 正在后台精排跨平台杯型（当前已可先选菜加购）...", isFinal = false)
        }

        val unified = if (needAi) {
            unifyWithOptionalAi(resolvedShopName, menusByPlatform, notes)
        } else {
            withContext(Dispatchers.Default) { PlatformParsers.unifyMenus(menusByPlatform) }
        }

        val finalResp = MenuResponse(items = unified, fromCache = allFromCache, notes = notes)
        if (onPartial != null) {
            withContext(Dispatchers.Main) {
                onPartial(finalResp, liveStages.toMap(), true)
            }
        }
        return finalResp
    }

    /**
     * 使用 DeepSeek 或规则引擎重新对齐当前门店已拉取的菜单（配置完 API Key 后可一键触发）。
     */
    suspend fun realignCurrentMenu(shopName: String): MenuResponse {
        val targetName = shopName.ifBlank { lastShopName }
        val notes = mutableListOf<String>()
        val unified = unifyWithOptionalAi(targetName, lastMenuByPlatform.mapValues { it.value.toList() }, notes)
        return MenuResponse(items = unified, fromCache = false, notes = notes)
    }

    /**
     * 模式 A 按需单分类加载：仅在用户主动点开美团未展开的分类时发起 1 次单独 menuproducts 请求，彻底消除进店 12 连 POST 风控。
     */
    suspend fun fetchMeituanCategoryOnDemand(
        shopId: String,
        tagId: String,
        tagName: String,
        location: GeoLocation,
        shopName: String
    ): MenuResponse {
        val notes = mutableListOf<String>()
        val cKey = cacheKey("meituan", shopId)
        val cached = shopCache[cKey]
        if (isInRiskCooldown("meituan") || pool.isRiskPage("meituan")) {
            notes.add("美团正处于安全校验或冷却中，可先切「官方App抄价（0风控）」")
            val cur = withContext(Dispatchers.Default) { PlatformParsers.unifyMenus(lastMenuByPlatform.mapValues { it.value.toList() }) }
            return MenuResponse(items = cur, fromCache = false, notes = notes)
        }

        try {
            val wmPoiNum = cached?.venderId?.takeIf { it.isNotBlank() && it.all(Char::isDigit) } ?: "-100"
            val curMtUrl = runCatching { pool.getCurrentUrl("meituan") }.getOrDefault("")
            if (!curMtUrl.contains("/waimai/mindex/menu") || !curMtUrl.contains(shopId)) {
                val targetMenuUrl = cached?.shopUrl?.takeIf { it.contains("/waimai/mindex/menu") }
                    ?: "https://h5.waimai.meituan.com/waimai/mindex/menu?mtShopId=-100&poi_id_str=${urlEncode(shopId)}"
                pool.navigate("meituan", targetMenuUrl)
                delay(1400L)
            }
            val payload = """{"poiIdStr":"${jsEscape(shopId)}","wmPoiId":"${jsEscape(wmPoiNum)}","tagId":"${jsEscape(tagId)}","tagName":"${jsEscape(tagName)}","lat":${location.lat},"lng":${location.lng}}"""
            val raw = runCatching {
                pool.invokeAction("meituan", "fetchMeituanSingleCategory", payload, 15000L)
            }.getOrNull()

            if (raw != null && (raw.contains("verify.meituan.com") || raw.contains("\"riskHit\":true"))) {
                extractVerifyUrlFromBody("meituan", raw)?.let { pool.setPendingVerifyUrl("meituan", it) }
                markRiskCooldown("meituan")
                notes.add("美团加载分类「$tagName」触发安全校验，可点「去验证」或「官方App抄价」")
            } else if (raw != null) {
                val parsed = withContext(Dispatchers.Default) { PlatformParsers.parseMeituanFullMenu(raw) }
                if (parsed.dishes.isNotEmpty()) {
                    mergeExtraDishes("meituan", parsed.dishes, notes)
                    val remain = incompleteMeituanTags[shopId].orEmpty().filterNot { it.first == tagId || it.second == tagName }
                    if (remain.isEmpty()) incompleteMeituanTags.remove(shopId) else incompleteMeituanTags[shopId] = remain
                    val fullMt = lastMenuByPlatform["meituan"]?.toList().orEmpty()
                    menuPlatformCache[cKey] = CachedPlatformMenu(fullMt, notes.toList(), System.currentTimeMillis())
                    withContext(Dispatchers.IO) {
                        diskCache.putPlatformMenu(cKey, fullMt, notes.toList(), shopCache[cKey], remain)
                    }
                } else {
                    notes.add("分类「$tagName」暂无更多新菜品")
                }
            }
        } finally {
            pool.scheduleIdleSleep("meituan", 2600L)
        }

        val unified = unifyWithOptionalAi(shopName.ifBlank { lastShopName }, lastMenuByPlatform.mapValues { it.value.toList() }, notes)
        return MenuResponse(items = unified, fromCache = false, notes = notes)
    }

    /**
     * 模式 B 回流合流：用户从官方美团/饿了么/京东 App 切回 WaimaiHub 时，自动把伴侣刚采集到的菜品、配送费与满减合并进当前门店。
     */
    suspend fun mergeCompanionIntoCurrentMenu(shop: AggregatedShop): CompanionMergeResult? {
        var changed = false
        val notes = mutableListOf<String>()
        val syncedPlatforms = LinkedHashMap<String, Int>()
        val updatedPlatforms = LinkedHashMap<String, PlatformShopCandidate>(shop.platforms)

        listOf("meituan", "eleme", "jd").forEach { p ->
            val snap = OfficialAppCompanionStore.findMatchingShop(p, shop.displayName) ?: return@forEach
            if (snap.dishes.isEmpty()) return@forEach

            val existingCand = updatedPlatforms[p]
            val cKey = if (existingCand != null) {
                cacheKey(p, existingCand.shopId)
            } else {
                val synthetic = OfficialAppCompanionStore.toPlatformShopCandidate(snap)
                updatedPlatforms[p] = synthetic
                val k = cacheKey(p, synthetic.shopId)
                shopCache[k] = synthetic
                changed = true
                k
            }

            val curList = lastMenuByPlatform.getOrPut(p) { mutableListOf() }
            val existingKeys = curList.map { "${it.name.trim().lowercase()}_${it.specLabel}" }.toMutableSet()
            var added = 0
            snap.dishes.forEach { d ->
                val dk = "${d.name.trim().lowercase()}_${d.specLabel}"
                if (existingKeys.add(dk)) {
                    curList.add(d)
                    added++
                }
            }

            val curShop = shopCache[cKey]
            if (curShop != null) {
                val mergedFr = (curShop.fullReductions + snap.fullReductions).distinctBy { "${it.threshold}_${it.discount}" }.sortedBy { it.threshold }
                val mergedCp = (curShop.coupons + snap.coupons).distinctBy { "${it.threshold}_${it.discount}" }
                val mergedTags = (curShop.promoTags + snap.promoTags).distinct().take(8)
                val nextShop = curShop.copy(
                    minOrderPrice = curShop.minOrderPrice.takeIf { it > 0.0 } ?: snap.minOrderPrice,
                    baseDeliveryFee = if (curShop.baseDeliveryFee > 0.0) curShop.baseDeliveryFee else snap.baseDeliveryFee,
                    fullReductions = mergedFr,
                    coupons = mergedCp,
                    promoTags = mergedTags
                )
                shopCache[cKey] = nextShop
                updatedPlatforms[p] = nextShop
            }

            if (added > 0 || existingCand == null) {
                changed = true
                syncedPlatforms[p] = curList.size
                if (added > 0) {
                    notes.add("已从官方 ${platformCn(p)} App 同步 +$added 项商品报价（0风控）")
                }
            }
        }

        if (!changed) return null
        val updatedShop = shop.copy(
            platforms = updatedPlatforms.toMap(),
            matchedCount = updatedPlatforms.size
        )
        val unified = unifyWithOptionalAi(updatedShop.displayName, lastMenuByPlatform.mapValues { it.value.toList() }, notes)
        return CompanionMergeResult(
            shop = updatedShop,
            menu = MenuResponse(items = unified, fromCache = false, notes = notes),
            syncedPlatforms = syncedPlatforms.toMap()
        )
    }

    /**
     * 补查任意单品：通过「店名 + 单品名(含杯型)」向美团/饿了么/京东精准查价并合并到当前统一菜单。
     */
    suspend fun searchExtraDish(
        shop: AggregatedShop,
        dishKeyword: String,
        location: GeoLocation
    ): MenuResponse {
        val dk = dishKeyword.trim()
        if (dk.isBlank()) {
            return MenuResponse(items = PlatformParsers.unifyMenus(lastMenuByPlatform))
        }
        val shortShop = PlatformParsers.normalizeShopKey(shop.displayName).ifBlank { shop.displayName.take(6) }
        val query = "$shortShop $dk"
        val notes = mutableListOf<String>()

        coroutineScope {
            val mtJob = async {
                if (!shop.platforms.containsKey("meituan")) return@async emptyList<PlatformDish>()
                fetchSinglePlatformDishCandidates("meituan", shop.platforms["meituan"]!!.shopId, shortShop, query, location)
            }
            val eleJob = async {
                if (!shop.platforms.containsKey("eleme")) return@async emptyList<PlatformDish>()
                fetchSinglePlatformDishCandidates("eleme", shop.platforms["eleme"]!!.shopId, shortShop, query, location)
            }
            val jdJob = async {
                if (!shop.platforms.containsKey("jd")) return@async emptyList<PlatformDish>()
                fetchSinglePlatformDishCandidates("jd", shop.platforms["jd"]!!.shopId, shortShop, query, location)
            }

            mergeExtraDishes("meituan", mtJob.await(), notes)
            mergeExtraDishes("eleme", eleJob.await(), notes)
            mergeExtraDishes("jd", jdJob.await(), notes)
        }

        if (notes.isEmpty()) {
            notes.add("未查到更多含「$dk」的新单品")
        }
        val unified = unifyWithOptionalAi(shop.displayName, lastMenuByPlatform.mapValues { it.value.toList() }, notes)
        return MenuResponse(items = unified, fromCache = false, notes = notes)
    }

    private fun mergeExtraDishes(platform: String, found: List<PlatformDish>, notes: MutableList<String>) {
        if (found.isEmpty()) return
        val cur = lastMenuByPlatform.getOrPut(platform) { mutableListOf() }
        val existingKeys = cur.map { "${it.name}_${it.specLabel}_${it.price}" }.toMutableSet()
        var added = 0
        found.forEach { d ->
            if (existingKeys.add("${d.name}_${d.specLabel}_${d.price}")) {
                cur.add(0, d)
                added++
            }
        }
        if (added > 0) notes.add("${platformCn(platform)}补查新增 $added 件")
    }

    private suspend fun fetchSinglePlatformDishCandidates(
        platform: String,
        targetShopId: String,
        shortShop: String,
        query: String,
        location: GeoLocation
    ): List<PlatformDish> {
        return runCatching {
            if (isInRiskCooldown(platform) || pool.isBlockedPage(platform)) {
                return@runCatching emptyList()
            }
            val shops = when (platform) {
                "meituan" -> searchMeituan(query).first
                "eleme" -> searchEleme(query, location).first
                "jd" -> searchJd(query).first
                else -> emptyList()
            }
            val matchedShop = shops.firstOrNull { it.shopId == targetShopId }
                ?: shops.firstOrNull { PlatformParsers.textSimilarity(PlatformParsers.normalizeShopKey(it.shopName), shortShop) >= 0.55 }
                ?: shops.firstOrNull()
            matchedShop?.previewDishes.orEmpty()
        }.getOrDefault(emptyList())
    }

    override suspend fun compareQuote(
        shopName: String,
        shopIds: Map<String, String>,
        items: List<SelectedCartItem>,
        location: GeoLocation
    ): CompareQuoteResponse {
        val t0 = System.currentTimeMillis()
        val platforms = listOf(
            "meituan" to "美团外卖",
            "eleme" to "饿了么",
            "jd" to "京东秒送"
        )
        val quoteNotes = mutableListOf<String>()

        // 第一步：全网比价前，仅在本地菜单池 + 官方 App 伴侣池内静默对齐缺失 SKU（彻底取消后台连发线上搜菜请求，防风控）
        val enrichedItems = mutableListOf<SelectedCartItem>()

        for (item in items) {
            val mutableSkus = item.platformSkus.toMutableMap()
            val targetSpec = item.specLabel.ifBlank { PlatformParsers.extractSpecLabel(item.displayName) }
            val refPrice = item.platformSkus.values.firstOrNull()?.unitPrice ?: 0.0

            val missingPlats = listOf("meituan", "eleme", "jd").filter { p ->
                !shopIds[p].isNullOrBlank() && !mutableSkus.containsKey(p)
            }

            if (missingPlats.isNotEmpty()) {
                coroutineScope {
                    val jobs = missingPlats.map { p ->
                        p to async {
                            val companionPool = OfficialAppCompanionStore.findMatchingShop(p, shopName)?.dishes.orEmpty()
                            val combined = (lastMenuByPlatform[p].orEmpty() + companionPool)
                                .distinctBy { "${it.name}_${it.specLabel}_${it.price}" }
                            if (combined.isEmpty()) {
                                return@async Triple<PlatformDish?, Boolean, String>(null, false, "")
                            }

                            val localRule = PlatformParsers.findBestRuleMatch(item.displayName, targetSpec, refPrice, combined)
                            if (localRule.first != null && localRule.second) {
                                val hitNote = localRule.third.ifBlank { "复用本地/伴侣菜单池" }
                                return@async Triple(localRule.first, true, hitNote)
                            }
                            val localAi = deepSeekAligner?.takeIf { it.loadConfig().isReady }?.pickBestDishCandidate(
                                shopName = shopName,
                                targetName = item.displayName,
                                targetSpec = targetSpec,
                                targetPrice = refPrice,
                                candidates = combined
                            )
                            if (localAi != null && localAi.first != null) localAi else localRule
                        }
                    }

                    for ((p, def) in jobs) {
                        val (picked, specOk, note) = def.await()
                        if (picked != null && specOk) {
                            mutableSkus[p] = CartPlatformSku(
                                skuId = picked.skuId,
                                spuId = picked.spuId,
                                name = picked.name,
                                unitPrice = picked.price,
                                packageFee = picked.packageFee,
                                specLabel = picked.specLabel
                            )
                            val specHint = if (note.isNotBlank()) "（$note）" else ""
                            quoteNotes.add("已自动补齐「${item.displayName}」${platformCn(p)}价 ¥${picked.price}$specHint")
                        } else if (picked != null && !specOk) {
                            quoteNotes.add("「${item.displayName}」${platformCn(p)}跳过混算：${note.ifBlank { "抓到 ${picked.name} ¥${picked.price}，杯型/规格不一致" }}")
                        } else if (note.isNotBlank()) {
                            quoteNotes.add("「${item.displayName}」${platformCn(p)}：$note")
                        }
                    }
                }
            }

            enrichedItems.add(item.copy(specLabel = targetSpec, platformSkus = mutableSkus.toMap()))
        }

        // 第二步：按补齐后的真实 SKU + 真实配送费/满减/神券计算三家全成本（切入 Default 线程防卡顿）
        val quoteResults = withContext(Dispatchers.Default) {
            platforms.map { (p, pName) ->
                val sid = shopIds[p]
                val elapsed = System.currentTimeMillis() - t0
                if (sid.isNullOrBlank()) {
                    PlatformQuoteResult(
                        platform = p,
                        platformName = pName,
                        status = "SHOP_NOT_FOUND",
                        errorMessage = "当前搜索未匹配到该平台门店",
                        shopName = shopName,
                        elapsedMs = elapsed
                    )
                } else {
                    val candidate = shopCache[cacheKey(p, sid)] ?: PlatformShopCandidate(
                        platform = p,
                        shopId = sid,
                        shopName = shopName,
                        baseDeliveryFee = 3.0,
                        originalDeliveryFee = 3.0
                    )
                    PlatformParsers.calculatePlatformQuote(
                        platform = p,
                        platformName = pName,
                        shop = candidate,
                        items = enrichedItems,
                        elapsedMs = elapsed
                    )
                }
            }
        }
        pool.scheduleIdleSleepAll(2200L)

        val validOrderable = quoteResults
            .filter {
                it.status == "OK" && it.missingItems.isEmpty() && it.breakdown != null &&
                    it.breakdown.belowMinOrderGap <= 0.005
            }
            .sortedBy { it.breakdown!!.finalPrice }

        val validComplete = quoteResults
            .filter { it.status == "OK" && it.missingItems.isEmpty() && it.breakdown != null }
            .sortedBy { it.breakdown!!.finalPrice }

        val validAny = quoteResults
            .filter { it.status == "OK" && it.breakdown != null }
            .sortedBy { it.breakdown!!.finalPrice }

        val ranking = when {
            validOrderable.isNotEmpty() -> validOrderable
            validComplete.isNotEmpty() -> validComplete
            else -> validAny
        }
        val cheapest = ranking.firstOrNull()?.platform
        val savings = if (ranking.size >= 2) {
            val diff = ranking.last().breakdown!!.finalPrice - ranking.first().breakdown!!.finalPrice
            (round(diff * 100.0) / 100.0).coerceAtLeast(0.0)
        } else 0.0

        val sortedDisplay = quoteResults.sortedWith(
            compareBy<PlatformQuoteResult> { if (it.status == "OK") 0 else 1 }
                .thenBy { it.missingItems.size }
                .thenBy { if ((it.breakdown?.belowMinOrderGap ?: 0.0) <= 0.005) 0 else 1 }
                .thenBy { it.breakdown?.finalPrice ?: Double.MAX_VALUE }
        )

        return CompareQuoteResponse(
            requestId = UUID.randomUUID().toString(),
            engineSource = if (deepSeekAligner?.loadConfig()?.isReady == true) "android-local+deepseek" else "android-local",
            totalElapsedMs = System.currentTimeMillis() - t0,
            cheapestPlatform = cheapest,
            maxSavings = savings,
            results = sortedDisplay,
            notes = quoteNotes
        )
    }
}

/**
 * 引擎路由器：默认优先手机本机实采（零依赖 PC、直接使用已登录 WebView），也可手动切换 PC 高速引擎。
 */
class HybridEngineRouter(
    private val pcEngine: RemotePcEngine,
    private val localEngine: LocalWebViewEngine
) {
    @Volatile
    var preferLocal: Boolean = true

    suspend fun activeEngine(): CompareEngine {
        if (preferLocal) return localEngine
        return if (pcEngine.isHealthy()) pcEngine else localEngine
    }
}
