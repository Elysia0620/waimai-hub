package com.waimaihub.app.model

import kotlinx.serialization.Serializable

@Serializable
data class GeoLocation(
    val lat: Double = 31.230416,
    val lng: Double = 121.473701,
    val address: String = "当前定位"
)

@Serializable
data class FullReductionRule(
    val threshold: Double,
    val discount: Double
)

@Serializable
data class PlatformShopCandidate(
    val platform: String,
    val shopId: String,
    val shopName: String,
    val venderId: String? = null,
    val address: String? = null,
    val distanceMeters: Double? = null,
    val deliveryTimeText: String = "",
    val rating: String = "",
    val monthSales: String = "",
    val minOrderPrice: Double = 0.0,
    val baseDeliveryFee: Double = 0.0,
    val originalDeliveryFee: Double = 0.0,
    val promoTags: List<String> = emptyList(),
    val fullReductions: List<FullReductionRule> = emptyList(),
    val coupons: List<CouponCandidate> = emptyList(),
    val previewDishes: List<PlatformDish> = emptyList(),
    val shopUrl: String? = null,
    val deepLink: String? = null,
    val logoUrl: String = ""
)

@Serializable
data class AggregatedShop(
    val groupId: String,
    val displayName: String,
    val addressHint: String? = null,
    val distanceMeters: Double? = null,
    val platforms: Map<String, PlatformShopCandidate> = emptyMap(),
    val matchedCount: Int = 0,
    val alignNote: String = ""
)

@Serializable
data class ShopSearchResponse(
    val elapsedMs: Long = 0,
    val shops: List<AggregatedShop> = emptyList(),
    val errors: Map<String, String> = emptyMap(),
    val platformHints: Map<String, String> = emptyMap(),
    val platformCandidates: Map<String, List<PlatformShopCandidate>> = emptyMap()
)

@Serializable
data class PlatformDish(
    val platform: String,
    val skuId: String,
    val spuId: String? = null,
    val name: String,
    val category: String = "热销推荐",
    val price: Double = 0.0,
    val originalPrice: Double = 0.0,
    val packageFee: Double = 0.0,
    val inStock: Boolean = true,
    // 规范化杯型/规格档位：小杯 / 中杯 / 大杯 / 超大杯 / 小份 / 中份 / 大份 / 单人 / 双人 / 多人 / ""(未标注)
    val specLabel: String = "",
    // 原始规格或描述信息（便于展示与发给 DeepSeek 做精准语义对齐）
    val rawSpec: String = "",
    // 是否为多规格起步价商品（接口未展开子 SKU 时用于提醒核对杯型）
    val hasMultiSpec: Boolean = false,
    // 菜品缩略图 URL（直接取自已有接口字段，零额外请求）
    val imageUrl: String = ""
)

@Serializable
data class UnifiedMenuItem(
    val unifiedId: String,
    val displayName: String,
    val normalizedName: String = "",
    val specLabel: String = "",
    val category: String = "热销推荐",
    val confidence: String = "single",
    val confidenceScore: Double = 1.0,
    val alignSource: String = "rule",
    val alignNote: String = "",
    val minPrice: Double = 0.0,
    val maxPrice: Double = 0.0,
    val availablePlatforms: List<String> = emptyList(),
    val missingPlatforms: List<String> = emptyList(),
    val platformDishes: Map<String, PlatformDish> = emptyMap(),
    val imageUrl: String = ""
)

@Serializable
data class MenuResponse(
    val items: List<UnifiedMenuItem> = emptyList(),
    val fromCache: Boolean = false,
    val notes: List<String> = emptyList()
)

@Serializable
data class CartPlatformSku(
    val skuId: String,
    val spuId: String? = null,
    val name: String,
    val unitPrice: Double,
    val originalPrice: Double = 0.0,
    val packageFee: Double,
    val specLabel: String = ""
)

@Serializable
data class SelectedCartItem(
    val unifiedId: String,
    val displayName: String,
    val quantity: Int,
    val specLabel: String = "",
    val platformSkus: Map<String, CartPlatformSku>
)

@Serializable
data class CouponCandidate(
    val couponId: String = "",
    val title: String = "",
    val discount: Double = 0.0,
    val threshold: Double = 0.0,
    val usable: Boolean = true,
    val isDeliveryCoupon: Boolean = false
)

@Serializable
data class ThresholdTip(
    val gapAmount: Double = 0.0,
    val extraDiscount: Double = 0.0,
    val netSavings: Double = 0.0,
    val description: String = ""
)

@Serializable
data class QuoteBreakdown(
    val goodsPrice: Double = 0.0,
    val packageFee: Double = 0.0,
    val deliveryFee: Double = 0.0,
    val deliveryDiscount: Double = 0.0,
    val shopDiscount: Double = 0.0,
    val platformCouponDiscount: Double = 0.0,
    val extraUserCouponDiscount: Double = 0.0,
    val discountExcludedAmount: Double = 0.0,
    val selectedCoupon: CouponCandidate? = null,
    val minOrderPrice: Double = 0.0,
    val belowMinOrderGap: Double = 0.0,
    val finalPrice: Double = 0.0
)

@Serializable
data class QuoteItemLine(
    val unifiedId: String,
    val displayName: String,
    val platformSkuName: String = "",
    val quantity: Int,
    val specLabel: String = "",
    val unitPrice: Double? = null,
    val packageFee: Double = 0.0,
    val isDiscounted: Boolean = false,
    val matched: Boolean = false
)

@Serializable
data class PlatformQuoteResult(
    val platform: String,
    val platformName: String,
    val status: String,
    val errorMessage: String? = null,
    val shopId: String? = null,
    val shopName: String? = null,
    val missingItems: List<String> = emptyList(),
    val breakdown: QuoteBreakdown? = null,
    val thresholdTip: ThresholdTip? = null,
    val checkoutUrl: String? = null,
    val deepLink: String? = null,
    val promoSummary: String = "",
    val elapsedMs: Long = 0,
    val itemLines: List<QuoteItemLine> = emptyList()
)

@Serializable
data class CompareQuoteResponse(
    val requestId: String = "",
    val engineSource: String = "android-local",
    val totalElapsedMs: Long = 0,
    val cheapestPlatform: String? = null,
    val maxSavings: Double = 0.0,
    val results: List<PlatformQuoteResult> = emptyList(),
    val notes: List<String> = emptyList()
)

data class AiAlignConfig(
    val enabled: Boolean = true,
    val apiKey: String = "",
    val baseUrl: String = "https://api.deepseek.com/chat/completions",
    val model: String = "deepseek-chat"
) {
    val isReady: Boolean get() = enabled && apiKey.trim().isNotEmpty()
}

enum class PlatformAuthState {
    VIRTUAL_DISPLAY_READY,
    LOGGED_IN,
    NEED_LOGIN,
    NEED_VERIFY,
    COOLDOWN
}

data class PlatformStageStatus(
    val platform: String,
    val label: String,
    val done: Boolean = false,
    val isWarning: Boolean = false,
    val count: Int = 0
)
