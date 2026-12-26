package com.waimaihub.app.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.waimaihub.app.model.*
import com.waimaihub.app.ui.theme.PlatformBrands
import com.waimaihub.app.ui.theme.WaimaiColors
import kotlinx.coroutines.launch
import kotlin.math.max

/**
 * 全网比价沉浸结果页（覆盖在主界面上方，支持系统返回键关闭后继续调整菜品）
 */
@Composable
fun QuoteResultOverlay(
    shopName: String,
    resp: CompareQuoteResponse,
    onClose: () -> Unit,
    onOrderPlatform: (PlatformQuoteResult) -> Unit,
    onOpenEmbedded: (PlatformQuoteResult) -> Unit
) {
    BackHandler { onClose() }

    val okResults = resp.results.filter { it.status == "OK" && it.breakdown != null }
    val bestResult = okResults.firstOrNull { it.platform == resp.cheapestPlatform } ?: okResults.firstOrNull()
    val maxPrice = okResults.maxOfOrNull { it.breakdown!!.finalPrice } ?: 0.0
    val minPrice = bestResult?.breakdown?.finalPrice ?: 0.0

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = WaimaiColors.BgCanvas
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            // 顶栏
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(WaimaiColors.SurfaceCard)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ArrowBack,
                            contentDescription = "返回选菜",
                            tint = WaimaiColors.TextPrimary
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "全网比价账单",
                            style = MaterialTheme.typography.titleMedium,
                            color = WaimaiColors.TextPrimary
                        )
                        Text(
                            text = "$shopName · 耗时 ${resp.totalElapsedMs}ms",
                            style = MaterialTheme.typography.labelSmall,
                            color = WaimaiColors.TextTertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                TextButton(onClick = onClose) {
                    Text(
                        text = "继续调菜",
                        style = MaterialTheme.typography.labelLarge,
                        color = WaimaiColors.BrandOrange
                    )
                }
            }

            HorizontalDivider(color = WaimaiColors.BorderHairline, thickness = 1.dp)

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // 冠军推荐 Hero 卡
                if (bestResult != null && bestResult.breakdown != null) {
                    item {
                        val brand = PlatformBrands.of(bestResult.platform)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(22.dp))
                                .background(
                                    Brush.linearGradient(
                                        listOf(Color(0xFF0A8F5B), Color(0xFF066341))
                                    )
                                )
                                .padding(18.dp)
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(99.dp),
                                        color = Color.White.copy(alpha = 0.18f)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Verified,
                                                contentDescription = null,
                                                tint = Color(0xFFA7F3D0),
                                                modifier = Modifier.size(14.dp)
                                            )
                                            Text(
                                                text = "全网最省推荐",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = Color.White
                                            )
                                        }
                                    }
                                    if (resp.maxSavings > 0.05) {
                                        Surface(
                                            shape = RoundedCornerShape(99.dp),
                                            color = Color(0xFFFFD166)
                                        ) {
                                            Text(
                                                text = "比最高省 ¥${formatMoneyFixed2(resp.maxSavings)}",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.Bold,
                                                color = Color(0xFF3E2700),
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                            )
                                        }
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.Bottom
                                ) {
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = brand.cnName,
                                            style = MaterialTheme.typography.titleLarge,
                                            color = Color.White
                                        )
                                        val heroSub = if (bestResult.breakdown.belowMinOrderGap > 0.005) {
                                            "还差 ¥${formatMoneyFixed2(bestResult.breakdown.belowMinOrderGap)} 达起送价（起送¥${formatMoney(bestResult.breakdown.minOrderPrice)}）"
                                        } else {
                                            "已含打包费、配送费与可用优惠"
                                        }
                                        Text(
                                            text = heroSub,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (bestResult.breakdown.belowMinOrderGap > 0.005) Color(0xFFFDE68A) else Color(0xFFD1FAE5)
                                        )
                                    }
                                    Row(verticalAlignment = Alignment.Bottom) {
                                        Text(
                                            text = "¥",
                                            fontSize = 18.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White,
                                            modifier = Modifier.padding(bottom = 4.dp, end = 2.dp)
                                        )
                                        Text(
                                            text = formatMoneyFixed2(bestResult.breakdown.finalPrice),
                                            fontSize = 34.sp,
                                            fontWeight = FontWeight.ExtraBold,
                                            color = Color.White,
                                            letterSpacing = (-1).sp
                                        )
                                    }
                                }

                                Button(
                                    onClick = { onOrderPlatform(bestResult) },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(14.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Color.White,
                                        contentColor = Color(0xFF065F46)
                                    ),
                                    contentPadding = PaddingValues(vertical = 12.dp)
                                ) {
                                    Text(
                                        text = "复制清单 · 去 ${brand.cnName} 下单",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Icon(
                                        imageVector = Icons.Rounded.OpenInNew,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // 三平台实付可视化对比条
                if (okResults.size >= 2 && maxPrice > 0.0) {
                    item {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(18.dp),
                            color = WaimaiColors.SurfaceCard,
                            border = BorderStroke(1.dp, WaimaiColors.BorderHairline)
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = "实付横向对比",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = WaimaiColors.TextPrimary
                                )
                                okResults.forEach { r ->
                                    val bd = r.breakdown!!
                                    val price = bd.finalPrice
                                    val isBest = r.platform == resp.cheapestPlatform
                                    val belowGap = bd.belowMinOrderGap
                                    val diff = (price - minPrice).coerceAtLeast(0.0)
                                    val ratio = (price / max(maxPrice, 0.01)).toFloat().coerceIn(0.18f, 1f)
                                    val brand = PlatformBrands.of(r.platform)
                                    val barTag = when {
                                        isBest && belowGap > 0.005 -> "最低(差¥${formatMoney(belowGap)}起送)"
                                        isBest -> "最省"
                                        belowGap > 0.005 -> "差¥${formatMoney(belowGap)}起送"
                                        price < minPrice - 0.005 -> "低¥${formatMoneyFixed2(minPrice - price)}"
                                        else -> "+¥${formatMoneyFixed2(diff)}"
                                    }
                                    val barTagColor = when {
                                        isBest -> WaimaiColors.DealGreenDark
                                        belowGap > 0.005 -> WaimaiColors.WarnAmberDark
                                        else -> WaimaiColors.TextTertiary
                                    }

                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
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
                                                    text = brand.cnName,
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = WaimaiColors.TextPrimary
                                                )
                                            }
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                Text(
                                                    text = barTag,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = barTagColor
                                                )
                                                Text(
                                                    text = "¥${formatMoneyFixed2(price)}",
                                                    style = MaterialTheme.typography.titleSmall,
                                                    fontWeight = FontWeight.Bold,
                                                    color = if (isBest) WaimaiColors.DealGreenDark else WaimaiColors.TextPrimary
                                                )
                                            }
                                        }
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(8.dp)
                                                .clip(RoundedCornerShape(99.dp))
                                                .background(WaimaiColors.SurfaceSubtle)
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth(ratio)
                                                    .fillMaxHeight()
                                                    .clip(RoundedCornerShape(99.dp))
                                                    .background(if (isBest) WaimaiColors.DealGreen else brand.accent)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 各平台详细账单卡片
                items(resp.results) { result ->
                    PlatformQuoteDetailCard(
                        result = result,
                        isBest = result.platform == resp.cheapestPlatform && result.status == "OK",
                        onOrder = { onOrderPlatform(result) },
                        onEmbedded = { onOpenEmbedded(result) }
                    )
                }

                // 比价备注说明
                if (resp.notes.isNotEmpty()) {
                    item {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = WaimaiColors.SurfaceSubtle
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = "核验与补查说明",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = WaimaiColors.TextSecondary
                                )
                                resp.notes.forEach { n ->
                                    Text(
                                        text = "• $n",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = WaimaiColors.TextSecondary
                                    )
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
private fun PlatformQuoteDetailCard(
    result: PlatformQuoteResult,
    isBest: Boolean,
    onOrder: () -> Unit,
    onEmbedded: () -> Unit
) {
    val brand = PlatformBrands.of(result.platform)

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = WaimaiColors.SurfaceCard,
        border = BorderStroke(
            width = if (isBest) 1.5.dp else 1.dp,
            color = if (isBest) WaimaiColors.DealGreen else WaimaiColors.BorderHairline
        )
    ) {
        Column(
            modifier = Modifier.padding(15.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // 平台标题与实付金额
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(brand.accent)
                    )
                    Text(
                        text = result.platformName.ifBlank { brand.cnName },
                        style = MaterialTheme.typography.titleMedium,
                        color = WaimaiColors.TextPrimary
                    )
                    if (isBest) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = WaimaiColors.DealGreenSoft
                        ) {
                            Text(
                                text = "全场最低",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = WaimaiColors.DealGreenDark,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                result.breakdown?.let { b ->
                    Text(
                        text = "¥${formatMoneyFixed2(b.finalPrice)}",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = if (isBest) WaimaiColors.DealGreenDark else WaimaiColors.TextPrimary
                    )
                }
            }

            // 费用明细网格
            result.breakdown?.let { b ->
                val netDelivery = (b.deliveryFee - b.deliveryDiscount).coerceAtLeast(0.0)
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = WaimaiColors.BgCanvas
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FeeRow("商品小计", "¥${formatMoneyFixed2(b.goodsPrice)}")
                        FeeRow("打包费", if (b.packageFee <= 0.005) "¥0.00" else "¥${formatMoneyFixed2(b.packageFee)}")
                        FeeRow(
                            "配送费",
                            if (netDelivery <= 0.005) "免配送" else "¥${formatMoneyFixed2(netDelivery)}",
                            valueColor = if (netDelivery <= 0.005) WaimaiColors.DealGreenDark else WaimaiColors.TextPrimary
                        )
                        if (b.shopDiscount > 0.005) {
                            FeeRow("门店满减", "-¥${formatMoneyFixed2(b.shopDiscount)}", valueColor = WaimaiColors.BrandOrange)
                        }
                        if (b.platformCouponDiscount > 0.005) {
                            val couponLabel = b.selectedCoupon?.title?.takeIf { it.isNotBlank() }?.let { "神券 ($it)" } ?: "平台券/红包"
                            FeeRow(couponLabel, "-¥${formatMoneyFixed2(b.platformCouponDiscount)}", valueColor = WaimaiColors.BrandOrange)
                        }
                    }
                }

                // 未达起送价提醒
                if (b.belowMinOrderGap > 0.005) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = WaimaiColors.WarnAmberSoft,
                        border = BorderStroke(0.5.dp, WaimaiColors.WarnAmberBorder)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                tint = WaimaiColors.WarnAmber,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "还差 ¥${formatMoneyFixed2(b.belowMinOrderGap)} 达到起送价（¥${formatMoney(b.minOrderPrice)}）",
                                style = MaterialTheme.typography.bodySmall,
                                color = WaimaiColors.WarnAmberDark,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            } ?: run {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = WaimaiColors.ErrorRedSoft
                ) {
                    Text(
                        text = "${result.status}：${result.errorMessage ?: "暂无法核算该平台"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = WaimaiColors.ErrorRed,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            // 凑单省钱建议
            result.thresholdTip?.let { tip ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = WaimaiColors.BrandOrangeSoft,
                    border = BorderStroke(0.5.dp, WaimaiColors.BrandOrangeBorder)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.TipsAndUpdates,
                            contentDescription = null,
                            tint = WaimaiColors.BrandOrange,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "凑单省钱：${tip.description}",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = WaimaiColors.BrandOrangeDark
                        )
                    }
                }
            }

            if (result.promoSummary.isNotBlank()) {
                Text(
                    text = "门店活动：${result.promoSummary}",
                    style = MaterialTheme.typography.bodySmall,
                    color = WaimaiColors.TextSecondary
                )
            }

            if (result.missingItems.isNotEmpty()) {
                Text(
                    text = "未匹配商品：${result.missingItems.joinToString("、")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = WaimaiColors.WarnAmberDark
                )
            }

            if (!result.errorMessage.isNullOrBlank() && result.breakdown != null) {
                Text(
                    text = result.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = WaimaiColors.TextSecondary
                )
            }

            // 操作按钮
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onOrder,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = brand.accent,
                        contentColor = brand.onAccent
                    ),
                    contentPadding = PaddingValues(vertical = 10.dp)
                ) {
                    Text(
                        text = "去 ${brand.shortName} 下单",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
                OutlinedButton(
                    onClick = onEmbedded,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, WaimaiColors.BorderHairline),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = "内嵌查看",
                        style = MaterialTheme.typography.labelLarge,
                        color = WaimaiColors.TextSecondary
                    )
                }
            }
        }
    }
}

