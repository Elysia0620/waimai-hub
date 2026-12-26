package com.waimaihub.app.engine

import android.util.Log
import com.waimaihub.app.model.*
import com.waimaihub.app.webview.OffscreenWebViewPool
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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

    private val shopCache = ConcurrentHashMap<String, PlatformShopCandidate>()
    private val menuPlatformCache = ConcurrentHashMap<String, CachedPlatformMenu>()
    private val searchCache = ConcurrentHashMap<String, CachedSearch>()
    // 平台触发硬风控/合规校验后记录保护性冷却，避免后台继续连刷激怒风控；用户在浮层完成验证后立即解除
    private val platformRiskCooldownUntil = ConcurrentHashMap<String, Long>()
    private val lastMenuByPlatform = ConcurrentHashMap<String, MutableList<PlatformDish>>()
    @Volatile
    private var lastShopName: String = ""

    private val searchCacheTtlMs = 3 * 60 * 1000L
    private val menuCacheTtlMs = 5 * 60 * 1000L
    private val riskCooldownMs = 3 * 60 * 1000L
    private val jdCode601Regex = Regex("""["']code["']\s*:\s*["']?601["']?""")

    fun clearPlatformRiskCooldown(platform: String) {
        platformRiskCooldownUntil.remove(platform)
        searchCache.clear()
        val prefix = "$platform:"
        menuPlatformCache.keys.filter { it.startsWith(prefix) }.forEach { menuPlatformCache.remove(it) }
    }

    fun registerShopCandidates(shop: AggregatedShop) {
        shop.platforms.forEach { (p, cand) ->
            shopCache[cacheKey(p, cand.shopId)] = cand
        }
    }

    private fun isInRiskCooldown(platform: String): Boolean {
        val until = platformRiskCooldownUntil[platform] ?: return false
        return System.currentTimeMillis() < until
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
        val kw = keyword.trim()
        if (kw.isBlank()) {
            return ShopSearchResponse(elapsedMs = 0, shops = emptyList(), errors = mapOf("all" to "请输入店铺名称"))
        }
        val t0 = System.currentTimeMillis()
        val sKey = "${kw.lowercase()}|${"%.3f".format(location.lat)}|${"%.3f".format(location.lng)}"
        val cachedSearch = searchCache[sKey]
        if (cachedSearch != null && (t0 - cachedSearch.timestamp) < searchCacheTtlMs && cachedSearch.response.shops.isNotEmpty()) {
            return cachedSearch.response.copy(elapsedMs = 1L)
        }
        pool.updateLocation(location.lat, location.lng)

        val errors = ConcurrentHashMap<String, String>()
        val hints = ConcurrentHashMap<String, String>()
        val byPlatform = ConcurrentHashMap<String, List<PlatformShopCandidate>>()

        coroutineScope {
            val mtJob = async {
                runCatching { searchMeituan(kw) }
                    .onSuccess { (list, hint) ->
                        byPlatform["meituan"] = list
                        list.forEach { shopCache[cacheKey("meituan", it.shopId)] = it }
                        if (!hint.isNullOrBlank()) {
                            hints["meituan"] = hint
                        } else if (list.isEmpty()) {
                            hints["meituan"] = "美团暂未返回门店，可点上方『美团』检查登录或定位"
                        }
                    }
                    .onFailure {
                        Log.w(tag, "meituan search failed", it)
                        errors["meituan"] = it.message ?: "美团检索超时"
                    }
            }

            val eleJob = async {
                runCatching { searchEleme(kw, location) }
                    .onSuccess { (list, hint) ->
                        byPlatform["eleme"] = list
                        list.forEach { shopCache[cacheKey("eleme", it.shopId)] = it }
                        if (!hint.isNullOrBlank()) {
                            hints["eleme"] = hint
                        } else if (list.isEmpty()) {
                            hints["eleme"] = "饿了么暂未抽出门店，可点上方『饿了么』检查页面"
                        }
                    }
                    .onFailure {
                        Log.w(tag, "eleme search failed", it)
                        errors["eleme"] = it.message ?: "饿了么检索超时"
                    }
            }

            val jdJob = async {
                runCatching { searchJd(kw) }
                    .onSuccess { (list, hint) ->
                        byPlatform["jd"] = list
                        list.forEach { shopCache[cacheKey("jd", it.shopId)] = it }
                        if (!hint.isNullOrBlank()) {
                            hints["jd"] = hint
                        } else if (list.isEmpty()) {
                            hints["jd"] = "京东附近未找到该店，可点上方『京东』切换收货地址"
                        }
                    }
                    .onFailure {
                        Log.w(tag, "jd search failed", it)
                        errors["jd"] = it.message ?: "京东检索超时"
                    }
            }

            mtJob.await()
            eleJob.await()
            jdJob.await()
        }

        val ruleAggregated = PlatformParsers.aggregateShops(byPlatform, kw)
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
        val aggregated = if (hasMergeableSameBrand && deepSeekAligner?.loadConfig()?.isReady == true) {
            val aiShops = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                deepSeekAligner.alignShops(kw, byPlatform)
            }
            if (aiShops != null && aiShops.first.isNotEmpty()) {
                aiShops.first
            } else {
                ruleAggregated
            }
        } else {
            ruleAggregated
        }

        val resp = ShopSearchResponse(
            elapsedMs = System.currentTimeMillis() - t0,
            shops = aggregated,
            errors = errors.toMap(),
            platformHints = hints.toMap(),
            platformCandidates = byPlatform.toMap()
        )
        if (aggregated.isNotEmpty() && hints.values.none {
                it.contains("验证") || it.contains("限流") || it.contains("风控") || it.contains("尚未登录")
            }
        ) {
            searchCache[sKey] = CachedSearch(resp, System.currentTimeMillis())
        }
        return resp
    }

    private suspend fun searchMeituan(keyword: String): Pair<List<PlatformShopCandidate>, String?> {
        if (isInRiskCooldown("meituan")) {
            return emptyList<PlatformShopCandidate>() to "美团处于安全验证冷却保护中，请点「去处理」完成验证后即自动恢复"
        }
        val since = System.currentTimeMillis()
        val enc = urlEncode(keyword)
        val searchUrl = "https://h5.waimai.meituan.com/waimai/mindex/searchresults" +
            "?queryType=12002&keyword=$enc&entranceId=0&qwTypeId=11002&mode=search"
        pool.navigate("meituan", searchUrl)
        val ev = pool.awaitNextApi("meituan", since, 3500L) { url ->
            url.contains("openh5/search/globalpage", ignoreCase = true)
        }
        if (ev != null) {
            if (ev.body.contains("verify.meituan.com")) {
                markRiskCooldown("meituan")
                return emptyList<PlatformShopCandidate>() to "美团需要安全滑块验证，点「去处理」完成验证后返回即可继续"
            }
            val fromApi = PlatformParsers.parseMeituanSearch(ev.body)
            if (fromApi.isNotEmpty()) return fromApi to null
        }
        if (pool.isLoginPage("meituan")) {
            return emptyList<PlatformShopCandidate>() to "美团尚未登录，点「去登录」完成后即可同步美团价格"
        }
        if (pool.isRiskPage("meituan")) {
            markRiskCooldown("meituan")
            return emptyList<PlatformShopCandidate>() to "美团需要安全滑块验证，点「去验证」完成验证后返回即可继续"
        }
        val safeKw = jsEscape(keyword)
        repeat(5) { attempt ->
            val rawDom = pool.evalJs("meituan", "window.__waimaiExtractMeituanSearch('$safeKw')")
            val fromDom = PlatformParsers.parseMeituanDomSearch(rawDom)
            if (fromDom.isNotEmpty()) return fromDom to null
            if (pool.isRiskPage("meituan")) {
                markRiskCooldown("meituan")
                return emptyList<PlatformShopCandidate>() to "美团需要安全滑块验证，点「去处理」完成验证后返回即可继续"
            }
            delay(if (attempt == 0) 900L else 800L)
        }
        return emptyList<PlatformShopCandidate>() to null
    }

    private suspend fun searchEleme(keyword: String, location: GeoLocation): Pair<List<PlatformShopCandidate>, String?> {
        if (isInRiskCooldown("eleme")) {
            return emptyList<PlatformShopCandidate>() to "饿了么处于安全验证冷却保护中，请点「去处理」完成验证后即自动恢复"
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
                markRiskCooldown("eleme")
                return emptyList<PlatformShopCandidate>() to "饿了么需要安全滑块验证，点「去处理」完成验证后返回即可继续"
            }
            val fromMtop = PlatformParsers.parseElemeMtopSearch(ev.body)
            if (fromMtop.isNotEmpty()) return fromMtop to null
        }
        if (pool.isLoginPage("eleme")) {
            return emptyList<PlatformShopCandidate>() to "饿了么尚未登录，点「去登录」完成后即可同步饿了么价格"
        }
        if (pool.isRiskPage("eleme")) {
            markRiskCooldown("eleme")
            return emptyList<PlatformShopCandidate>() to "饿了么需要安全滑块验证，点「去验证」完成验证后返回即可继续"
        }
        val safeKw = jsEscape(keyword)
        val rawDom = pool.evalJs("eleme", "window.__waimaiExtractElemeSearch('$safeKw')")
        return PlatformParsers.parseElemeDomSearch(rawDom) to null
    }

    private suspend fun isJdRiskPage(): Boolean = pool.isRiskPage("jd")
    private suspend fun isJdLoginPage(): Boolean = pool.isLoginPage("jd")

    private suspend fun searchJd(keyword: String): Pair<List<PlatformShopCandidate>, String?> {
        val riskHint = "京东需要安全滑块验证，点「去验证」完成拼图后返回即可同步京东价格"
        val loginHint = "京东尚未登录，点「去登录」登录京东账号后即可同步京东价格"
        if (isInRiskCooldown("jd")) {
            val coolMsg = if (isJdLoginPage()) loginHint else "京东处于安全校验冷却中，点「去验证」完成验证后即自动解锁"
            return emptyList<PlatformShopCandidate>() to coolMsg
        }
        if (isJdLoginPage()) {
            return emptyList<PlatformShopCandidate>() to loginHint
        }
        if (isJdRiskPage()) {
            markRiskCooldown("jd")
            return emptyList<PlatformShopCandidate>() to riskHint
        }

        val since = System.currentTimeMillis()
        val enc = urlEncode(keyword)
        val searchUrl = "https://hour.jd.com/mscenter/mssearch/result" +
            "?keyword=$enc&extParams=%7B%22hourlyGoChannelStyle%22%3A%221%22%7D"
        pool.navigate("jd", searchUrl)

        // 并发等待搜索响应与登录/风控跳转，一旦跳到登录页或 risk_handler 立刻提前结束，绝不空等 9.5 秒
        val ev = coroutineScope {
            val def = async {
                pool.awaitNextApi("jd", since, 9500L) { url ->
                    url.contains("search_lbsChannelSearch", ignoreCase = true)
                }
            }
            var waited = 0L
            while (def.isActive && waited < 9500L) {
                delay(350L)
                waited += 350L
                if (isJdLoginPage() || isJdRiskPage()) {
                    def.cancel()
                    break
                }
            }
            if (def.isCancelled) null else runCatching { def.await() }.getOrNull()
        }

        if (isJdLoginPage()) {
            return emptyList<PlatformShopCandidate>() to loginHint
        }
        if (isJdRiskPage()) {
            markRiskCooldown("jd")
            return emptyList<PlatformShopCandidate>() to riskHint
        }

        val (shops, baseHint) = if (ev != null) {
            PlatformParsers.parseJdSearch(ev.body)
        } else {
            emptyList<PlatformShopCandidate>() to null
        }

        // 若搜索接口返回空包（典型为京东未登录前先回 522B 空 JSON，约 500~900ms 后页面 JS 才重定向到 plogin），稍等片刻再检测跳转，防止误报地址错误
        if (shops.isEmpty() && baseHint.isNullOrBlank()) {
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

        if (jdLoginRequired) {
            return shops to loginHint
        }
        if (jdRiskBlocked) {
            markRiskCooldown("jd")
            return shops to "京东需要安全滑块验证（${jdRiskReason.ifBlank { "合规安全校验" }}）：点「去验证」完成验证后点「完成并返回」即可解锁"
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
        return PlatformParsers.unifyMenus(menusByPlatform)
    }

    override suspend fun fetchMenu(shopIds: Map<String, String>, location: GeoLocation): MenuResponse {
        return fetchMenu(shopIds, location, forceRefresh = false)
    }

    suspend fun fetchMenu(
        shopIds: Map<String, String>,
        location: GeoLocation,
        forceRefresh: Boolean
    ): MenuResponse {
        data class MenuPart(val platform: String, val dishes: List<PlatformDish>, val notes: List<String>, val fromCache: Boolean = false)

        val now = System.currentTimeMillis()
        if (forceRefresh) {
            shopIds.forEach { (p, sid) -> menuPlatformCache.remove(cacheKey(p, sid)) }
        }

        // 三家平台并发拉取整店菜单（已完整拉取的平台 5 分钟内直接复用缓存，既降风控又提速）
        val parts = coroutineScope {
            val mtDef = async {
                val pNotes = mutableListOf<String>()
                val sid = shopIds["meituan"]
                val mtList = mutableListOf<PlatformDish>()
                var hitCache = false
                if (sid != null) {
                    val cKey = cacheKey("meituan", sid)
                    val mem = if (!forceRefresh) menuPlatformCache[cKey]?.takeIf { now - it.timestamp < menuCacheTtlMs } else null
                    val cached = shopCache[cKey]
                    if (mem != null) {
                        mtList.addAll(mem.dishes)
                        pNotes.add("美团菜单命中 5 分钟缓存（${mem.dishes.size} 项）")
                        hitCache = true
                    } else if (cached != null) {
                        mtList.addAll(cached.previewDishes)
                        if (isInRiskCooldown("meituan") || pool.isRiskPage("meituan")) {
                            markRiskCooldown("meituan")
                            pNotes.add("美团需要安全滑块验证：请在弹出的美团窗口完成验证后点「完成并返回」，系统将自动补拉美团菜单")
                        } else {
                            // 必须在美团 menu 页上下文调 openh5/v2/poi/food，避免在 searchresults 页上收到 code=1
                            val targetMenuUrl = cached.shopUrl?.takeIf { it.contains("/waimai/mindex/menu") }
                                ?: "https://h5.waimai.meituan.com/waimai/mindex/menu?mtShopId=-100&poi_id_str=${urlEncode(sid)}"
                            val curMtUrl = runCatching { pool.getCurrentUrl("meituan") }.getOrDefault("")
                            val alreadyOnMenu = curMtUrl.contains("/waimai/mindex/menu") && curMtUrl.contains(sid)
                            if (!alreadyOnMenu) {
                                pool.navigate("meituan", targetMenuUrl)
                                // 轮询等待 H5guard 就绪（通常 1.0~1.8 秒），替代死等 3.2 秒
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
                            val payload = """{"poiIdStr":"${jsEscape(sid)}","wmPoiId":"${jsEscape(wmPoiNum)}","lat":${location.lat},"lng":${location.lng}}"""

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
                                    if (!mtRiskHit && !mtLoginHit && (full == null || full!!.dishes.size < 5)) {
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
                                            pool.invokeAction("meituan", "fetchMeituanFullMenu", payload, 20000L)
                                        }.getOrElse { e ->
                                            failReason = e.message ?: "调用超时"
                                            null
                                        }
                                        if (raw != null && (raw.contains("verify.meituan.com") || raw.contains("yoda") || raw.contains("\"riskHit\":true") || raw.contains("risk_blocked"))) {
                                            mtRiskHit = true
                                        }
                                        if (raw != null && (raw.contains("\"loginHit\":true") || raw.contains("login_required"))) {
                                            mtLoginHit = true
                                        }
                                        if (!mtRiskHit && !mtLoginHit && raw != null) {
                                            val parsed = runCatching { PlatformParsers.parseMeituanFullMenu(raw) }.getOrNull()
                                            if (parsed != null && parsed.dishes.size >= 5) {
                                                full = parsed
                                            } else {
                                                failReason = parsed?.notes?.firstOrNull() ?: failReason.ifBlank { "整店菜单响应为空" }
                                            }
                                        }
                                    }
                                }
                            }

                            val okFull = full
                            if (okFull != null && okFull.dishes.size >= 5) {
                                mtList.clear()
                                mtList.addAll(okFull.dishes)
                                pNotes.addAll(okFull.notes)
                                if (mtRiskHit) {
                                    pNotes.add("美团部分后续分类触发限流，已保留已抓取的 ${okFull.dishes.size} 项商品")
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
                            } else if (mtLoginHit || pool.isLoginPage("meituan")) {
                                pNotes.add("美团尚未登录：点「去美团登录」登录后返回即可自动补拉美团菜单")
                            } else if (mtRiskHit || pool.isRiskPage("meituan")) {
                                markRiskCooldown("meituan")
                                pNotes.add("美团需要安全滑块验证：点「去美团验证」完成滑块后点「完成并返回」即可补齐美团整店菜单")
                            } else {
                                pNotes.add("美团整店菜单暂未完整返回（$failReason），已先用预览热销菜兜底；点全网比价会自动补查所选单品")
                            }
                        }
                    }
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
                    val mem = if (!forceRefresh) menuPlatformCache[cKey]?.takeIf { now - it.timestamp < menuCacheTtlMs } else null
                    val cached = shopCache[cKey]
                    if (mem != null) {
                        eleList.addAll(mem.dishes)
                        pNotes.add("饿了么菜单命中 5 分钟缓存（${mem.dishes.size} 项）")
                        hitCache = true
                    } else if (cached != null) {
                        eleList.addAll(cached.previewDishes)
                        if (isInRiskCooldown("eleme") || pool.isRiskPage("eleme")) {
                            markRiskCooldown("eleme")
                            pNotes.add("饿了么需要安全滑块验证：请在弹出的饿了么窗口完成验证后点「完成并返回」，系统将自动补拉饿了么菜单")
                        } else {
                            val storeUrl = if (cached.shopUrl?.startsWith("https://h5.ele.me/") == true) {
                                cached.shopUrl!!
                            } else {
                                "https://h5.ele.me/2021001185671035/pages/ele-takeout-index/ele-takeout-index?shopId=${urlEncode(sid)}"
                            }
                            val since = System.currentTimeMillis()
                            pool.navigate("eleme", storeUrl)
                            val ev = pool.awaitNextApi("eleme", since, 13000L) { u ->
                                u.contains("store.detail.body.query.v2", ignoreCase = true)
                            }
                            val eleRiskBody = ev != null && (ev.body.contains("rgv587_flag") || ev.body.contains("FAIL_SYS_USER_VALIDATE"))
                            val parsed = if (eleRiskBody) null else ev?.let { e -> runCatching { PlatformParsers.parseElemeStoreMenu(e.body) }.getOrNull() }
                            if (parsed != null && parsed.dishes.size >= 10) {
                                eleList.clear()
                                eleList.addAll(parsed.dishes)
                                pNotes.addAll(parsed.notes)
                                menuPlatformCache[cKey] = CachedPlatformMenu(parsed.dishes, parsed.notes, System.currentTimeMillis())
                            } else if (eleRiskBody || pool.isRiskPage("eleme")) {
                                markRiskCooldown("eleme")
                                pNotes.add("饿了么需要安全滑块验证：请在弹出的饿了么窗口完成验证后点「完成并返回」，系统将自动补拉饿了么菜单")
                            } else {
                                pNotes.add("饿了么整店菜单暂未完整返回，已先用预览热销菜兜底；点全网比价会自动补查所选单品")
                            }
                        }
                    }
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
                    val mem = if (!forceRefresh) menuPlatformCache[cKey]?.takeIf { now - it.timestamp < menuCacheTtlMs } else null
                    val cached = shopCache[cKey]
                    if (mem != null) {
                        jdList = mem.dishes
                        pNotes.add("京东菜单命中 5 分钟缓存（${mem.dishes.size} 项，免重复进店防风控）")
                        hitCache = true
                    } else if (cached != null) {
                        jdList = cached.previewDishes
                        if (isJdLoginPage()) {
                            pNotes.add("京东尚未登录：点「去登录」登录后返回即可自动补拉京东菜单")
                        } else if (isInRiskCooldown("jd") || isJdRiskPage()) {
                            markRiskCooldown("jd")
                            pNotes.add("京东需要安全滑块验证：点「去验证」完成拼图后返回即可补拉京东菜单")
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
                                val deadline = System.currentTimeMillis() + 7000L

                                // 批次收集：拿到商品后再静默 1.6 秒无新批次即提前收工；首包最多等 4 秒
                                while (System.currentTimeMillis() < deadline) {
                                    val rem = deadline - System.currentTimeMillis()
                                    val waitMs = if (fullJdMap.isEmpty()) minOf(rem, 4000L) else minOf(rem, 1600L)
                                    if (waitMs <= 0L) break
                                    val ev = pool.awaitNextApiEvent("jd", since, waitMs) { e ->
                                        e !in processed &&
                                            (e.url.contains("shop_bpaas_prodlist", ignoreCase = true) ||
                                                e.url.contains("shop_bpaas_popup_storeCoupon", ignoreCase = true))
                                    } ?: break
                                    processed.add(ev)

                                    if (ev.url.contains("shop_bpaas_prodlist", ignoreCase = true)) {
                                        if (jdCode601Regex.containsMatchIn(ev.body)) blocked601 = true
                                        val parsed = runCatching { PlatformParsers.parseJdStoreProdList(ev.body) }.getOrDefault(emptyList())
                                        parsed.forEach { d -> fullJdMap[d.skuId] = d }
                                    } else {
                                        val extraCoupons = PlatformParsers.parseJdStoreCoupons(ev.body)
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
                            } else if (isJdLoginPage()) {
                                pNotes.add("京东尚未登录：点「去登录」登录后返回即可自动补拉京东菜单")
                            } else if (isJdRiskPage()) {
                                markRiskCooldown("jd")
                                pNotes.add("京东需要安全滑块验证：点「去验证」完成拼图后返回即可补拉京东菜单")
                            } else if (blocked601) {
                                markRiskCooldown("jd")
                                pNotes.add("京东菜单接口当前返回 601（限流或未到营业时段），已暂停重复请求防加重风控；京东缺失项会在比价中如实标出")
                            } else {
                                pNotes.add("京东暂未抓到完整门店菜单，已用预览商品；比价时会自动补查缺失单品")
                            }
                        }
                    }
                }
                MenuPart("jd", jdList, pNotes, hitCache)
            }

            listOf(mtDef.await(), eleDef.await(), jdDef.await())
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

        // 开启 DeepSeek 时自动执行「全局最优规则 + AI 精准攻坚未满三平台菜品」（2~5 秒，零盲截）；未开启则走本地全局最优规则
        val unified = if (menusByPlatform.size >= 2 && deepSeekAligner?.loadConfig()?.isReady == true) {
            unifyWithOptionalAi(resolvedShopName, menusByPlatform, notes)
        } else {
            PlatformParsers.unifyMenus(menusByPlatform)
        }

        return MenuResponse(items = unified, fromCache = allFromCache, notes = notes)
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

        // 第一步：全网比价前，对已匹配门店但缺少对应单品 SKU 的平台自动静默补查 + 规格核验
        val shortShop = PlatformParsers.normalizeShopKey(shopName).ifBlank { shopName.take(6) }
        val enrichedItems = mutableListOf<SelectedCartItem>()

        for (item in items) {
            val mutableSkus = item.platformSkus.toMutableMap()
            val targetSpec = item.specLabel.ifBlank { PlatformParsers.extractSpecLabel(item.displayName) }
            val refPrice = item.platformSkus.values.firstOrNull()?.unitPrice ?: 0.0
            val cleanDishQuery = PlatformParsers.cleanDisplayDishName(item.displayName)

            val missingPlats = listOf("meituan", "eleme", "jd").filter { p ->
                !shopIds[p].isNullOrBlank() && !mutableSkus.containsKey(p)
            }

            if (missingPlats.isNotEmpty()) {
                coroutineScope {
                    val jobs = missingPlats.map { p ->
                        p to async {
                            // 优先复用已拉取的本地门店菜单池：规则已高置信度命中同规格时直接秒回，仅在规则未命中/存疑时调用 AI，避免无谓阻塞比价
                            val localPool = lastMenuByPlatform[p].orEmpty()
                            if (localPool.isNotEmpty()) {
                                val localRule = PlatformParsers.findBestRuleMatch(item.displayName, targetSpec, refPrice, localPool)
                                if (localRule.first != null && localRule.second) {
                                    val hitNote = localRule.third.ifBlank { "复用已拉取门店菜单" }
                                    return@async Triple(localRule.first, true, hitNote)
                                }
                                val localAi = deepSeekAligner?.takeIf { it.loadConfig().isReady }?.pickBestDishCandidate(
                                    shopName = shopName,
                                    targetName = item.displayName,
                                    targetSpec = targetSpec,
                                    targetPrice = refPrice,
                                    candidates = localPool
                                )
                                if (localAi != null && localAi.first != null && localAi.second) {
                                    val hitNote = localAi.third.ifBlank { "AI 复用已拉取门店菜单" }
                                    return@async Triple(localAi.first, true, hitNote)
                                }
                            }

                            // 平台处于登录/风控验证页或冷却时跳过线上定向补查，避免反复导航加重风控
                            if (isInRiskCooldown(p) || pool.isBlockedPage(p)) {
                                return@async Triple<PlatformDish?, Boolean, String>(null, false, "${platformCn(p)}尚未登录或正处于安全校验中，已跳过线上补查")
                            }

                            val queryStr = buildString {
                                append(shortShop)
                                append(" ")
                                append(cleanDishQuery)
                                if (targetSpec.isNotBlank() && !cleanDishQuery.contains(targetSpec)) {
                                    append(" ")
                                    append(targetSpec)
                                }
                            }
                            val onlineFound = fetchSinglePlatformDishCandidates(p, shopIds[p]!!, shortShop, queryStr, location)
                            if (onlineFound.isNotEmpty()) {
                                val cur = lastMenuByPlatform.getOrPut(p) { mutableListOf() }
                                val exist = cur.map { "${it.name}_${it.price}" }.toMutableSet()
                                onlineFound.forEach { if (exist.add("${it.name}_${it.price}")) cur.add(0, it) }
                            }
                            val combined = (onlineFound + localPool).distinctBy { "${it.name}_${it.specLabel}_${it.price}" }
                            if (combined.isEmpty()) return@async Triple<PlatformDish?, Boolean, String>(null, false, "")

                            val ruleMatch = PlatformParsers.findBestRuleMatch(item.displayName, targetSpec, refPrice, combined)
                            val aiMatch = deepSeekAligner?.takeIf { it.loadConfig().isReady }?.pickBestDishCandidate(
                                shopName = shopName,
                                targetName = item.displayName,
                                targetSpec = targetSpec,
                                targetPrice = refPrice,
                                candidates = combined
                            )
                            if (aiMatch != null && aiMatch.first != null) aiMatch else ruleMatch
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

        // 第二步：按补齐后的真实 SKU + 真实配送费/满减/神券计算三家全成本
        val quoteResults = platforms.map { (p, pName) ->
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
