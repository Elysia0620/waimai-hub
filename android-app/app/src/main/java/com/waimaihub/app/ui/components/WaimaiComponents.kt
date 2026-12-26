package com.waimaihub.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.ShoppingBag
import androidx.compose.material.icons.rounded.Storefront
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest
import com.waimaihub.app.model.AggregatedShop
import com.waimaihub.app.model.PlatformAuthState
import com.waimaihub.app.model.PlatformShopCandidate
import com.waimaihub.app.model.PlatformStageStatus
import com.waimaihub.app.model.UnifiedMenuItem
import com.waimaihub.app.ui.theme.PlatformBrands
import com.waimaihub.app.ui.theme.WaimaiColors
import kotlin.math.abs

fun formatMoney(v: Double): String {
    val clean = if (abs(v) < 0.005) 0.0 else v
    val s = "%.2f".format(clean)
    return s.trimEnd('0').trimEnd('.')
}

private val PlaceholderPalette = listOf(
    Color(0xFFFFEFE6) to Color(0xFFD9480F),
    Color(0xFFE6F4FE) to Color(0xFF0062B8),
    Color(0xFFE6F7EE) to Color(0xFF0A8754),
    Color(0xFFF3ECFF) to Color(0xFF5B21B6),
    Color(0xFFFEF3C7) to Color(0xFFB45309)
)

/**
 * 高性能缩略图（仅复用已有 API 返回的 CDN 图片，零额外业务请求，无图时优雅降级为品牌首字色块）。
 */
@Composable
fun ThumbnailImage(
    url: String,
    fallbackText: String,
    size: Dp,
    cornerRadius: Dp = 12.dp,
    modifier: Modifier = Modifier
) {
    val initial = fallbackText.trim().firstOrNull()?.toString() ?: "味"
    val (bg, fg) = remember(fallbackText) {
        PlaceholderPalette[abs(fallbackText.hashCode()) % PlaceholderPalette.size]
    }
    val shape = RoundedCornerShape(cornerRadius)

    if (url.isBlank()) {
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(bg),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = initial,
                fontSize = (size.value * 0.36f).sp,
                fontWeight = FontWeight.Bold,
                color = fg
            )
        }
    } else {
        val ctx = LocalContext.current
        val req = remember(url) {
            ImageRequest.Builder(ctx)
                .data(url)
                .crossfade(160)
                .size(220)
                .build()
        }
        SubcomposeAsyncImage(
            model = req,
            contentDescription = fallbackText,
            contentScale = ContentScale.Crop,
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(WaimaiColors.SurfaceSubtle),
            loading = {
                Box(
                    modifier = Modifier.fillMaxSize().background(bg.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(initial, fontSize = (size.value * 0.32f).sp, fontWeight = FontWeight.Bold, color = fg.copy(alpha = 0.7f))
                }
            },
            error = {
                Box(
                    modifier = Modifier.fillMaxSize().background(bg),
                    contentAlignment = Alignment.Center
                ) {
                    Text(initial, fontSize = (size.value * 0.36f).sp, fontWeight = FontWeight.Bold, color = fg)
                }
            }
        )
    }
}

@Composable
fun PlatformPill(
    platformCode: String,
    label: String? = null,
    selected: Boolean = true,
    onClick: (() -> Unit)? = null
) {
    val brand = PlatformBrands.of(platformCode)
    val bg = if (selected) brand.container else WaimaiColors.SurfaceSubtle
    val fg = if (selected) brand.onContainer else WaimaiColors.TextSecondary
    val borderColor = if (selected) brand.accent.copy(alpha = 0.55f) else WaimaiColors.BorderHairline

    Surface(
        modifier = if (onClick != null) Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick) else Modifier,
        shape = RoundedCornerShape(8.dp),
        color = bg,
        border = BorderStroke(0.8.dp, borderColor)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(if (selected) brand.accent else WaimaiColors.TextTertiary)
            )
            Text(
                text = label ?: brand.cnName,
                style = MaterialTheme.typography.labelSmall,
                color = fg,
                maxLines = 1
            )
        }
    }
}

