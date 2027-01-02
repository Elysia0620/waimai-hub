package com.waimaihub.app.engine

import com.waimaihub.app.model.*
import kotlinx.serialization.json.*
import java.net.URLEncoder
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * 三平台真实响应解析、杯型/规格拆解、跨平台同店聚合、同规格精准对齐、以及全成本最优券算价引擎。
 */
object PlatformParsers {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val numRe = Regex("""(\d+(?:\.\d+)?)""")
    private val fullRedRe = Regex("""(?:满)?\s*(\d+(?:\.\d+)?)\s*减\s*(\d+(?:\.\d+)?)""")
    private val couponRe = Regex("""(\d+(?:\.\d+)?)\s*元(?:无门槛|红包|神券|店铺券|券)?""")

    // 安全访问器：彻底避免服务端返回 JsonNull / 异构类型时触发 IllegalArgumentException
    private val JsonElement?.asObj: JsonObject?
        get() = this as? JsonObject
    private val JsonElement?.asArr: JsonArray?
        get() = this as? JsonArray
    private val JsonElement?.asStr: String?
        get() = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    private val JsonElement?.asDbl: Double?
        get() = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull
    private val JsonElement?.asInt: Int?
        get() = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.intOrNull
    private val JsonElement?.asBool: Boolean?
        get() = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.booleanOrNull

    fun stripJsonp(raw: String): String {
        val t = raw.trim()
        if (t.startsWith("{") || t.startsWith("[")) return t
        val startObj = t.indexOf('{')
        val endObj = t.lastIndexOf('}')
        if (startObj >= 0 && endObj > startObj) {
            return t.substring(startObj, endObj + 1)
        }
        return t
    }

