package com.waimaihub.app.xposed

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.util.Log
import com.waimaihub.app.companion.OfficialAppCompanionStore
import com.waimaihub.app.engine.PlatformParsers
import java.util.concurrent.Executors

/**
 * Tier 4 本地安全 IPC Provider：
 * 1. 严格校验 callingPackage，仅允许 6 个官方外卖白名单包名及 WaimaiHub 自身调用；
 * 2. 异步复用 PlatformParsers 解析 LSPosed 直读传回的明文 JSON，写入 OfficialAppCompanionStore，
 *    自动带全量杯型 SKU、打包费、满减与神券，零划屏、零风控。
 */
class XposedBridgeProvider : ContentProvider() {

    companion object {
        private const val TAG = "XposedBridgeProvider"
        const val AUTHORITY = "com.waimaihub.app.xposed.bridge"
        const val METHOD_PING = "ping"
        const val METHOD_PUSH_JSON = "push_json"

        val ALLOWED_PACKAGES = setOf(
            "com.waimaihub.app",
            "com.sankuai.meituan",
            "com.sankuai.meituan.takeoutnew",
            "me.ele",
            "com.taobao.taobao",
            "com.jingdong.app.mall",
            "com.jingdong.pdj"
        )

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
            METHOD_PUSH_JSON -> {
                val platform = extras?.getString("platform").orEmpty()
                val kind = extras?.getString("kind").orEmpty()
                val payload = extras?.getString("json").orEmpty()
                val shopHint = extras?.getString("shopName").orEmpty()
                if (platform.isBlank() || payload.length < 200) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                XposedStatusBridge.recordActivity(appCtx, caller, isDataPacket = true)
                worker.execute {
                    runCatching {
                        ingestPayload(platform, kind, payload, shopHint)
                    }.onFailure {
                        Log.w(TAG, "ingestPayload($platform/$kind) error: ${it.message}")
                    }
                }
                Bundle().apply { putBoolean("ok", true) }
            }
            else -> null
        }
    }

    private fun ingestPayload(platform: String, kind: String, rawJson: String, shopHint: String) {
        when (platform) {
            "meituan" -> {
                if (kind == "menu") {
                    val parsed = PlatformParsers.parseMeituanFullMenu(rawJson)
                    if (parsed.dishes.isNotEmpty()) {
                        val name = extractJsonShopName(rawJson).ifBlank { shopHint }
                        OfficialAppCompanionStore.recordObservedPage(
                            platform = "meituan",
                            detectedShopName = name.ifBlank { null },
                            minOrderPrice = null,
                            baseDeliveryFee = null,
                            promoTags = listOf("LSPosed直读"),
                            fullReductions = emptyList(),
                            coupons = emptyList(),
                            observedDishes = parsed.dishes
                        )
                        Log.i(TAG, "LSPosed ingested Meituan menu: ${parsed.dishes.size} dishes")
                    }
                } else if (kind == "search") {
                    val shops = PlatformParsers.parseMeituanSearch(rawJson)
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
                    val parsed = PlatformParsers.parseElemeStoreMenu(rawJson)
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
                            observedDishes = parsed.dishes
                        )
                        Log.i(TAG, "LSPosed ingested Eleme menu: ${parsed.dishes.size} dishes")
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
                    val dishes = PlatformParsers.parseJdStoreProdList(rawJson)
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
                            observedDishes = dishes
                        )
                        Log.i(TAG, "LSPosed ingested JD menu: ${dishes.size} dishes")
                    }
                } else if (kind == "search") {
                    val (shops, _) = PlatformParsers.parseJdSearch(rawJson)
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
