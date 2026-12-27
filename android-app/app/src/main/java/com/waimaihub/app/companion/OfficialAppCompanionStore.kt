package com.waimaihub.app.companion

import android.content.Context
import com.waimaihub.app.engine.PlatformParsers
import com.waimaihub.app.model.AggregatedShop
import com.waimaihub.app.model.CouponCandidate
import com.waimaihub.app.model.FullReductionRule
import com.waimaihub.app.model.PlatformDish
import com.waimaihub.app.model.PlatformShopCandidate
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class CompanionShopSnapshot(
    val key: String,
    val platform: String,
    val shopName: String,
    val normalizedName: String,
    val minOrderPrice: Double = 0.0,
    val baseDeliveryFee: Double = 0.0,
    val promoTags: List<String> = emptyList(),
    val fullReductions: List<FullReductionRule> = emptyList(),
    val coupons: List<CouponCandidate> = emptyList(),
    val dishes: List<PlatformDish> = emptyList(),
    val fullMenu: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis()
)

data class ActiveRelayTarget(
    val platform: String,
    val shopName: String,
    val shopId: String? = null,
    val displayId: Int = -1,
    val startedAt: Long = System.currentTimeMillis()
)

data class CapturedSearchBatch(
    val platform: String,
    val keyword: String,
    val candidates: List<PlatformShopCandidate>,
    val source: String = "lsposed",
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * 模式 B（官方 App 定向抄价伴侣）本地状态与持久化仓库：
 * 1. 只保存用户亲自在美团 / 饿了么 / 京东官方 App 浏览时采集到的门店和菜品报价（纯本地 cacheDir，不上传任何服务器）；
 * 2. 支持被动随时同步到首页「官方 App 刚收录的门店」，以及接力回流到正在比价的当前门店中，实现 0 H5 风控补全。
 */
object OfficialAppCompanionStore {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }
    private val storeMap = ConcurrentHashMap<String, CompanionShopSnapshot>()
    private val _snapshots = MutableStateFlow<List<CompanionShopSnapshot>>(emptyList())
    val snapshots: StateFlow<List<CompanionShopSnapshot>> = _snapshots.asStateFlow()

    private val _activeRelay = MutableStateFlow<ActiveRelayTarget?>(null)
    val activeRelay: StateFlow<ActiveRelayTarget?> = _activeRelay.asStateFlow()

    private val activeSearchKeywords = ConcurrentHashMap<String, String>()
    private val latestSearchBatches = ConcurrentHashMap<String, CapturedSearchBatch>()
    private val _searchEvents = MutableSharedFlow<CapturedSearchBatch>(replay = 0, extraBufferCapacity = 32)
    val searchEvents: SharedFlow<CapturedSearchBatch> = _searchEvents.asSharedFlow()

    @Volatile
    private var storageFile: File? = null
    @Volatile
    private var lastPersistAt: Long = 0L

    private const val SNAPSHOT_TTL_MS = 2 * 60 * 60 * 1000L // 2 小时有效
    private const val RELAY_TTL_MS = 10 * 60 * 1000L // 10 分钟接力关联窗口

    fun init(context: Context) {
        if (storageFile != null) return
        // 清理旧版 v1 缓存（避免历史误抓数据残留）
        runCatching { File(context.applicationContext.cacheDir, "waimai_companion_store_v1.json").delete() }
        val f = File(context.applicationContext.cacheDir, "waimai_companion_store_v2.json")
        storageFile = f
        if (f.exists()) {
            runCatching {
                val list = json.decodeFromString<List<CompanionShopSnapshot>>(f.readText(Charsets.UTF_8))
                val now = System.currentTimeMillis()
                list.filter { now - it.updatedAt <= SNAPSHOT_TTL_MS && it.dishes.isNotEmpty() }
                    .forEach { storeMap[it.key] = it }
                publish()
            }
        }
    }

    private val activeSearchDisplayIds = ConcurrentHashMap<String, Int>()

    fun setActiveRelay(platform: String, shopName: String, shopId: String? = null, displayId: Int = -1) {
        if (shopName.isBlank()) {
            _activeRelay.value = null
            return
        }
        _activeRelay.value = ActiveRelayTarget(platform = platform, shopName = shopName.trim(), shopId = shopId, displayId = displayId)
    }

    fun consumeRelayIfExpired() {
        val cur = _activeRelay.value ?: return
        if (System.currentTimeMillis() - cur.startedAt > RELAY_TTL_MS) {
            _activeRelay.value = null
        }
    }

    fun clearActiveRelay() {
        _activeRelay.value = null
    }

    fun setActiveSearch(platform: String, keyword: String, displayId: Int = -1) {
        val clean = keyword.trim()
        if (clean.isBlank()) {
            activeSearchKeywords.remove(platform)
            activeSearchDisplayIds.remove(platform)
        } else {
            activeSearchKeywords[platform] = clean
            if (displayId > 0) activeSearchDisplayIds[platform] = displayId
        }
    }

    fun getActiveSearchKeyword(platform: String): String = activeSearchKeywords[platform].orEmpty()

    fun clearActiveSearch(platform: String) {
        activeSearchKeywords.remove(platform)
        activeSearchDisplayIds.remove(platform)
    }

    /** 当前平台正在采集的后台虚拟屏 displayId（>0 时无障碍只准读这块屏，严禁串读主屏或其他虚拟屏窗口） */
    fun getActiveVdDisplayId(platform: String): Int? {
        val now = System.currentTimeMillis()
        val relay = _activeRelay.value?.takeIf {
            it.platform == platform && it.displayId > 0 && now - it.startedAt <= RELAY_TTL_MS
        }
        return relay?.displayId ?: activeSearchDisplayIds[platform]?.takeIf { it > 0 }
    }

    fun recordSearchCandidates(
        platform: String,
        keyword: String,
        candidates: List<PlatformShopCandidate>,
        source: String = "lsposed"
    ) {
        if (candidates.isEmpty()) return
        val resolvedKw = keyword.trim().ifBlank { activeSearchKeywords[platform].orEmpty() }
        val batch = CapturedSearchBatch(
            platform = platform,
            keyword = resolvedKw,
            candidates = candidates,
            source = source,
            timestamp = System.currentTimeMillis()
        )
        latestSearchBatches[platform] = batch
        _searchEvents.tryEmit(batch)
    }

    fun getSearchCandidatesSince(platform: String, sinceMs: Long): CapturedSearchBatch? {
        return latestSearchBatches[platform]?.takeIf { it.timestamp >= sinceMs && it.candidates.isNotEmpty() }
    }

    suspend fun awaitSearchCandidates(
        platform: String,
        sinceMs: Long,
        timeoutMs: Long = 5500L
    ): CapturedSearchBatch? {
        getSearchCandidatesSince(platform, sinceMs)?.let { return it }
        return withTimeoutOrNull(timeoutMs) {
            searchEvents
                .filter { it.platform == platform && it.timestamp >= sinceMs && it.candidates.isNotEmpty() }
                .first()
        }
    }

    fun getShopUpdatedAt(platform: String, shopName: String): Long {
        return findMatchingShop(platform, shopName)?.updatedAt ?: 0L
    }

    fun recordObservedPage(
        platform: String,
        detectedShopName: String?,
        minOrderPrice: Double?,
        baseDeliveryFee: Double?,
        promoTags: List<String>,
        fullReductions: List<FullReductionRule>,
        coupons: List<CouponCandidate>,
        observedDishes: List<PlatformDish>,
        isFullMenuSample: Boolean = false
    ) {
        if (observedDishes.isEmpty() && detectedShopName.isNullOrBlank()) return
        val now = System.currentTimeMillis()
        consumeRelayIfExpired()

        // 若页面滚动中顶栏店名暂时折叠，优先回落到当前正在接力的同平台店名或 3 分钟内同平台最近一次浏览的店名
        val relay = _activeRelay.value?.takeIf { it.platform == platform && now - it.startedAt <= RELAY_TTL_MS }
        val recentSamePlatform = storeMap.values
            .filter { it.platform == platform && now - it.updatedAt <= 3 * 60 * 1000L }
            .maxByOrNull { it.updatedAt }

        val resolvedName = when {
            // 接力采集（虚拟屏进店）期间，目标门店名由任务发起方指定，优先于无障碍从页面顶栏猜出的标题（顶栏可能误抓「联系商家」按钮或折叠态错位文本）
            relay != null -> relay.shopName
            !detectedShopName.isNullOrBlank() -> detectedShopName.trim()
            recentSamePlatform != null -> recentSamePlatform.shopName
            else -> return
        }

        val norm = PlatformParsers.normalizeShopKey(resolvedName).ifBlank { resolvedName.lowercase() }
        // 若已有高相似同平台门店，复用其 key，避免因为店名多了括号分店后缀被拆成两份
        val existingKey = storeMap.values
            .filter { it.platform == platform && now - it.updatedAt <= SNAPSHOT_TTL_MS }
            .firstOrNull { snap ->
                snap.normalizedName == norm ||
                    (norm.length >= 2 && snap.normalizedName.length >= 2 &&
                        (snap.normalizedName.contains(norm) || norm.contains(snap.normalizedName) ||
                            PlatformParsers.textSimilarity(snap.normalizedName, norm) >= 0.72))
            }?.key

        val key = existingKey ?: "$platform:$norm"
        val prev = storeMap[key]

        val mergedDishMap = LinkedHashMap<String, PlatformDish>()
        prev?.dishes?.forEach { d ->
            mergedDishMap[dishKey(d)] = d
        }
        observedDishes.forEach { d ->
            val dk = dishKey(d)
            val old = mergedDishMap[dk]
            val newIsNetwork = !d.skuId.startsWith("cmp_")
            // 网络直读的真实 SKU（非 cmp_ 前缀屏幕估算 ID）优先级最高，覆盖同名同规格的屏幕猜测项；否则按原有规则择优
            if (old == null || (d.price > 0.0 && (old.price <= 0.0 || d.specLabel.length > old.specLabel.length || (newIsNetwork && old.skuId.startsWith("cmp_"))))) {
                mergedDishMap[dk] = d
            }
        }
        if (mergedDishMap.isEmpty()) return

        val mergedTags = ((prev?.promoTags.orEmpty()) + promoTags)
            .map { it.trim() }
            .filter { it.isNotBlank() && it.length <= 20 }
            .distinct()
            .take(8)

        val mergedFr = ((prev?.fullReductions.orEmpty()) + fullReductions)
            .distinctBy { "${it.threshold}_${it.discount}" }
            .sortedBy { it.threshold }

        val mergedCp = ((prev?.coupons.orEmpty()) + coupons)
            .distinctBy { "${it.threshold}_${it.discount}" }

        val updated = CompanionShopSnapshot(
            key = key,
            platform = platform,
            shopName = if ((prev?.shopName?.length ?: 0) >= resolvedName.length && prev != null) prev.shopName else resolvedName,
            normalizedName = prev?.normalizedName ?: norm,
            minOrderPrice = minOrderPrice?.takeIf { it > 0.0 } ?: (prev?.minOrderPrice ?: 0.0),
            baseDeliveryFee = baseDeliveryFee?.takeIf { it >= 0.0 } ?: (prev?.baseDeliveryFee ?: 0.0),
            promoTags = mergedTags,
            fullReductions = mergedFr,
            coupons = mergedCp,
            dishes = mergedDishMap.values.take(260),
            fullMenu = prev?.fullMenu == true || isFullMenuSample,
            updatedAt = now
        )
        storeMap[key] = updated
        publish()
        persistThrottled(now)
    }

    fun findMatchingShop(platform: String, shopName: String): CompanionShopSnapshot? {
        val targetNorm = PlatformParsers.normalizeShopKey(shopName).ifBlank { shopName.trim().lowercase() }
        if (targetNorm.isBlank()) return null
        val now = System.currentTimeMillis()
        val candidates = storeMap.values.filter { it.platform == platform && now - it.updatedAt <= SNAPSHOT_TTL_MS && it.dishes.isNotEmpty() }
        if (candidates.isEmpty()) return null

        val targetBrand = PlatformParsers.extractShopBrandAndBranch(shopName, "").brand
        return candidates
            .map { snap ->
                val sim = PlatformParsers.textSimilarity(snap.normalizedName, targetNorm)
                val containsBonus = if (targetNorm.length >= 2 && (snap.normalizedName.contains(targetNorm) || targetNorm.contains(snap.normalizedName))) 0.25 else 0.0
                val brandMatch = targetBrand.length >= 2 &&
                    PlatformParsers.extractShopBrandAndBranch(snap.shopName, "").brand == targetBrand
                val score = sim + containsBonus + if (brandMatch) 0.20 else 0.0
                snap to score
            }
            .filter { it.second >= 0.58 }
            .maxByOrNull { it.second }
            ?.first
    }

    fun toPlatformShopCandidate(snap: CompanionShopSnapshot): PlatformShopCandidate {
        val hash = shortHash(snap.key)
        return PlatformShopCandidate(
            platform = snap.platform,
            shopId = "cmp_${snap.platform}_$hash",
            shopName = snap.shopName,
            address = "来自官方 App 伴侣收录（0风控）",
            deliveryTimeText = "官方App同步",
            minOrderPrice = snap.minOrderPrice,
            baseDeliveryFee = snap.baseDeliveryFee,
            originalDeliveryFee = snap.baseDeliveryFee,
            promoTags = (listOf("官方App同步") + snap.promoTags).distinct().take(8),
            fullReductions = snap.fullReductions,
            coupons = snap.coupons,
            previewDishes = snap.dishes
        )
    }

    fun findMatchingCandidatesForKeyword(keyword: String): Map<String, List<PlatformShopCandidate>> {
        val kwNorm = PlatformParsers.normalizeShopKey(keyword).ifBlank { keyword.trim().lowercase() }
        if (kwNorm.isBlank()) return emptyMap()
        val now = System.currentTimeMillis()
        val grouped = mutableMapOf<String, MutableList<PlatformShopCandidate>>()
        storeMap.values
            .filter { now - it.updatedAt <= SNAPSHOT_TTL_MS && it.dishes.isNotEmpty() }
            .filter { snap ->
                snap.normalizedName.contains(kwNorm) ||
                    kwNorm.contains(snap.normalizedName) ||
                    snap.shopName.contains(keyword.trim(), ignoreCase = true) ||
                    PlatformParsers.textSimilarity(snap.normalizedName, kwNorm) >= 0.52
            }
            .sortedByDescending { it.updatedAt }
            .forEach { snap ->
                grouped.getOrPut(snap.platform) { mutableListOf() }.add(toPlatformShopCandidate(snap))
            }
        return grouped
    }

    fun buildAggregatedShops(): List<AggregatedShop> {
        val now = System.currentTimeMillis()
        val valid = storeMap.values
            .filter { now - it.updatedAt <= SNAPSHOT_TTL_MS && it.dishes.isNotEmpty() }
            .sortedByDescending { it.updatedAt }
        if (valid.isEmpty()) return emptyList()
        val byPlatform = mutableMapOf<String, MutableList<PlatformShopCandidate>>()
        valid.forEach { snap ->
            byPlatform.getOrPut(snap.platform) { mutableListOf() }.add(toPlatformShopCandidate(snap))
        }
        return PlatformParsers.aggregateShops(byPlatform, "")
    }

    fun getAllSnapshots(): List<CompanionShopSnapshot> {
        val now = System.currentTimeMillis()
        return storeMap.values
            .filter { now - it.updatedAt <= SNAPSHOT_TTL_MS && it.dishes.isNotEmpty() }
            .sortedByDescending { it.updatedAt }
    }

    fun clearAll() {
        storeMap.clear()
        _activeRelay.value = null
        publish()
        runCatching { storageFile?.delete() }
    }

    private fun dishKey(d: PlatformDish): String {
        val n = d.name.trim().lowercase().replace(Regex("""\s+"""), "")
        return "${n}_${d.specLabel}"
    }

    private fun shortHash(raw: String): String {
        val md = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return md.take(6).joinToString("") { "%02x".format(it) }
    }

    private fun publish() {
        _snapshots.value = getAllSnapshots()
    }

    private fun persistThrottled(now: Long) {
        if (now - lastPersistAt < 1200L) return
        lastPersistAt = now
        val f = storageFile ?: return
        val list = getAllSnapshots()
        runCatching {
            f.writeText(json.encodeToString(list), Charsets.UTF_8)
        }
    }
}
