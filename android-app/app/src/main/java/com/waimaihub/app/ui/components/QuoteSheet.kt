package com.waimaihub.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.LocalOffer
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Savings
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.waimaihub.app.model.AiAlignConfig
import com.waimaihub.app.model.CompareQuoteResponse
import com.waimaihub.app.model.PlatformQuoteResult
import com.waimaihub.app.ui.theme.PlatformBrands
import com.waimaihub.app.ui.theme.WaimaiColors
import kotlinx.coroutines.launch

/**
 * 全网比价账单浮层（v1.1 精算账单风格）：
 * 顶部翡翠绿最省 Hero 卡 -> 三平台实付横条 -> 逐品横向价目对照表 -> 分平台详细成本明细 -> 一键复制并跳去下单。
 */
@Composable
fun QuoteResultOverlay(
    quote: CompareQuoteResponse,
    shopName: String,
    onDismiss: () -> Unit,
    onCopyAndGo: (PlatformQuoteResult) -> Unit,
    onCopyOnly: () -> Unit
) {
    // 支持用户一键微调各平台手头私域膨胀红包 / 会员神券额外立减额，毫秒级实时重算全网最省推荐平台
    var extraUserCoupons by remember(quote.requestId) {
        mutableStateOf(mapOf("meituan" to 0.0, "eleme" to 0.0, "jd" to 0.0))
    }
    val adjustedResults = remember(quote.results, extraUserCoupons) {
        quote.results.map { res ->
            val extra = (extraUserCoupons[res.platform] ?: 0.0).coerceAtLeast(0.0)
            val b = res.breakdown
            if (b == null || res.status != "OK" || extra <= 0.001) {
                res
            } else {
                val baseBeforeExtra = (b.finalPrice + b.extraUserCouponDiscount).coerceAtLeast(0.0)
                val nextFinal = (kotlin.math.round((baseBeforeExtra - extra).coerceAtLeast(0.0) * 100.0) / 100.0)
                res.copy(
                    breakdown = b.copy(
                        extraUserCouponDiscount = extra,
                        finalPrice = nextFinal
                    )
                )
            }
        }
    }
    val okList = remember(adjustedResults) {
        adjustedResults
            .filter { it.status == "OK" && it.breakdown != null }
            .sortedWith(
                compareBy<PlatformQuoteResult> { (it.breakdown?.belowMinOrderGap ?: 0.0) > 0.005 }
                    .thenBy { it.missingItems.size }
                    .thenBy { it.breakdown?.finalPrice ?: Double.MAX_VALUE }
            )
    }
    val winner = okList.firstOrNull()
    val dynamicMaxSavings = remember(okList) {
        val comparable = okList.filter { (it.breakdown?.belowMinOrderGap ?: 0.0) <= 0.005 && it.missingItems.isEmpty() }
            .ifEmpty { okList }
        if (comparable.size >= 2) {
            val hi = comparable.maxOf { it.breakdown?.finalPrice ?: 0.0 }
            val lo = comparable.minOf { it.breakdown?.finalPrice ?: 0.0 }
            (kotlin.math.round((hi - lo).coerceAtLeast(0.0) * 100.0) / 100.0)
        } else 0.0
    }
    val maxPrice = okList.maxOfOrNull { it.breakdown?.finalPrice ?: 0.0 }?.coerceAtLeast(1.0) ?: 1.0
    val bestPrice = winner?.breakdown?.finalPrice ?: 0.0
    val winnerBrand = winner?.let { PlatformBrands.of(it.platform) }
    val allItemIds = remember(adjustedResults) {
        adjustedResults.flatMap { it.itemLines }.distinctBy { it.unifiedId }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WaimaiColors.Scrim)
            .clickable(onClick = onDismiss),
        contentAlignment = Alignment.BottomCenter
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.90f)
                .clickable(enabled = false) {},
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            color = WaimaiColors.BgCanvas,
            shadowElevation = 16.dp
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 9.dp, bottom = 3.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .width(38.dp)
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(WaimaiColors.BorderStrong)
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "全网比价账单",
                            style = MaterialTheme.typography.titleLarge,
                            color = WaimaiColors.TextPrimary
                        )
                        Text(
                            text = "$shopName · 耗时 ${quote.totalElapsedMs}ms",
                            style = MaterialTheme.typography.bodySmall,
                            color = WaimaiColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "关闭",
                            tint = WaimaiColors.TextSecondary
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // 1. 最省 Hero 结论卡
                    if (winner != null && winner.breakdown != null && winnerBrand != null) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(
                                    Brush.linearGradient(
                                        colors = listOf(Color(0xFF0A8754), Color(0xFF066940))
                                    )
                                )
                                .padding(16.dp)
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(99.dp),
                                        color = Color.White.copy(alpha = 0.2f)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(Icons.Rounded.Savings, null, tint = Color.White, modifier = Modifier.size(13.dp))
                                            Text(
                                                text = "全网最省推荐 · ${winner.platformName}",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = Color.White
                                            )
                                        }
                                    }
                                    if (dynamicMaxSavings > 0.01) {
                                        Surface(
                                            shape = RoundedCornerShape(99.dp),
                                            color = Color(0xFFFFD84D)
                                        ) {
                                            Text(
                                                text = "立省 ¥${formatMoney(dynamicMaxSavings)}",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.ExtraBold,
                                                color = Color(0xFF3E2600),
                                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                                            )
                                        }
                                    }
                                }

                                Row(
                                    verticalAlignment = Alignment.Bottom,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = "¥${formatMoney(winner.breakdown.finalPrice)}",
                                        fontSize = 32.sp,
                                        lineHeight = 36.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color.White
                                    )
                                    Text(
                                        text = "预估到手实付",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color.White.copy(alpha = 0.85f),
                                        modifier = Modifier.padding(bottom = 5.dp)
                                    )
                                }

                                val b = winner.breakdown
                                val deliveryNet = (b.deliveryFee - b.deliveryDiscount).coerceAtLeast(0.0)
                                val totalOff = b.shopDiscount + b.platformCouponDiscount + b.extraUserCouponDiscount
                                Text(
                                    text = buildString {
                                        append("菜品 ¥${formatMoney(b.goodsPrice)} · 打包 ¥${formatMoney(b.packageFee)} · 配送 ")
                                        append(if (deliveryNet <= 0.01) "免配" else "¥${formatMoney(deliveryNet)}")
                                        if (totalOff > 0.01) append(" · 满减/券 -¥${formatMoney(totalOff)}")
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color.White.copy(alpha = 0.9f)
                                )
                            }
                        }
                    }

                    // 2. 三平台实付可视化横条
                    if (okList.size >= 2) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            color = WaimaiColors.SurfaceCard,
                            border = BorderStroke(0.7.dp, WaimaiColors.BorderHairline)
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(9.dp)
                            ) {
                                Text("实付总价对比", style = MaterialTheme.typography.titleSmall, color = WaimaiColors.TextPrimary)
                                okList.forEach { r ->
                                    val b = r.breakdown!!
                                    val brand = PlatformBrands.of(r.platform)
                                    val isBest = r.platform == winner?.platform
                                    val ratio = (b.finalPrice / maxPrice).toFloat().coerceIn(0.18f, 1f)
                                    val delta = b.finalPrice - bestPrice
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            text = brand.cnName,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = if (isBest) WaimaiColors.DealGreenDark else WaimaiColors.TextPrimary,
                                            modifier = Modifier.width(46.dp)
                                        )
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(10.dp)
                                                .clip(RoundedCornerShape(99.dp))
                                                .background(WaimaiColors.SurfaceSubtle)
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth(ratio)
                                                    .fillMaxHeight()
                                                    .clip(RoundedCornerShape(99.dp))
                                                    .background(if (isBest) WaimaiColors.DealGreen else brand.accent.copy(alpha = 0.72f))
                                            )
                                        }
                                        Column(
                                            horizontalAlignment = Alignment.End,
                                            modifier = Modifier.width(80.dp)
                                        ) {
                                            Text(
                                                text = "¥${formatMoney(b.finalPrice)}",
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.ExtraBold,
                                                color = if (isBest) WaimaiColors.DealGreenDark else WaimaiColors.TextPrimary
                                            )
                                            val tagText = when {
                                                isBest -> "最省"
                                                b.belowMinOrderGap > 0.005 -> "差¥${formatMoney(b.belowMinOrderGap)}起送"
                                                delta < -0.005 -> "低¥${formatMoney(-delta)}"
                                                else -> "+¥${formatMoney(delta.coerceAtLeast(0.0))}"
                                            }
                                            Text(
                                                text = tagText,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = when {
                                                    isBest -> WaimaiColors.DealGreen
                                                    b.belowMinOrderGap > 0.005 -> WaimaiColors.WarnAmber
                                                    else -> WaimaiColors.TextTertiary
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 2b. 个人私域膨胀神券 / 会员红包快捷微调栏（实时重算赢家）
                    val tunablePlatforms = remember(adjustedResults) {
                        adjustedResults.filter { it.status == "OK" && it.breakdown != null }
                    }
                    if (tunablePlatforms.isNotEmpty()) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            color = WaimaiColors.SurfaceCard,
                            border = BorderStroke(0.7.dp, WaimaiColors.BorderHairline)
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("手头额外红包 / 膨胀神券抵扣", style = MaterialTheme.typography.titleSmall, color = WaimaiColors.TextPrimary)
                                    if (extraUserCoupons.values.any { it > 0.01 }) {
                                        Text(
                                            text = "重置",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = WaimaiColors.BrandOrange,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .clickable {
                                                    extraUserCoupons = mapOf("meituan" to 0.0, "eleme" to 0.0, "jd" to 0.0)
                                                }
                                                .padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                Text(
                                    text = "若某平台卡包另有私域神券/会员红包，点选下方金额即可实时计入到手价（特价爆品已自动排除店铺满减双扣）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = WaimaiColors.TextTertiary
                                )
                                tunablePlatforms.forEach { r ->
                                    val curExtra = extraUserCoupons[r.platform] ?: 0.0
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = PlatformBrands.of(r.platform).cnName,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = WaimaiColors.TextPrimary,
                                            modifier = Modifier.width(50.dp)
                                        )
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            listOf(-1.0 to "-1", 1.0 to "+1", 3.0 to "+3", 5.0 to "+5").forEach { (delta, lbl) ->
                                                Surface(
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(7.dp))
                                                        .clickable {
                                                            val next = (curExtra + delta).coerceIn(0.0, 50.0)
                                                            extraUserCoupons = extraUserCoupons + (r.platform to next)
                                                        },
                                                    shape = RoundedCornerShape(7.dp),
                                                    color = WaimaiColors.SurfaceSubtle
                                                ) {
                                                    Text(
                                                        text = lbl,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = WaimaiColors.TextPrimary,
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                                    )
                                                }
                                            }
                                            Text(
                                                text = if (curExtra > 0.01) "-¥${formatMoney(curExtra)}" else "¥0",
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.Bold,
                                                color = if (curExtra > 0.01) WaimaiColors.DealGreenDark else WaimaiColors.TextTertiary,
                                                textAlign = TextAlign.End,
                                                modifier = Modifier.width(54.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 3. 逐品三平台价目对照表（一眼看懂哪道菜在哪个平台更便宜）
                    if (allItemIds.isNotEmpty()) {
                        val activePlats = adjustedResults.filter { it.status == "OK" }
                        if (activePlats.isNotEmpty()) {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp),
                                color = WaimaiColors.SurfaceCard,
                                border = BorderStroke(0.7.dp, WaimaiColors.BorderHairline)
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text("逐品单价对照表", style = MaterialTheme.typography.titleSmall, color = WaimaiColors.TextPrimary)
                                    // 表头
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(WaimaiColors.SurfaceSubtle)
                                            .padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "菜品",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = WaimaiColors.TextSecondary,
                                            modifier = Modifier.weight(1.6f)
                                        )
                                        activePlats.forEach { pr ->
                                            Text(
                                                text = PlatformBrands.of(pr.platform).cnName,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = PlatformBrands.of(pr.platform).onContainer,
                                                textAlign = TextAlign.End,
                                                modifier = Modifier.weight(0.75f)
                                            )
                                        }
                                    }

                                    allItemIds.forEachIndexed { idx, baseLine ->
                                        val rowPrices = activePlats.map { pr ->
                                            pr.itemLines.firstOrNull { it.unifiedId == baseLine.unifiedId }?.unitPrice
                                        }
                                        val minUnit = rowPrices.filterNotNull().minOrNull()
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 6.dp, vertical = 3.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "${baseLine.displayName} ×${baseLine.quantity}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = WaimaiColors.TextPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1.6f)
                                            )
                                            rowPrices.forEach { p ->
                                                val isLow = p != null && minUnit != null && rowPrices.count { it != null } >= 2 && (p - minUnit) < 0.01
                                                Text(
                                                    text = if (p != null) "¥${formatMoney(p)}" else "缺货",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = if (isLow) FontWeight.ExtraBold else FontWeight.Medium,
                                                    color = when {
                                                        p == null -> WaimaiColors.TextTertiary
                                                        isLow -> WaimaiColors.DealGreenDark
                                                        else -> WaimaiColors.TextPrimary
                                                    },
                                                    textAlign = TextAlign.End,
                                                    modifier = Modifier.weight(0.75f)
                                                )
                                            }
                                        }
                                        if (idx < allItemIds.lastIndex) {
                                            HorizontalDivider(color = WaimaiColors.BorderHairline, thickness = 0.5.dp)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 4. 各平台详细费用拆解卡
                    adjustedResults.forEach { res ->
                        PlatformBreakdownCard(
                            result = res,
                            isRecommended = res.platform == winner?.platform,
                            onGoClick = { onCopyAndGo(res) }
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                }

                // 底部主行动栏
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = WaimaiColors.SurfaceCard,
                    shadowElevation = 8.dp
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = onCopyOnly,
                            shape = RoundedCornerShape(13.dp),
                            border = BorderStroke(1.dp, WaimaiColors.BorderStrong),
                            contentPadding = PaddingValues(horizontal = 13.dp, vertical = 12.dp)
                        ) {
                            Icon(Icons.Rounded.ContentCopy, null, tint = WaimaiColors.TextPrimary, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(5.dp))
                            Text("复制清单", style = MaterialTheme.typography.labelLarge, color = WaimaiColors.TextPrimary)
                        }

                        Button(
                            enabled = winner != null,
                            onClick = { winner?.let(onCopyAndGo) },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(13.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.BrandOrange),
                            contentPadding = PaddingValues(vertical = 12.dp)
                        ) {
                            Icon(Icons.Rounded.OpenInNew, null, modifier = Modifier.size(17.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (winner != null) "复制并去${winner.platformName}下单" else "暂无可下单平台",
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlatformBreakdownCard(
    result: PlatformQuoteResult,
    isRecommended: Boolean,
    onGoClick: () -> Unit
) {
    val brand = PlatformBrands.of(result.platform)
    val b = result.breakdown
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = WaimaiColors.SurfaceCard,
        border = BorderStroke(
            width = if (isRecommended) 1.3.dp else 0.7.dp,
            color = if (isRecommended) WaimaiColors.DealGreen else WaimaiColors.BorderHairline
        )
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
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
                    PlatformPill(platformCode = result.platform, label = result.platformName)
                    if (isRecommended) {
                        Surface(shape = RoundedCornerShape(6.dp), color = WaimaiColors.DealGreenSoft) {
                            Text(
                                text = "最省推荐",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = WaimaiColors.DealGreenDark,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                if (b != null && result.status == "OK") {
                    Text(
                        text = "¥${formatMoney(b.finalPrice)}",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.ExtraBold,
                        color = if (isRecommended) WaimaiColors.DealGreenDark else WaimaiColors.TextPrimary
                    )
                } else {
                    Text(
                        text = "暂不可比",
                        style = MaterialTheme.typography.labelLarge,
                        color = WaimaiColors.TextTertiary
                    )
                }
            }

            if (b != null && result.status == "OK") {
                val netDeliv = (b.deliveryFee - b.deliveryDiscount).coerceAtLeast(0.0)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    CostRow("商品小计", "¥${formatMoney(b.goodsPrice)}")
                    CostRow("打包费", "¥${formatMoney(b.packageFee)}")
                    CostRow(
                        label = "配送费",
                        value = if (netDeliv <= 0.01) "免配送" else "¥${formatMoney(netDeliv)}",
                        highlightGreen = netDeliv <= 0.01
                    )
                    if (b.discountExcludedAmount > 0.01 && b.shopDiscount <= 0.01 && result.promoSummary.contains("不叠满减")) {
                        CostRow("店铺满减（特价品不计门槛）", "未达正价门槛")
                    }
                    if (b.shopDiscount > 0.01) {
                        CostRow("店铺满减", "-¥${formatMoney(b.shopDiscount)}", highlightGreen = true)
                    }
                    if (b.platformCouponDiscount > 0.01) {
                        CostRow(b.selectedCoupon?.title ?: "平台神券", "-¥${formatMoney(b.platformCouponDiscount)}", highlightGreen = true)
                    }
                    if (b.extraUserCouponDiscount > 0.01) {
                        CostRow("手头额外红包/神券", "-¥${formatMoney(b.extraUserCouponDiscount)}", highlightGreen = true)
                    }
                }

                if (b.belowMinOrderGap > 0.01) {
                    Surface(shape = RoundedCornerShape(8.dp), color = WaimaiColors.WarnAmberSoft) {
                        Text(
                            text = "差 ¥${formatMoney(b.belowMinOrderGap)} 达起送价（起送 ¥${formatMoney(b.minOrderPrice)}）",
                            style = MaterialTheme.typography.bodySmall,
                            color = WaimaiColors.WarnAmber,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 5.dp)
                        )
                    }
                }

                result.thresholdTip?.let { tip ->
                    Surface(shape = RoundedCornerShape(8.dp), color = WaimaiColors.DealGreenSoft) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(Icons.Rounded.LocalOffer, null, tint = WaimaiColors.DealGreenDark, modifier = Modifier.size(14.dp))
                            Text(
                                text = tip.description,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = WaimaiColors.DealGreenDark
                            )
                        }
                    }
                }

                if (result.missingItems.isNotEmpty()) {
                    Text(
                        text = "未匹配：${result.missingItems.joinToString("、")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = WaimaiColors.ErrorRed
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(
                        onClick = onGoClick,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("去${brand.cnName}核对下单", style = MaterialTheme.typography.labelLarge, color = brand.onContainer)
                        Spacer(modifier = Modifier.width(3.dp))
                        Icon(Icons.Rounded.OpenInNew, null, tint = brand.onContainer, modifier = Modifier.size(14.dp))
                    }
                }
            } else {
                Text(
                    text = result.errorMessage ?: "当前门店在该平台暂不可比",
                    style = MaterialTheme.typography.bodySmall,
                    color = WaimaiColors.TextSecondary
                )
            }
        }
    }
}

@Composable
private fun CostRow(
    label: String,
    value: String,
    highlightGreen: Boolean = false
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = WaimaiColors.TextSecondary)
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (highlightGreen) FontWeight.Bold else FontWeight.Medium,
            color = if (highlightGreen) WaimaiColors.DealGreenDark else WaimaiColors.TextPrimary
        )
    }
}

/**
 * 运行引擎与双模式防风控设置弹窗（模式 A 本地磁盘缓存 + 模式 B 官方 App 伴侣 + PC 加速）。
 */
@Composable
fun EngineSettingsDialog(
    initialUsePc: Boolean,
    initialPcUrl: String,
    activeTierLabel: String = "",
    diskCacheCount: Int = 0,
    companionEnabled: Boolean = false,
    companionShopCount: Int = 0,
    onOpenChannelCenter: () -> Unit = {},
    onClearDiskCache: () -> Unit = {},
    onEnableCompanionRoot: () -> Unit = {},
    onOpenCompanionSettings: () -> Unit = {},
    onClearCompanion: () -> Unit = {},
    onDismiss: () -> Unit,
    onSave: (Boolean, String) -> Unit
) {
    var usePc by remember { mutableStateOf(initialUsePc) }
    var pcUrl by remember { mutableStateOf(initialPcUrl) }
    var cacheCount by remember(diskCacheCount) { mutableStateOf(diskCacheCount) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(20.dp),
        containerColor = WaimaiColors.SurfaceCard,
        title = { Text("双模式引擎与防风控设置", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // v1.3.0 五档权限自动检测与通道中心入口
                if (activeTierLabel.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = WaimaiColors.DealGreenSoft,
                        border = BorderStroke(0.7.dp, WaimaiColors.DealGreenBorder)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text("五档采集通道（当前：$activeTierLabel）", style = MaterialTheme.typography.titleSmall, color = WaimaiColors.DealGreenDark)
                            Text(
                                text = "支持 LSPosed 旗舰直读、单 Root / 内置无线 ADB / Shizuku 后台虚拟屏与开机自恢复。",
                                style = MaterialTheme.typography.bodySmall,
                                color = WaimaiColors.TextSecondary
                            )
                            Button(
                                onClick = onOpenChannelCenter,
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.DealGreen),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("打开五档通道与无线调试配对", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }

                // 模式 A：30 分钟磁盘缓存
                Surface(shape = RoundedCornerShape(12.dp), color = WaimaiColors.BgCanvas) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("模式 A · 低频隐身 WebView 缓存", style = MaterialTheme.typography.titleSmall, color = WaimaiColors.TextPrimary)
                        Text(
                            text = "已开启 30 分钟本地持久化缓存与美团单分类懒加载，当前已缓存 $cacheCount 份结果（杀后台重开仍零请求秒读）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = WaimaiColors.TextSecondary
                        )
                        OutlinedButton(
                            onClick = {
                                onClearDiskCache()
                                cacheCount = 0
                            },
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text("清空 30 分钟本地缓存", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }

                // 模式 B：官方 App 抄价伴侣
                Surface(shape = RoundedCornerShape(12.dp), color = WaimaiColors.BgCanvas) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("模式 B · 官方 App 抄价伴侣", style = MaterialTheme.typography.titleSmall, color = WaimaiColors.TextPrimary)
                            Text(
                                text = if (companionEnabled) "运行中" else "未开启",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (companionEnabled) WaimaiColors.DealGreenDark else WaimaiColors.TextTertiary
                            )
                        }
                        Text(
                            text = "仅白名单监听美团/饿了么/京东官方 App（已收录 $companionShopCount 家门店），遇到 H5 验证码时切官方 App 滑看即 0 风控同步。",
                            style = MaterialTheme.typography.bodySmall,
                            color = WaimaiColors.TextSecondary
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!companionEnabled) {
                                Button(
                                    onClick = onEnableCompanionRoot,
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.DealGreen),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    Text("Root一键开", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            OutlinedButton(
                                onClick = onOpenCompanionSettings,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text("系统设置", style = MaterialTheme.typography.labelSmall)
                            }
                            if (companionShopCount > 0) {
                                OutlinedButton(
                                    onClick = onClearCompanion,
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    Text("清收录", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }

                // PC 引擎加速
                Surface(shape = RoundedCornerShape(12.dp), color = WaimaiColors.BgCanvas) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("启用局域网 PC 引擎加速", style = MaterialTheme.typography.titleSmall)
                        Switch(checked = usePc, onCheckedChange = { usePc = it })
                    }
                }
                if (usePc) {
                    OutlinedTextField(
                        value = pcUrl,
                        onValueChange = { pcUrl = it },
                        label = { Text("PC 服务地址") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(usePc, pcUrl.trim()) },
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.BrandOrange)
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = WaimaiColors.TextSecondary)
            }
        }
    )
}

/**
 * DeepSeek / OpenAI 兼容 AI 辅助对齐配置弹窗。
 */
@Composable
fun DeepSeekSettingsDialog(
    initialConfig: AiAlignConfig,
    onDismiss: () -> Unit,
    onTestConnection: suspend (AiAlignConfig) -> Result<String>,
    onSave: (AiAlignConfig) -> Unit
) {
    var enabledInput by remember { mutableStateOf(initialConfig.enabled) }
    var keyInput by remember { mutableStateOf(initialConfig.apiKey) }
    var baseUrlInput by remember { mutableStateOf(initialConfig.baseUrl) }
    var modelInput by remember { mutableStateOf(initialConfig.model) }
    var showKeyPlain by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testMsg by remember { mutableStateOf("") }
    var testOk by remember { mutableStateOf<Boolean?>(null) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(20.dp),
        containerColor = WaimaiColors.SurfaceCard,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)).background(WaimaiColors.AiIndigoSoft),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.AutoAwesome, null, tint = WaimaiColors.AiIndigo, modifier = Modifier.size(17.dp))
                }
                Text("DeepSeek AI 精准对齐", style = MaterialTheme.typography.titleLarge)
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "在后台静默精排跨平台杯型与菜品名，不阻塞菜单展示，且严防大/中杯混比。",
                    style = MaterialTheme.typography.bodySmall,
                    color = WaimaiColors.TextSecondary
                )
                Surface(shape = RoundedCornerShape(12.dp), color = WaimaiColors.BgCanvas) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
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
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        enabled = !testing && keyInput.isNotBlank(),
                        shape = RoundedCornerShape(10.dp),
                        onClick = {
                            scope.launch {
                                testing = true
                                testOk = null
                                testMsg = "正在测试连通..."
                                val draft = AiAlignConfig(enabledInput, keyInput.trim(), baseUrlInput.trim(), modelInput.trim())
                                onTestConnection(draft)
                                    .onSuccess { testOk = true; testMsg = it }
                                    .onFailure { testOk = false; testMsg = it.message ?: "连接失败" }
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
