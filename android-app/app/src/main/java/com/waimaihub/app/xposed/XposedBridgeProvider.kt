package com.waimaihub.app.xposed

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import com.waimaihub.app.companion.OfficialAppCompanionStore
import com.waimaihub.app.engine.PlatformParsers
import com.waimaihub.app.model.PlatformDish
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream

/**
 * Tier 4 本地安全 IPC Provider：
 * 1. 严格校验 callingPackage，仅允许 6 个官方外卖白名单包名及 WaimaiHub 自身调用；
 * 2. 兼容官方原生 App 直出 JSON 与 H5 桥接 JSON 两种结构，自动适配后复用 PlatformParsers 解析入库。
 */
class XposedBridgeProvider : ContentProvider() {

    companion object {
        private const val TAG = "XposedBridgeProvider"
        const val AUTHORITY = "com.waimaihub.app.xposed.bridge"
        const val METHOD_PING = "ping"
        const val METHOD_PUSH_JSON = "push_json"
        const val METHOD_GET_GEO = "get_geo"

        val ALLOWED_PACKAGES = setOf(
            "com.waimaihub.app",
            "com.sankuai.meituan",
            "com.sankuai.meituan.takeoutnew",
            "me.ele",
            "com.taobao.taobao",
            "com.jingdong.app.mall",
            "com.jingdong.pdj"
        )

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }
        private val worker = Executors.newSingleThreadExecutor()
    }

    override fun onCreate(): Boolean {
        context?.let {
            OfficialAppCompanionStore.init(it.applicationContext)
            XposedStatusBridge.init(it.applicationContext)
        }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val caller = callingPackage.orEmpty()
        if (caller !in ALLOWED_PACKAGES) {
            Log.w(TAG, "Rejected unauthorized caller: $caller")
            return null
        }
        val appCtx = context?.applicationContext ?: return null
        OfficialAppCompanionStore.init(appCtx)
        XposedStatusBridge.init(appCtx)

        return when (method) {
            METHOD_PING -> {
                XposedStatusBridge.recordActivity(appCtx, caller, isDataPacket = false)
                Bundle().apply { putBoolean("ok", true) }
            }
            METHOD_GET_GEO -> {
                var la = extras?.getDouble("lat", 0.0) ?: 0.0
                var lo = extras?.getDouble("lng", 0.0) ?: 0.0
                if (la == 0.0 && lo == 0.0 && !arg.isNullOrBlank()) {
                    val parts = arg.split(",")
                    if (parts.size == 2) {
                        la = parts[0].trim().toDoubleOrNull() ?: 0.0
                        lo = parts[1].trim().toDoubleOrNull() ?: 0.0
                    }
                }
                if (la == 0.0 && lo == 0.0) {
                    val cur = XposedStatusBridge.getCurrentGeo(appCtx)
                    la = cur.first
                    lo = cur.second
                }
                val info = if (la != 0.0 || lo != 0.0) {
                    XposedStatusBridge.ensureJdGeoResolved(appCtx, la, lo)
                } else {
                    JdGeoInfo()
                }
                Log.i(TAG, "GET_GEO caller=$caller arg=${arg.orEmpty()} -> (${info.lat},${info.lng}) area=${info.areaStr("-")}")
                Bundle().apply {
                    putDouble("lat", info.lat)
                    putDouble("lng", info.lng)
                    putInt("provinceId", info.provinceId)
                    putString("provinceName", info.provinceName)
                    putInt("cityId", info.cityId)
                    putString("cityName", info.cityName)
                    putInt("countyId", info.countyId)
                    putString("countyName", info.countyName)
                    putInt("townId", info.townId)
                    putString("townName", info.townName)
                }
            }
            METHOD_PUSH_JSON -> {
                val platform = extras?.getString("platform").orEmpty()
                val kind = extras?.getString("kind").orEmpty()
                val payload = extractPayload(extras)
                val shopHint = extras?.getString("shopName").orEmpty()
                val urlHint = extras?.getString("url").orEmpty()
                if (kind == "diag") {
                    val safe = payload.replace(Regex("""[A-Za-z0-9_-]{32,}"""), "<RED>").take(420)
                    Log.i(TAG, "DIAG [$platform] url=${urlHint.take(90)} body=$safe")
                    return Bundle().apply { putBoolean("ok", true) }
                }
                if (platform.isBlank() || payload.length < 200) {
                    if (payload.isNotBlank()) {
                        Log.i(TAG, "SHORT [$platform/$kind] len=${payload.length} url=${urlHint.take(70)} body=${payload.take(180)}")
                    }
                    return Bundle().apply { putBoolean("ok", false) }
                }
                XposedStatusBridge.recordActivity(appCtx, caller, isDataPacket = true)
                Log.i(TAG, "Push received [$platform/$kind] len=${payload.length} url=${urlHint.take(90)}")
                worker.execute {
                    runCatching {
                        ingestPayload(platform, kind, payload, shopHint, urlHint)
                    }.onFailure {
                        Log.w(TAG, "ingestPayload($platform/$kind) error: ${it.message}")
                    }
                }
                Bundle().apply { putBoolean("ok", true) }
            }
            else -> null
        }
    }

    private fun extractPayload(extras: Bundle?): String {
        if (extras == null) return ""
        val fd = runCatching {
            @Suppress("DEPRECATION")
            extras.getParcelable<ParcelFileDescriptor>("json_fd")
        }.getOrNull()
        if (fd != null) {
            return runCatching {
                ParcelFileDescriptor.AutoCloseInputStream(fd).use { ins ->
                    GZIPInputStream(ins).bufferedReader(Charsets.UTF_8).use { it.readText() }
                }
            }.getOrDefault("")
        }
        val gz = extras.getByteArray("json_gz")
        if (gz != null && gz.isNotEmpty()) {
            return runCatching {
                GZIPInputStream(ByteArrayInputStream(gz)).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.getOrDefault("")
        }
        return extras.getString("json").orEmpty()
    }

    private fun ingestPayload(platform: String, kind: String, rawJson: String, shopHint: String, urlHint: String = "") {
        val activeKw = OfficialAppCompanionStore.getActiveSearchKeyword(platform)
        when (platform) {
            "meituan" -> {
                if (kind == "menu") {
                    val adapted = adaptNativeMeituanMenuJson(rawJson)
                    val parsed = PlatformParsers.parseMeituanFullMenu(adapted)
                    if (parsed.dishes.isNotEmpty()) {
                        val name = extractJsonShopName(rawJson).ifBlank { shopHint }
                        val fr = PlatformParsers.parseFullReductionsFromText(parsed.poiDiscountTexts.joinToString(" "))
                        val cp = PlatformParsers.parseCouponsFromText(parsed.poiDiscountTexts.joinToString(" "))
                        OfficialAppCompanionStore.recordObservedPage(
                            platform = "meituan",
                            detectedShopName = name.ifBlank { null },
                            minOrderPrice = parsed.poiMinOrder,
                            baseDeliveryFee = parsed.poiShippingFee,
                            promoTags = (listOf("LSPosed直读") + parsed.poiDiscountTexts.filter { it.length <= 18 }).distinct().take(8),
                            fullReductions = fr,
                            coupons = cp,
                            observedDishes = parsed.dishes,
                            isFullMenuSample = true
                        )
                        Log.i(TAG, "LSPosed ingested Meituan menu: ${parsed.dishes.size} dishes (shop=$name)")
                    }
                } else if (kind == "search") {
                    val shops = PlatformParsers.parseMeituanSearch(rawJson)
                    if (shops.isNotEmpty()) {
                        OfficialAppCompanionStore.recordSearchCandidates("meituan", activeKw, shops, "lsposed")
                        Log.i(TAG, "LSPosed ingested Meituan search: ${shops.size} shops (kw=$activeKw)")
                    } else {
                        // 临时诊断：原生 v11/search/globalpage 解析为 0 时落盘样本供结构适配，后续正式版移除
                        runCatching {
                            val f = java.io.File(context?.cacheDir, "mt_search_unparsed.json")
                            if (!f.exists() || System.currentTimeMillis() - f.lastModified() > 8000L) {
                                f.writeText(rawJson, Charsets.UTF_8)
                                Log.w(TAG, "Saved MT search sample ${rawJson.length}B")
                            }
                        }
                    }
                    shops.filter { it.previewDishes.isNotEmpty() }.take(5).forEach { s ->
                        OfficialAppCompanionStore.recordObservedPage(
                            platform = "meituan",
                            detectedShopName = s.shopName,
                            minOrderPrice = s.minOrderPrice.takeIf { it > 0.0 },
                            baseDeliveryFee = s.baseDeliveryFee,
                            promoTags = (listOf("LSPosed直读") + s.promoTags).distinct().take(8),
                            fullReductions = s.fullReductions,
                            coupons = s.coupons,
                            observedDishes = s.previewDishes
                        )
                    }
                }
            }
            "eleme" -> {
                if (kind == "menu") {
                    val adapted = adaptNativeElemeMenuJson(rawJson)
                    val parsed = PlatformParsers.parseElemeStoreMenu(adapted)
                    if (parsed.dishes.isNotEmpty()) {
                        val name = extractJsonShopName(rawJson).ifBlank { shopHint }
                        OfficialAppCompanionStore.recordObservedPage(
                            platform = "eleme",
                            detectedShopName = name.ifBlank { null },
                            minOrderPrice = null,
                            baseDeliveryFee = null,
                            promoTags = listOf("LSPosed直读"),
                            fullReductions = emptyList(),
                            coupons = emptyList(),
                            observedDishes = parsed.dishes,
                            isFullMenuSample = true
                        )
                        Log.i(TAG, "LSPosed ingested Eleme menu: ${parsed.dishes.size} dishes (shop=$name)")
                    }
                } else if (kind == "head") {
                    val head = PlatformParsers.parseElemeStoreHead(rawJson)
                    val name = extractJsonShopName(rawJson).ifBlank { shopHint }
                    if (name.isNotBlank() && (head.fullReductions.isNotEmpty() || head.coupons.isNotEmpty())) {
                        OfficialAppCompanionStore.recordObservedPage(
                            platform = "eleme",
                            detectedShopName = name,
                            minOrderPrice = head.minOrderPrice,
                            baseDeliveryFee = head.baseDeliveryFee,
                            promoTags = (listOf("LSPosed直读") + head.promoTags).distinct().take(8),
                            fullReductions = head.fullReductions,
                            coupons = head.coupons,
                            observedDishes = emptyList()
                        )
                    }
                } else if (kind == "search") {
                    val shops = PlatformParsers.parseElemeMtopSearch(rawJson)
                    if (shops.isNotEmpty()) {
                        OfficialAppCompanionStore.recordSearchCandidates("eleme", activeKw, shops, "lsposed")
                        Log.i(TAG, "LSPosed ingested Eleme search: ${shops.size} shops (kw=$activeKw)")
                    }
                    shops.filter { it.previewDishes.isNotEmpty() }.take(5).forEach { s ->
                        OfficialAppCompanionStore.recordObservedPage(
                            platform = "eleme",
                            detectedShopName = s.shopName,
                            minOrderPrice = s.minOrderPrice.takeIf { it > 0.0 },
                            baseDeliveryFee = s.baseDeliveryFee,
                            promoTags = (listOf("LSPosed直读") + s.promoTags).distinct().take(8),
                            fullReductions = s.fullReductions,
                            coupons = s.coupons,
                            observedDishes = s.previewDishes
                        )
                    }
                }
            }
            "jd" -> {
                if (kind == "menu") {
                    if (urlHint.contains("storeCoupon", ignoreCase = true)) {
                        val extraCoupons = PlatformParsers.parseJdStoreCoupons(rawJson)
                        if (extraCoupons.isNotEmpty()) {
                            OfficialAppCompanionStore.recordObservedPage(
                                platform = "jd",
                                detectedShopName = extractJsonShopName(rawJson).ifBlank { shopHint }.ifBlank { null },
                                minOrderPrice = null,
                                baseDeliveryFee = null,
                                promoTags = listOf("LSPosed直读"),
                                fullReductions = emptyList(),
                                coupons = extraCoupons,
                                observedDishes = emptyList()
                            )
                        }
                    } else {
                        val dishes = PlatformParsers.parseJdStoreProdList(rawJson).ifEmpty {
                            parseGenericNativeJdDishes(rawJson)
                        }
                        if (dishes.isNotEmpty()) {
                            val name = extractJsonShopName(rawJson).ifBlank { shopHint }
                            OfficialAppCompanionStore.recordObservedPage(
                                platform = "jd",
                                detectedShopName = name.ifBlank { null },
                                minOrderPrice = null,
                                baseDeliveryFee = null,
                                promoTags = listOf("LSPosed直读"),
                                fullReductions = emptyList(),
                                coupons = emptyList(),
                                observedDishes = dishes,
                                isFullMenuSample = true
                            )
                            Log.i(TAG, "LSPosed ingested JD menu: ${dishes.size} dishes (shop=$name)")
                        }
                    }
                } else if (kind == "search") {
                    val (shops, _) = PlatformParsers.parseJdSearch(rawJson)
                    val curGeo = context?.applicationContext?.let { XposedStatusBridge.getCurrentGeo(it) } ?: (0.0 to 0.0)
                    val userOutsideBeijing = (curGeo.first != 0.0 || curGeo.second != 0.0) &&
                        !(curGeo.first in 39.0..41.1 && curGeo.second in 115.4..117.6)
                    val bjHint = Regex("北京|东城区|西城区|朝阳|海淀|三里屯|酒仙桥|望京|丰台")
                    val bjCount = shops.count { s -> bjHint.containsMatchIn(s.shopName + " " + s.address.orEmpty()) }
                    if (userOutsideBeijing && shops.isNotEmpty() && bjCount * 2 >= shops.size) {
                        Log.w(TAG, "Dropped off-city JD search batch ($bjCount/${shops.size} Beijing shops while userGeo=${curGeo.first},${curGeo.second})")
                        return
                    }
                    if (shops.isNotEmpty()) {
                        OfficialAppCompanionStore.recordSearchCandidates("jd", activeKw, shops, "lsposed")
                        Log.i(TAG, "LSPosed ingested JD search: ${shops.size} shops (kw=$activeKw)")
                    }
                    shops.filter { it.previewDishes.isNotEmpty() }.take(5).forEach { s ->
                        OfficialAppCompanionStore.recordObservedPage(
                            platform = "jd",
                            detectedShopName = s.shopName,
                            minOrderPrice = s.minOrderPrice.takeIf { it > 0.0 },
                            baseDeliveryFee = s.baseDeliveryFee,
                            promoTags = (listOf("LSPosed直读") + s.promoTags).distinct().take(8),
                            fullReductions = s.fullReductions,
                            coupons = s.coupons,
                            observedDishes = s.previewDishes
                        )
                    }
                }
            }
        }
    }

    /**
     * 将美团原生 App 接口的 food_spu_tags / product_spu_list 适配为 PlatformParsers.parseMeituanFullMenu 识别的 tagResults 结构。
     */
    private fun adaptNativeMeituanMenuJson(raw: String): String {
        if (raw.contains("\"tagResults\"")) return raw
        return runCatching {
            val root = json.parseToJsonElement(raw).jsonObject
            val data = (root["data"] as? JsonObject) ?: root
            val foodTags = (data["food_spu_tags"] as? JsonArray) ?: findJsonArrayByKey(root, "food_spu_tags", 0)
            val prodList = (data["product_spu_list"] as? JsonArray) ?: findJsonArrayByKey(root, "product_spu_list", 0)
            val poiInfo = (data["poi_info"] as? JsonObject) ?: findJsonObjectByKey(root, "poi_info", 0)

            val tagResults = buildJsonArray {
                if (foodTags != null) {
                    for (tEl in foodTags) {
                        val tObj = tEl as? JsonObject ?: continue
                        val spus = tObj["spus"] as? JsonArray ?: continue
                        if (spus.isEmpty()) continue
                        add(
                            buildJsonObject {
                                put("tagName", tObj["name"]?.jsonPrimitive?.contentOrNull ?: "门店商品")
                                put("spus", spus)
                            }
                        )
                    }
                } else if (prodList != null && prodList.isNotEmpty()) {
                    add(
                        buildJsonObject {
                            put("tagName", data["tag_name"]?.jsonPrimitive?.contentOrNull ?: "门店商品")
                            put("spus", prodList)
                        }
                    )
                }
            }
            if (tagResults.isEmpty()) return raw

            val wrapped = buildJsonObject {
                put("tagResults", tagResults)
                if (poiInfo != null) {
                    put("poiInfo", poiInfo)
                }
            }
            wrapped.toString()
        }.getOrDefault(raw)
    }

    private fun findJsonArrayByKey(el: JsonElement, key: String, depth: Int): JsonArray? {
        if (depth > 5) return null
        return when (el) {
            is JsonObject -> {
                (el[key] as? JsonArray) ?: el.values.firstNotNullOfOrNull { findJsonArrayByKey(it, key, depth + 1) }
            }
            is JsonArray -> el.firstNotNullOfOrNull { findJsonArrayByKey(it, key, depth + 1) }
            else -> null
        }
    }

    private fun findJsonObjectByKey(el: JsonElement, key: String, depth: Int): JsonObject? {
        if (depth > 5) return null
        return when (el) {
            is JsonObject -> {
                (el[key] as? JsonObject) ?: el.values.firstNotNullOfOrNull { findJsonObjectByKey(it, key, depth + 1) }
            }
            is JsonArray -> el.firstNotNullOfOrNull { findJsonObjectByKey(it, key, depth + 1) }
            else -> null
        }
    }

    /**
     * 将饿了么原生 App 可能直接解包后的 itemGroups 适配为 PlatformParsers.parseElemeStoreMenu 识别的结构。
     */
    private fun adaptNativeElemeMenuJson(raw: String): String {
        if (raw.contains("\"resultMap\"") && raw.contains("\"menu\"")) return raw
        return runCatching {
            val root = json.parseToJsonElement(raw).jsonObject
            val itemGroups: JsonArray? = (root["itemGroups"] as? JsonArray)
                ?: ((root["menu"] as? JsonObject)?.get("itemGroups") as? JsonArray)
                ?: ((root["data"] as? JsonObject)?.get("menu") as? JsonObject)?.get("itemGroups") as? JsonArray
                ?: ((root["data"] as? JsonObject)?.get("itemGroups") as? JsonArray)
            if (itemGroups == null || itemGroups.isEmpty()) return raw
            buildJsonObject {
                put(
                    "data",
                    buildJsonObject {
                        put(
                            "resultMap",
                            buildJsonObject {
                                put(
                                    "menu",
                                    buildJsonObject {
                                        put("itemGroups", itemGroups)
                                    }
                                )
                            }
                        )
                    }
                )
            }.toString()
        }.getOrDefault(raw)
    }

    /**
     * 兜底解析京东秒送/到家原生 App 门店商品 JSON：严格校验秒送字段并剔除数码/网购商品，严防污染餐饮菜单。
     */
    private fun parseGenericNativeJdDishes(raw: String): List<PlatformDish> {
        if (!raw.contains("\"prodList\"") && !raw.contains("\"packageFee\"") && !raw.contains("\"prodName\"") && !raw.contains("\"skuName\"")) {
            return emptyList()
        }
        val nonFoodRe = Regex("""(手机|耳机|笔记本|显卡|电脑|平板|手表|机器人|相机|路由器|电视|空调|洗衣机|索尼|苹果|华为|红魔|努比亚|SONY|iPhone|iPad|nubia|PRO\+|Ultra)""", RegexOption.IGNORE_CASE)
        return runCatching {
            val root = json.parseToJsonElement(raw)
            val out = mutableListOf<PlatformDish>()
            val seen = mutableSetOf<String>()
            fun walk(el: JsonElement, depth: Int) {
                if (depth > 8 || out.size >= 240) return
                when (el) {
                    is JsonArray -> el.forEach { walk(it, depth + 1) }
                    is JsonObject -> {
                        val name = (el["skuName"]?.jsonPrimitive?.contentOrNull ?: el["prodName"]?.jsonPrimitive?.contentOrNull)?.trim()
                        val skuId = el["skuId"]?.jsonPrimitive?.contentOrNull?.trim()
                        if (!name.isNullOrBlank() && !skuId.isNullOrBlank() && !nonFoodRe.containsMatchIn(name) && seen.add(skuId)) {
                            val priceStr = el["realTimePrice"]?.jsonPrimitive?.contentOrNull
                                ?: el["handPrice"]?.jsonPrimitive?.contentOrNull
                                ?: el["jdPrice"]?.jsonPrimitive?.contentOrNull
                                ?: el["price"]?.jsonPrimitive?.contentOrNull
                            val price = priceStr?.toDoubleOrNull()
                                ?: el["realTimePrice"]?.jsonPrimitive?.doubleOrNull
                                ?: el["price"]?.jsonPrimitive?.doubleOrNull
                                ?: 0.0
                            if (price in 0.5..480.0) {
                                out.add(
                                    PlatformDish(
                                        platform = "jd",
                                        skuId = skuId,
                                        name = name,
                                        category = "门店商品",
                                        price = price,
                                        originalPrice = price,
                                        packageFee = 1.0,
                                        inStock = true,
                                        specLabel = PlatformParsers.extractSpecLabel(name)
                                    )
                                )
                            }
                        }
                        el.values.forEach { walk(it, depth + 1) }
                    }
                    is JsonPrimitive -> Unit
                }
            }
            walk(root, 0)
            out
        }.getOrDefault(emptyList())
    }

    private fun extractJsonShopName(raw: String): String {
        val re = Regex(""""(?:poi_name|poiName|shopName|storeName|restaurantName)"\s*:\s*"([^"]{2,40})"""")
        return re.find(raw)?.groupValues?.getOrNull(1)?.trim().orEmpty()
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
