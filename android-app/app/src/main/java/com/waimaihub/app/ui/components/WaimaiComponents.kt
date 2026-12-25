package com.waimaihub.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.waimaihub.app.engine.PlatformParsers
import com.waimaihub.app.model.*
import com.waimaihub.app.ui.theme.PlatformBrands
import com.waimaihub.app.ui.theme.WaimaiColors
import kotlin.math.abs

fun formatMoney(v: Double): String {
    val clean = if (abs(v) < 0.005) 0.0 else v
    return if (abs(clean - clean.toInt().toDouble()) < 0.005) {
        clean.toInt().toString()
    } else {
        "%.2f".format(clean).trimEnd('0').trimEnd('.')
    }
}

fun formatMoneyFixed2(v: Double): String {
    val clean = if (abs(v) < 0.005) 0.0 else v
    return "%.2f".format(clean)
}

@Composable
fun PlatformAccountStrip(
    onOpenPlatform: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        PlatformBrands.all.forEach { brand ->
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { onOpenPlatform(brand.code) },
                shape = RoundedCornerShape(14.dp),
                color = WaimaiColors.SurfaceCard,
                border = BorderStroke(1.dp, WaimaiColors.BorderHairline)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(brand.accent)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = brand.shortName,
                            style = MaterialTheme.typography.labelLarge,
                            color = WaimaiColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "登录 / 切址",
                            style = MaterialTheme.typography.labelSmall,
                            color = WaimaiColors.TextTertiary,
                            maxLines = 1
                        )
                    }
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = WaimaiColors.TextTertiary,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ShopResultCard(
    shop: AggregatedShop,
    busy: Boolean,
    canAdjustBranches: Boolean = false,
    onAdjustBranches: () -> Unit = {},
    onSelect: () -> Unit,
    modifier: Modifier = Modifier
) {
    val matchBadgeBg = when {
        shop.matchedCount >= 3 -> WaimaiColors.DealGreenSoft
        shop.matchedCount == 2 -> Color(0xFFEAF4FF)
        else -> WaimaiColors.SurfaceSubtle
    }
    val matchBadgeFg = when {
        shop.matchedCount >= 3 -> WaimaiColors.DealGreenDark
        shop.matchedCount == 2 -> Color(0xFF005EA8)
        else -> WaimaiColors.TextSecondary
    }
    val distText = shop.distanceMeters?.let { d ->
        if (d >= 1000) "${"%.1f".format(d / 1000.0)}km" else "${d.toInt()}m"
    }.orEmpty()

    val orderedPlatforms = listOf("meituan", "eleme", "jd").mapNotNull { code ->
        shop.platforms[code]?.let { code to it }
    }
    val promos = orderedPlatforms.flatMap { it.second.promoTags }.distinct().take(4)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(enabled = !busy) { onSelect() },
        shape = RoundedCornerShape(18.dp),
        color = WaimaiColors.SurfaceCard,
        border = BorderStroke(1.dp, WaimaiColors.BorderHairline)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // 第一行：店名 + 平台匹配角标
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = shop.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        color = WaimaiColors.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (distText.isNotBlank()) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.LocationOn,
                                    contentDescription = null,
                                    tint = WaimaiColors.TextTertiary,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = distText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = WaimaiColors.TextSecondary
                                )
                            }
                        }
                        val firstTime = orderedPlatforms.firstNotNullOfOrNull { (_, c) ->
                            c.deliveryTimeText.takeIf { it.isNotBlank() }
                        }
                        if (!firstTime.isNullOrBlank()) {
                            Text(
                                text = firstTime,
                                style = MaterialTheme.typography.bodySmall,
                                color = WaimaiColors.TextTertiary
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = matchBadgeBg
                ) {
                    Text(
                        text = if (shop.matchedCount >= 2) "${shop.matchedCount}平台可比" else "单平台",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = matchBadgeFg,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                    )
                }
            }

            // 第二行：各平台起送与配送明细胶囊
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                orderedPlatforms.forEach { (code, candidate) ->
                    val brand = PlatformBrands.of(code)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(WaimaiColors.BgCanvas)
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(brand.accent)
                            )
                            Text(
                                text = brand.shortName,
                                style = MaterialTheme.typography.labelLarge,
                                color = WaimaiColors.TextPrimary
                            )
                            val branchSuffix = PlatformParsers.extractBranchDisplay(candidate.shopName)
                            if (branchSuffix.isNotBlank()) {
                                Text(
                                    text = branchSuffix,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = WaimaiColors.TextTertiary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                            } else if (candidate.rating.isNotBlank()) {
                                Text(
                                    text = candidate.rating,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = WaimaiColors.WarnAmber
                                )
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "起送 ¥${formatMoney(candidate.minOrderPrice)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = WaimaiColors.TextSecondary
                            )
                            val freeDelivery = candidate.baseDeliveryFee <= 0.01
                            Text(
                                text = if (freeDelivery) "免配送费" else "配送 ¥${formatMoney(candidate.baseDeliveryFee)}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = if (freeDelivery) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (freeDelivery) WaimaiColors.DealGreenDark else WaimaiColors.TextSecondary
                            )
                        }
                    }
                }
            }

            if (shop.alignNote.isNotBlank()) {
                Text(
                    text = shop.alignNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = WaimaiColors.AiIndigo,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // 第三行：优惠标签 + 调分店/进入选菜按钮
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                FlowRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    promos.forEach { tag ->
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = WaimaiColors.BrandOrangeSoft,
                            border = BorderStroke(0.5.dp, WaimaiColors.BrandOrangeBorder)
                        ) {
                            Text(
                                text = tag,
                                style = MaterialTheme.typography.labelSmall,
                                color = WaimaiColors.BrandOrangeDark,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (canAdjustBranches) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = WaimaiColors.BgCanvas,
                            border = BorderStroke(0.8.dp, WaimaiColors.BorderHairline),
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(enabled = !busy) { onAdjustBranches() }
                        ) {
                            Text(
                                text = "调分店",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = WaimaiColors.TextSecondary,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = WaimaiColors.BrandOrange,
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(enabled = !busy) { onSelect() }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Text(
                                text = "进店选菜",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color.White
                            )
                            Icon(
                                imageVector = Icons.Rounded.ChevronRight,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MenuDishCard(
    dish: UnifiedMenuItem,
    qty: Int,
    onInc: () -> Unit,
    onDec: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isSelected = qty > 0
    val orderedDishes = listOf("meituan", "eleme", "jd").mapNotNull { code ->
        dish.platformDishes[code]?.let { code to it }
    }
    val spread = (dish.maxPrice - dish.minPrice).coerceAtLeast(0.0)
    val showSpread = orderedDishes.size >= 2 && spread >= 0.5

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = WaimaiColors.SurfaceCard,
        border = BorderStroke(
            width = if (isSelected) 1.5.dp else 1.dp,
            color = if (isSelected) WaimaiColors.BrandOrange else WaimaiColors.BorderHairline
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 13.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                // 标题行 + 标签
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = dish.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = WaimaiColors.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (dish.alignSource == "deepseek") {
                        Surface(
                            shape = RoundedCornerShape(5.dp),
                            color = WaimaiColors.AiIndigoSoft
                        ) {
                            Text(
                                text = "AI",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = WaimaiColors.AiIndigo,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                        }
                    }
                    if (showSpread) {
                        Surface(
                            shape = RoundedCornerShape(5.dp),
                            color = WaimaiColors.DealGreenSoft
                        ) {
                            Text(
                                text = "差¥${formatMoney(spread)}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = WaimaiColors.DealGreenDark,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                        }
                    }
                }

                // 分类 + 规格小注
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = dish.category,
                        style = MaterialTheme.typography.labelSmall,
                        color = WaimaiColors.TextTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (dish.specLabel.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = WaimaiColors.SurfaceSubtle
                        ) {
                            Text(
                                text = dish.specLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = WaimaiColors.TextSecondary,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                        }
                    }
                }

                // 三平台价签横向流
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    orderedDishes.forEach { (code, pd) ->
                        val brand = PlatformBrands.of(code)
                        val isLowest = orderedDishes.size >= 2 && pd.price <= dish.minPrice + 0.005
                        val multiTag = if (pd.hasMultiSpec && pd.specLabel.isBlank()) "起" else ""
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (isLowest) WaimaiColors.DealGreenSoft else brand.container.copy(alpha = 0.72f),
                            border = BorderStroke(
                                width = if (isLowest) 1.dp else 0.5.dp,
                                color = if (isLowest) WaimaiColors.DealGreenBorder else brand.border
                            )
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(brand.accent)
                                )
                                Text(
                                    text = brand.shortName,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isLowest) WaimaiColors.DealGreenDark else brand.onContainer
                                )
                                Text(
                                    text = "¥${formatMoney(pd.price)}$multiTag",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isLowest) WaimaiColors.DealGreenDark else WaimaiColors.TextPrimary
                                )
                            }
                        }
                    }
                }

                if (dish.alignNote.isNotBlank()) {
                    Text(
                        text = dish.alignNote,
                        style = MaterialTheme.typography.labelSmall,
                        color = WaimaiColors.TextTertiary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.width(10.dp))

            // 精致圆形数量步进器
            QuantityStepper(
                qty = qty,
                onInc = onInc,
                onDec = onDec
            )
        }
    }
}

@Composable
fun QuantityStepper(
    qty: Int,
    onInc: () -> Unit,
    onDec: () -> Unit
) {
    if (qty <= 0) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(WaimaiColors.BrandOrange)
                .clickable { onInc() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = "加一份",
                tint = Color.White,
                modifier = Modifier.size(19.dp)
            )
        }
    } else {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .border(1.2.dp, WaimaiColors.BrandOrange, CircleShape)
                    .background(Color.White)
                    .clickable { onDec() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Remove,
                    contentDescription = "减一份",
                    tint = WaimaiColors.BrandOrange,
                    modifier = Modifier.size(16.dp)
                )
            }
            Text(
                text = qty.toString(),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = WaimaiColors.TextPrimary,
                modifier = Modifier.widthIn(min = 18.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(WaimaiColors.BrandOrange)
                    .clickable { onInc() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = "加一份",
                    tint = Color.White,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
fun FloatingCartDock(
    totalCount: Int,
    minEstimate: Double,
    maxEstimate: Double,
    busy: Boolean,
    hasPreviousQuote: Boolean,
    onClearCart: () -> Unit,
    onOpenPreviousQuote: () -> Unit,
    onCompare: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = WaimaiColors.DockDark,
            shadowElevation = 10.dp
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // 左侧购物袋与预估价
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(contentAlignment = Alignment.TopEnd) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(
                                    if (totalCount > 0) WaimaiColors.BrandOrange else WaimaiColors.DockDarkSubtle
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ShoppingBag,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        if (totalCount > 0) {
                            Box(
                                modifier = Modifier
                                    .offset(x = 3.dp, y = (-2).dp)
                                    .sizeIn(minWidth = 18.dp, minHeight = 18.dp)
                                    .clip(CircleShape)
                                    .background(WaimaiColors.DealGreen)
                                    .border(1.5.dp, WaimaiColors.DockDark, CircleShape)
                                    .padding(horizontal = 4.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = totalCount.toString(),
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White
                                )
                            }
                        }
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        if (totalCount == 0) {
                            Text(
                                text = "请先加购想点的菜品",
                                style = MaterialTheme.typography.titleSmall,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "选完一键算出三平台最低实付",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF9BA4B8),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        } else {
                            val estText = if (abs(maxEstimate - minEstimate) < 0.05) {
                                "商品约 ¥${formatMoney(minEstimate)}"
                            } else {
                                "约 ¥${formatMoney(minEstimate)}~${formatMoney(maxEstimate)}"
                            }
                            Text(
                                text = estText,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "清空",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF9BA4B8),
                                    modifier = Modifier.clickable { onClearCart() }
                                )
                                if (hasPreviousQuote) {
                                    Text(
                                        text = "看上次比价",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF6EE7B7),
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.clickable { onOpenPreviousQuote() }
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                // 右侧主比价 CTA
                val canCompare = !busy && totalCount > 0
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .background(
                            if (canCompare) {
                                Brush.horizontalGradient(
                                    listOf(WaimaiColors.BrandOrange, Color(0xFFFF7A2F))
                                )
                            } else {
                                Brush.horizontalGradient(
                                    listOf(WaimaiColors.DockDarkSubtle, WaimaiColors.DockDarkSubtle)
                                )
                            }
                        )
                        .clickable(enabled = canCompare) { onCompare() }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(15.dp),
                                strokeWidth = 2.dp,
                                color = Color.White
                            )
                            Text(
                                text = "比价中",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color.White
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.CompareArrows,
                                contentDescription = null,
                                tint = if (canCompare) Color.White else Color(0xFF7B859C),
                                modifier = Modifier.size(17.dp)
                            )
                            Text(
                                text = "全网比价",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (canCompare) Color.White else Color(0xFF7B859C)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun EmptyGuideCard(
    onPickHot: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = WaimaiColors.SurfaceCard,
        border = BorderStroke(1.dp, WaimaiColors.BorderHairline)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(WaimaiColors.BrandOrangeSoft),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Bolt,
                        contentDescription = null,
                        tint = WaimaiColors.BrandOrange,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column {
                    Text(
                        text = "三步找出全网最低实付",
                        style = MaterialTheme.typography.titleMedium,
                        color = WaimaiColors.TextPrimary
                    )
                    Text(
                        text = "使用你的本机真实账号，自动算满减、配送费与神券",
                        style = MaterialTheme.typography.bodySmall,
                        color = WaimaiColors.TextSecondary
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                GuideStepRow("1", "搜附近店铺", "输入品牌或店名，美团/饿了么/京东秒送并发检索")
                GuideStepRow("2", "挑菜品杯型", "一眼看穿单品差价，支持大/中/小杯筛选与单品补查")
                GuideStepRow("3", "一键去最省平台", "自动给出凑单建议并复制清单，直达最低价下单")
            }

            Button(
                onClick = { onPickHot("古茗") },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.BrandOrange),
                contentPadding = PaddingValues(vertical = 12.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("试试搜索「古茗」开始比价", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun GuideStepRow(num: String, title: String, desc: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(WaimaiColors.BgCanvas)
                .border(1.dp, WaimaiColors.BorderHairline, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = num,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = WaimaiColors.BrandOrange
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = WaimaiColors.TextPrimary
            )
            Text(
                text = desc,
                style = MaterialTheme.typography.bodySmall,
                color = WaimaiColors.TextSecondary
            )
        }
    }
}

/**
 * 跨平台分店手动绑定弹窗：当连锁品牌（如肯德基/麦当劳/古茗）三平台分店叫法不同或附近有多家分店时，
 * 允许用户自由选择每个平台绑定的分店并立即进入比价。
 */
@Composable
fun ShopBranchBindDialog(
    shop: AggregatedShop,
    allCandidates: Map<String, List<PlatformShopCandidate>>,
    onDismiss: () -> Unit,
    onApplyAndEnter: (AggregatedShop) -> Unit
) {
    var pickedMap by remember(shop.groupId) { mutableStateOf(shop.platforms.toMap()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(22.dp),
        containerColor = WaimaiColors.SurfaceCard,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "调整跨平台绑定分店",
                    style = MaterialTheme.typography.titleLarge,
                    color = WaimaiColors.TextPrimary
                )
                Text(
                    text = "可把三个平台的同品牌分店绑定到一起进行三端比价",
                    style = MaterialTheme.typography.bodySmall,
                    color = WaimaiColors.TextSecondary
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                listOf("meituan", "eleme", "jd").forEach { code ->
                    val brand = PlatformBrands.of(code)
                    val cands = allCandidates[code].orEmpty()
                    val cur = pickedMap[code]
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(brand.accent)
                            )
                            Text(
                                text = "${brand.cnName}（${cands.size}家可选）",
                                style = MaterialTheme.typography.labelLarge,
                                color = WaimaiColors.TextPrimary
                            )
                        }
                        if (cands.isEmpty()) {
                            Text(
                                text = "本次搜索暂未抓到该平台分店",
                                style = MaterialTheme.typography.bodySmall,
                                color = WaimaiColors.TextTertiary
                            )
                        } else {
                            cands.take(5).forEach { cand ->
                                val selected = cur?.shopId == cand.shopId
                                val distStr = cand.distanceMeters?.let { d ->
                                    if (d >= 1000) "${"%.1f".format(d / 1000.0)}km" else "${d.toInt()}m"
                                }.orEmpty()
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable {
                                            pickedMap = if (selected) {
                                                pickedMap - code
                                            } else {
                                                pickedMap + (code to cand)
                                            }
                                        },
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (selected) brand.container else WaimaiColors.BgCanvas,
                                    border = BorderStroke(
                                        width = if (selected) 1.2.dp else 0.6.dp,
                                        color = if (selected) brand.accent else WaimaiColors.BorderHairline
                                    )
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = cand.shopName,
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                                color = WaimaiColors.TextPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            val meta = listOfNotNull(
                                                distStr.takeIf { it.isNotBlank() },
                                                "起送¥${formatMoney(cand.minOrderPrice)}",
                                                if (cand.baseDeliveryFee <= 0.01) "免配送" else "配送¥${formatMoney(cand.baseDeliveryFee)}"
                                            ).joinToString(" · ")
                                            Text(
                                                text = meta,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = WaimaiColors.TextTertiary
                                            )
                                        }
                                        Icon(
                                            imageVector = if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                                            contentDescription = null,
                                            tint = if (selected) brand.accent else WaimaiColors.TextTertiary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = pickedMap.isNotEmpty(),
                onClick = {
                    val primary = pickedMap["meituan"] ?: pickedMap["eleme"] ?: pickedMap["jd"]!!
                    val updated = shop.copy(
                        displayName = primary.shopName,
                        addressHint = primary.address ?: primary.deliveryTimeText,
                        distanceMeters = pickedMap.values.mapNotNull { it.distanceMeters }.minOrNull(),
                        platforms = pickedMap.toMap(),
                        matchedCount = pickedMap.size,
                        alignNote = if (pickedMap.size >= 2) "已手动确认跨平台分店绑定" else ""
                    )
                    onApplyAndEnter(updated)
                },
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.BrandOrange)
            ) {
                Text("绑定并进店 (${pickedMap.size}平台)")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = WaimaiColors.TextSecondary)
            }
        }
    )
}
