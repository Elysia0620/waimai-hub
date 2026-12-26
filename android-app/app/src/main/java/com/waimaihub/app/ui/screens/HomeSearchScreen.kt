package com.waimaihub.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.waimaihub.app.model.AggregatedShop
import com.waimaihub.app.model.AiAlignConfig
import com.waimaihub.app.model.PlatformAuthState
import com.waimaihub.app.model.PlatformStageStatus
import com.waimaihub.app.model.ShopSearchResponse
import com.waimaihub.app.privileged.ChannelCapabilities
import com.waimaihub.app.ui.components.CompanionStatusCard
import com.waimaihub.app.ui.components.EmptyGuideCard
import com.waimaihub.app.ui.components.PlatformAuthBar
import com.waimaihub.app.ui.components.ShopCard
import com.waimaihub.app.ui.components.SkeletonCard
import com.waimaihub.app.ui.components.StreamingStageRow
import com.waimaihub.app.ui.components.VerificationBanner
import com.waimaihub.app.ui.theme.PlatformBrands
import com.waimaihub.app.ui.theme.WaimaiColors

private val HotSearchBrands = listOf("古茗", "霸王茶姬", "瑞幸咖啡", "肯德基", "麦当劳", "蜜雪冰城", "喜茶", "星巴克")

/**
 * 首页搜店屏（轻盈白底 + 实时三平台账号健康条 + 流式进度徽章 + 带门店图的聚合卡片）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeSearchScreen(
    locationName: String,
    locating: Boolean,
    aiConfig: AiAlignConfig,
    channelCaps: ChannelCapabilities,
    authStates: Map<String, PlatformAuthState>,
    enabledPlatforms: Set<String>,
    companionEnabled: Boolean,
    companionShops: List<AggregatedShop>,
    keyword: String,
    searching: Boolean,
    searchStages: Map<String, PlatformStageStatus>,
    searchResp: ShopSearchResponse?,
    searchHistory: List<String>,
    onKeywordChange: (String) -> Unit,
    onSearch: (String) -> Unit,
    onForceSearch: (String) -> Unit = onSearch,
    onRefreshLocation: () -> Unit,
    onOpenChannelCenter: () -> Unit,
    onOpenAiSettings: () -> Unit,
    onOpenEngineSettings: () -> Unit,
    onOpenPlatform: (String) -> Unit,
    onTogglePlatform: (String) -> Unit,
    onEnableCompanionRoot: () -> Unit,
    onOpenCompanionSettings: () -> Unit,
    onClearCompanion: () -> Unit,
    onRelayOfficialApp: (String) -> Unit,
    onClearHistory: () -> Unit,
    onSelectShop: (AggregatedShop) -> Unit,
    onAdjustBranch: (AggregatedShop) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(WaimaiColors.BgCanvas)
    ) {
        // 顶部轻盈白底操作区
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = WaimaiColors.BgHeader,
            shadowElevation = 1.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // 第一行：品牌标题/定位胶囊 + AI与引擎设置
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onRefreshLocation)
                            .padding(vertical = 3.dp, horizontal = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(WaimaiColors.BrandOrangeSoft),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (locating) Icons.Rounded.MyLocation else Icons.Rounded.LocationOn,
                                contentDescription = "定位",
                                tint = WaimaiColors.BrandOrange,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "外卖比价",
                                style = MaterialTheme.typography.titleMedium,
                                color = WaimaiColors.TextPrimary
                            )
                            Text(
                                text = if (locating) "正在定位附近门店..." else locationName,
                                style = MaterialTheme.typography.bodySmall,
                                color = WaimaiColors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val tierElevated = channelCaps.effectiveTier.level >= 1
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(onClick = onOpenChannelCenter),
                            shape = RoundedCornerShape(10.dp),
                            color = if (tierElevated) WaimaiColors.DealGreenSoft else WaimaiColors.SurfaceSubtle,
                            border = if (tierElevated) BorderStroke(0.6.dp, WaimaiColors.DealGreenBorder) else null
                        ) {
                            Text(
                                text = channelCaps.effectiveTier.shortBadge,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = if (tierElevated) WaimaiColors.DealGreenDark else WaimaiColors.TextSecondary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                            )
                        }

                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(onClick = onOpenAiSettings),
                            shape = RoundedCornerShape(10.dp),
                            color = if (aiConfig.isReady) WaimaiColors.AiIndigoSoft else WaimaiColors.SurfaceSubtle
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.AutoAwesome,
                                    contentDescription = "AI配置",
                                    tint = if (aiConfig.isReady) WaimaiColors.AiIndigo else WaimaiColors.TextSecondary,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = if (aiConfig.isReady) "AI已开" else "AI对齐",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (aiConfig.isReady) WaimaiColors.AiIndigo else WaimaiColors.TextSecondary
                                )
                            }
                        }

                        Surface(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(onClick = onOpenEngineSettings),
                            shape = RoundedCornerShape(10.dp),
                            color = WaimaiColors.SurfaceSubtle
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.Tune,
                                    contentDescription = "设置",
                                    tint = WaimaiColors.TextSecondary,
                                    modifier = Modifier.size(17.dp)
                                )
                            }
                        }
                    }
                }

                // 第二行：圆角搜索框 + 主 CTA
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = WaimaiColors.BgCanvas,
                    border = BorderStroke(1.dp, WaimaiColors.BorderHairline)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 5.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = null,
                            tint = WaimaiColors.TextTertiary,
                            modifier = Modifier.size(19.dp)
                        )
                        Box(modifier = Modifier.weight(1f)) {
                            if (keyword.isEmpty()) {
                                Text(
                                    text = "输入想点的店名，三平台同店比价",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = WaimaiColors.TextTertiary
                                )
                            }
                            BasicTextField(
                                value = keyword,
                                onValueChange = onKeywordChange,
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyLarge.copy(color = WaimaiColors.TextPrimary),
                                cursorBrush = SolidColor(WaimaiColors.BrandOrange),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = {
                                    if (keyword.isNotBlank()) onSearch(keyword)
                                }),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        if (keyword.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .clip(CircleShape)
                                    .clickable { onKeywordChange("") },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "清空",
                                    tint = WaimaiColors.TextTertiary,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                        Button(
                            enabled = keyword.isNotBlank() && !searching,
                            onClick = { onSearch(keyword) },
                            shape = RoundedCornerShape(11.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.BrandOrange),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = if (searching) "搜店中" else "比价",
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }

                // 第三行：三平台账号健康状态 + 独立开关胶囊条
                PlatformAuthBar(
                    authStates = authStates,
                    enabledPlatforms = enabledPlatforms,
                    onOpenPlatform = onOpenPlatform,
                    onTogglePlatform = onTogglePlatform
                )
            }
        }

        // 主体滚动区
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // 流式采集进度条（搜店中或刚搜完展示）
            if (searchStages.isNotEmpty()) {
                item(key = "stream_stages") {
                    StreamingStageRow(stages = searchStages)
                }
            }

            // 需要验证或未登录的单平台快捷处理条（若该平台已成功返回真实门店，不再展示干扰性的切址提示条）
            val hints = searchResp?.platformHints.orEmpty()
            val candsMap = searchResp?.platformCandidates.orEmpty()
            val actionableHints = hints.entries.filter { (plat, msg) ->
                val hasShops = !candsMap[plat].isNullOrEmpty()
                val hardBlock = msg.contains("验证") || msg.contains("滑块") || msg.contains("尚未登录") || msg.contains("去登录") || msg.contains("风控") || msg.contains("冷却")
                hardBlock || (!hasShops && msg.contains("切址"))
            }
            if (actionableHints.isNotEmpty()) {
                items(actionableHints, key = { "hint_${it.key}" }) { (plat, msg) ->
                    val brand = PlatformBrands.of(plat)
                    val isLogin = msg.contains("尚未登录") || msg.contains("去登录")
                    val btnLabel = if (isLogin) "去${brand.cnName}登录" else "去${brand.cnName}验证"
                    VerificationBanner(
                        title = "${brand.cnName}需要处理",
                        subtitle = msg,
                        actionLabel = btnLabel,
                        onAction = { onOpenPlatform(plat) },
                        secondaryActionLabel = "官方App抄价",
                        onSecondaryAction = { onRelayOfficialApp(plat) }
                    )
                }
            }

            // 模式 B 官方 App 定向伴侣卡片（首页空态始终展示；有已收录门店时随时置顶可见）
            if (companionShops.isNotEmpty() || (searchResp == null && !searching)) {
                item(key = "companion_card") {
                    CompanionStatusCard(
                        serviceEnabled = companionEnabled,
                        companionShops = companionShops,
                        onEnableViaRoot = onEnableCompanionRoot,
                        onOpenSettings = onOpenCompanionSettings,
                        onSelectShop = onSelectShop,
                        onClearAll = onClearCompanion
                    )
                }
            }

            // 尚未搜过时：展示历史记录 + 热门品牌 + 极简引导卡
            if (searchResp == null && !searching) {
                if (searchHistory.isNotEmpty()) {
                    item(key = "history_section") {
                        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(Icons.Rounded.History, null, tint = WaimaiColors.TextTertiary, modifier = Modifier.size(15.dp))
                                    Text("最近搜过", style = MaterialTheme.typography.titleSmall, color = WaimaiColors.TextSecondary)
                                }
                                Text(
                                    text = "清空",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = WaimaiColors.TextTertiary,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable(onClick = onClearHistory)
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                                verticalArrangement = Arrangement.spacedBy(7.dp)
                            ) {
                                searchHistory.take(8).forEach { h ->
                                    Surface(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(99.dp))
                                            .clickable {
                                                onKeywordChange(h)
                                                onSearch(h)
                                            },
                                        shape = RoundedCornerShape(99.dp),
                                        color = WaimaiColors.SurfaceCard,
                                        border = BorderStroke(0.7.dp, WaimaiColors.BorderHairline)
                                    ) {
                                        Text(
                                            text = h,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = WaimaiColors.TextPrimary,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "hot_brands") {
                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text("热门连锁一键搜", style = MaterialTheme.typography.titleSmall, color = WaimaiColors.TextSecondary)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                            verticalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            HotSearchBrands.forEach { b ->
                                Surface(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(99.dp))
                                        .clickable {
                                            onKeywordChange(b)
                                            onSearch(b)
                                        },
                                    shape = RoundedCornerShape(99.dp),
                                    color = WaimaiColors.SurfaceCard,
                                    border = BorderStroke(0.7.dp, WaimaiColors.BorderHairline)
                                ) {
                                    Text(
                                        text = b,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = WaimaiColors.TextPrimary,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                item(key = "guide_card") {
                    EmptyGuideCard(
                        onPickHot = {
                            onKeywordChange(it)
                            onSearch(it)
                        }
                    )
                }
            }

            // 流式搜店中且暂无首家结果时：展示轻盈骨架屏
            if (searching && searchResp?.shops.isNullOrEmpty()) {
                items(3, key = { "skel_$it" }) {
                    SkeletonCard()
                }
            }

            // 门店结果列表
            val shops = searchResp?.shops.orEmpty()
            if (shops.isNotEmpty()) {
                item(key = "result_header") {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val multiCnt = shops.count { it.matchedCount >= 2 }
                        Text(
                            text = "找到 ${shops.size} 家门店" + if (multiCnt > 0) "（${multiCnt} 家多端同店）" else "",
                            style = MaterialTheme.typography.titleSmall,
                            color = WaimaiColors.TextPrimary
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = if (searching) "其余平台补齐中..." else "${searchResp?.elapsedMs ?: 0}ms",
                                style = MaterialTheme.typography.labelSmall,
                                color = WaimaiColors.TextTertiary
                            )
                            if (!searching && keyword.isNotBlank()) {
                                Surface(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { onForceSearch(keyword) },
                                    shape = RoundedCornerShape(8.dp),
                                    color = WaimaiColors.SurfaceSubtle
                                ) {
                                    Text(
                                        text = "重搜",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = WaimaiColors.BrandOrange,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                val hasMultipleCandidates = (searchResp?.platformCandidates?.values?.count { it.isNotEmpty() } ?: 0) >= 2
                items(shops, key = { it.groupId }) { shop ->
                    ShopCard(
                        shop = shop,
                        canAdjustBinding = hasMultipleCandidates,
                        onAdjustBinding = { onAdjustBranch(shop) },
                        onClick = { onSelectShop(shop) }
                    )
                }
            } else if (!searching && searchResp != null) {
                item(key = "no_shop_found") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = WaimaiColors.SurfaceCard,
                        border = BorderStroke(0.8.dp, WaimaiColors.BorderHairline)
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("暂未找到「$keyword」附近门店", style = MaterialTheme.typography.titleMedium, color = WaimaiColors.TextPrimary)
                            Text(
                                text = "请检查上方三平台登录/验证状态，或换一个更简短的品牌关键词重试。",
                                style = MaterialTheme.typography.bodySmall,
                                color = WaimaiColors.TextSecondary
                            )
                        }
                    }
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.navigationBarsPadding().height(8.dp))
            }
        }
    }
}