@Composable
private fun FeeRow(
    label: String,
    value: String,
    valueColor: Color = WaimaiColors.TextPrimary
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = WaimaiColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            color = valueColor
        )
    }
}

/**
 * 引擎与连接设置弹窗（把原本暴露在首页的 PC 地址/切换收进清爽弹窗）
 */
@Composable
fun EngineSettingsDialog(
    preferLocal: Boolean,
    pcUrl: String,
    engineBadge: String,
    onDismiss: () -> Unit,
    onSave: (Boolean, String) -> Unit
) {
    var localToggle by remember { mutableStateOf(preferLocal) }
    var urlInput by remember { mutableStateOf(pcUrl) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(22.dp),
        containerColor = WaimaiColors.SurfaceCard,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = null,
                    tint = WaimaiColors.BrandOrange
                )
                Text("采集引擎设置", style = MaterialTheme.typography.titleLarge)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = WaimaiColors.BgCanvas
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "手机本机实采（推荐）",
                                style = MaterialTheme.typography.titleSmall,
                                color = WaimaiColors.TextPrimary
                            )
                            Text(
                                text = "当前：$engineBadge",
                                style = MaterialTheme.typography.bodySmall,
                                color = WaimaiColors.TextSecondary
                            )
                        }
                        Switch(
                            checked = localToggle,
                            onCheckedChange = { localToggle = it }
                        )
                    }
                }

                if (!localToggle) {
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        label = { Text("PC 引擎地址") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = urlInput == "http://127.0.0.1:3721",
                            onClick = { urlInput = "http://127.0.0.1:3721" },
                            label = { Text("USB 直连") }
                        )
                        FilterChip(
                            selected = urlInput == "http://192.168.1.100:3721",
                            onClick = { urlInput = "http://192.168.1.100:3721" },
                            label = { Text("局域网 PC") }
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(localToggle, urlInput.trim().ifBlank { "http://127.0.0.1:3721" }) },
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.BrandOrange)
            ) {
                Text("应用")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭", color = WaimaiColors.TextSecondary)
            }
        }
    )
}

