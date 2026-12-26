package com.waimaihub.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBackIosNew
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.waimaihub.app.model.AggregatedShop
import com.waimaihub.app.model.PlatformStageStatus
import com.waimaihub.app.model.UnifiedMenuItem
import com.waimaihub.app.ui.components.CompactDishRow
import com.waimaihub.app.ui.components.FloatingCartDock
import com.waimaihub.app.ui.components.PlatformPill
import com.waimaihub.app.ui.components.SkeletonCard
import com.waimaihub.app.ui.components.StreamingStageRow
import com.waimaihub.app.ui.components.VerificationBanner
import com.waimaihub.app.ui.theme.PlatformBrands
import com.waimaihub.app.ui.theme.WaimaiColors
import kotlinx.coroutines.launch

/**
 * 店内选菜屏（v1.1 左窄分类栏 + 右菜品流 + 顶部流式进度微标 + 底部可展开悬浮购物车抽屉）。
 */
@Composable
fun ShopMenuScreen(
    shop: AggregatedShop,
    loadingMenu: Boolean,
    aiRefining: Boolean,
    aiReady: Boolean = false,
    menuStages: Map<String, PlatformStageStatus>,
    menuNotes: List<String>,
    menuItems: List<UnifiedMenuItem>,
    cartQty: Map<String, Int>,
    comparing: Boolean,
    incompleteMeituanTags: Map<String, String> = emptyMap(),
    loadingCategoryName: String? = null,
    onBack: () -> Unit,
    onForceRefresh: () -> Unit,
    onTriggerAiAlign: () -> Unit = {},
    onOpenPlatform: (String) -> Unit,
    onRelayOfficialApp: (String) -> Unit = {},
    onLoadMeituanCategory: (tagId: String, tagName: String) -> Unit = { _, _ -> },
    onAddCart: (String) -> Unit,
    onRemoveCart: (String) -> Unit,
    onClearCart: () -> Unit,
    onSearchMissingDish: (UnifiedMenuItem) -> Unit,
    onCompareQuote: () -> Unit
) {
    var dishFilter by remember(shop.groupId) { mutableStateOf("") }
    var selectedCategory by remember(shop.groupId) { mutableStateOf("全部") }
    var selectedSpec by remember(shop.groupId) { mutableStateOf("全部") }
    var onlyMultiPlatform by remember(shop.groupId) { mutableStateOf(false) }

    val dishListState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    // 计算可用杯型筛选标签
    val availableSpecs by remember(menuItems) {
        derivedStateOf {
            val counts = menuItems
                .map { it.specLabel }
                .filter { it.isNotBlank() }
                .groupingBy { it }
                .eachCount()
            listOf("全部") + counts.entries.sortedByDescending { it.value }.take(5).map { it.key }
        }
    }

    // 计算左侧分类列表（全部 + 有差价 + 真实业务分类 + 美团防风控待按需加载的分类）
    val categories by remember(menuItems, onlyMultiPlatform, selectedSpec, dishFilter, incompleteMeituanTags) {
        derivedStateOf {
            val baseFiltered = menuItems.filter { item ->
                val okMulti = !onlyMultiPlatform || item.availablePlatforms.size >= 2
                val okSpec = selectedSpec == "全部" || item.specLabel == selectedSpec
                val q = dishFilter.trim().lowercase()
                val okQuery = q.isBlank() || item.displayName.lowercase().contains(q) || item.category.lowercase().contains(q)
                okMulti && okSpec && okQuery
            }
            val diffCnt = baseFiltered.count { it.availablePlatforms.size >= 2 && (it.maxPrice - it.minPrice) >= 0.1 }
            val grouped = linkedMapOf<String, Int>()
            baseFiltered.forEach { itItem ->
                val c = itItem.category.ifBlank { "门店商品" }
                grouped[c] = (grouped[c] ?: 0) + 1
            }
            if (dishFilter.isBlank()) {
                incompleteMeituanTags.keys.forEach { tagName ->
                    if (!grouped.containsKey(tagName)) {
                        grouped[tagName] = 0
                    }
                }
            }
            buildList {
                add("全部" to baseFiltered.size)
                if (diffCnt > 0) add("有差价" to diffCnt)
                grouped.entries.forEach { (c, n) -> add(c to n) }
            }
        }
    }

    // 当前分类失效时自动回退到「全部」
    LaunchedEffect(categories) {
        if (categories.none { it.first == selectedCategory }) {
            selectedCategory = "全部"
        }
    }

    // 右侧最终展示的菜品流（轻量 derivedStateOf 避免不必要重组）
    val displayedDishes by remember(menuItems, selectedCategory, selectedSpec, onlyMultiPlatform, dishFilter) {
        derivedStateOf {
            val q = dishFilter.trim().lowercase()
            menuItems.filter { item ->
                val okMulti = !onlyMultiPlatform || item.availablePlatforms.size >= 2
                val okSpec = selectedSpec == "全部" || item.specLabel == selectedSpec
                val okQuery = q.isBlank() || item.displayName.lowercase().contains(q) || item.category.lowercase().contains(q)
                val okCat = when (selectedCategory) {
                    "全部" -> true
                    "有差价" -> item.availablePlatforms.size >= 2 && (item.maxPrice - item.minPrice) >= 0.1
                    else -> item.category.ifBlank { "门店商品" } == selectedCategory
                }
                okMulti && okSpec && okQuery && okCat
            }
        }
    }

    // 底部购物车已选列表
    val selectedCartPairs by remember(menuItems, cartQty) {
        derivedStateOf {
            val byId = menuItems.associateBy { it.unifiedId }
            cartQty.entries
                .filter { it.value > 0 }
                .mapNotNull { (id, qty) -> byId[id]?.let { it to qty } }
        }
    }

    // 提炼需验证/登录的单条最关键提醒（严格排除「低风控」「0风控」等正向提示，绝不误弹报错横幅）
    val verifyActionNote = remember(menuNotes) {
        menuNotes.firstOrNull { n ->
            val isPositive = n.contains("低风控") || n.contains("0风控") || n.contains("零风控") || n.contains("防风控")
            !isPositive && (
                n.contains("滑块验证") || n.contains("尚未登录") || n.contains("需要安全") ||
                    n.contains("触发安全") || n.contains("触发限流") || n.contains("601") || n.contains("冷却")
                )
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WaimaiColors.BgCanvas)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // 顶部白底导航与筛选栏
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = WaimaiColors.BgHeader,
                shadowElevation = 1.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    // 导航头
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 4.dp, end = 8.dp, top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = onBack) {
                            Icon(
                                imageVector = Icons.Rounded.ArrowBackIosNew,
                                contentDescription = "返回",
                                tint = WaimaiColors.TextPrimary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = shop.displayName,
                                style = MaterialTheme.typography.titleMedium,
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
                                        PlatformPill(
                                            platformCode = code,
                                            label = PlatformBrands.of(code).cnName,
                                            onClick = { onOpenPlatform(code) }
                                        )
                                    }
                                }
                                if (aiRefining) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Icon(Icons.Rounded.AutoAwesome, null, tint = WaimaiColors.AiIndigo, modifier = Modifier.size(12.dp))
                                        Text("AI精排中", style = MaterialTheme.typography.labelSmall, color = WaimaiColors.AiIndigo)
                                    }
                                }
                            }
                        }
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(enabled = !aiRefining && !loadingMenu, onClick = onTriggerAiAlign),
                            shape = RoundedCornerShape(10.dp),
                            color = if (aiReady) WaimaiColors.AiIndigoSoft else WaimaiColors.SurfaceSubtle
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.AutoAwesome,
                                    contentDescription = "AI对齐",
                                    tint = if (aiReady) WaimaiColors.AiIndigo else WaimaiColors.TextSecondary,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = when {
                                        aiRefining -> "对齐中"
                                        aiReady -> "AI对齐"
                                        else -> "配AI"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (aiReady) WaimaiColors.AiIndigo else WaimaiColors.TextSecondary
                                )
                            }
                        }
                        IconButton(onClick = onForceRefresh, enabled = !loadingMenu) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "刷新菜单",
                                tint = if (loadingMenu) WaimaiColors.TextTertiary else WaimaiColors.TextPrimary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    // 店内搜菜框 + 紧凑过滤胶囊
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(11.dp),
                            color = WaimaiColors.BgCanvas,
                            border = BorderStroke(0.7.dp, WaimaiColors.BorderHairline)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(Icons.Rounded.Search, null, tint = WaimaiColors.TextTertiary, modifier = Modifier.size(16.dp))
                                Box(modifier = Modifier.weight(1f)) {
                                    if (dishFilter.isEmpty()) {
                                        Text("搜店内菜品或杯型", style = MaterialTheme.typography.bodySmall, color = WaimaiColors.TextTertiary)
                                    }
                                    BasicTextField(
                                        value = dishFilter,
                                        onValueChange = { dishFilter = it },
                                        singleLine = true,
                                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = WaimaiColors.TextPrimary),
                                        cursorBrush = SolidColor(WaimaiColors.BrandOrange),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                if (dishFilter.isNotEmpty()) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "清除",
                                        tint = WaimaiColors.TextTertiary,
                                        modifier = Modifier.size(15.dp).clickable { dishFilter = "" }
                                    )
                                }
                            }
                        }

                        // 「只看多端同款」切换胶囊
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(11.dp))
                                .clickable { onlyMultiPlatform = !onlyMultiPlatform },
                            shape = RoundedCornerShape(11.dp),
                            color = if (onlyMultiPlatform) WaimaiColors.DealGreenSoft else WaimaiColors.SurfaceSubtle,
                            border = BorderStroke(
                                0.8.dp,
                                if (onlyMultiPlatform) WaimaiColors.DealGreenBorder else Color.Transparent
                            )
                        ) {
                            Text(
                                text = "同款可比",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (onlyMultiPlatform) WaimaiColors.DealGreenDark else WaimaiColors.TextSecondary,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                            )
                        }
                    }

                    // 杯型快捷筛选（存在多个杯型时出现）
                    if (availableSpecs.size > 1) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            availableSpecs.forEach { spec ->
                                val active = selectedSpec == spec
                                Surface(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(99.dp))
                                        .clickable { selectedSpec = spec },
                                    shape = RoundedCornerShape(99.dp),
                                    color = if (active) WaimaiColors.BrandOrangeSoft else WaimaiColors.SurfaceSubtle,
                                    border = BorderStroke(
                                        0.8.dp,
                                        if (active) WaimaiColors.BrandOrange else Color.Transparent
                                    )
                                ) {
                                    Text(
                                        text = if (spec == "全部") "全部规格" else spec,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                        color = if (active) WaimaiColors.BrandOrangeDark else WaimaiColors.TextSecondary,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }

                    // 三平台流式拉取状态微标
                    if (menuStages.isNotEmpty()) {
                        StreamingStageRow(
                            stages = menuStages,
                            modifier = Modifier.padding(horizontal = 12.dp)
                        )
                    }
                }
            }

            // 如有验证/登录阻断，仅展示一条紧凑高响应直达横幅
            if (!verifyActionNote.isNullOrBlank()) {
                val targetPlat = when {
                    verifyActionNote.contains("美团") -> "meituan"
                    verifyActionNote.contains("饿了么") -> "eleme"
                    else -> "jd"
                }
                val brand = PlatformBrands.of(targetPlat)
                val isLogin = verifyActionNote.contains("登录")
                VerificationBanner(
                    title = "${brand.cnName}菜单待补齐",
                    subtitle = verifyActionNote,
                    actionLabel = if (isLogin) "去${brand.cnName}登录" else "去${brand.cnName}验证",
                    onAction = { onOpenPlatform(targetPlat) },
                    secondaryActionLabel = "官方App抄价",
                    onSecondaryAction = { onRelayOfficialApp(targetPlat) },
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }

            // 主体区：左窄分类导航栏（84dp） + 右侧高密度菜品流
            if (loadingMenu && menuItems.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    repeat(5) { SkeletonCard() }
                }
            } else {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    // 左侧分类导航条
                    LazyColumn(
                        modifier = Modifier
                            .width(86.dp)
                            .fillMaxHeight()
                            .background(WaimaiColors.RailBg),
                        contentPadding = PaddingValues(top = 6.dp, bottom = 110.dp)
                    ) {
                        items(categories, key = { it.first }) { (catName, cnt) ->
                            val active = catName == selectedCategory
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(if (active) WaimaiColors.BgCanvas else Color.Transparent)
                                    .clickable {
                                        selectedCategory = catName
                                        scope.launch { dishListState.animateScrollToItem(0) }
                                        val lazyId = incompleteMeituanTags[catName]
                                        if (lazyId != null && cnt == 0 && loadingCategoryName == null) {
                                            onLoadMeituanCategory(lazyId, catName)
                                        }
                                    }
                                    .padding(vertical = 12.dp, horizontal = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(3.dp)
                                        .height(if (active) 18.dp else 0.dp)
                                        .clip(CircleShape)
                                        .background(if (catName == "有差价") WaimaiColors.DealGreen else WaimaiColors.BrandOrange)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = catName,
                                        fontSize = 11.5.sp,
                                        lineHeight = 14.5.sp,
                                        fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                        color = when {
                                            catName == "有差价" && active -> WaimaiColors.DealGreenDark
                                            active -> WaimaiColors.TextPrimary
                                            else -> WaimaiColors.TextSecondary
                                        },
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val isLazyTag = incompleteMeituanTags.containsKey(catName)
                                    Text(
                                        text = if (isLazyTag && cnt == 0) "按需加载" else if (isLazyTag) "$cnt · 可补" else "$cnt",
                                        fontSize = 9.5.sp,
                                        color = if (isLazyTag) WaimaiColors.BrandOrange else WaimaiColors.TextTertiary
                                    )
                                }
                            }
                        }
                    }

                    // 右侧菜品流
                    LazyColumn(
                        state = dishListState,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .background(WaimaiColors.BgCanvas),
                        contentPadding = PaddingValues(start = 8.dp, end = 10.dp, top = 8.dp, bottom = 112.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val pendingTagId = incompleteMeituanTags[selectedCategory]
                        if (pendingTagId != null) {
                            item(key = "lazy_mt_cat_$pendingTagId") {
                                val isLoadingThis = loadingCategoryName == selectedCategory
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable(enabled = !isLoadingThis) {
                                            onLoadMeituanCategory(pendingTagId, selectedCategory)
                                        },
                                    shape = RoundedCornerShape(12.dp),
                                    color = WaimaiColors.BrandOrangeSoft,
                                    border = BorderStroke(0.8.dp, WaimaiColors.BrandOrangeBorder)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = if (isLoadingThis) "正在按需拉取美团「$selectedCategory」..." else "美团「$selectedCategory」防风控未预拉，点此加载（仅1次请求）",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Medium,
                                            color = WaimaiColors.BrandOrangeDark,
                                            modifier = Modifier.weight(1f)
                                        )
                                        if (!isLoadingThis) {
                                            Text(
                                                text = "加载",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.Bold,
                                                color = WaimaiColors.BrandOrange
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (displayedDishes.isEmpty()) {
                            item(key = "empty_dishes") {
                                Surface(
                                    modifier = Modifier.fillMaxWidth().padding(top = 24.dp),
                                    shape = RoundedCornerShape(14.dp),
                                    color = WaimaiColors.SurfaceCard,
                                    border = BorderStroke(0.7.dp, WaimaiColors.BorderHairline)
                                ) {
                                    Column(
                                        modifier = Modifier.padding(18.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text("当前筛选下暂无菜品", style = MaterialTheme.typography.titleSmall, color = WaimaiColors.TextPrimary)
                                        Text("可切换左侧「全部」分类或取消筛选查看全部菜品", style = MaterialTheme.typography.bodySmall, color = WaimaiColors.TextSecondary)
                                    }
                                }
                            }
                        } else {
                            items(
                                items = displayedDishes,
                                key = { it.unifiedId }
                            ) { item ->
                                val qty = cartQty[item.unifiedId] ?: 0
                                CompactDishRow(
                                    item = item,
                                    quantity = qty,
                                    onAdd = { onAddCart(item.unifiedId) },
                                    onRemove = { onRemoveCart(item.unifiedId) },
                                    onSearchMissing = if (item.missingPlatforms.isNotEmpty()) {
                                        { onSearchMissingDish(item) }
                                    } else null
                                )
                            }
                        }
                    }
                }
            }
        }

        // 底部常驻深墨色悬浮购物车栏 + 可展开明细抽屉
        FloatingCartDock(
            selectedItems = selectedCartPairs,
            comparing = comparing,
            onAdd = onAddCart,
            onRemove = onRemoveCart,
            onClearAll = onClearCart,
            onCompareClick = onCompareQuote,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }
}