/**
 * 首页三平台账号健康状态 + 独立开关胶囊条：
 * 点击主区打开对应平台登录/验证；点击右侧开关图标单独启用或暂停某平台（关闭后搜店 0 网络请求，降风控）。
 */
@Composable
fun PlatformAuthBar(
    authStates: Map<String, PlatformAuthState>,
    enabledPlatforms: Set<String> = setOf("meituan", "eleme", "jd"),
    onOpenPlatform: (String) -> Unit,
    onTogglePlatform: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        listOf("meituan", "eleme", "jd").forEach { code ->
            val brand = PlatformBrands.of(code)
            val isEnabled = code in enabledPlatforms
            val state = authStates[code] ?: PlatformAuthState.LOGGED_IN
            val (dotColor, statusText, statusColor, bgColor, borderColor) = if (!isEnabled) {
                Quintuple(
                    WaimaiColors.TextTertiary,
                    "已关闭",
                    WaimaiColors.TextTertiary,
                    WaimaiColors.SurfaceSubtle,
                    WaimaiColors.BorderHairline
                )
            } else {
                when (state) {
                    PlatformAuthState.VIRTUAL_DISPLAY_READY -> Quintuple(
                        WaimaiColors.DealGreen,
                        "官方免登",
                        WaimaiColors.DealGreenDark,
                        WaimaiColors.DealGreenSoft,
                        WaimaiColors.DealGreenBorder
                    )
                    PlatformAuthState.LOGGED_IN -> Quintuple(
                        WaimaiColors.DealGreen,
                        "已登录",
                        WaimaiColors.DealGreenDark,
                        WaimaiColors.SurfaceCard,
                        WaimaiColors.BorderHairline
                    )
                    PlatformAuthState.NEED_LOGIN -> Quintuple(
                        WaimaiColors.TextTertiary,
                        "去登录",
                        WaimaiColors.TextSecondary,
                        WaimaiColors.SurfaceCard,
                        WaimaiColors.BorderStrong
                    )
                    PlatformAuthState.NEED_VERIFY, PlatformAuthState.COOLDOWN -> Quintuple(
                        WaimaiColors.WarnAmber,
                        "去验证",
                        WaimaiColors.WarnAmber,
                        WaimaiColors.WarnAmberSoft,
                        WaimaiColors.WarnAmberBorder
                    )
                }
            }

            Surface(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        if (!isEnabled && onTogglePlatform != null) {
                            onTogglePlatform(code)
                        } else {
                            onOpenPlatform(code)
                        }
                    },
                shape = RoundedCornerShape(12.dp),
                color = bgColor,
                border = BorderStroke(0.8.dp, borderColor)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (onTogglePlatform != null) {
                            Icon(
                                imageVector = if (isEnabled) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                                contentDescription = if (isEnabled) "关闭${brand.cnName}" else "开启${brand.cnName}",
                                tint = if (isEnabled) dotColor else WaimaiColors.TextTertiary,
                                modifier = Modifier
                                    .size(14.dp)
                                    .clip(CircleShape)
                                    .clickable { onTogglePlatform(code) }
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(dotColor)
                            )
                        }
                        Text(
                            text = brand.cnName,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (isEnabled) WaimaiColors.TextPrimary else WaimaiColors.TextTertiary,
                            maxLines = 1
                        )
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

private data class Quintuple<A, B, C, D, E>(val first: A, val second: B, val third: C, val fourth: D, val fifth: E)

/**
 * 流式采集进度微标行：谁先采完谁先亮绿，不再让用户盯着死转圈猜进度。
 */
@Composable
fun StreamingStageRow(
    stages: Map<String, PlatformStageStatus>,
    modifier: Modifier = Modifier
) {
    if (stages.isEmpty()) return
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        listOf("meituan", "eleme", "jd").forEach { code ->
            val st = stages[code] ?: return@forEach
            val brand = PlatformBrands.of(code)
            val bg = when {
                !st.done -> WaimaiColors.SurfaceCard
                st.isWarning -> WaimaiColors.WarnAmberSoft
                st.count > 0 -> WaimaiColors.DealGreenSoft
                else -> WaimaiColors.SurfaceSubtle
            }
            val fg = when {
                !st.done -> WaimaiColors.TextSecondary
                st.isWarning -> WaimaiColors.WarnAmber
                st.count > 0 -> WaimaiColors.DealGreenDark
                else -> WaimaiColors.TextTertiary
            }
            Surface(
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(10.dp),
                color = bg,
                border = BorderStroke(0.6.dp, if (!st.done) WaimaiColors.BorderHairline else Color.Transparent)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    if (!st.done) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(10.dp),
                            strokeWidth = 1.6.dp,
                            color = brand.accent
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                    } else {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(if (st.isWarning) WaimaiColors.WarnAmber else if (st.count > 0) WaimaiColors.DealGreen else WaimaiColors.TextTertiary)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                    }
                    Text(
                        text = "${brand.cnName} ${st.label}",
                        style = MaterialTheme.typography.labelSmall,
                        color = fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * 门店卡片（首页搜索结果）：带真实门店 Logo 缩略图、距离、三平台覆盖与优惠标签。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ShopCard(
    shop: AggregatedShop,
    canAdjustBinding: Boolean = false,
    onAdjustBinding: (() -> Unit)? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val logoUrl = remember(shop.groupId, shop.platforms) {
        listOf("meituan", "eleme", "jd")
            .mapNotNull { shop.platforms[it]?.logoUrl?.takeIf { u -> u.isNotBlank() } }
            .firstOrNull()
            .orEmpty()
    }
    val distanceText = shop.distanceMeters?.let { d ->
        if (d >= 1000) "${"%.1f".format(d / 1000.0)}km" else "${d.toInt()}m"
    }
    val promos = remember(shop.groupId, shop.platforms) {
        shop.platforms.values.flatMap { it.promoTags }
            .filter { it.isNotBlank() && it.length <= 16 }
            .distinct()
            .take(3)
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = WaimaiColors.SurfaceCard,
        border = BorderStroke(0.8.dp, WaimaiColors.BorderHairline),
        shadowElevation = 1.dp
    ) {
        Column(
            modifier = Modifier.padding(13.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(11.dp),
                verticalAlignment = Alignment.Top
            ) {
                ThumbnailImage(
                    url = logoUrl,
                    fallbackText = shop.displayName,
                    size = 54.dp,
                    cornerRadius = 12.dp
                )

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = shop.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            color = WaimaiColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        val isMulti = shop.matchedCount >= 2
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (isMulti) WaimaiColors.DealGreenSoft else WaimaiColors.SurfaceSubtle
                        ) {
                            Text(
                                text = if (isMulti) "${shop.matchedCount}端同店" else "单平台",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (isMulti) WaimaiColors.DealGreenDark else WaimaiColors.TextSecondary,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (!distanceText.isNullOrBlank()) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Rounded.LocationOn,
                                    contentDescription = null,
                                    tint = WaimaiColors.TextTertiary,
                                    modifier = Modifier.size(12.dp)
                                )
                                Text(
                                    text = distanceText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = WaimaiColors.TextSecondary
                                )
                            }
                        }
                        if (!shop.addressHint.isNullOrBlank()) {
                            Text(
                                text = shop.addressHint,
                                style = MaterialTheme.typography.bodySmall,
                                color = WaimaiColors.TextTertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        listOf("meituan", "eleme", "jd").forEach { code ->
                            val cand = shop.platforms[code]
                            if (cand != null) {
                                val feeStr = if (cand.baseDeliveryFee <= 0.01) "免配" else "配¥${formatMoney(cand.baseDeliveryFee)}"
                                PlatformPill(
                                    platformCode = code,
                                    label = "${PlatformBrands.of(code).cnName} $feeStr",
                                    selected = true
                                )
                            }
                        }
                    }
                }
            }

            if (promos.isNotEmpty() || canAdjustBinding) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FlowRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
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
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    maxLines = 1
                                )
                            }
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (canAdjustBinding && onAdjustBinding != null) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(WaimaiColors.SurfaceSubtle)
                                    .clickable { onAdjustBinding() }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.SwapHoriz,
                                    contentDescription = null,
                                    tint = WaimaiColors.TextSecondary,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = "调分店",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = WaimaiColors.TextSecondary
                                )
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "进店比价",
                                style = MaterialTheme.typography.labelLarge,
                                color = WaimaiColors.BrandOrange
                            )
                            Icon(
                                imageVector = Icons.Rounded.KeyboardArrowRight,
                                contentDescription = null,
                                tint = WaimaiColors.BrandOrange,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 紧凑高信息密度菜品行（适配左侧分类栏 + 右侧菜品流布局）：
 * 左图（带差价绿角标）+ 右侧品名/规格/三平台价格条/丝滑步进器。
 */
@Composable
fun CompactDishRow(
    item: UnifiedMenuItem,
    quantity: Int,
    onAdd: () -> Unit,
    onRemove: () -> Unit,
    onSearchMissing: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val spread = (item.maxPrice - item.minPrice).coerceAtLeast(0.0)
    val hasDiff = item.availablePlatforms.size >= 2 && spread >= 0.1
    val bestPlatform = remember(item.unifiedId, item.platformDishes) {
        item.platformDishes.entries.minByOrNull { it.value.price }?.key
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = WaimaiColors.SurfaceCard,
        border = BorderStroke(
            width = if (quantity > 0) 1.2.dp else 0.7.dp,
            color = if (quantity > 0) WaimaiColors.BrandOrange else WaimaiColors.BorderHairline
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top
        ) {
            Box(modifier = Modifier.size(66.dp)) {
                ThumbnailImage(
                    url = item.imageUrl,
                    fallbackText = item.displayName,
                    size = 66.dp,
                    cornerRadius = 11.dp
                )
                if (hasDiff) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(3.dp),
                        shape = RoundedCornerShape(5.dp),
                        color = WaimaiColors.DealGreen
                    ) {
                        Text(
                            text = "差¥${formatMoney(spread)}",
                            fontSize = 9.5.sp,
                            lineHeight = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.5.dp)
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = item.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        color = WaimaiColors.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (item.alignSource == "deepseek") {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = "AI对齐",
                            tint = WaimaiColors.AiIndigo,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                }

                // 三平台同屏单品价格对比胶囊
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    listOf("meituan", "eleme", "jd").forEach { code ->
                        val dish = item.platformDishes[code]
                        if (dish != null) {
                            val isCheapest = code == bestPlatform && item.availablePlatforms.size >= 2
                            val brand = PlatformBrands.of(code)
                            Surface(
                                shape = RoundedCornerShape(7.dp),
                                color = if (isCheapest) WaimaiColors.DealGreenSoft else WaimaiColors.SurfaceSubtle,
                                border = if (isCheapest) BorderStroke(0.8.dp, WaimaiColors.DealGreenBorder) else null
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = brand.shortTag,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isCheapest) WaimaiColors.DealGreenDark else brand.onContainer
                                    )
                                    Text(
                                        text = "¥${formatMoney(dish.price)}",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (isCheapest) FontWeight.ExtraBold else FontWeight.SemiBold,
                                        color = if (isCheapest) WaimaiColors.DealGreenDark else WaimaiColors.TextPrimary
                                    )
                                }
                            }
                        }
                    }
                }

                // 底部行：最低价 + 缺端补查 + 步进器
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "¥${formatMoney(item.minPrice)}",
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = WaimaiColors.BrandOrange
                        )
                        if (hasDiff) {
                            Text(
                                text = "¥${formatMoney(item.maxPrice)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = WaimaiColors.TextTertiary,
                                textDecoration = TextDecoration.LineThrough
                            )
                        }
                        if (item.missingPlatforms.isNotEmpty() && onSearchMissing != null) {
                            Surface(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { onSearchMissing() },
                                shape = RoundedCornerShape(6.dp),
                                color = WaimaiColors.SurfaceSubtle
                            ) {
                                Text(
                                    text = "补查",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = WaimaiColors.TextSecondary,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }

                    // 加减步进器
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (quantity > 0) {
                            Box(
                                modifier = Modifier
                                    .size(25.dp)
                                    .clip(CircleShape)
                                    .border(1.dp, WaimaiColors.BrandOrange, CircleShape)
                                    .clickable(onClick = onRemove),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Remove,
                                    contentDescription = "减少",
                                    tint = WaimaiColors.BrandOrange,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                            Text(
                                text = "$quantity",
                                style = MaterialTheme.typography.titleSmall,
                                color = WaimaiColors.TextPrimary
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(25.dp)
                                .clip(CircleShape)
                                .background(WaimaiColors.BrandOrange)
                                .clickable(onClick = onAdd),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Add,
                                contentDescription = "加一份",
                                tint = Color.White,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 底部常驻深色悬浮购物车栏 + 点击展开的可编辑已选明细抽屉。
 */
@Composable
fun FloatingCartDock(
    selectedItems: List<Pair<UnifiedMenuItem, Int>>,
    comparing: Boolean,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
    onClearAll: () -> Unit,
    onCompareClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    val totalQty = selectedItems.sumOf { it.second }
    val minEst = selectedItems.sumOf { it.first.minPrice * it.second }
    val maxEst = selectedItems.sumOf { it.first.maxPrice * it.second }
    val estSave = (maxEst - minEst).coerceAtLeast(0.0)

    if (totalQty == 0 && expanded) {
        expanded = false
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        AnimatedVisibility(visible = expanded && selectedItems.isNotEmpty()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = WaimaiColors.SurfaceCard,
                border = BorderStroke(0.8.dp, WaimaiColors.BorderHairline),
                shadowElevation = 8.dp
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "已选菜品（共 $totalQty 件）",
                            style = MaterialTheme.typography.titleSmall,
                            color = WaimaiColors.TextPrimary
                        )
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    expanded = false
                                    onClearAll()
                                }
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteOutline,
                                contentDescription = null,
                                tint = WaimaiColors.TextTertiary,
                                modifier = Modifier.size(14.dp)
                            )
                            Text("清空", style = MaterialTheme.typography.labelSmall, color = WaimaiColors.TextTertiary)
                        }
                    }
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 8.dp),
                        color = WaimaiColors.BorderHairline
                    )
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(selectedItems, key = { it.first.unifiedId }) { (item, qty) ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.displayName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        color = WaimaiColors.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "最低 ¥${formatMoney(item.minPrice)}/件",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = WaimaiColors.TextTertiary
                                    )
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(24.dp)
                                            .clip(CircleShape)
                                            .border(1.dp, WaimaiColors.BrandOrange, CircleShape)
                                            .clickable { onRemove(item.unifiedId) },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(Icons.Rounded.Remove, null, tint = WaimaiColors.BrandOrange, modifier = Modifier.size(14.dp))
                                    }
                                    Text("$qty", style = MaterialTheme.typography.titleSmall, color = WaimaiColors.TextPrimary)
                                    Box(
                                        modifier = Modifier
                                            .size(24.dp)
                                            .clip(CircleShape)
                                            .background(WaimaiColors.BrandOrange)
                                            .clickable { onAdd(item.unifiedId) },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(Icons.Rounded.Add, null, tint = Color.White, modifier = Modifier.size(14.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
            color = WaimaiColors.CartBarDark,
            shadowElevation = 10.dp
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(20.dp))
                        .clickable(enabled = totalQty > 0) { expanded = !expanded }
                        .padding(vertical = 4.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(contentAlignment = Alignment.TopEnd) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(if (totalQty > 0) WaimaiColors.BrandOrange else Color(0xFF323949)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ShoppingBag,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        if (totalQty > 0) {
                            Box(
                                modifier = Modifier
                                    .size(17.dp)
                                    .clip(CircleShape)
                                    .background(WaimaiColors.DealGreen)
                                    .border(1.2.dp, WaimaiColors.CartBarDark, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "$totalQty",
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White
                                )
                            }
                        }
                    }

                    Column {
                        if (totalQty == 0) {
                            Text(
                                text = "请先选菜加入比价单",
                                style = MaterialTheme.typography.titleSmall,
                                color = Color.White.copy(alpha = 0.85f)
                            )
                            Text(
                                text = "自动算满减、配送费与神券",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White.copy(alpha = 0.55f)
                            )
                        } else {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Text(
                                    text = "约 ¥${formatMoney(minEst)} 起",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = Color.White
                                )
                                Icon(
                                    imageVector = if (expanded) Icons.Rounded.ExpandMore else Icons.Rounded.ExpandLess,
                                    contentDescription = null,
                                    tint = Color.White.copy(alpha = 0.65f),
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            Text(
                                text = if (estSave >= 0.5) "仅商品价已差 ¥${formatMoney(estSave)} · 点此看明细" else "点此展开已选 $totalQty 件明细",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (estSave >= 0.5) Color(0xFF6EE7B7) else Color.White.copy(alpha = 0.62f)
                            )
                        }
                    }
                }

                Button(
                    enabled = totalQty > 0 && !comparing,
                    onClick = {
                        expanded = false
                        onCompareClick()
                    },
                    shape = RoundedCornerShape(22.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = WaimaiColors.BrandOrange,
                        disabledContainerColor = Color(0xFF394152),
                        disabledContentColor = Color.White.copy(alpha = 0.45f)
                    ),
                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 11.dp)
                ) {
                    if (comparing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 2.dp,
                            color = Color.White
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("精算中", style = MaterialTheme.typography.labelLarge)
                    } else {
                        Text("全网比价", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

@Composable
fun VerificationBanner(
    title: String,
    subtitle: String,
    actionLabel: String,
    onAction: () -> Unit,
    secondaryActionLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = WaimaiColors.WarnAmberSoft,
        border = BorderStroke(0.9.dp, WaimaiColors.WarnAmberBorder)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    tint = WaimaiColors.WarnAmber,
                    modifier = Modifier.size(19.dp)
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelLarge,
                        color = WaimaiColors.TextPrimary
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = WaimaiColors.TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (secondaryActionLabel.isNullOrBlank() || onSecondaryAction == null) {
                    Button(
                        onClick = onAction,
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.BrandOrange),
                        contentPadding = PaddingValues(horizontal = 11.dp, vertical = 6.dp)
                    ) {
                        Text(actionLabel, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            if (!secondaryActionLabel.isNullOrBlank() && onSecondaryAction != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onAction,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.BrandOrange),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(actionLabel, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                    Button(
                        onClick = onSecondaryAction,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.DealGreen),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(secondaryActionLabel, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                }
            }
        }
    }
}

/**
 * 模式 B（官方 App 定向抄价伴侣）首页状态与已收录门店卡片：
 * 严格白名单仅限美团 / 饿了么 / 京东官方 App，0 H5 风控，支持 Root 一键开启或系统无障碍页手动开启。
 */
@Composable
fun CompanionStatusCard(
    serviceEnabled: Boolean,
    companionShops: List<AggregatedShop>,
    onEnableViaRoot: () -> Unit,
    onOpenSettings: () -> Unit,
    onSelectShop: (AggregatedShop) -> Unit,
    onClearAll: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = WaimaiColors.SurfaceCard,
        border = BorderStroke(
            0.8.dp,
            if (serviceEnabled) WaimaiColors.DealGreenBorder else WaimaiColors.BorderHairline
        )
    ) {
        Column(
            modifier = Modifier.padding(13.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (serviceEnabled) WaimaiColors.DealGreenSoft else WaimaiColors.SurfaceSubtle),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Storefront,
                            contentDescription = null,
                            tint = if (serviceEnabled) WaimaiColors.DealGreenDark else WaimaiColors.TextSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Column {
                        Text(
                            text = "官方 App 伴侣抄价（0风控）",
                            style = MaterialTheme.typography.titleSmall,
                            color = WaimaiColors.TextPrimary
                        )
                        Text(
                            text = if (serviceEnabled) "仅限美团/饿了么/京东官方 App 白名单监听" else "逛官方外卖 App 自动抄价，彻底绕开 H5 风控",
                            style = MaterialTheme.typography.labelSmall,
                            color = WaimaiColors.TextSecondary
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(99.dp),
                    color = if (serviceEnabled) WaimaiColors.DealGreenSoft else WaimaiColors.SurfaceSubtle
                ) {
                    Text(
                        text = if (serviceEnabled) "运行中" else "未开启",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = if (serviceEnabled) WaimaiColors.DealGreenDark else WaimaiColors.TextSecondary,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }

            if (!serviceEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onEnableViaRoot,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.DealGreen),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 7.dp)
                    ) {
                        Text("Root 一键开启", style = MaterialTheme.typography.labelMedium)
                    }
                    Button(
                        onClick = onOpenSettings,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = WaimaiColors.SurfaceSubtle,
                            contentColor = WaimaiColors.TextPrimary
                        ),
                        border = BorderStroke(0.8.dp, WaimaiColors.BorderStrong),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 7.dp)
                    ) {
                        Text("系统设置开启", style = MaterialTheme.typography.labelMedium)
                    }
                }
            } else if (companionShops.isEmpty()) {
                Text(
                    text = "直接打开官方美团 / 饿了么 / 京东进任意门店滑看 1-2 屏，切回这里即自动出现可比价门店。",
                    style = MaterialTheme.typography.bodySmall,
                    color = WaimaiColors.TextSecondary
                )
            }

            if (companionShops.isNotEmpty()) {
                HorizontalDivider(color = WaimaiColors.BorderHairline, thickness = 0.6.dp)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "官方 App 刚收录的门店（${companionShops.size}）",
                        style = MaterialTheme.typography.labelLarge,
                        color = WaimaiColors.TextPrimary
                    )
                    Text(
                        text = "清空",
                        style = MaterialTheme.typography.labelSmall,
                        color = WaimaiColors.TextTertiary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(onClick = onClearAll)
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    companionShops.take(4).forEach { shop ->
                        val dishCnt = shop.platforms.values.sumOf { it.previewDishes.size }
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(11.dp))
                                .clickable { onSelectShop(shop) },
                            shape = RoundedCornerShape(11.dp),
                            color = WaimaiColors.BgCanvas,
                            border = BorderStroke(0.6.dp, WaimaiColors.BorderHairline)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        text = shop.displayName,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = WaimaiColors.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        listOf("meituan", "eleme", "jd").forEach { code ->
                                            if (shop.platforms.containsKey(code)) {
                                                PlatformPill(platformCode = code, label = PlatformBrands.of(code).cnName)
                                            }
                                        }
                                        Text(
                                            text = "已收 ${dishCnt} 道",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = WaimaiColors.TextSecondary
                                        )
                                    }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("进店比价", style = MaterialTheme.typography.labelMedium, color = WaimaiColors.DealGreenDark)
                                    Icon(Icons.Rounded.KeyboardArrowRight, null, tint = WaimaiColors.DealGreenDark, modifier = Modifier.size(15.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SkeletonCard(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "shimmer")
    val shift by transition.animateFloat(
        initialValue = -280f,
        targetValue = 780f,
        animationSpec = infiniteRepeatable(
            animation = tween(1050, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "shimmerShift"
    )
    val brush = Brush.linearGradient(
        colors = listOf(Color(0xFFEDF0F5), Color(0xFFF7F8FA), Color(0xFFEDF0F5)),
        start = Offset(shift, 0f),
        end = Offset(shift + 240f, 100f)
    )
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = WaimaiColors.SurfaceCard,
        border = BorderStroke(0.7.dp, WaimaiColors.BorderHairline)
    ) {
        Row(
            modifier = Modifier.padding(13.dp),
            horizontalArrangement = Arrangement.spacedBy(11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(54.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(brush)
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(modifier = Modifier.fillMaxWidth(0.65f).height(15.dp).clip(RoundedCornerShape(6.dp)).background(brush))
                Box(modifier = Modifier.fillMaxWidth(0.45f).height(11.dp).clip(RoundedCornerShape(6.dp)).background(brush))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(modifier = Modifier.width(64.dp).height(18.dp).clip(RoundedCornerShape(6.dp)).background(brush))
                    Box(modifier = Modifier.width(64.dp).height(18.dp).clip(RoundedCornerShape(6.dp)).background(brush))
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
        shape = RoundedCornerShape(18.dp),
        color = WaimaiColors.SurfaceCard,
        border = BorderStroke(0.8.dp, WaimaiColors.BorderHairline)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)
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
                    Text("三步算清全网最低实付", style = MaterialTheme.typography.titleMedium, color = WaimaiColors.TextPrimary)
                    Text("直连你的本机真实账号，满减、配送与神券一并算净", style = MaterialTheme.typography.bodySmall, color = WaimaiColors.TextSecondary)
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GuideStepRow("1", "搜附近同店", "美团 / 饿了么 / 京东流式并发，谁先到谁先出")
                GuideStepRow("2", "挑菜品与杯型", "左分类右菜品，一眼看穿单品价差与杯型")
                GuideStepRow("3", "一键去最省下单", "自动算凑单净省，复制清单直达最低价平台")
            }

            Button(
                onClick = { onPickHot("古茗") },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(13.dp),
                colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.BrandOrange),
                contentPadding = PaddingValues(vertical = 11.dp)
            ) {
                Icon(Icons.Rounded.Search, null, modifier = Modifier.size(17.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("试试搜「古茗」立刻比价", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun GuideStepRow(num: String, title: String, desc: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(WaimaiColors.BrandOrangeSoft),
            contentAlignment = Alignment.Center
        ) {
            Text(num, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = WaimaiColors.BrandOrange)
        }
        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = WaimaiColors.TextPrimary)
            Text(desc, style = MaterialTheme.typography.bodySmall, color = WaimaiColors.TextSecondary)
        }
    }
}

/**
 * 跨平台分店手动绑定弹窗。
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
        shape = RoundedCornerShape(20.dp),
        containerColor = WaimaiColors.SurfaceCard,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("调整跨平台绑定分店", style = MaterialTheme.typography.titleLarge, color = WaimaiColors.TextPrimary)
                Text("自由指定三个平台对应的同品牌分店，立即进店三端比价", style = MaterialTheme.typography.bodySmall, color = WaimaiColors.TextSecondary)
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
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(brand.accent))
                            Text("${brand.cnName}（${cands.size}家可选）", style = MaterialTheme.typography.labelLarge, color = WaimaiColors.TextPrimary)
                        }
                        if (cands.isEmpty()) {
                            Text("本次搜索暂未抓到该平台分店", style = MaterialTheme.typography.bodySmall, color = WaimaiColors.TextTertiary)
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
                                            pickedMap = if (selected) pickedMap - code else pickedMap + (code to cand)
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
                                            Text(meta, style = MaterialTheme.typography.labelSmall, color = WaimaiColors.TextTertiary)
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