/**
 * DeepSeek AI 辅助对齐设置弹窗（美化版，完整保留所有参数、连通性测试与生效回调）
 */
@Composable
fun DeepSeekSettingsDialog(
    initialConfig: AiAlignConfig,
    onTestConnection: suspend (AiAlignConfig) -> Result<String>,
    onDismiss: () -> Unit,
    onSave: (AiAlignConfig) -> Unit
) {
    var enabledInput by remember { mutableStateOf(initialConfig.enabled) }
    var keyInput by remember { mutableStateOf(initialConfig.apiKey) }
    var baseUrlInput by remember { mutableStateOf(initialConfig.baseUrl) }
    var modelInput by remember { mutableStateOf(initialConfig.model) }
    var showKeyPlain by remember { mutableStateOf(false) }
    var testMsg by remember { mutableStateOf("") }
    var testOk by remember { mutableStateOf<Boolean?>(null) }
    var testing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(22.dp),
        containerColor = WaimaiColors.SurfaceCard,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(WaimaiColors.AiIndigoSoft),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        tint = WaimaiColors.AiIndigo,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Text("DeepSeek 智能对齐", style = MaterialTheme.typography.titleLarge)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "自动拆分大/中/小杯规格、精准跨平台对齐菜品，并在比价补查时防止大小杯混比。",
                    style = MaterialTheme.typography.bodySmall,
                    color = WaimaiColors.TextSecondary
                )
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = WaimaiColors.BgCanvas
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("启用 AI 辅助识别", style = MaterialTheme.typography.titleSmall)
                        Switch(checked = enabledInput, onCheckedChange = { enabledInput = it })
                    }
                }
                OutlinedTextField(
                    value = keyInput,
                    onValueChange = { keyInput = it },
                    label = { Text("API Key (sk-...)") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    visualTransformation = if (showKeyPlain) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showKeyPlain = !showKeyPlain }) {
                            Icon(
                                imageVector = if (showKeyPlain) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = if (showKeyPlain) "隐藏" else "显示",
                                tint = WaimaiColors.TextSecondary
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = baseUrlInput,
                    onValueChange = { baseUrlInput = it },
                    label = { Text("API 地址（OpenAI 兼容）") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = modelInput,
                    onValueChange = { modelInput = it },
                    label = { Text("模型名（如 deepseek-chat）") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        enabled = !testing && keyInput.isNotBlank(),
                        shape = RoundedCornerShape(10.dp),
                        onClick = {
                            scope.launch {
                                testing = true
                                testOk = null
                                testMsg = "正在测试连通..."
                                val draft = AiAlignConfig(
                                    enabled = enabledInput,
                                    apiKey = keyInput.trim(),
                                    baseUrl = baseUrlInput.trim(),
                                    model = modelInput.trim()
                                )
                                onTestConnection(draft)
                                    .onSuccess {
                                        testOk = true
                                        testMsg = it
                                    }
                                    .onFailure {
                                        testOk = false
                                        testMsg = it.message ?: "连接失败"
                                    }
                                testing = false
                            }
                        }
                    ) {
                        Text(if (testing) "测试中..." else "测试连通")
                    }
                }
                if (testMsg.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = when (testOk) {
                            true -> WaimaiColors.DealGreenSoft
                            false -> WaimaiColors.ErrorRedSoft
                            null -> WaimaiColors.SurfaceSubtle
                        }
                    ) {
                        Text(
                            text = testMsg,
                            style = MaterialTheme.typography.bodySmall,
                            color = when (testOk) {
                                true -> WaimaiColors.DealGreenDark
                                false -> WaimaiColors.ErrorRed
                                null -> WaimaiColors.TextSecondary
                            },
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        AiAlignConfig(
                            enabled = enabledInput,
                            apiKey = keyInput.trim(),
                            baseUrl = baseUrlInput.trim().ifBlank { "https://api.deepseek.com/chat/completions" },
                            model = modelInput.trim().ifBlank { "deepseek-chat" }
                        )
                    )
                },
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.AiIndigo)
            ) {
                Text("保存并生效")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = WaimaiColors.TextSecondary)
            }
        }
    )
}