    fun unquoteJsString(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed == "null" || trimmed.isEmpty()) return ""
        return runCatching {
            val el = json.parseToJsonElement(trimmed)
            if (el is JsonPrimitive && el.isString) el.content else trimmed
        }.getOrDefault(trimmed)
    }

    fun unescapeHtml(raw: String): String {
        if (!raw.contains('&')) return raw
        var cur = raw
        // 两轮解码，同时解决饿了么接口偶发的双层转义（如 &amp;amp;）
        repeat(2) {
            val next = cur
                .replace("&amp;", "&")
                .replace("&nbsp;", " ")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace(Regex("""&#(\d+);""")) { m ->
                    m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: m.value
                }
            if (next == cur) return@repeat
            cur = next
        }
        return cur.replace(Regex("""\s{2,}"""), " ").trim()
    }

    fun normalizeImageUrl(raw: String?, elemeHashFallback: Boolean = false): String {
        val s = raw?.trim().orEmpty()
        if (s.isBlank()) return ""
        return when {
            s.startsWith("https://") -> s
            s.startsWith("http://") -> "https://" + s.removePrefix("http://")
            s.startsWith("//") -> "https:$s"
            s.startsWith("jfs/") -> "https://m.360buyimg.com/mobilecms/$s"
            elemeHashFallback && s.length >= 16 && !s.contains("/") -> {
                val ext = when {
                    s.endsWith("png", ignoreCase = true) -> "png"
                    s.endsWith("jpeg", ignoreCase = true) -> "jpeg"
                    s.endsWith("gif", ignoreCase = true) -> "gif"
                    s.endsWith("webp", ignoreCase = true) -> "webp"
                    else -> "jpeg"
                }
                "https://cube.elemecdn.com/${s[0]}/${s.substring(1, 3)}/${s.substring(3)}.$ext"
            }
            else -> ""
        }
    }

    fun extractFirstNumber(text: String?, defaultVal: Double = 0.0): Double {
        if (text.isNullOrBlank()) return defaultVal
        return numRe.find(text)?.groupValues?.get(1)?.toDoubleOrNull() ?: defaultVal
    }

    fun parseDistanceMeters(text: String?): Double? {
        if (text.isNullOrBlank()) return null
        val m = Regex("""(\d+(?:\.\d+)?)\s*(km|m)""", RegexOption.IGNORE_CASE).find(text) ?: return null
        val v = m.groupValues[1].toDoubleOrNull() ?: return null
        return if (m.groupValues[2].equals("km", ignoreCase = true)) v * 1000.0 else v
    }

    // ==================== 0. 杯型 / 份量规格提取与标准化 ====================
    private val mlRe = Regex("""(\d{3,4})\s*(ml|毫升)""", RegexOption.IGNORE_CASE)
    private val literRe = Regex("""(\d+(?:\.\d+)?)\s*(l|升)(?![a-z])""", RegexOption.IGNORE_CASE)

    /**
     * 从商品名称与规格文本中提取标准化杯型/规格档位：
     * 饮品杯型：超大杯 / 大杯 / 中杯 / 小杯
     * 餐食份量：超大份 / 大份 / 中份 / 小份 / 单人 / 双人 / 多人
     */
    fun extractSpecLabel(name: String, rawSpec: String = ""): String {
        val text = "$name $rawSpec"
        if (text.isBlank()) return ""

        // 1. 优先匹配显式杯型
        when {
            Regex("""(超大杯|特大杯|巨无霸杯|吨吨桶|1L桶|XL杯|加大杯)""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> return "超大杯"
            Regex("""(大杯|(?<![a-zA-Z])L杯|大号杯)""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> return "大杯"
            Regex("""(中杯|标准杯|常规杯|(?<![a-zA-Z])M杯)""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> return "中杯"
            Regex("""(小杯|迷你杯|(?<![a-zA-Z])S杯|mini杯)""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> return "小杯"
        }

        // 2. 按容量毫秒/升推断杯型（奶茶/咖啡常用标准：<=420ml 小杯，430~580ml 中杯，590~850ml 大杯，>=860ml 超大杯）
        literRe.find(text)?.groupValues?.get(1)?.toDoubleOrNull()?.let { lVal ->
            if (lVal >= 0.85) return "超大杯"
            if (lVal >= 0.58) return "大杯"
        }
        mlRe.find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { ml ->
            return when {
                ml >= 860 -> "超大杯"
                ml >= 590 -> "大杯"
                ml >= 430 -> "中杯"
                ml in 180..429 -> "小杯"
                else -> ""
            }
        }

        // 3. 餐食份量、快餐件数与人数套餐（防止「2块原味鸡」与「5块原味鸡」混比）
        when {
            Regex("""(双人餐|双人份|2人餐|两杯装|2杯装|双杯|双人桶)""").containsMatchIn(text) -> return "双人"
            Regex("""(三人餐|3人餐|四人餐|4人餐|多人餐|全家桶|欢享桶|分享桶)""").containsMatchIn(text) -> return "多人"
            Regex("""(单人餐|1人餐|一人食|单人套餐)""").containsMatchIn(text) -> return "单人"
            Regex("""(超大份|特大份|加大份)""").containsMatchIn(text) -> return "超大份"
            Regex("""(大份|大碗|大盒|大薯|大可)""").containsMatchIn(text) -> return "大份"
            Regex("""(中份|中碗|常规份|标准份|中薯|中可)""").containsMatchIn(text) -> return "中份"
            Regex("""(小份|小碗|迷你份|小薯|小可)""").containsMatchIn(text) -> return "小份"
        }
        Regex("""(\d+|两|二|三|四|五|六|八|十)\s*(块|只|个|翅|根|串|片|枚|粒|杯)(?:装)?""").find(text)?.let { m ->
            val rawNum = m.groupValues[1]
            val unit = m.groupValues[2]
            val normNum = when (rawNum) {
                "两", "二" -> "2"
                "三" -> "3"
                "四" -> "4"
                "五" -> "5"
                "六" -> "6"
                "八" -> "8"
                "十" -> "10"
                else -> rawNum
            }
            val nVal = normNum.toIntOrNull()
            if (nVal != null && nVal in 2..20) {
                return "${nVal}${unit}"
            }
        }

        return ""
    }

    /**
     * 判断两个规格标签的兼容度：
     * - 1.0：完全一致（例如 大杯 vs 大杯，或都未标注）
     * - 0.55：一方未标注，另一方是常见默认档（中杯/中份），或价格非常接近（<=12%）
     * - 0.0：明确冲突（如 大杯 vs 中杯、大杯 vs 小杯、双人 vs 单人），绝不合并！
     */
    fun specCompatibility(specA: String, specB: String, priceDiffRatio: Double): Double {
        if (specA == specB) return 1.0
        if (specA.isNotBlank() && specB.isNotBlank()) return 0.0
        val known = specA.ifBlank { specB }
        return when (known) {
            "中杯", "中份", "单人" -> if (priceDiffRatio <= 0.20) 0.65 else 0.0
            "小杯", "小份" -> if (priceDiffRatio <= 0.12) 0.55 else 0.0
            "大杯", "大份", "超大杯", "超大份" -> if (priceDiffRatio <= 0.05) 0.50 else 0.0
            else -> 0.0
        }
    }

    fun cleanDisplayDishName(rawName: String): String {
        return unescapeHtml(rawName)
            .replace(Regex("""【[^】]{1,12}】"""), "")
            .replace(Regex("""\[[^\]]{1,12}]"""), "")
            .replace(Regex("""^(招牌|热销|人气|必点|爆款|推荐|经典|新品|门店第\d+|店长推荐|超值|限量)[·\s\-|]*"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .ifBlank { unescapeHtml(rawName).trim() }
    }

    fun parseFullReductionsFromText(text: String): List<FullReductionRule> {
        val seen = mutableSetOf<String>()
        val list = mutableListOf<FullReductionRule>()
        fullRedRe.findAll(text).forEach { m ->
            val th = m.groupValues[1].toDoubleOrNull() ?: return@forEach
            val dc = m.groupValues[2].toDoubleOrNull() ?: return@forEach
            if (th > dc && dc > 0.0 && th <= 500.0) {
                val key = "$th-$dc"
                if (seen.add(key)) list.add(FullReductionRule(th, dc))
            }
        }
        return list.sortedBy { it.threshold }
    }

    fun parseCouponsFromText(text: String): List<CouponCandidate> {
        val seen = mutableSetOf<String>()
        val out = mutableListOf<CouponCandidate>()
        Regex("""满\s*(\d+(?:\.\d+)?)\s*(?:可用|减)\s*[¥￥]?\s*(\d+(?:\.\d+)?)""").findAll(text).forEach { m ->
            val th = m.groupValues[1].toDoubleOrNull() ?: return@forEach
            val dc = m.groupValues[2].toDoubleOrNull() ?: return@forEach
            if (dc > 0 && dc <= 60 && seen.add("c-$th-$dc")) {
                out.add(CouponCandidate("c_${th}_${dc}", "满${th.toInt()}减${dc.toInt()}券", dc, th, true))
            }
        }
        couponRe.findAll(text).forEach { m ->
            val dc = m.groupValues[1].toDoubleOrNull() ?: return@forEach
            if (dc in 1.0..40.0 && seen.add("raw-$dc")) {
                val noThresh = m.value.contains("无门槛")
                out.add(
                    CouponCandidate(
                        couponId = "r_$dc",
                        title = m.value,
                        discount = dc,
                        threshold = if (noThresh) 0.0 else max(dc + 8.0, 20.0),
                        usable = true
                    )
                )
            }
        }
        return out
    }

    // ==================== 1. 美团 globalpage & DOM 解析 ====================
    fun parseMeituanSearch(rawBody: String): List<PlatformShopCandidate> {
        val root = runCatching { json.parseToJsonElement(rawBody).asObj }.getOrNull() ?: return emptyList()
        val modules = root["data"].asObj?.get("module_list").asArr ?: return emptyList()
        val shops = mutableListOf<PlatformShopCandidate>()

        for (mod in modules) {
            val mObj = mod.asObj ?: continue
            val strData = mObj["string_data"].asStr
            if (strData == null) {
                // 原生外卖搜索 v11/search/globalpage：卡片结构为 data.{base, ship_fee, delivery, products, coupon_infos}，无 string_data
                parseMeituanNativeSearchModule(mObj)?.let { nativeShop ->
                    if (shops.none { it.shopId == nativeShop.shopId || it.shopName == nativeShop.shopName }) {
                        shops.add(nativeShop)
                    }
                }
                if (shops.size >= 8) break
                continue
            }
            val sd = runCatching { json.parseToJsonElement(strData).asObj }.getOrNull() ?: continue
            val name = sd["name"].asStr?.trim() ?: continue
            if (name.isBlank()) continue
            val poiIdStr = sd["poi_id_str"].asStr
                ?: sd["id"].asStr
                ?: continue

            val minPriceTip = sd["min_price_tip"].asStr ?: ""
            val shipTip = sd["shipping_fee_tip"].asStr ?: ""
            val origShipTip = sd["origin_shipping_fee_tip"].asStr ?: ""
            val shipFeeNum = sd["shipping_fee"].asDbl
                ?: if (shipTip.contains("免配送")) 0.0 else extractFirstNumber(shipTip, 0.0)
            val origShipNum = extractFirstNumber(origShipTip, shipFeeNum)

            val promoTexts = mutableListOf<String>()
            sd["poi_tags"].asArr?.forEach { tagEl ->
                tagEl.asObj?.get("text").asStr?.let { if (it.isNotBlank()) promoTexts.add(it) }
            }
            sd["discounts2"].asArr?.forEach { dEl ->
                dEl.asObj?.get("info").asStr?.let { if (it.isNotBlank()) promoTexts.add(it) }
            }
            sd["coupon_infos"].asArr?.forEach { cEl ->
                cEl.asObj?.get("title").asStr?.let { if (it.isNotBlank()) promoTexts.add(it) }
            }
            val joinedPromos = promoTexts.joinToString(" ")
            val fullReds = parseFullReductionsFromText(joinedPromos)
            val coupons = parseCouponsFromText(joinedPromos)

            val dishes = mutableListOf<PlatformDish>()
            sd["product_list"].asArr?.forEach { prodEl ->
                val pObj = prodEl.asObj ?: return@forEach
                val pName = pObj["product_name"].asStr?.trim() ?: return@forEach
                val pImg = normalizeImageUrl(pObj["picture"].asStr ?: pObj["pic_url"].asStr ?: pObj["pic"].asStr)
                val basePrice = pObj["price"].asDbl
                    ?: extractFirstNumber(pObj["activity_info"].asObj?.get("activity_price").asStr, 0.0)
                val baseOrig = pObj["original_price"].asDbl ?: basePrice
                val spuId = pObj["product_spu_id"].asStr ?: ""
                val skuId = pObj["product_sku_id"].asStr ?: spuId
                val rawSpec = listOfNotNull(
                    pObj["spec"].asStr,
                    pObj["product_desc"].asStr,
                    pObj["description"].asStr,
                    pObj["unit"].asStr
                ).joinToString(" ").trim()

                val subSkus = pObj["skus"].asArr ?: pObj["sku_list"].asArr
                if (subSkus != null && subSkus.size > 1) {
                    var addedSub = false
                    subSkus.forEachIndexed { sIdx, sEl ->
                        val sObj = sEl.asObj ?: return@forEachIndexed
                        val sPrice = sObj["price"].asDbl ?: basePrice
                        val sOrig = sObj["origin_price"].asDbl ?: sObj["original_price"].asDbl ?: sPrice
                        val sSpecRaw = listOfNotNull(sObj["spec"].asStr, sObj["description"].asStr).joinToString(" ").trim()
                        val sLabel = extractSpecLabel(pName, sSpecRaw).ifBlank { sSpecRaw.take(8) }
                        if (sPrice > 0) {
                            addedSub = true
                            dishes.add(
                                PlatformDish(
                                    platform = "meituan",
                                    skuId = sObj["id"].asStr ?: "${skuId}_$sIdx",
                                    spuId = spuId,
                                    name = if (sLabel.isNotBlank() && !pName.contains(sLabel)) "$pName（$sLabel）" else pName,
                                    category = "店铺热销",
                                    price = sPrice,
                                    originalPrice = max(sOrig, sPrice),
                                    packageFee = sObj["box_fee"].asDbl ?: 1.0,
                                    specLabel = extractSpecLabel(pName, sSpecRaw),
                                    rawSpec = sSpecRaw,
                                    hasMultiSpec = true,
                                    imageUrl = normalizeImageUrl(sObj["picture"].asStr).ifBlank { pImg }
                                )
                            )
                        }
                    }
                    if (addedSub) return@forEach
                }

                if (basePrice > 0) {
                    val specLbl = extractSpecLabel(pName, rawSpec)
                    val boxFeeRaw = pObj["box_price"].asDbl ?: pObj["box_fee"].asDbl
                    dishes.add(
                        PlatformDish(
                            platform = "meituan",
                            skuId = skuId.ifBlank { UUID.randomUUID().toString() },
                            spuId = spuId,
                            name = pName,
                            category = "店铺热销",
                            price = basePrice,
                            originalPrice = max(baseOrig, basePrice),
                            packageFee = if (boxFeeRaw != null && boxFeeRaw >= 0.0) boxFeeRaw else 0.0,
                            specLabel = specLbl,
                            rawSpec = rawSpec,
                            hasMultiSpec = (pObj["has_multi_sku"].asBool == true),
                            imageUrl = pImg
                        )
                    )
                }
            }

            val scheme = sd["scheme"].asStr
                ?: "imeituan://www.meituan.com/takeout/food/menu?poi_id_str=${URLEncoder.encode(poiIdStr, "UTF-8")}"
            val shopLogo = normalizeImageUrl(sd["pic_url"].asStr ?: sd["poi_pic"].asStr ?: sd["pic"].asStr)

            shops.add(
                PlatformShopCandidate(
                    platform = "meituan",
                    shopId = poiIdStr,
                    shopName = name,
                    venderId = sd["id"].asStr,
                    address = sd["address"].asStr,
                    distanceMeters = parseDistanceMeters(sd["distance"].asStr),
                    deliveryTimeText = sd["delivery_time_tip"].asStr ?: "",
                    rating = sd["wm_poi_score"].asStr ?: "",
                    monthSales = sd["month_sales_tip"].asStr ?: "",
                    minOrderPrice = extractFirstNumber(minPriceTip, 0.0),
                    baseDeliveryFee = shipFeeNum,
                    originalDeliveryFee = max(origShipNum, shipFeeNum),
                    promoTags = promoTexts.distinct().take(6),
                    fullReductions = fullReds,
                    coupons = coupons,
                    previewDishes = dishes,
                    shopUrl = "https://h5.waimai.meituan.com/waimai/mindex/menu?mtShopId=-100&poi_id_str=$poiIdStr",
                    deepLink = scheme,
                    logoUrl = shopLogo
                )
            )
            if (shops.size >= 8) break
        }
        return shops
    }

    fun parseMeituanDomSearch(rawEvalResult: String): List<PlatformShopCandidate> {
        val unwrapped = unquoteJsString(rawEvalResult)
        val root = runCatching { json.parseToJsonElement(unwrapped).asObj }.getOrNull() ?: return emptyList()
        val cards = root["cards"].asArr ?: return emptyList()
        val shops = mutableListOf<PlatformShopCandidate>()

        cards.forEachIndexed { idx, el ->
            val obj = el.asObj ?: return@forEachIndexed
            val name = obj["shopName"].asStr?.trim() ?: return@forEachIndexed
            val minOrder = obj["minOrderPrice"].asDbl ?: 0.0
            val deliv = obj["baseDeliveryFee"].asDbl ?: 0.0
            val origDeliv = obj["originalDeliveryFee"].asDbl ?: deliv
            val dist = obj["distanceMeters"].asDbl
            val timeTxt = obj["deliveryTimeText"].asStr ?: ""
            val rating = obj["rating"].asStr ?: ""
            val sales = obj["monthSales"].asStr ?: ""
            val promoTags = obj["promoTags"].asArr?.mapNotNull { it.asStr } ?: emptyList()

            val frs = obj["fullReductions"].asArr?.mapNotNull { fe ->
                val fo = fe.asObj ?: return@mapNotNull null
                val th = fo["threshold"].asDbl ?: return@mapNotNull null
                val dc = fo["discount"].asDbl ?: return@mapNotNull null
                FullReductionRule(th, dc)
            } ?: emptyList()

            val coupons = obj["coupons"].asArr?.mapNotNull { ce ->
                val co = ce.asObj ?: return@mapNotNull null
                val dc = co["discount"].asDbl ?: return@mapNotNull null
                val th = co["threshold"].asDbl ?: 0.0
                val title = co["title"].asStr ?: "${dc.toInt()}元红包"
                CouponCandidate("mt_dom_${idx}_$dc", title, dc, th, true)
            } ?: emptyList()

            val dishes = obj["dishes"].asArr?.mapIndexedNotNull { dIdx, de ->
                val dobj = de.asObj ?: return@mapIndexedNotNull null
                val dn = dobj["name"].asStr?.trim() ?: return@mapIndexedNotNull null
                val dp = dobj["price"].asDbl ?: return@mapIndexedNotNull null
                PlatformDish(
                    platform = "meituan",
                    skuId = "mt_dom_sku_${idx}_$dIdx",
                    name = dn,
                    category = "店铺热销",
                    price = dp,
                    originalPrice = dp,
                    packageFee = 1.0,
                    specLabel = extractSpecLabel(dn)
                )
            } ?: emptyList()

            val encName = URLEncoder.encode(name, "UTF-8")
            shops.add(
                PlatformShopCandidate(
                    platform = "meituan",
                    shopId = "mt_dom_${idx}_${normalizeShopKey(name)}",
                    shopName = name,
                    distanceMeters = dist,
                    deliveryTimeText = timeTxt,
                    rating = rating,
                    monthSales = sales,
                    minOrderPrice = minOrder,
                    baseDeliveryFee = deliv,
                    originalDeliveryFee = max(origDeliv, deliv),
                    promoTags = promoTags.distinct().take(6),
                    fullReductions = frs,
                    coupons = coupons,
                    previewDishes = dishes,
                    shopUrl = "https://h5.waimai.meituan.com/waimai/mindex/searchresults?queryType=12002&keyword=$encName&entranceId=0&qwTypeId=11002&mode=search",
                    deepLink = "imeituan://www.meituan.com/search?q=$encName"
                )
            )
        }
        return shops
    }

    // ==================== 2. 饿了么 MTOP 原生 JSON & DOM 解析 ====================
    fun parseElemeMtopSearch(rawBody: String): List<PlatformShopCandidate> {
        val root = runCatching { json.parseToJsonElement(stripJsonp(rawBody)).asObj }.getOrNull() ?: return emptyList()
        val resultArr = root["data"].asObj?.get("result").asArr ?: return emptyList()
        val shops = mutableListOf<PlatformShopCandidate>()
        val seenIds = mutableSetOf<String>()

        for (resEl in resultArr) {
            val listItems = resEl.asObj?.get("listItems").asArr ?: continue
            for (itemEl in listItems) {
                val info = itemEl.asObj?.get("info").asObj ?: continue
                val rest = info["restaurant"].asObj ?: continue
                val sid = rest["id"].asStr
                    ?: itemEl.asObj?.get("uniqueId").asStr
                    ?: continue
                val name = rest["name"].asStr?.trim() ?: continue
                if (name.isBlank() || !seenIds.add(sid)) continue

                val minOrder = rest["floatMinimumOrderAmount"].asDbl ?: 0.0
                val piece = rest["piecewiseAgentFee"].asObj
                val deliv = rest["floatDeliveryFee"].asDbl
                    ?: piece?.get("rules").asArr?.firstOrNull().asObj?.get("fee").asDbl
                    ?: extractFirstNumber(piece?.get("description").asStr, 2.0)
                val origDeliv = extractFirstNumber(piece?.get("noSubsidyFee").asStr, deliv)
                val dist = rest["distance"].asDbl
                val leadTime = rest["orderLeadTime"].asInt
                val rating = rest["rating"].asStr ?: ""
                val sales = rest["recentOrderNumDisplay"].asStr?.let { "月售$it" } ?: ""
                val scheme = rest["scheme"].asStr
                    ?: "https://h5.ele.me/minisearch?from=mobile.default"

                val fullReds = mutableListOf<FullReductionRule>()
                val frSeen = mutableSetOf<String>()
                val coupons = mutableListOf<CouponCandidate>()
                val cpSeen = mutableSetOf<String>()
                val promoTags = mutableListOf<String>()

                rest["smartSupportTags"].asArr?.forEach { tagEl ->
                    val tagObj = tagEl.asObj ?: return@forEach
                    val dataObj = tagObj["data"].asObj
                    val track = dataObj?.get("tagUserTrack").asStr ?: ""
                    val benefitFen = dataObj?.get("benefitAmount").asDbl
                    val condFen = dataObj?.get("useCondition").asDbl
                    val isCouponTag = benefitFen != null || track.startsWith("et:")

                    if (benefitFen != null && benefitFen >= 100.0) {
                        val dc = benefitFen / 100.0
                        val th = (condFen ?: 0.0) / 100.0
                        if (dc <= 60.0 && cpSeen.add("et_${th}_$dc")) {
                            val title = if (th > 0) "满${th.toInt()}减${dc.toInt()}神券" else "${dc.toInt()}元无门槛券"
                            coupons.add(CouponCandidate("ele_et_${th.toInt()}_${dc.toInt()}", title, dc, th, true))
                            promoTags.add(title)
                        }
                    }

                    Regex("""(\d+)#(\d+)""").findAll(track).forEach { m ->
                        val th = (m.groupValues[1].toDoubleOrNull() ?: 0.0) / 100.0
                        val dc = (m.groupValues[2].toDoubleOrNull() ?: 0.0) / 100.0
                        if (th > dc && dc > 0 && th <= 500) {
                            if (isCouponTag) {
                                if (cpSeen.add("et_${th}_$dc")) {
                                    val title = "满${th.toInt()}减${dc.toInt()}神券"
                                    coupons.add(CouponCandidate("ele_et_${th.toInt()}_${dc.toInt()}", title, dc, th, true))
                                    promoTags.add(title)
                                }
                            } else if (frSeen.add("$th-$dc")) {
                                fullReds.add(FullReductionRule(th, dc))
                                promoTags.add("${th.toInt()}减${dc.toInt()}")
                            }
                        }
                    }

                    if (!isCouponTag) {
                        val rawTagText = tagObj.toString()
                        parseFullReductionsFromText(rawTagText).forEach { fr ->
                            if (frSeen.add("${fr.threshold}-${fr.discount}")) {
                                fullReds.add(fr)
                                promoTags.add("${fr.threshold.toInt()}减${fr.discount.toInt()}")
                            }
                        }
                    }
                }

                val dishes = mutableListOf<PlatformDish>()
                info["foods"].asArr?.forEach { fEl ->
                    val fo = fEl.asObj ?: return@forEach
                    val fn = fo["name"].asStr?.trim() ?: return@forEach
                    val fImg = normalizeImageUrl(
                        fo["imagePath"].asStr ?: fo["imageUrl"].asStr ?: fo["imageHash"].asStr ?: fo["picUrl"].asStr,
                        elemeHashFallback = true
                    )
                    val sellPrice = fo["price"].asDbl
                        ?: fo["sellPrice"].asDbl
                        ?: fo["predictPrice"].asDbl
                        ?: 0.0
                    val predictPrice = fo["predictPrice"].asDbl ?: sellPrice
                    val skuId = fo["skuIdStr"].asStr
                        ?: fo["id"].asStr
                        ?: UUID.randomUUID().toString()
                    val rawSpec = listOfNotNull(
                        fo["spec"].asStr,
                        fo["description"].asStr,
                        fo["materials"].asStr,
                        fo["attrs"].asArr?.joinToString(" ") { it.asObj?.get("value").asStr ?: "" }
                    ).joinToString(" ").trim()

                    val specFoods = fo["specfoods"].asArr
                    if (specFoods != null && specFoods.size > 1) {
                        var addedSub = false
                        specFoods.forEachIndexed { sfIdx, sfEl ->
                            val sfo = sfEl.asObj ?: return@forEachIndexed
                            val sfPrice = sfo["price"].asDbl ?: sellPrice
                            val sfOrig = sfo["original_price"].asDbl ?: sfPrice
                            val sfSpecs = sfo["specs"].asArr?.mapNotNull { it.asObj?.get("value").asStr }?.joinToString(" ") ?: ""
                            val sfLabel = extractSpecLabel(fn, "$sfSpecs $rawSpec")
                            if (sfPrice > 0) {
                                addedSub = true
                                dishes.add(
                                    PlatformDish(
                                        platform = "eleme",
                                        skuId = sfo["sku_id"].asStr ?: "${skuId}_$sfIdx",
                                        spuId = fo["eleItemId"].asStr ?: "",
                                        name = if (sfLabel.isNotBlank() && !fn.contains(sfLabel)) "$fn（$sfLabel）" else fn,
                                        category = "店铺热销",
                                        price = sfPrice,
                                        originalPrice = max(sfOrig, sfPrice),
                                        packageFee = sfo["packing_fee"].asDbl ?: 1.0,
                                        specLabel = sfLabel,
                                        rawSpec = sfSpecs.ifBlank { rawSpec },
                                        hasMultiSpec = true,
                                        imageUrl = fImg
                                    )
                                )
                            }
                        }
                        if (addedSub) return@forEach
                    }

                    if (sellPrice > 0) {
                        val finalP = if (fullReds.isNotEmpty() || coupons.isNotEmpty()) sellPrice else min(sellPrice, predictPrice)
                        dishes.add(
                            PlatformDish(
                                platform = "eleme",
                                skuId = skuId,
                                spuId = fo["eleItemId"].asStr ?: "",
                                name = fn,
                                category = "店铺热销",
                                price = finalP,
                                originalPrice = max(sellPrice, predictPrice),
                                packageFee = fo["packingFee"].asDbl ?: 1.0,
                                specLabel = extractSpecLabel(fn, rawSpec),
                                rawSpec = rawSpec,
                                hasMultiSpec = (fo["hasMultiSpec"].asBool == true),
                                imageUrl = fImg
                            )
                        )
                    }
                }

                val eleLogo = normalizeImageUrl(
                    rest["imagePath"].asStr ?: rest["imageHash"].asStr ?: rest["logo"].asStr ?: rest["restaurantLogo"].asStr,
                    elemeHashFallback = true
                )
                shops.add(
                    PlatformShopCandidate(
                        platform = "eleme",
                        shopId = sid,
                        shopName = name,
                        distanceMeters = dist,
                        deliveryTimeText = if (leadTime != null && leadTime > 0) "${leadTime}分钟" else "",
                        rating = rating,
                        monthSales = sales,
                        minOrderPrice = minOrder,
                        baseDeliveryFee = deliv,
                        originalDeliveryFee = max(origDeliv, deliv),
                        promoTags = promoTags.distinct().take(6),
                        fullReductions = fullReds.sortedBy { it.threshold },
                        coupons = coupons,
                        previewDishes = dishes,
                        shopUrl = scheme,
                        deepLink = "eleme://restaurants?restaurant_id=$sid",
                        logoUrl = eleLogo
                    )
                )
                if (shops.size >= 8) break
            }
            if (shops.size >= 8) break
        }
        return shops
    }

    fun parseElemeDomSearch(rawEvalResult: String): List<PlatformShopCandidate> {
        val unwrapped = unquoteJsString(rawEvalResult)
        val root = runCatching { json.parseToJsonElement(unwrapped).asObj }.getOrNull() ?: return emptyList()
        val cards = root["cards"].asArr ?: return emptyList()
        val shops = mutableListOf<PlatformShopCandidate>()

        cards.forEachIndexed { idx, el ->
            val obj = el.asObj ?: return@forEachIndexed
            val name = obj["shopName"].asStr?.trim() ?: return@forEachIndexed
            val minOrder = obj["minOrderPrice"].asDbl ?: 0.0
            val deliv = obj["baseDeliveryFee"].asDbl ?: 2.0
            val origDeliv = obj["originalDeliveryFee"].asDbl ?: deliv
            val dist = obj["distanceMeters"].asDbl
            val timeTxt = obj["deliveryTimeText"].asStr ?: ""
            val rating = obj["rating"].asStr ?: ""
            val sales = obj["monthSales"].asStr ?: ""

            val frs = obj["fullReductions"].asArr?.mapNotNull { fe ->
                val fo = fe.asObj ?: return@mapNotNull null
                val th = fo["threshold"].asDbl ?: return@mapNotNull null
                val dc = fo["discount"].asDbl ?: return@mapNotNull null
                FullReductionRule(th, dc)
            } ?: emptyList()

            val coupons = obj["coupons"].asArr?.mapNotNull { ce ->
                val co = ce.asObj ?: return@mapNotNull null
                val dc = co["discount"].asDbl ?: return@mapNotNull null
                val th = co["threshold"].asDbl ?: 0.0
                val title = co["title"].asStr ?: "${dc.toInt()}元红包"
                CouponCandidate("ele_${idx}_$dc", title, dc, th, true)
            } ?: emptyList()

            val dishes = obj["dishes"].asArr?.mapIndexedNotNull { dIdx, de ->
                val dobj = de.asObj ?: return@mapIndexedNotNull null
                val dn = dobj["name"].asStr ?: return@mapIndexedNotNull null
                val dp = dobj["price"].asDbl ?: return@mapIndexedNotNull null
                PlatformDish(
                    platform = "eleme",
                    skuId = "ele_sku_${idx}_$dIdx",
                    name = dn,
                    category = "店铺热销",
                    price = dp,
                    originalPrice = dp,
                    packageFee = 1.0,
                    specLabel = extractSpecLabel(dn)
                )
            } ?: emptyList()

            val tags = buildList {
                frs.forEach { add("${it.threshold.toInt()}减${it.discount.toInt()}") }
                coupons.forEach { add(it.title) }
            }

            shops.add(
                PlatformShopCandidate(
                    platform = "eleme",
                    shopId = "ele_dom_${idx}_${normalizeShopKey(name)}",
                    shopName = name,
                    distanceMeters = dist,
                    deliveryTimeText = timeTxt,
                    rating = rating,
                    monthSales = sales,
                    minOrderPrice = minOrder,
                    baseDeliveryFee = deliv,
                    originalDeliveryFee = max(origDeliv, deliv),
                    promoTags = tags.distinct().take(6),
                    fullReductions = frs,
                    coupons = coupons,
                    previewDishes = dishes,
                    shopUrl = "https://h5.ele.me/minisearch?from=mobile.default",
                    deepLink = "eleme://search?keyword=${URLEncoder.encode(name, "UTF-8")}"
                )
            )
        }
        return shops
    }

    // ==================== 3. 京东秒送 search_lbsChannelSearch & 进店菜单解析 ====================
    fun parseJdSearch(rawBody: String): Pair<List<PlatformShopCandidate>, String?> {
        val cleaned = stripJsonp(rawBody)
        val root = runCatching { json.parseToJsonElement(cleaned).asObj }.getOrNull()
            ?: return emptyList<PlatformShopCandidate>() to "京东搜索返回非 JSON"
        val topCode = root["code"].asStr ?: ""
        val subCode = root["subCode"].asStr ?: ""
        val topMsg = root["msg"].asStr ?: root["tips"].asStr ?: root["echo"].asStr ?: ""
        val hasResultPayload = root["result"] != null
        val explicitLoginFail = topCode == "3" || topCode == "202" || topCode == "1003" ||
            topMsg.contains("未登录") || topMsg.contains("请登录") ||
            (!hasResultPayload && (
                cleaned.contains("not login", ignoreCase = true) ||
                    Regex(""""needLogin"\s*:\s*(?:true|1|"true"|"1")""", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)
                ))
        if (explicitLoginFail) {
            return emptyList<PlatformShopCandidate>() to "京东尚未登录，点「去登录」登录京东账号后即可同步京东价格"
        }
        if (topCode == "601" || topMsg.contains("非常火爆") || topMsg.contains("验证") || topMsg.contains("风控")) {
            return emptyList<PlatformShopCandidate>() to "京东接口触发安全限流（code=$topCode $topMsg），请点「去处理」完成一次验证或稍后再试"
        }
        val result = root["result"].asObj
        if (result == null) {
            if (subCode == "1001") {
                return emptyList<PlatformShopCandidate>() to "京东秒送返回无结果（subCode=1001，可能触发安全限流或当前定位附近无该店）"
            }
            return emptyList<PlatformShopCandidate>() to null
        }

        val shops = mutableListOf<PlatformShopCandidate>()
        val seenStoreIds = mutableSetOf<String>()
        var hasRecommendedFallback = false
        var nonRecCount = 0

        fun scan(el: JsonElement) {
            when (el) {
                is JsonArray -> el.forEach { scan(it) }
                is JsonObject -> {
                    val sid = el["storeId"].asStr
                        ?: el["orgCode"].asStr
                    val sName = el["storeName"].asStr
                        ?: el["shopName"].asStr
                    if (!sid.isNullOrBlank() && !sName.isNullOrBlank() && seenStoreIds.add(sid)) {
                        if (el["rec"].asStr == "1") {
                            hasRecommendedFallback = true
                        } else {
                            nonRecCount++
                        }
                        val venderId = el["venderId"].asStr ?: ""
                        val prodArr = el["productVOList"].asArr
                            ?: el["skuList"].asArr
                            ?: el["wareList"].asArr
                            ?: el["productList"].asArr
                        val firstProdUa = prodArr?.firstOrNull().asObj?.get("userAction").asObj
                        val freightData = firstProdUa?.get("FreightBuriedData").asObj

                        val minOrder = freightData?.get("startCharge").asDbl
                            ?: extractFirstNumber(
                                el["startPrice"].asStr
                                    ?: el["minOrderPrice"].asStr
                                    ?: el["deliveryFirst"].asStr,
                                0.0
                            )
                        val baseF = freightData?.get("baseFreight").asDbl ?: 0.0
                        val distF = freightData?.get("distanceFreight").asDbl ?: 0.0
                        val rewardF = freightData?.get("reward").asDbl ?: 0.0
                        val computedFreight = if (freightData != null) max(0.0, baseF + distF - rewardF) else extractFirstNumber(
                            el["freightWords"].asStr
                                ?: el["freight"].asStr
                                ?: el["deliveryFee"].asStr,
                            3.0
                        )
                        val origFreight = if (freightData != null) max(computedFreight, baseF + distF) else computedFreight

                        val distMeters = freightData?.get("distance").asDbl
                            ?: firstProdUa?.get("distance").asDbl?.let { if (it < 100) it * 1000.0 else it }
                            ?: parseDistanceMeters(el["distance"].asStr)
                        val timeMin = firstProdUa?.get("time").asInt
                        val delivTimeText = el["deliveryTime"].asStr
                            ?: if (timeMin != null && timeMin > 0) "约${timeMin}分钟" else ""

                        val coupons = mutableListOf<CouponCandidate>()
                        val cpSeen = mutableSetOf<String>()
                        val promoTags = mutableListOf<String>()

                        el["storeBestCouponVO"].asObj?.let { best ->
                            val quota = best["couponQuota"].asObj?.get("text").asDbl ?: 0.0
                            val thText = best["couponThreshold"].asObj?.get("text").asStr ?: ""
                            val cName = best["couponName"].asObj?.get("text").asStr ?: "店铺券"
                            val th = extractFirstNumber(thText, 0.0)
                            if (quota > 0 && cpSeen.add("best_${th}_$quota")) {
                                coupons.add(CouponCandidate("jd_best_${th.toInt()}_${quota.toInt()}", "$cName(${thText}减${quota.toInt()})", quota, th, true))
                                promoTags.add("${cName}¥${quota.toInt()}")
                            }
                        }

                        val frs = mutableListOf<FullReductionRule>()
                        val frSeen = mutableSetOf<String>()
                        firstProdUa?.get("tagList").asArr?.forEach { tEl ->
                            val to = tEl.asObj ?: return@forEach
                            val txt = to["prodCardText"].asStr ?: ""
                            if (txt.isNotBlank() && !txt.contains("无明厨") && !txt.contains("种草") && !txt.contains("品牌售")) {
                                promoTags.add(txt)
                            }
                            to["prodCardData"].asObj?.let { pcd ->
                                val amt = pcd["coupon_amount"].asDbl ?: 0.0
                                val lim = pcd["couponLimitRule"].asDbl ?: 0.0
                                if (amt > 0 && cpSeen.add("tag_${lim}_$amt")) {
                                    coupons.add(CouponCandidate("jd_tag_${lim.toInt()}_${amt.toInt()}", txt.ifBlank { "满${lim.toInt()}减${amt.toInt()}券" }, amt, lim, true))
                                }
                            }
                            parseFullReductionsFromText(txt).forEach { fr ->
                                if (frSeen.add("${fr.threshold}-${fr.discount}")) frs.add(fr)
                            }
                        }

                        val dishes = mutableListOf<PlatformDish>()
                        prodArr?.forEach { sk ->
                            val so = sk.asObj ?: return@forEach
                            val sn = so["name"].asStr
                                ?: so["skuName"].asStr ?: return@forEach
                            val ua = so["userAction"].asObj
                            val secP = extractFirstNumber(ua?.get("secprice").asStr, 0.0)
                            val firP = extractFirstNumber(ua?.get("firprice").asStr, 0.0)
                            val fallbackP = extractFirstNumber(
                                so["realTimePrice"].asStr
                                    ?: so["handPrice"].asStr
                                    ?: so["price"].asStr,
                                0.0
                            )
                            val sellP = if (secP > 0) secP else if (firP > 0) firP else fallbackP
                            val origP = max(sellP, extractFirstNumber(so["basicPrice"].asStr, sellP))
                            val skuId = so["wareId"].asStr
                                ?: so["skuId"].asStr
                                ?: UUID.randomUUID().toString()
                            val rawSpec = listOfNotNull(
                                so["spec"].asStr,
                                so["saleAttr"].asStr,
                                so["skuDesc"].asStr,
                                so["subTitle"].asStr
                            ).joinToString(" ").trim()
                            if (sellP > 0) {
                                val jdDishImg = normalizeImageUrl(so["imgUrl"].asStr ?: so["imageUrl"].asStr ?: so["picUrl"].asStr)
                                dishes.add(
                                    PlatformDish(
                                        platform = "jd",
                                        skuId = skuId,
                                        name = sn,
                                        category = "门店热销",
                                        price = if (coupons.isNotEmpty()) sellP else (if (firP > 0) firP else sellP),
                                        originalPrice = origP,
                                        packageFee = 1.0,
                                        specLabel = extractSpecLabel(sn, rawSpec),
                                        rawSpec = rawSpec,
                                        imageUrl = jdDishImg
                                    )
                                )
                            }
                        }
                        val storeUrl = el["jumpUrl"].asStr?.takeIf { it.startsWith("http") }
                            ?: "https://hour.jd.com/msstore/index?launchChannel=JDJL&venderId=$venderId&storeId=$sid&extParams=%7B%22hourlyGoChannelStyle%22%3A%221%22%7D"
                        val jdLogo = normalizeImageUrl(el["storeLogo"].asStr ?: el["logo"].asStr ?: el["imgUrl"].asStr)
                        shops.add(
                            PlatformShopCandidate(
                                platform = "jd",
                                shopId = sid,
                                shopName = sName,
                                venderId = venderId,
                                distanceMeters = distMeters,
                                deliveryTimeText = delivTimeText,
                                rating = el["scoreAvg"].asStr ?: "",
                                minOrderPrice = minOrder,
                                baseDeliveryFee = computedFreight,
                                originalDeliveryFee = origFreight,
                                promoTags = promoTags.distinct().take(6),
                                fullReductions = frs,
                                coupons = coupons,
                                previewDishes = dishes,
                                shopUrl = storeUrl,
                                deepLink = "openapp.jdmobile://virtual?params=${URLEncoder.encode("""{"category":"jump","des":"m","url":"${storeUrl.replace("\\", "\\\\").replace("\"", "\\\"")}"}""", "UTF-8")}",
                                logoUrl = jdLogo
                            )
                        )
                    }
                    el.values.forEach { scan(it) }
                }
                else -> {}
            }
        }
        scan(result)
        val noDirectMatchHint = if (nonRecCount == 0 && (cleaned.contains("抱歉，您附近没有") || hasRecommendedFallback)) {
            "京东当前收货地址附近暂无该品牌，返回了附近推荐店；点上方『京东(登录/切址)』切到本地收货地址即可同店比价"
        } else null
        return shops.take(8) to noDirectMatchHint
    }

    data class FullMenuParseResult(
        val dishes: List<PlatformDish>,
        val categoryCount: Int,
        val notes: List<String> = emptyList(),
        val poiShippingFee: Double? = null,
        val poiMinOrder: Double? = null,
        val poiDiscountTexts: List<String> = emptyList(),
        val incompleteTags: List<Pair<String, String>> = emptyList()
    )

    fun isSideDishCategory(category: String): Boolean {
        return category.contains("加料") || category.contains("小料") || category.contains("配料") ||
            category.contains("券") || category.contains("周边") || category.contains("须知")
    }

    /**
     * 从单个 SKU 的规格文本（如「中·常规(1杯)」「大」「中杯500ml」「1人份」）提取杯型/规格标签。
     * 注意：绝不把包含多个杯型描述的长 description 直接交给 extractSpecLabel，以免大杯正则优先命中导致大小杯全判成大杯。
     */
    fun extractSkuCupSpec(specText: String, itemName: String = "", contextText: String = ""): String {
        val raw = specText.trim()
        val noParen = raw.replace(Regex("""[（(][^）)]*[）)]"""), "").trim()
        val head = noParen.split('·', '／', '/').firstOrNull()?.trim().orEmpty()
        if (head.isBlank() || head in setOf("杯", "份", "瓶", "个", "碗", "盒", "袋")) return ""

        val ctx = "$contextText $itemName"
        val isPortion = !ctx.contains("杯") && (ctx.contains("份") || ctx.contains("饭") || ctx.contains("面"))

        // 1人份/2人份 等人数规格
        Regex("""^(\d+|一|两|双)人份?$""").find(head)?.let { m ->
            val n = m.groupValues[1]
            return when (n) {
                "1", "一" -> "单人"
                "2", "两", "双" -> "双人"
                else -> "${n}人份"
            }
        }

        when (head) {
            "中", "中杯", "常规", "常规杯", "标准", "标准杯" -> return if (isPortion && head == "中") "中份" else if (isPortion) "中份" else "中杯"
            "大", "大杯", "大碗" -> return if (isPortion) "大份" else "大杯"
            "小", "小杯", "迷你", "mini杯", "Mini杯" -> return if (isPortion) "小份" else "小杯"
            "大份" -> return "大份"
            "中份" -> return "中份"
            "小份" -> return "小份"
        }

        if (Regex("""(超大|特大|巨无霸|加大)""").containsMatchIn(head)) {
            return if (isPortion) "超大份" else "超大杯"
        }

        // 规格片段本身已带容量或显式杯型时交给通用提取（不带长描述，避免串杯）
        return extractSpecLabel(head, itemName.take(30)).ifBlank {
            // 如果规格片段本身很短（<=8字）且不是纯数字杯量，保留为自定义标签（如「鲜果杯」除外）
            val cleanHead = head.trim()
            if (cleanHead.length in 2..6 && !cleanHead.contains("杯") && !cleanHead.contains("份")) cleanHead else ""
        }
    }

    /**
     * 解析美团整店全量菜单（来自页面内 /openh5/v2/poi/food + menuproducts 聚合的桥接 JSON）。
     * 对同一 SPU 下的多个加料组合 SKU 按杯型前缀归组，取该杯型的最低基础价，避免「加珍珠版」被当成另一道菜。
     */
    private fun parseMeituanNativeSearchModule(mObj: JsonObject): PlatformShopCandidate? {
        val data = mObj["data"].asObj ?: return null
        if (data["poi_type"].asStr != null && data["poi_type"].asStr != "wm") return null
        val base = data["base"].asObj ?: return null
        val poiIdStr = base["id_str"].asStr ?: base["poi_id_str"].asStr ?: return null
        val name = base["name"].asStr?.trim().orEmpty()
        if (name.isBlank() || poiIdStr.isBlank()) return null

        val ship = data["ship_fee"].asObj
        val shipFee = ship?.get("finalFee").asDbl
            ?: if (ship?.get("feeTip").asStr.orEmpty().contains("免")) 0.0 else extractFirstNumber(ship?.get("feeTip").asStr, 0.0)
        val origShip = extractFirstNumber(ship?.get("oriFeeTip").asStr, shipFee)
        val mpEl = ship?.get("minPrice")
        val minOrder = mpEl.asDbl ?: mpEl.asObj?.get("min_price").asDbl
            ?: extractFirstNumber(mpEl.asObj?.get("min_price").asStr ?: mpEl.asStr, 0.0)

        val promoTexts = mutableListOf<String>()
        data["coupon_infos"].asArr?.forEach { cEl ->
            val ct = cEl.asObj?.get("coupon_text").asStr?.trim().orEmpty()
            if (ct.isNotBlank()) {
                promoTexts.add(ct)
                if (Regex("""\d+(?:\.\d+)?减\d+(?:\.\d+)?""").matches(ct)) promoTexts.add("满$ct")
            }
        }
        val joinedPromos = promoTexts.joinToString(" ")
        val fullReds = parseFullReductionsFromText(joinedPromos)
        val coupons = parseCouponsFromText(joinedPromos)

        val dishes = mutableListOf<PlatformDish>()
        data["products"].asArr?.forEach { prodEl ->
            val spuVo = prodEl.asObj?.get("wmSpuVo").asObj ?: return@forEach
            val sb = spuVo["spuBaseVo"].asObj ?: return@forEach
            val pName = sb["name"].asStr?.trim().orEmpty()
            if (pName.isBlank()) return@forEach
            val rawPrice = sb["price"].asDbl ?: 0.0
            val actPrice = sb["act_info"].asObj?.get("activity_price").asDbl
                ?: extractFirstNumber(sb["act_info"].asObj?.get("activity_price").asStr, 0.0)
            val price = if (actPrice > 0.0 && (rawPrice <= 0.0 || actPrice < rawPrice)) actPrice else rawPrice
            if (price <= 0.0) return@forEach
            val spuId = sb["id"].asStr ?: ""
            val skuId = sb["act_info"].asObj?.get("skuId").asStr ?: spuId
            val orig = sb["ori_price"].asDbl?.takeIf { it > 0 } ?: extractFirstNumber(sb["lined_Price"].asStr, price)
            dishes.add(
                PlatformDish(
                    platform = "meituan",
                    skuId = skuId.ifBlank { UUID.randomUUID().toString() },
                    spuId = spuId,
                    name = pName,
                    category = "店铺热销",
                    price = price,
                    originalPrice = max(orig, price),
                    packageFee = 1.0,
                    inStock = (sb["status"].asInt ?: 0) == 0,
                    specLabel = extractSpecLabel(pName, ""),
                    imageUrl = normalizeImageUrl(sb["pic"].asStr ?: sb["picture"].asStr)
                )
            )
        }

        val scheme = base["scheme"].asStr
            ?: "imeituan://www.meituan.com/takeout/foods?poi_id_str=${URLEncoder.encode(poiIdStr, "UTF-8")}"
        val salesObj = base["sales"].asObj
        val monthSales = ((salesObj?.get("sale_text").asStr ?: "") + (salesObj?.get("sale_count").asStr ?: "")).trim()
        return PlatformShopCandidate(
            platform = "meituan",
            shopId = poiIdStr,
            shopName = name,
            venderId = base["id"].asStr?.takeIf { it != "-100" },
            distanceMeters = parseDistanceMeters(base["distance"].asStr),
            deliveryTimeText = data["delivery"].asObj?.get("time_tip").asStr ?: "",
            rating = base["score"].asStr ?: "",
            monthSales = monthSales,
            minOrderPrice = minOrder,
            baseDeliveryFee = shipFee,
            originalDeliveryFee = max(origShip, shipFee),
            promoTags = promoTexts.distinct().take(6),
            fullReductions = fullReds,
            coupons = coupons,
            previewDishes = dishes.take(8),
            shopUrl = "https://h5.waimai.meituan.com/waimai/mindex/menu?mtShopId=-100&poi_id_str=$poiIdStr",
            deepLink = scheme,
            logoUrl = normalizeImageUrl(base["url"].asStr)
        )
    }

    fun parseMeituanFullMenu(rawBridgeJson: String): FullMenuParseResult {
        val root = runCatching { json.parseToJsonElement(rawBridgeJson.trim()).asObj }.getOrNull()
            ?: return FullMenuParseResult(emptyList(), 0, listOf("美团菜单桥接返回非 JSON 数据"))
        val data = root["data"].asObj ?: root
        val dataError = data["error"].asStr ?: root["error"].asStr
        val tagResults = data["tagResults"].asArr
        if (tagResults.isNullOrEmpty()) {
            return FullMenuParseResult(
                emptyList(),
                0,
                listOf("美团整店菜单暂未取到分类列表${dataError?.let { "（$it）" } ?: ""}，已用预览菜兜底")
            )
        }

        data class SpuEntry(var category: String, val obj: JsonObject)
        val spuMap = LinkedHashMap<String, SpuEntry>()
        val genericCats = setOf("新品推荐", "热门推荐", "推荐", "早餐推荐")
        val catNames = linkedSetOf<String>()

        for (trEl in tagResults) {
            val tr = trEl.asObj ?: continue
            val cat = unescapeHtml(tr["tagName"].asStr?.trim().orEmpty()).ifBlank { "门店商品" }
            if (cat.contains("须知")) continue
            catNames.add(cat)
            val spus = tr["spus"].asArr ?: continue
            for (sEl in spus) {
                val s = sEl.asObj ?: continue
                val spuId = s["id"].asStr ?: continue
                val existing = spuMap[spuId]
                when {
                    existing == null -> spuMap[spuId] = SpuEntry(cat, s)
                    existing.category in genericCats && cat !in genericCats -> existing.category = cat
                }
            }
        }

        val dishes = mutableListOf<PlatformDish>()
        for ((spuId, entry) in spuMap) {
            val cat = entry.category
            val s = entry.obj
            val spuName = unescapeHtml(s["name"].asStr?.trim().orEmpty())
            if (spuName.isBlank() || spuName == "温馨提示") continue
            val spuImg = normalizeImageUrl(s["picture"].asStr ?: s["pic_url"].asStr ?: s["pic"].asStr)
            val skus = s["skus"].asArr.orEmpty()
            val unit = s["unit"].asStr.orEmpty()

            val groups = LinkedHashMap<String, MutableList<JsonObject>>()
            if (skus.isEmpty()) {
                val minP = s["min_price"].asDbl ?: 0.0
                if (minP > 0) {
                    val lbl = extractSpecLabel(spuName)
                    dishes.add(
                        PlatformDish(
                            platform = "meituan", skuId = spuId, spuId = spuId, name = spuName,
                            category = cat, price = minP, originalPrice = minP, packageFee = 1.0,
                            inStock = true, specLabel = lbl, rawSpec = unit, hasMultiSpec = false,
                            imageUrl = spuImg
                        )
                    )
                }
                continue
            }

            for (skEl in skus) {
                val sk = skEl.asObj ?: continue
                val specTxt = sk["spec"].asStr.orEmpty()
                var lbl = extractSkuCupSpec(specTxt, spuName, "$spuName $cat $unit")
                // 单个甜品/小食常在美团标「1人份(1人份)」，若 SPU 仅 1 个 SKU 且非套餐则不强加「单人」标签
                if (skus.size == 1 && lbl == "单人" && !Regex("""(餐|套餐|桶|人份|份)""").containsMatchIn(spuName)) {
                    lbl = ""
                }
                groups.getOrPut(lbl) { mutableListOf() }.add(sk)
            }

            for ((cupLbl, list) in groups) {
                val available = list.filter { (it["status"].asInt ?: 0) == 0 }.ifEmpty { list }
                val best = available
                    .mapNotNull { sk -> sk["price"].asDbl?.let { p -> if (p > 0) Pair(sk, p) else null } }
                    .minByOrNull { it.second } ?: continue
                val sk = best.first
                val price = best.second
                val orig = max(price, sk["origin_price"].asDbl ?: price)
                val boxRaw = sk["box_price"].asDbl
                val pkgFee = if (boxRaw != null && boxRaw >= 0.0) boxRaw else 1.0
                val dispName = if (cupLbl.isNotBlank() && !spuName.contains(cupLbl)) "$spuName（$cupLbl）" else spuName
                dishes.add(
                    PlatformDish(
                        platform = "meituan",
                        skuId = sk["id"].asStr ?: "${spuId}_$cupLbl",
                        spuId = spuId,
                        name = dispName,
                        category = cat,
                        price = price,
                        originalPrice = orig,
                        packageFee = pkgFee,
                        inStock = (sk["status"].asInt ?: 0) == 0,
                        specLabel = cupLbl,
                        rawSpec = sk["spec"].asStr.orEmpty().take(40),
                        hasMultiSpec = false,
                        imageUrl = normalizeImageUrl(sk["picture"].asStr).ifBlank { spuImg }
                    )
                )
            }
        }

        val poi = data["poiInfo"].asObj
        val shipFee = poi?.get("shipping_fee").asDbl
        val minOrder = poi?.get("min_price").asDbl ?: extractFirstNumber(poi?.get("min_price").asStr, 0.0).let { if (it > 0) it else null }
        val discounts = poi?.get("discounts").asArr?.mapNotNull { it.asStr }.orEmpty()
        val incompleteTags = data["incompleteTags"].asArr?.mapNotNull { el ->
            val o = el.asObj ?: return@mapNotNull null
            val tid = o["tag"].asStr?.trim().orEmpty()
            val tname = unescapeHtml(o["tagName"].asStr?.trim().orEmpty())
            if (tid.isNotBlank() && tname.isNotBlank()) tid to tname else null
        }.orEmpty()
        val isLazy = data["lazyMode"].asBool == true

        val distinctDishes = dishes.distinctBy { "${it.skuId}_${it.name}_${it.price}" }
        val summaryNote = if (isLazy && incompleteTags.isNotEmpty()) {
            "美团首屏已加载 ${distinctDishes.size} 项（可点左侧分类按需补拉其余 ${incompleteTags.size} 个分类）"
        } else {
            "美团整店菜单：${catNames.size} 个分类，${spuMap.size} 款商品，展开杯型后 ${distinctDishes.size} 个规格项"
        }
        return FullMenuParseResult(
            dishes = distinctDishes,
            categoryCount = catNames.size,
            notes = listOf(summaryNote),
            poiShippingFee = shipFee,
            poiMinOrder = minOrder,
            poiDiscountTexts = discounts,
            incompleteTags = incompleteTags
        )
    }

    data class ElemeStoreHeadPromo(
        val fullReductions: List<FullReductionRule> = emptyList(),
        val coupons: List<CouponCandidate> = emptyList(),
        val promoTags: List<String> = emptyList(),
        val minOrderPrice: Double? = null,
        val baseDeliveryFee: Double? = null
    )

    /**
     * 解析饿了么门店头部接口 store.detail.head.query.v2，提取店头满减（如 25减5、28减10）、店铺红包与配送优惠。
     */
    fun parseElemeStoreHead(rawBody: String): ElemeStoreHeadPromo {
        val root = runCatching { json.parseToJsonElement(stripJsonp(rawBody)).asObj }.getOrNull()
            ?: return ElemeStoreHeadPromo()
        val rm = root["data"].asObj?.get("resultMap").asObj ?: root["data"].asObj ?: return ElemeStoreHeadPromo()
        val storeHead = rm["storeHead"].asObj ?: return ElemeStoreHeadPromo()

        val promoStrings = mutableListOf<String>()
        fun collectText(el: JsonElement?, depth: Int = 0) {
            if (el == null || depth > 8) return
            when (el) {
                is JsonPrimitive -> {
                    val s = el.asStr?.trim().orEmpty()
                    if (s.length in 2..60 && !s.startsWith("http") && !s.startsWith("eleme://")) {
                        promoStrings.add(unescapeHtml(s))
                    }
                }
                is JsonArray -> el.forEach { collectText(it, depth + 1) }
                is JsonObject -> {
                    el.forEach { (k, v) ->
                        if (k !in setOf("userTrack", "bizParams", "jumpLink", "image", "icon", "storeLogo", "announcement")) {
                            collectText(v, depth + 1)
                        }
                    }
                }
            }
        }
        collectText(storeHead["storePromotionInfo"])
        storeHead["storeInfo"].asObj?.let { si ->
            collectText(si["activityList"])
            collectText(si["promotionTags"])
            collectText(si["serviceDesc"])
        }

        val joined = promoStrings.distinct().joinToString(" ")
        val frs = parseFullReductionsFromText(joined)
        val cps = parseCouponsFromText(joined)
        val tags = promoStrings.filter { s ->
            s.length <= 16 && (s.contains("减") || s.contains("券") || s.contains("红包") || s.contains("配送费") || s.contains("折"))
        }.distinct().take(8)
        val minOrder = Regex("""起送\s*[¥￥]?\s*(\d+(?:\.\d+)?)""").find(joined)?.groupValues?.get(1)?.toDoubleOrNull()
        val delivFee = Regex("""配送(?:费)?\s*[¥￥]?\s*(\d+(?:\.\d+)?)""").find(joined)?.groupValues?.get(1)?.toDoubleOrNull()
        return ElemeStoreHeadPromo(
            fullReductions = frs,
            coupons = cps,
            promoTags = tags,
            minOrderPrice = minOrder,
            baseDeliveryFee = delivFee
        )
    }

    private fun extractOrderedCupSpecsFromDescription(desc: String): List<String> {
        if (desc.isBlank()) return emptyList()
        val cupLine = Regex("""杯型[：:]\s*([^\n·*]{2,80})""").find(desc)?.groupValues?.get(1) ?: desc.take(260)
        val ordered = mutableListOf<String>()
        val cupOrderRe = Regex("""(超大杯|特大杯|大杯|中杯|标准杯|常规杯|小杯|迷你杯)""")
        cupOrderRe.findAll(cupLine).forEach { m ->
            val norm = when (m.groupValues[1]) {
                "特大杯" -> "超大杯"
                "标准杯", "常规杯" -> "中杯"
                "迷你杯" -> "小杯"
                else -> m.groupValues[1]
            }
            if (norm !in ordered) ordered.add(norm)
        }
        return ordered
    }

    /**
     * 解析饿了么整店菜单接口 mtop.alsc.waimai.store.miniapp.store.detail.body.query.v2 响应。
     * 1. 先按 itemId 去重并优先保留真实分类（非「猜你喜欢」），确保拿到完整 description 与分类名；
     * 2. 对 specFoods[] 无显式杯型字段但存在多价位档的饮品，结合 description 中「杯型：中杯...；大杯...」按价位升序还原真实杯型，避免大小杯混算。
     */
    fun parseElemeStoreMenu(rawBody: String): FullMenuParseResult {
        val root = runCatching { json.parseToJsonElement(stripJsonp(rawBody)).asObj }.getOrNull()
            ?: return FullMenuParseResult(emptyList(), 0, listOf("饿了么菜单响应解析失败"))
        val rm = root["data"].asObj?.get("resultMap").asObj ?: root["data"].asObj
        val groups = rm?.get("menu").asObj?.get("itemGroups").asArr
            ?: return FullMenuParseResult(emptyList(), 0, listOf("饿了么菜单响应缺少 itemGroups"))

        data class EleItemEntry(var category: String, var obj: JsonObject)
        val genericCats = setOf("猜你喜欢", "新品推荐", "热门推荐", "推荐", "热销", "人气热卖", "早餐推荐")
        val itemMap = LinkedHashMap<String, EleItemEntry>()
        val validCats = linkedSetOf<String>()

        for (gEl in groups) {
            val g = gEl.asObj ?: continue
            val cat = unescapeHtml((g["name"].asStr ?: g["title"].asStr ?: "门店商品").trim()).ifBlank { "门店商品" }
            val items = g["items"].asArr ?: continue
            if (items.isNotEmpty() && cat != "猜你喜欢") validCats.add(cat)
            for (itEl in items) {
                val it = itEl.asObj ?: continue
                if (it["inSaleTime"].asBool == false) continue
                val itemName = unescapeHtml(it["name"].asStr?.trim().orEmpty())
                if (itemName.isBlank()) continue
                val itemId = it["itemId"].asStr ?: it["id"].asStr ?: "${itemName}_${it["price"].asStr.orEmpty()}"
                val existing = itemMap[itemId]
                val hasDesc = !it["description"].asStr.isNullOrBlank()
                when {
                    existing == null -> itemMap[itemId] = EleItemEntry(cat, it)
                    existing.category in genericCats && cat !in genericCats -> {
                        existing.category = cat
                        existing.obj = it
                    }
                    existing.obj["description"].asStr.isNullOrBlank() && hasDesc -> {
                        existing.obj = it
                        if (existing.category == "猜你喜欢") existing.category = cat
                    }
                }
            }
        }

        val drinkHintRe = Regex("""(茶|奶|咖|拿铁|美式|果|柠檬|饮|冰|沙冰|萃|甘露|轻乳|厚乳|椰|汁|啵啵|抹茶|可可|玛奇朵)""")
        val dishes = mutableListOf<PlatformDish>()

        for ((itemId, entry) in itemMap) {
            val cat = entry.category
            val it = entry.obj
            val itemName = unescapeHtml(it["name"].asStr?.trim().orEmpty())
            val descText = unescapeHtml(it["description"].asStr.orEmpty())
            val eleImg = normalizeImageUrl(
                it["imageUrl"].asStr ?: it["imagePath"].asStr ?: it["imageHash"].asStr ?: it["picUrl"].asStr ?: it["photo"].asStr,
                elemeHashFallback = true
            )
            val sfs = it["specFoods"].asArr

            if (!sfs.isNullOrEmpty()) {
                data class RawSpecFood(
                    val sf: JsonObject,
                    val idx: Int,
                    val price: Double,
                    val specVal: String,
                    var label: String
                )
                val parsedFoods = sfs.mapIndexedNotNull { idx, sfEl ->
                    val sf = sfEl.asObj ?: return@mapIndexedNotNull null
                    val price = sf["price"].asDbl ?: return@mapIndexedNotNull null
                    if (price <= 0.0) return@mapIndexedNotNull null
                    val specFromArr = sf["specs"].asArr?.mapNotNull { v ->
                        val vo = v.asObj
                        vo?.get("value").asStr ?: vo?.get("specValue").asStr ?: vo?.get("name").asStr
                    }?.joinToString(" ").orEmpty()
                    val specVal = listOf(specFromArr, sf["spec"].asStr.orEmpty(), sf["specName"].asStr.orEmpty())
                        .filter { s -> s.isNotBlank() }
                        .joinToString(" ")
                        .ifBlank { sf["name"].asStr?.takeIf { n -> n != itemName }.orEmpty() }
                    val lbl = extractSkuCupSpec(specVal, itemName, "$itemName $cat")
                    RawSpecFood(sf, idx, price, specVal, lbl)
                }

                // 若所有 specFoods 均缺少显式杯型字段，但存在多个不同价格档位，则通过 description 杯型说明或饮品价位档推断杯型
                val distinctPrices = parsedFoods.map { it.price }.distinct().sorted()
                if (distinctPrices.size >= 2 && parsedFoods.all { it.label.isBlank() }) {
                    val descCups = extractOrderedCupSpecsFromDescription(descText)
                    val inferredLabels: List<String> = when {
                        descCups.size == distinctPrices.size -> descCups
                        distinctPrices.size == 2 && (descText.contains("杯") || drinkHintRe.containsMatchIn("$cat $itemName")) ->
                            listOf("中杯", "大杯")
                        distinctPrices.size == 3 && (descText.contains("杯") || drinkHintRe.containsMatchIn("$cat $itemName")) ->
                            listOf("小杯", "中杯", "大杯")
                        else -> emptyList()
                    }
                    if (inferredLabels.size == distinctPrices.size) {
                        val priceToCup = distinctPrices.zip(inferredLabels).toMap()
                        parsedFoods.forEach { rf ->
                            rf.label = priceToCup[rf.price].orEmpty()
                        }
                    }
                }

                // 同杯型多 SKU 时按在售最低价归组（与美团保持一致）
                val grouped = LinkedHashMap<String, MutableList<RawSpecFood>>()
                parsedFoods.forEach { rf ->
                    val gKey = rf.label.ifBlank { "p_${rf.price}" }
                    grouped.getOrPut(gKey) { mutableListOf() }.add(rf)
                }

                var added = 0
                for ((_, list) in grouped) {
                    val available = list.filter { it.sf["soldOut"].asBool != true }.ifEmpty { list }
                    val best = available.minByOrNull { it.price } ?: continue
                    val sf = best.sf
                    val price = best.price
                    val lbl = best.label
                    val pkgRaw = sf["packageFee"].asDbl ?: sf["packingFee"].asDbl ?: sf["packing_fee"].asDbl
                    val pkg = if (pkgRaw != null && pkgRaw >= 0.0) pkgRaw else 1.0
                    val orig = max(price, sf["originalPrice"].asDbl ?: sf["originPrice"].asDbl ?: price)
                    val dispName = if (lbl.isNotBlank() && !itemName.contains(lbl)) "$itemName（$lbl）" else itemName
                    val skuId = sf["skuId"].asStr ?: sf["foodId"].asStr ?: "${itemId}_${best.idx}"
                    dishes.add(
                        PlatformDish(
                            platform = "eleme",
                            skuId = skuId,
                            spuId = itemId,
                            name = dispName,
                            category = cat,
                            price = price,
                            originalPrice = orig,
                            packageFee = pkg,
                            inStock = sf["soldOut"].asBool != true,
                            specLabel = lbl,
                            rawSpec = best.specVal.take(30),
                            hasMultiSpec = distinctPrices.size > 1 && lbl.isBlank(),
                            imageUrl = eleImg
                        )
                    )
                    added++
                }
                if (added > 0) continue
            }

            val price = it["price"].asDbl ?: 0.0
            if (price <= 0.0) continue
            val lbl = extractSpecLabel(itemName)
            val itemPkgRaw = it["packageFee"].asDbl ?: it["packingFee"].asDbl ?: it["packing_fee"].asDbl
            val itemPkg = if (itemPkgRaw != null && itemPkgRaw >= 0.0) itemPkgRaw else 1.0
            dishes.add(
                PlatformDish(
                    platform = "eleme",
                    skuId = it["itemSkuInfo"].asObj?.get("skuId").asStr ?: itemId,
                    spuId = itemId,
                    name = itemName,
                    category = cat,
                    price = price,
                    originalPrice = price,
                    packageFee = itemPkg,
                    inStock = true,
                    specLabel = lbl,
                    rawSpec = "",
                    hasMultiSpec = false,
                    imageUrl = eleImg
                )
            )
        }

        val distinctDishes = dishes.distinctBy { "${it.skuId}_${it.specLabel}_${it.price}" }
        return FullMenuParseResult(
            dishes = distinctDishes,
            categoryCount = max(validCats.size, 1),
            notes = listOf("饿了么整店菜单：${max(validCats.size, 1)} 个分类，${itemMap.size} 款商品，展开杯型后 ${distinctDishes.size} 个规格项")
        )
    }

    fun parseJdStoreProdList(rawBody: String): List<PlatformDish> {
        val cleaned = stripJsonp(rawBody)
        val root = runCatching { json.parseToJsonElement(cleaned).asObj }.getOrNull() ?: return emptyList()
        val dishes = mutableListOf<PlatformDish>()
        val seen = mutableSetOf<String>()

        fun extractJdPrice(obj: JsonObject, fallback: Double = 0.0): Double {
            val direct = obj["realTimePrice"].asStr
                ?: obj["handPrice"].asStr
                ?: obj["jdPrice"].asStr
                ?: obj["price"].asStr
                ?: obj["purchasePrice"].asStr
                ?: obj["majorPrice"].asObj?.get("price").asStr
                ?: obj["priceMap"].asObj?.get("majorPrice").asObj?.get("price").asStr
                ?: obj["priceInfo"].asObj?.get("price").asStr
                ?: obj["salePrice"].asStr
            val parsed = extractFirstNumber(direct, 0.0)
            if (parsed > 0.0) return parsed
            return obj["realTimePrice"].asDbl?.takeIf { it > 0.0 }
                ?: obj["handPrice"].asDbl?.takeIf { it > 0.0 }
                ?: obj["jdPrice"].asDbl?.takeIf { it > 0.0 }
                ?: obj["price"].asDbl?.takeIf { it > 0.0 }
                ?: fallback
        }

        fun parseSingleProd(p: JsonObject, catName: String) {
            val skuId = p["skuId"].asStr ?: p["warepid"].asStr ?: p["productId"].asStr ?: p["id"].asStr ?: return
            val name = (p["skuName"].asStr ?: p["name"].asStr ?: p["wareName"].asStr ?: p["prodName"].asStr)?.trim() ?: return
            if (name.length < 2) return
            val jdImg = normalizeImageUrl(p["imgUrl"].asStr ?: p["imageUrl"].asStr ?: p["picUrl"].asStr ?: p["img"].asStr)
            val basePrice = extractJdPrice(p, 0.0)
            val orig = extractFirstNumber(
                p["basicPrice"].asStr ?: p["originalPrice"].asStr ?: p["originPrice"].asStr ?: p["linePrice"].asStr ?: p["jgLinePrice"].asStr,
                basePrice
            )
            val pkgFee = p["packageFee"].asDbl?.takeIf { it >= 0.0 }
                ?: extractFirstNumber(p["packageFee"].asStr, 1.0)
            val inStock = p["noSaleFlag"].asBool != true && (p["stockStatus"].asInt ?: 1) != 0 &&
                (p["stockCount"].asInt ?: 1) > 0 && (p["stockState"].asInt ?: 1) != 0
            val isMultiSpec = (p["showMultiSpec"].asBool == true) ||
                (p["isMultiSpec"].asBool == true) ||
                (p["multiSpec"].asBool == true) ||
                (p["spuType"].asInt ?: 0) > 1 ||
                (p["buttonText"].asStr?.contains("规格") == true)

            val attrTexts = mutableListOf<String>()
            p["spec"].asStr?.let { attrTexts.add(it) }
            p["skuSpec"].asStr?.let { attrTexts.add(it) }
            p["funcIndicatrix"].asStr?.let { attrTexts.add(it) }
            p["skuDesc"].asStr?.let { attrTexts.add(it) }
            p["saleAttrList"].asArr?.forEach { aEl ->
                val ao = aEl.asObj ?: return@forEach
                ao["attrVal"].asStr?.let { attrTexts.add(it) }
                ao["attrName"].asStr?.let { attrTexts.add(it) }
                ao["saleAttrValues"].asArr?.forEach { vEl ->
                    vEl.asObj?.get("attrValueName").asStr?.let { attrTexts.add(it) }
                }
            }
            val rawSpec = attrTexts.distinct().joinToString(" ").trim()

            // 若该商品直接携带多规格子 SKU 列表，自动拆成独立杯型条目
            val childSkus = p["skuList"].asArr ?: p["childSkuList"].asArr
            if (childSkus != null && childSkus.size > 1) {
                var addedChild = false
                childSkus.forEachIndexed { cIdx, cEl ->
                    val co = cEl.asObj ?: return@forEachIndexed
                    val cSkuId = co["skuId"].asStr ?: "${skuId}_$cIdx"
                    if (!seen.add(cSkuId)) return@forEachIndexed
                    val cName = (co["skuName"].asStr ?: co["name"].asStr)?.trim() ?: name
                    val cSpecRaw = listOfNotNull(co["spec"].asStr, co["skuSpec"].asStr, co["attrDesc"].asStr).joinToString(" ").trim()
                    val cSpecLabel = extractSpecLabel(cName, cSpecRaw)
                    val cPrice = extractJdPrice(co, basePrice)
                    if (cPrice > 0) {
                        addedChild = true
                        dishes.add(
                            PlatformDish(
                                platform = "jd",
                                skuId = cSkuId,
                                spuId = p["spuId"].asStr ?: skuId,
                                name = if (cSpecLabel.isNotBlank() && !cName.contains(cSpecLabel)) "$cName（$cSpecLabel）" else cName,
                                category = catName,
                                price = cPrice,
                                originalPrice = max(extractFirstNumber(co["basicPrice"].asStr, cPrice), cPrice),
                                packageFee = co["packageFee"].asDbl?.takeIf { it >= 0.0 }
                                    ?: extractFirstNumber(co["packageFee"].asStr, pkgFee),
                                inStock = (co["stockCount"].asInt ?: 1) > 0,
                                specLabel = cSpecLabel,
                                rawSpec = cSpecRaw.ifBlank { rawSpec },
                                hasMultiSpec = true,
                                imageUrl = normalizeImageUrl(co["imgUrl"].asStr).ifBlank { jdImg }
                            )
                        )
                    }
                }
                if (addedChild) return
            }

            if (!seen.add(skuId)) return
            if (basePrice > 0) {
                dishes.add(
                    PlatformDish(
                        platform = "jd",
                        skuId = skuId,
                        spuId = p["spuId"].asStr,
                        name = name,
                        category = catName,
                        price = basePrice,
                        originalPrice = max(orig, basePrice),
                        packageFee = pkgFee,
                        inStock = inStock,
                        specLabel = extractSpecLabel(name, rawSpec),
                        rawSpec = rawSpec,
                        hasMultiSpec = isMultiSpec,
                        imageUrl = jdImg
                    )
                )
            }
        }

        // 递归兼容 shop_bpaas_prodlist（body 数组）与新版 shop_bpaas_prodlist_batch（result/body 对象多层嵌套）
        fun walk(el: JsonElement, currentCat: String, depth: Int) {
            if (depth > 10 || dishes.size >= 300) return
            when (el) {
                is JsonArray -> el.forEach { walk(it, currentCat, depth + 1) }
                is JsonObject -> {
                    val nextCat = (el["cateName"].asStr
                        ?: el["catName"].asStr
                        ?: el["categoryName"].asStr
                        ?: el["title"].asStr?.takeIf { it.length in 2..16 }
                        ?: currentCat).ifBlank { "门店商品" }

                    val prodArr = el["prodList"].asArr
                        ?: el["productList"].asArr
                        ?: el["productVOList"].asArr
                        ?: el["wareList"].asArr
                    if (prodArr != null) {
                        prodArr.forEach { pEl ->
                            pEl.asObj?.let { parseSingleProd(it, nextCat) }
                        }
                    } else if (el["skuId"].asStr != null && (el["skuName"].asStr != null || el["wareName"].asStr != null || el["prodName"].asStr != null)) {
                        parseSingleProd(el, nextCat)
                    }

                    for ((k, v) in el) {
                        if (k == "prodList" || k == "productList" || k == "productVOList" || k == "wareList") continue
                        if (v is JsonObject || v is JsonArray) {
                            walk(v, nextCat, depth + 1)
                        } else if (v is JsonPrimitive && v.isString) {
                            val s = v.content.trim()
                            if (s.length > 40 && (s.startsWith("{") || s.startsWith("[")) &&
                                (s.contains("skuId") || s.contains("prodList") || s.contains("skuName") || s.contains("prodName"))
                            ) {
                                runCatching { json.parseToJsonElement(s) }.getOrNull()?.let { nested ->
                                    walk(nested, nextCat, depth + 1)
                                }
                            }
                        }
                    }
                }
                else -> Unit
            }
        }

        walk(root, "门店商品", 0)
        return dishes
    }

    fun parseJdStoreCoupons(rawBody: String): List<CouponCandidate> {
        val out = mutableListOf<CouponCandidate>()
        val seen = mutableSetOf<String>()
        val root = runCatching { json.parseToJsonElement(rawBody) }.getOrNull() ?: return emptyList()

        fun scan(el: JsonElement) {
            when (el) {
                is JsonArray -> el.forEach { scan(it) }
                is JsonObject -> {
                    val amt = el["amount"].asStr?.toDoubleOrNull()
                        ?: el["discount"].asStr?.toDoubleOrNull()
                        ?: extractFirstNumber(el["amountDesc"].asStr, 0.0)
                    val limitStr = el["limitRule"].asStr
                        ?: el["conditionDesc"].asStr
                        ?: el["quota"].asStr
                    val title = el["couponName"].asStr
                        ?: el["title"].asStr
                        ?: el["limitRule"].asStr
                    if (amt in 1.0..60.0 && (!limitStr.isNullOrBlank() || !title.isNullOrBlank())) {
                        val th = if (limitStr?.contains("无门槛") == true) 0.0 else extractFirstNumber(limitStr, 0.0)
                        val isDeliv = (title ?: "").contains("运费") || (limitStr ?: "").contains("运费")
                        val key = "${th}_${amt}_$isDeliv"
                        if (seen.add(key)) {
                            out.add(
                                CouponCandidate(
                                    couponId = el["couponId"].asStr ?: "jd_cp_$key",
                                    title = title?.take(20) ?: "满${th.toInt()}减${amt.toInt()}券",
                                    discount = amt,
                                    threshold = th,
                                    usable = true,
                                    isDeliveryCoupon = isDeliv
                                )
                            )
                        }
                    }
                    el.values.forEach { scan(it) }
                }
                else -> {}
            }
        }
        scan(root)
        return out
    }

    // ==================== 4. 跨平台同店聚合 & 同规格 SKU 对齐 ====================
    private val brandAliasPairs = listOf(
        "肯德基" to listOf("肯德基", "kfc", "肯德基宅急送", "宅急送"),
        "麦当劳" to listOf("麦当劳", "mcdonald", "麦乐送", "金拱门"),
        "必胜客" to listOf("必胜客", "pizzahut", "必胜客宅急送"),
        "汉堡王" to listOf("汉堡王", "burgerking"),
        "星巴克" to listOf("星巴克", "starbucks", "专星送"),
        "瑞幸咖啡" to listOf("瑞幸咖啡", "瑞幸", "luckin"),
        "库迪咖啡" to listOf("库迪咖啡", "库迪", "cotti"),
        "霸王茶姬" to listOf("霸王茶姬", "chagee"),
        "喜茶" to listOf("喜茶", "heytea"),
        "古茗" to listOf("古茗", "goodme"),
        "蜜雪冰城" to listOf("蜜雪冰城", "蜜雪", "mixue"),
        "茶百道" to listOf("茶百道", "chabaidao"),
        "沪上阿姨" to listOf("沪上阿姨"),
        "一点点" to listOf("一点点", "1点点"),
        "coco都可" to listOf("coco都可", "coco", "都可"),
        "塔斯汀" to listOf("塔斯汀"),
        "华莱士" to listOf("华莱士"),
        "德克士" to listOf("德克士", "dicos"),
        "赛百味" to listOf("赛百味", "subway"),
        "奈雪的茶" to listOf("奈雪的茶", "奈雪")
    )

    private val branchRegionNoiseRe = Regex("""(华东|华南|华北|华中|华西|西南|西北|东北|浙江省|江苏省|广东省|上海市|北京市|深圳市|广州市|杭州市|南京市|成都市|武汉市|重庆市|天津市|苏州市|上海|北京|深圳|广州|杭州|南京|成都|武汉|重庆|天津|苏州)""")
    private val branchSuffixNoiseRe = Regex("""(dt餐厅|dt店|得来速餐厅|得来速店|汽车餐厅|甜品站|精选店|旗舰店|专卖店|外卖店|专送店|直营店|形象店|概念店|标准店|餐厅|门店|分店|餐饮店|奶茶店|咖啡店|饮品店|店)+$""", RegexOption.IGNORE_CASE)
    private val shopTailNoiseRe = Regex("""^(华东|华南|华北|华中|华西|西南|西北|东北)|(宅急送|麦乐送|专星送|外卖|专送|官方|旗舰店|dt餐厅|得来速餐厅|餐厅|门店|奶茶店|咖啡店|饮品店|美食|小吃|快餐)""", RegexOption.IGNORE_CASE)

    data class ShopBrandBranch(
        val brand: String,
        val branch: String,
        val fullKey: String
    )

    fun extractBranchDisplay(rawName: String): String {
        val m = Regex("""[（(]([^）)]{2,24})[）)]""").find(rawName)
        if (m != null) return m.groupValues[1].trim()
        val dashIdx = rawName.indexOfAny(charArrayOf('-', '·', '—'))
        if (dashIdx in 2 until rawName.length - 2) {
            return rawName.substring(dashIdx + 1).trim()
        }
        return ""
    }

    fun extractShopBrandAndBranch(rawName: String, searchKeyword: String = ""): ShopBrandBranch {
        val lower = rawName.lowercase().trim()
        val bracketMatch = Regex("""[（(]([^）)]+)[）)]""").find(lower)
        var rawBranch = bracketMatch?.groupValues?.get(1).orEmpty()
        var rawBrand = if (bracketMatch != null) {
            lower.replace(bracketMatch.value, " ")
        } else {
            val sepIdx = lower.indexOfAny(charArrayOf('-', '·', '—'))
            if (sepIdx in 2 until lower.length - 2) {
                rawBranch = lower.substring(sepIdx + 1)
                lower.substring(0, sepIdx)
            } else {
                lower
            }
        }

        // 统一常见大连锁品牌别名（如 KFC / 肯德基宅急送 -> 肯德基）
        val compactLower = lower.replace(Regex("""[\s·\-_.,，。()（）【】\[\]•/|]+"""), "")
        var canonicalBrand = ""
        for ((canon, aliases) in brandAliasPairs) {
            if (aliases.any { compactLower.contains(it) }) {
                canonicalBrand = canon
                break
            }
        }
        if (canonicalBrand.isBlank()) {
            canonicalBrand = rawBrand
                .replace(Regex("""[\s·\-_.,，。()（）【】\[\]•/|]+"""), "")
                .replace(shopTailNoiseRe, "")
                .trim()
        }
        // 如果搜索词本身就是品牌前缀，尝试拆出剩余部分做分店名
        if (rawBranch.isBlank() && searchKeyword.isNotBlank()) {
            val kwNorm = searchKeyword.lowercase().replace(Regex("""\s+"""), "")
            if (compactLower.startsWith(kwNorm) && compactLower.length > kwNorm.length + 1) {
                rawBranch = compactLower.removePrefix(kwNorm)
            }
        }

        val cleanBranch = rawBranch
            .replace(Regex("""[\s·\-_.,，。()（）【】\[\]•/|]+"""), "")
            .replace(branchRegionNoiseRe, "")
            .replace(branchSuffixNoiseRe, "")
            .trim()

        val fullKey = (canonicalBrand + cleanBranch).ifBlank { normalizeShopKey(rawName) }
        return ShopBrandBranch(
            brand = canonicalBrand.ifBlank { normalizeShopKey(rawName) },
            branch = cleanBranch,
            fullKey = fullKey
        )
    }

    fun normalizeShopKey(name: String): String {
        val compact = name.lowercase()
            .replace(Regex("""[\s·\-_.,，。()（）【】\[\]•/|]+"""), "")
            .replace(shopTailNoiseRe, "")
            .trim()
        for ((canon, aliases) in brandAliasPairs) {
            if (aliases.any { compact.contains(it) }) {
                var rest = compact
                aliases.forEach { rest = rest.replace(it, "") }
                return (canon + rest).trim()
            }
        }
        return compact
    }

    /**
     * 评估两家跨平台门店是否属于同一家店或同品牌可比门店：
     * - 必须同品牌（brandSim >= 0.60），绝不跨品牌乱合；
     * - 综合「品牌主体 + 分店地标 + 距离差」，解决肯德基/麦当劳/瑞幸等三平台括号分店名写法不同导致拆成三家孤立店的问题。
     */
    fun shopMatchScore(
        a: PlatformShopCandidate,
        b: PlatformShopCandidate,
        searchKeyword: String = ""
    ): Double {
        val pa = extractShopBrandAndBranch(a.shopName, searchKeyword)
        val pb = extractShopBrandAndBranch(b.shopName, searchKeyword)
        val brandSim = textSimilarity(pa.brand, pb.brand)
        val fullSim = textSimilarity(pa.fullKey, pb.fullKey)
        if (brandSim < 0.58 && fullSim < 0.62) return 0.0

        val branchSim = when {
            pa.branch.isNotBlank() && pb.branch.isNotBlank() -> textSimilarity(pa.branch, pb.branch)
            pa.branch.isBlank() && pb.branch.isBlank() -> 0.85
            else -> 0.55
        }

        val distSim = if (a.distanceMeters != null && b.distanceMeters != null) {
            val diff = abs(a.distanceMeters - b.distanceMeters)
            when {
                diff <= 150.0 -> 1.0
                diff <= 400.0 -> 0.88
                diff <= 800.0 -> 0.72
                diff <= 1500.0 -> 0.52
                diff <= 2800.0 -> 0.35
                else -> 0.12
            }
        } else {
            0.62
        }

        // 明确同品牌（如都是「肯德基」/「古茗」/「麦当劳」）
        if (brandSim >= 0.85) {
            val score = brandSim * 0.42 + branchSim * 0.33 + distSim * 0.25
            // 同品牌且距离很近（<= 450m）即使一个写路名、一个写商场名，直接视作同店高分
            if (a.distanceMeters != null && b.distanceMeters != null && abs(a.distanceMeters - b.distanceMeters) <= 450.0) {
                return max(score, 0.86)
            }
            // 若两家分店都写明了不同路名/商圈，且无近距证明（距离缺失或距离相差 > 750m），绝不保底强绑成同一家店
            val bothNamedDiffBranch = pa.branch.isNotBlank() && pb.branch.isNotBlank() && branchSim < 0.25
            val distDiff = if (a.distanceMeters != null && b.distanceMeters != null) abs(a.distanceMeters - b.distanceMeters) else null
            if (bothNamedDiffBranch && (distDiff == null || distDiff > 750.0)) {
                return min(score, 0.52)
            }
            val withinCloseArea = distDiff != null && distDiff <= 1200.0
            return if (withinCloseArea) max(score, 0.62) else score
        }

        return max(fullSim, brandSim * 0.55 + branchSim * 0.25 + distSim * 0.20)
    }

    /**
     * 剥离营销词、甜度冰度和杯型（杯型/件数单独存入 specLabel；保留括号内的口味/特色区分词，避免过度抹平）
     */
    fun normalizeBaseDishName(name: String): String {
        val cleanedParens = name.lowercase()
            .replace(Regex("""[（(【\[]([^）)】\]]*)[）)】\]]""")) { mr ->
                val inner = mr.groupValues[1].trim()
                val stripped = inner
                    .replace(
                        Regex("""(小杯|中杯|大杯|超大杯|特大杯|标准杯|常规杯|常规|标准|小份|中份|大份|超大份|单人|双人|多人|热饮|冰饮|热|冰|温|少冰|去冰|正常冰|多冰|常温|七分糖|五分糖|三分糖|不另外加糖|无糖|半糖|标准糖|微糖|推荐|热销|人气|必点|爆款|新品|限量|约?\d+(?:\.\d+)?(?:g|kg|ml|l|克|毫升|升|杯|份|块|只|个|片|根))"""),
                        ""
                    )
                    .replace(Regex("""[\s·\-_/\\,+|、]+"""), "")
                // 括号里如果剩下有意义的口味/版本词（如「椰奶」「轻盈」「芝士」「香辣」「双层」），保留下来参与区分
                if (stripped.length in 1..6) stripped else ""
            }

        return cleanedParens
            .replace(
                Regex(
                    """(招牌|热销|人气|必点|爆款|推荐|经典|新品|标准杯|常规杯|超大杯|特大杯|加大杯|大杯|中杯|小杯|迷你杯|超大份|大份|中份|小份|单人餐|双人餐|多人餐|热饮|冰饮|少冰|去冰|正常冰|常温|七分糖|五分糖|三分糖|不另外加糖|无糖|半糖|店长推荐|超值|限量|古茗|喜茶|霸王茶姬|茶百道|蜜雪冰城|瑞幸|星巴克|肯德基|麦当劳|kfc|华莱士|塔斯汀|德克士|宅急送|麦乐送)"""
                ),
                ""
            )
            .replace(Regex("""约?\d+(?:\.\d+)?\s*(g|kg|ml|l|克|毫升|升|杯|份|个|只|片|块|根|串)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""[\s|·\-_.,，。/\\+!！?？~]+"""), "")
            .trim()
    }

    // 保留旧方法名兼容其他调用处
    fun normalizeDishKey(name: String): String = normalizeBaseDishName(name)

    fun textSimilarity(aRaw: String, bRaw: String): Double {
        val a = aRaw.trim()
        val b = bRaw.trim()
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val setA = if (a.length <= 1) setOf(a) else (0 until a.length - 1).map { a.substring(it, it + 2) }.toSet()
        val setB = if (b.length <= 1) setOf(b) else (0 until b.length - 1).map { b.substring(it, it + 2) }.toSet()
        val inter = setA.intersect(setB).size.toDouble()
        val union = (setA.size + setB.size - inter).coerceAtLeast(1.0)
        val jaccard = inter / union

        // 单字重叠度补充，处理如「杨枝甘露椰奶」vs「杨枝甘露」
        val charsA = a.toSet()
        val charsB = b.toSet()
        val charDice = (2.0 * charsA.intersect(charsB).size) / (charsA.size + charsB.size).coerceAtLeast(1)

        val containBonus = if (a.contains(b) || b.contains(a)) 0.22 else 0.0
        return min(1.0, jaccard * 0.55 + charDice * 0.35 + containBonus)
    }

    /**
     * 跨平台门店全局最优聚合：
     * 先计算全量跨平台配对分数，按最高分优先做全局 1 对 1 对齐，
     * 避免肯德基/麦当劳/古茗等因三平台括号分店名写法不同被拆成多个单平台孤立卡片。
     */
    fun aggregateShops(
        byPlatform: Map<String, List<PlatformShopCandidate>>,
        searchKeyword: String = ""
    ): List<AggregatedShop> {
        val platforms = listOf("meituan", "eleme", "jd")
        val allNodes = mutableListOf<PlatformShopCandidate>()
        for (p in platforms) {
            byPlatform[p].orEmpty().forEach { allNodes.add(it) }
        }
        if (allNodes.isEmpty()) return emptyList()

        data class ShopEdge(val i: Int, val j: Int, val score: Double)
        val edges = mutableListOf<ShopEdge>()
        for (i in allNodes.indices) {
            for (j in i + 1 until allNodes.size) {
                if (allNodes[i].platform == allNodes[j].platform) continue
                val s = shopMatchScore(allNodes[i], allNodes[j], searchKeyword)
                if (s >= 0.60) {
                    edges.add(ShopEdge(i, j, s))
                }
            }
        }
        edges.sortByDescending { it.score }

        // 并查集式分组，确保每个组内同一平台最多 1 家店
        val groupOf = IntArray(allNodes.size) { it }
        val groupMembers = HashMap<Int, MutableList<Int>>()
        for (i in allNodes.indices) groupMembers[i] = mutableListOf(i)

        for (edge in edges) {
            val g1 = groupOf[edge.i]
            val g2 = groupOf[edge.j]
            if (g1 == g2) continue
            val m1 = groupMembers[g1] ?: continue
            val m2 = groupMembers[g2] ?: continue
            val plats1 = m1.map { allNodes[it].platform }.toSet()
            val plats2 = m2.map { allNodes[it].platform }.toSet()
            if (plats1.intersect(plats2).isNotEmpty()) continue

            // 二次校验：跨组合并时要求组内任意两家跨平台门店也能兼容（防止传递性把两个不相关分店粘在一起）
            var allCompatible = true
            for (aIdx in m1) {
                for (bIdx in m2) {
                    if (shopMatchScore(allNodes[aIdx], allNodes[bIdx], searchKeyword) < 0.58) {
                        allCompatible = false
                        break
                    }
                }
                if (!allCompatible) break
            }
            if (!allCompatible) continue

            m1.addAll(m2)
            m2.forEach { groupOf[it] = g1 }
            groupMembers.remove(g2)
        }

        val aggregated = groupMembers.values.mapIndexed { idx, memberIds ->
            val platMap = LinkedHashMap<String, PlatformShopCandidate>()
            for (p in platforms) {
                memberIds.firstOrNull { allNodes[it].platform == p }?.let { platMap[p] = allNodes[it] }
            }
            val primary = platMap["meituan"] ?: platMap["eleme"] ?: platMap["jd"]!!
            val key = normalizeShopKey(primary.shopName)

            val distinctBranches = platMap.values.map { extractShopBrandAndBranch(it.shopName, searchKeyword).branch }
                .filter { it.isNotBlank() }.distinct()
            val note = when {
                platMap.size >= 2 && distinctBranches.size >= 2 ->
                    "同品牌跨平台对齐（各平台分店名略有差异，可点「调分店」微调）"
                else -> ""
            }

            AggregatedShop(
                groupId = "grp_${idx}_$key",
                displayName = primary.shopName,
                addressHint = primary.address ?: primary.deliveryTimeText,
                distanceMeters = platMap.values.mapNotNull { it.distanceMeters }.minOrNull(),
                platforms = platMap.toMap(),
                matchedCount = platMap.size,
                alignNote = note
            )
        }

        return aggregated.sortedWith(
            compareByDescending<AggregatedShop> { it.matchedCount }
                .thenBy { it.distanceMeters ?: 999999.0 }
        )
    }

    /**
     * 规格感知的本地全局最优菜单对齐引擎：
     * 先计算全量合法跨平台配对得分，按最高分降序全局 1 对 1 合并，消除单趟贪心顺序抢占；
     * 严格遵守「同款同杯型/同件数才能合并」，大杯/中杯/小杯、2块/5块不会错误混并。
     */
    fun unifyMenus(menusByPlatform: Map<String, List<PlatformDish>>): List<UnifiedMenuItem> {
        val platforms = listOf("meituan", "eleme", "jd")

        data class NormDish(
            val idx: Int,
            val platform: String,
            val dish: PlatformDish,
            val norm: String,
            val spec: String
        )

        val nodes = mutableListOf<NormDish>()
        for (p in platforms) {
            for (rawDish in menusByPlatform[p].orEmpty()) {
                val spec = rawDish.specLabel.ifBlank { extractSpecLabel(rawDish.name, rawDish.rawSpec) }
                val dish = if (spec != rawDish.specLabel) rawDish.copy(specLabel = spec) else rawDish
                val norm = normalizeBaseDishName(dish.name).ifBlank { dish.name.lowercase() }
                nodes.add(NormDish(nodes.size, p, dish, norm, spec))
            }
        }
        if (nodes.isEmpty()) return emptyList()

        data class DishEdge(val i: Int, val j: Int, val score: Double, val specCompat: Double)
        val edges = mutableListOf<DishEdge>()

        for (i in nodes.indices) {
            val a = nodes[i]
            for (j in i + 1 until nodes.size) {
                val b = nodes[j]
                if (a.platform == b.platform) continue
                val tSim = textSimilarity(a.norm, b.norm)
                if (tSim < 0.58) continue

                val pDiff = abs(a.dish.price - b.dish.price) / max(max(a.dish.price, b.dish.price), 1.0)
                // 禁止将明确大杯/超大杯与未标杯型的多规格起步价合并
                if ((a.spec in setOf("大杯", "超大杯", "大份", "超大份") && b.spec.isBlank() && (b.dish.hasMultiSpec || pDiff > 0.05)) ||
                    (b.spec in setOf("大杯", "超大杯", "大份", "超大份") && a.spec.isBlank() && (a.dish.hasMultiSpec || pDiff > 0.05))
                ) continue
                val specCompat = specCompatibility(a.spec, b.spec, pDiff)
                if (specCompat <= 0.0) continue
                // 一方未标杯型时要求更高品名相似度，防止串菜
                if (specCompat < 1.0 && tSim < 0.74) continue

                val pSim = max(0.0, 1.0 - pDiff * 1.4)
                val exactBonus = if (a.norm == b.norm) 0.10 else 0.0
                val score = min(1.0, tSim * 0.65 + pSim * 0.20 + specCompat * 0.15 + exactBonus)
                if (score >= 0.70) {
                    edges.add(DishEdge(i, j, score, specCompat))
                }
            }
        }
        edges.sortByDescending { it.score }

        val groupOf = IntArray(nodes.size) { it }
        val groupMembers = HashMap<Int, MutableList<Int>>()
        val groupScores = HashMap<Int, MutableList<Double>>()
        val groupPartialSpec = HashSet<Int>()
        for (i in nodes.indices) {
            groupMembers[i] = mutableListOf(i)
            groupScores[i] = mutableListOf(1.0)
        }

        for (edge in edges) {
            val g1 = groupOf[edge.i]
            val g2 = groupOf[edge.j]
            if (g1 == g2) continue
            val m1 = groupMembers[g1] ?: continue
            val m2 = groupMembers[g2] ?: continue
            val p1 = m1.map { nodes[it].platform }.toSet()
            val p2 = m2.map { nodes[it].platform }.toSet()
            if (p1.intersect(p2).isNotEmpty()) continue

            // 校验三元合并时不出现隐性规格冲突（例如 A中杯-B空-C大杯）
            var conflict = false
            for (aIdx in m1) {
                for (bIdx in m2) {
                    val na = nodes[aIdx]
                    val nb = nodes[bIdx]
                    val pd = abs(na.dish.price - nb.dish.price) / max(max(na.dish.price, nb.dish.price), 1.0)
                    if (specCompatibility(na.spec, nb.spec, pd) <= 0.0) {
                        conflict = true
                        break
                    }
                }
                if (conflict) break
            }
            if (conflict) continue

            m1.addAll(m2)
            m2.forEach { groupOf[it] = g1 }
            groupScores[g1]?.add(edge.score)
            groupScores[g2]?.filter { it < 1.0 }?.let { groupScores[g1]?.addAll(it) }
            if (edge.specCompat < 1.0 || groupPartialSpec.contains(g2)) {
                groupPartialSpec.add(g1)
            }
            groupMembers.remove(g2)
            groupScores.remove(g2)
            groupPartialSpec.remove(g2)
        }

        return groupMembers.entries.mapIndexed { idx, (gid, memberIds) ->
            val dishMap = LinkedHashMap<String, PlatformDish>()
            val memberNodes = memberIds.map { nodes[it] }
            for (p in platforms) {
                memberNodes.firstOrNull { it.platform == p }?.let { dishMap[p] = it.dish }
            }
            val anchorNode = memberNodes.firstOrNull { it.platform == "meituan" }
                ?: memberNodes.firstOrNull { it.platform == "eleme" }
                ?: memberNodes.first()
            val resolvedSpec = memberNodes.firstOrNull { it.spec.isNotBlank() }?.spec.orEmpty()
            val avail = platforms.filter { dishMap.containsKey(it) }
            val missing = platforms.filter { !dishMap.containsKey(it) }
            val prices = avail.map { dishMap[it]!!.price }
            val scoreList = groupScores[gid].orEmpty().filter { it < 1.0 }
            val avgScore = if (scoreList.isNotEmpty()) scoreList.average() else 1.0
            val conf = when {
                avail.size < 2 -> "single"
                avgScore >= 0.85 -> "high"
                else -> "medium"
            }
            val cleanBase = cleanDisplayDishName(anchorNode.dish.name)
            val display = if (resolvedSpec.isNotBlank() && !cleanBase.contains(resolvedSpec)) {
                "$cleanBase（$resolvedSpec）"
            } else {
                cleanBase
            }
            val noteParts = mutableListOf<String>()
            if (groupPartialSpec.contains(gid) && avail.size >= 2) {
                noteParts.add("部分平台未标杯型，按默认规格对齐，下单前请核对")
            } else if (avail.size == 1 && anchorNode.dish.hasMultiSpec && resolvedSpec.isBlank()) {
                noteParts.add("多规格商品(起步价)，下单时需选杯型")
            }

            val stableSig = platforms.mapNotNull { p -> dishMap[p]?.let { "$p:${it.skuId}" } }.joinToString("|")
            val bestImg = listOf("meituan", "eleme", "jd")
                .mapNotNull { dishMap[it]?.imageUrl?.takeIf { u -> u.isNotBlank() } }
                .firstOrNull()
                .orEmpty()
            UnifiedMenuItem(
                unifiedId = "u_${stableSig.hashCode()}_${anchorNode.norm.hashCode()}_${resolvedSpec.hashCode()}",
                displayName = display,
                normalizedName = anchorNode.norm,
                specLabel = resolvedSpec,
                category = anchorNode.dish.category,
                confidence = conf,
                confidenceScore = round(avgScore * 1000) / 1000.0,
                alignSource = "rule",
                alignNote = noteParts.joinToString("；"),
                minPrice = prices.minOrNull() ?: 0.0,
                maxPrice = prices.maxOrNull() ?: 0.0,
                availablePlatforms = avail,
                missingPlatforms = missing,
                platformDishes = dishMap.toMap(),
                imageUrl = bestImg
            )
        }.sortedWith(
            compareBy<UnifiedMenuItem> { isSideDishCategory(it.category) }
                .thenByDescending { it.availablePlatforms.size }
                .thenByDescending { if (it.specLabel.isNotBlank()) 1 else 0 }
                .thenBy { it.minPrice }
        )
    }

    /**
     * 为比价单品补查做本地相关度粗排：
     * 绝不盲截列表前 15 个，而是按核心词相似度 + 规格兼容度 + 价格接近度挑出最相关的 Top-N 交给 AI 或规则精判。
     */
    fun preRankDishCandidates(
        targetName: String,
        targetSpec: String,
        targetPrice: Double,
        candidates: List<PlatformDish>,
        limit: Int = 18
    ): List<PlatformDish> {
        if (candidates.size <= limit) return candidates
        val normTarget = normalizeBaseDishName(targetName).ifBlank { targetName.lowercase() }
        val targetChars = normTarget.toSet()

        return candidates.map { raw ->
            val cSpec = raw.specLabel.ifBlank { extractSpecLabel(raw.name, raw.rawSpec) }
            val normCand = normalizeBaseDishName(raw.name).ifBlank { raw.name.lowercase() }
            val tSim = textSimilarity(normTarget, normCand)
            val charOverlap = if (targetChars.isEmpty()) 0.0 else {
                normCand.toSet().intersect(targetChars).size.toDouble() / targetChars.size.toDouble()
            }
            val pDiff = if (targetPrice > 0.0 && raw.price > 0.0) {
                abs(targetPrice - raw.price) / max(targetPrice, raw.price)
            } else 0.5
            val pSim = max(0.0, 1.0 - pDiff)
            val specBonus = when {
                targetSpec.isNotBlank() && cSpec == targetSpec -> 0.20
                targetSpec.isNotBlank() && cSpec.isNotBlank() && cSpec != targetSpec -> -0.15
                else -> 0.04
            }
            val rankScore = tSim * 0.55 + charOverlap * 0.25 + pSim * 0.20 + specBonus
            raw to rankScore
        }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
    }

    /**
     * 规则引擎单品精准匹配（当未配置 DeepSeek API Key 时用于自动补查兜底）：
     * 返回 Triple(最佳候选?, 是否规格一致, 备注)
     */
    fun findBestRuleMatch(
        targetName: String,
        targetSpec: String,
        targetPrice: Double,
        candidates: List<PlatformDish>
    ): Triple<PlatformDish?, Boolean, String> {
        val normTarget = normalizeBaseDishName(targetName).ifBlank { targetName.lowercase() }
        var bestSameSpec: Pair<PlatformDish, Double>? = null
        var bestDiffSpec: Pair<PlatformDish, Double>? = null

        for (raw in candidates) {
            val cSpec = raw.specLabel.ifBlank { extractSpecLabel(raw.name, raw.rawSpec) }
            val cand = if (cSpec != raw.specLabel) raw.copy(specLabel = cSpec) else raw
            val normCand = normalizeBaseDishName(cand.name).ifBlank { cand.name.lowercase() }
            val tSim = textSimilarity(normTarget, normCand)
            if (tSim < 0.62) continue

            val pDiff = if (targetPrice > 0) abs(targetPrice - cand.price) / max(targetPrice, cand.price) else 0.0
            val compat = specCompatibility(targetSpec, cand.specLabel, pDiff)
            val total = tSim * 0.75 + max(0.0, 1.0 - pDiff) * 0.25

            if (compat > 0.0) {
                if (bestSameSpec == null || total > bestSameSpec.second) {
                    bestSameSpec = cand to total
                }
            } else {
                if (bestDiffSpec == null || total > bestDiffSpec.second) {
                    bestDiffSpec = cand to total
                }
            }
        }

        if (bestSameSpec != null) {
            val picked = bestSameSpec.first
            val note = if (targetSpec.isNotBlank() && picked.specLabel.isBlank()) {
                "候选未标杯型，按默认规格参考"
            } else ""
            return Triple(picked, true, note)
        }
        if (bestDiffSpec != null) {
            val picked = bestDiffSpec.first
            return Triple(
                picked,
                false,
                "规格不一致：目标「${targetSpec.ifBlank { "默认" }}」，但该平台仅抓到「${picked.specLabel.ifBlank { "默认" }}」¥${picked.price}"
            )
        }
        return Triple(null, false, "")
    }

    // ==================== 5. 全费用 + 最优满减/神券 + 凑单提示计算器 ====================
    private fun round2(v: Double): Double = max(0.0, round(v * 100.0) / 100.0)

    fun calculatePlatformQuote(
        platform: String,
        platformName: String,
        shop: PlatformShopCandidate,
        items: List<SelectedCartItem>,
        elapsedMs: Long,
        extraUserCoupon: Double = 0.0
    ): PlatformQuoteResult {
        val missing = mutableListOf<String>()
        val itemLines = mutableListOf<QuoteItemLine>()
        var goodsPrice = 0.0
        var fullReductionEligibleGoods = 0.0
        var discountedGoods = 0.0
        var packageFee = 0.0

        for (item in items) {
            val sku = item.platformSkus[platform]
            if (sku == null) {
                missing.add(item.displayName)
                itemLines.add(
                    QuoteItemLine(
                        unifiedId = item.unifiedId,
                        displayName = item.displayName,
                        platformSkuName = "",
                        quantity = item.quantity,
                        specLabel = item.specLabel,
                        unitPrice = null,
                        packageFee = 0.0,
                        isDiscounted = false,
                        matched = false
                    )
                )
            } else {
                val lineGoods = sku.unitPrice * item.quantity
                val isDisc = sku.originalPrice > sku.unitPrice + 0.05
                goodsPrice += lineGoods
                if (isDisc) {
                    discountedGoods += lineGoods
                } else {
                    fullReductionEligibleGoods += lineGoods
                }
                packageFee += sku.packageFee * item.quantity
                itemLines.add(
                    QuoteItemLine(
                        unifiedId = item.unifiedId,
                        displayName = item.displayName,
                        platformSkuName = sku.name,
                        quantity = item.quantity,
                        specLabel = sku.specLabel.ifBlank { item.specLabel },
                        unitPrice = sku.unitPrice,
                        packageFee = sku.packageFee,
                        isDiscounted = isDisc,
                        matched = true
                    )
                )
            }
        }

        goodsPrice = round2(goodsPrice)
        fullReductionEligibleGoods = round2(fullReductionEligibleGoods)
        discountedGoods = round2(discountedGoods)
        packageFee = round2(packageFee)
        val orderSubtotal = round2(goodsPrice + packageFee)

        // 三平台真实结算规则：已享单品特价/爆品折扣的商品（originalPrice > unitPrice）与打包费默认不计入店铺满减门槛，防止“特价菜+店铺满减”虚假双扣
        val bestFr = shop.fullReductions
            .filter { fullReductionEligibleGoods >= it.threshold }
            .maxByOrNull { it.discount }
        val shopDiscount = round2(bestFr?.discount ?: 0.0)

        val deliveryFee = round2(max(shop.originalDeliveryFee, shop.baseDeliveryFee))
        val deliveryDiscount = round2(max(0.0, deliveryFee - shop.baseDeliveryFee))

        val afterFr = round2(max(0.0, goodsPrice - shopDiscount))
        val bestCoupon = shop.coupons
            .filter { cp ->
                cp.usable && !cp.isDeliveryCoupon && afterFr >= cp.threshold &&
                    !(bestFr != null && cp.threshold == bestFr.threshold && cp.discount == bestFr.discount)
            }
            .maxByOrNull { it.discount }
        val couponDiscount = round2(bestCoupon?.discount ?: 0.0)
        val extraOff = round2(extraUserCoupon.coerceAtLeast(0.0))

        val finalPrice = round2(
            max(0.0, goodsPrice + packageFee + (deliveryFee - deliveryDiscount) - shopDiscount - couponDiscount - extraOff)
        )

        val belowMinGap = if (shop.minOrderPrice > 0 && goodsPrice < shop.minOrderPrice) {
            round2(shop.minOrderPrice - goodsPrice)
        } else 0.0

        val tips = mutableListOf<ThresholdTip>()
        shop.fullReductions
            .filter { it.threshold > fullReductionEligibleGoods && it.discount > shopDiscount }
            .forEach { fr ->
                val gap = round2(fr.threshold - fullReductionEligibleGoods)
                val extra = round2(fr.discount - shopDiscount)
                val net = round2(extra - gap)
                if (gap <= 8.0 && net > 0.0) {
                    tips.add(ThresholdTip(gap, extra, net, "再凑正价品 ¥$gap 触发满${fr.threshold.toInt()}减${fr.discount.toInt()}，净省 ¥$net"))
                }
            }
        shop.coupons
            .filter { it.usable && it.threshold > afterFr && it.discount > couponDiscount }
            .forEach { cp ->
                val gap = round2(cp.threshold - afterFr)
                val extra = round2(cp.discount - couponDiscount)
                val net = round2(extra - gap)
                if (gap <= 8.0 && net > 0.0) {
                    tips.add(ThresholdTip(gap, extra, net, "再凑 ¥$gap 可用「${cp.title}」，净省 ¥$net"))
                }
            }
        val bestTip = tips.maxByOrNull { it.netSavings }

        val promoSummary = buildList {
            if (shop.minOrderPrice > 0) add("起送¥${shop.minOrderPrice.toInt()}")
            if (discountedGoods > 0.01 && shop.fullReductions.isNotEmpty()) {
                add("特价品¥${round2(discountedGoods)}不叠满减")
            }
            if (shop.fullReductions.isNotEmpty()) add("满减:" + shop.fullReductions.take(2).joinToString("/") { "${it.threshold.toInt()}减${it.discount.toInt()}" })
            if (bestCoupon != null) add("已用:${bestCoupon.title}")
        }.joinToString(" · ")

        return PlatformQuoteResult(
            platform = platform,
            platformName = platformName,
            status = if (missing.size == items.size) "ITEMS_MISSING" else "OK",
            errorMessage = when {
                missing.size == items.size -> "该平台暂未匹配到所选菜品，可点下方去门店核对"
                else -> null
            },
            shopId = shop.shopId,
            shopName = shop.shopName,
            missingItems = missing,
            breakdown = QuoteBreakdown(
                goodsPrice = goodsPrice,
                packageFee = packageFee,
                deliveryFee = deliveryFee,
                deliveryDiscount = deliveryDiscount,
                shopDiscount = shopDiscount,
                platformCouponDiscount = couponDiscount,
                extraUserCouponDiscount = extraOff,
                discountExcludedAmount = discountedGoods,
                selectedCoupon = bestCoupon,
                minOrderPrice = shop.minOrderPrice,
                belowMinOrderGap = belowMinGap,
                finalPrice = finalPrice
            ),
            thresholdTip = bestTip,
            checkoutUrl = shop.shopUrl,
            deepLink = shop.deepLink,
            promoSummary = promoSummary,
            elapsedMs = elapsedMs,
            itemLines = itemLines
        )
    }
}
