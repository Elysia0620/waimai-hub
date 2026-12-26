package com.waimaihub.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.waimaihub.app.deeplink.AppLauncher
import com.waimaihub.app.engine.DeepSeekAligner
import com.waimaihub.app.engine.HybridEngineRouter
import com.waimaihub.app.engine.LocalWebViewEngine
import com.waimaihub.app.engine.RemotePcEngine
import com.waimaihub.app.model.*
import com.waimaihub.app.ui.components.*
import com.waimaihub.app.ui.theme.PlatformBrands
import com.waimaihub.app.ui.theme.WaimaiColors
import com.waimaihub.app.ui.theme.WaimaiHubTheme
import com.waimaihub.app.webview.OffscreenWebViewPool
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private lateinit var webViewPool: OffscreenWebViewPool

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        webViewPool = OffscreenWebViewPool(this)
        setContent {
            WaimaiHubTheme {
                WaimaiHubScreen(webViewPool)
            }
        }
    }

    override fun onDestroy() {
        webViewPool.destroyAll()
        super.onDestroy()
    }
}

private val HOT_KEYWORDS = listOf("古茗", "瑞幸咖啡", "霸王茶姬", "蜜雪冰城", "麦当劳", "肯德基")

@SuppressLint("MissingPermission")
private fun readDeviceLocation(context: Context): GeoLocation? {
    val fineGranted = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED
    val coarseGranted = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.ACCESS_COARSE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED
    if (!fineGranted && !coarseGranted) return null
    val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
    val providers = listOf(
        LocationManager.GPS_PROVIDER,
        LocationManager.NETWORK_PROVIDER,
        LocationManager.PASSIVE_PROVIDER
    )
    val best = providers
        .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
        .maxByOrNull { it.time }
        ?: return null
    if (best.latitude == 0.0 && best.longitude == 0.0) return null
    return GeoLocation(lat = best.latitude, lng = best.longitude, address = "当前定位")
}

@SuppressLint("MissingPermission")
private fun requestFreshDeviceLocation(context: Context, onResult: (GeoLocation) -> Unit) {
    val fineGranted = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED
    val coarseGranted = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.ACCESS_COARSE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED
    if (!fineGranted && !coarseGranted) return
    val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val provider = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                runCatching { lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }.getOrDefault(false) -> LocationManager.FUSED_PROVIDER
            runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false) -> LocationManager.NETWORK_PROVIDER
            else -> LocationManager.GPS_PROVIDER
        }
        runCatching {
            lm.getCurrentLocation(provider, null, ContextCompat.getMainExecutor(context)) { loc ->
                if (loc != null && (loc.latitude != 0.0 || loc.longitude != 0.0)) {
                    onResult(GeoLocation(lat = loc.latitude, lng = loc.longitude, address = "当前定位"))
                }
            }
        }
    }
}

@Composable
fun WaimaiHubScreen(webViewPool: OffscreenWebViewPool) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()

    val enginePrefs = remember { context.applicationContext.getSharedPreferences("waimaihub_engine_prefs", Context.MODE_PRIVATE) }
    val savedLat = remember { enginePrefs.getString("last_lat", null)?.toDoubleOrNull() }
    val savedLng = remember { enginePrefs.getString("last_lng", null)?.toDoubleOrNull() }
    val persistLocation: (GeoLocation) -> Unit = { loc ->
        enginePrefs.edit()
            .putString("last_lat", loc.lat.toString())
            .putString("last_lng", loc.lng.toString())
            .apply()
    }

    var currentLocation by remember {
        mutableStateOf(
            readDeviceLocation(context)
                ?: if (savedLat != null && savedLng != null) GeoLocation(savedLat, savedLng, "上次定位") else GeoLocation()
        )
    }
    val applyNewLocation: (GeoLocation) -> Unit = { loc ->
        currentLocation = loc
        persistLocation(loc)
        webViewPool.updateLocation(loc.lat, loc.lng)
    }
    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.any { it }) {
            val immediate = readDeviceLocation(context)
            if (immediate != null) {
                applyNewLocation(immediate)
            } else {
                requestFreshDeviceLocation(context, applyNewLocation)
            }
        }
    }
    LaunchedEffect(Unit) {
        val detected = readDeviceLocation(context)
        if (detected != null) {
            applyNewLocation(detected)
        } else {
            webViewPool.updateLocation(currentLocation.lat, currentLocation.lng)
            val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (hasPerm) {
                requestFreshDeviceLocation(context, applyNewLocation)
            } else {
                locationPermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            }
        }
    }

    val deepSeekAligner = remember { DeepSeekAligner(context) }
    var aiConfig by remember { mutableStateOf(deepSeekAligner.loadConfig()) }
    var showAiDialog by remember { mutableStateOf(false) }
    var showEngineDialog by remember { mutableStateOf(false) }

    var preferLocal by remember { mutableStateOf(enginePrefs.getBoolean("prefer_local", true)) }
    var pcUrl by remember { mutableStateOf(enginePrefs.getString("pc_url", "http://127.0.0.1:3721") ?: "http://127.0.0.1:3721") }
    var engineBadge by remember { mutableStateOf("手机本机实采") }

    var keyword by remember { mutableStateOf("古茗") }
    var extraDishQuery by remember { mutableStateOf("") }
    var showExtraDishBar by remember { mutableStateOf(false) }
    var expandMenuNotes by remember { mutableStateOf(false) }
    var specFilter by remember { mutableStateOf("全部") }
    var catFilter by remember { mutableStateOf("全部") }
    var menuKeyword by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    var shops by remember { mutableStateOf<List<AggregatedShop>>(emptyList()) }
    var lastSearchResp by remember { mutableStateOf<ShopSearchResponse?>(null) }
    var searchPlatformCandidates by remember { mutableStateOf<Map<String, List<PlatformShopCandidate>>>(emptyMap()) }
    var bindingShop by remember { mutableStateOf<AggregatedShop?>(null) }
    var searchHints by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var searchErrors by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var selectedShop by remember { mutableStateOf<AggregatedShop?>(null) }
    var menuItems by remember { mutableStateOf<List<UnifiedMenuItem>>(emptyList()) }
    var menuNotes by remember { mutableStateOf<List<String>>(emptyList()) }
    var cartQty by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var quoteResp by remember { mutableStateOf<CompareQuoteResponse?>(null) }
    var showQuoteOverlay by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf("") }
    var activeWebViewPlatform by remember { mutableStateOf<String?>(null) }
    var overlayOpenedAtMs by remember { mutableStateOf(0L) }
    var overlayWasBlockedOnOpen by remember { mutableStateOf(false) }
    var overlayResolvedBanner by remember { mutableStateOf(false) }

    // 重对齐菜单后按平台 skuId 无缝保留原购物车，不再清空已加购商品
    val remapCartQty: (List<UnifiedMenuItem>, List<UnifiedMenuItem>, Map<String, Int>) -> Map<String, Int> =
        { oldItems, newItems, oldCart ->
            if (oldCart.isEmpty()) emptyMap() else {
                val newCart = LinkedHashMap<String, Int>()
                oldCart.forEach { (oldUid, q) ->
                    if (q <= 0) return@forEach
                    val oldDish = oldItems.find { it.unifiedId == oldUid } ?: return@forEach
                    val oldSkuKeys = oldDish.platformDishes.map { (p, d) -> "$p:${d.skuId}" }.toSet()
                    val matched = newItems.firstOrNull { cand ->
                        cand.platformDishes.any { (p, d) -> "$p:${d.skuId}" in oldSkuKeys }
                    } ?: newItems.firstOrNull { cand ->
                        cand.normalizedName == oldDish.normalizedName && cand.specLabel == oldDish.specLabel
                    }
                    if (matched != null) {
                        newCart[matched.unifiedId] = (newCart[matched.unifiedId] ?: 0) + q
                    }
                }
                newCart
            }
        }

    // 打开平台前台浮层：优先保持当前验证/登录页；若 API 返回了独立滑块链接则直接跳转该验证页
    val openPlatformDialog: (String) -> Unit = { p ->
        scope.launch {
            val isBlocked = runCatching { webViewPool.isBlockedPage(p) }.getOrDefault(false)
            val pendingVerify = webViewPool.getPendingVerifyUrl(p)
            val cur = runCatching { webViewPool.getCurrentUrl(p) }.getOrDefault("")
            overlayOpenedAtMs = System.currentTimeMillis()
            overlayWasBlockedOnOpen = isBlocked || !pendingVerify.isNullOrBlank()
            overlayResolvedBanner = false
            activeWebViewPlatform = p
            if (isBlocked) {
                // 保留当前登录/安全验证页，让用户直接完成操作
            } else if (!pendingVerify.isNullOrBlank()) {
                webViewPool.navigate(p, pendingVerify)
            } else if (cur.isBlank() || cur == "about:blank") {
                webViewPool.navigate(p, OffscreenWebViewPool.HOME_URLS[p] ?: "about:blank")
            } else {
                // 已加载过有效页面则直接展示，避免无谓重刷首页消耗风控配额
            }
        }
    }

    val pcEngine = remember { RemotePcEngine(baseUrlProvider = { pcUrl }) }
    val localEngine = remember { LocalWebViewEngine(webViewPool, deepSeekAligner) }
    val router = remember { HybridEngineRouter(pcEngine, localEngine) }

    LaunchedEffect(preferLocal, pcUrl) {
        router.preferLocal = preferLocal
        engineBadge = router.activeEngine().engineLabel
    }

    // 触发搜店动作
    val triggerSearch: (String) -> Unit = { queryText ->
        val trimmed = queryText.trim()
        if (trimmed.isNotBlank() && !busy) {
            keyword = trimmed
            focusManager.clearFocus()
            scope.launch {
                busy = true
                statusMsg = "正在三平台并发实采「$trimmed」..."
                selectedShop = null
                menuItems = emptyList()
                menuNotes = emptyList()
                cartQty = emptyMap()
                quoteResp = null
                showQuoteOverlay = false
                specFilter = "全部"
                catFilter = "全部"
                menuKeyword = ""
                val eng = router.activeEngine()
                engineBadge = eng.engineLabel
                runCatching { eng.searchShops(trimmed, currentLocation) }
                    .onSuccess { resp ->
                        lastSearchResp = resp
                        shops = resp.shops
                        searchPlatformCandidates = resp.platformCandidates
                        searchHints = resp.platformHints
                        searchErrors = resp.errors
                        val multiCnt = resp.shops.count { it.matchedCount >= 2 }
                        statusMsg = "找到 ${resp.shops.size} 家门店（${multiCnt}家可跨平台比价）· ${resp.elapsedMs}ms"
                        // 不再自动强弹全屏平台页打断用户，直接在门店列表顶部以提醒条提示按需「去登录/去验证」
                    }
                    .onFailure {
                        statusMsg = "搜店失败：${it.message}"
                    }
                busy = false
            }
        }
    }

    // 进入门店拉取菜单
    val enterShop: (AggregatedShop, Boolean) -> Unit = { shop, forceRefresh ->
        if (!busy) {
            scope.launch {
                busy = true
                selectedShop = shop
                if (!forceRefresh) {
                    cartQty = emptyMap()
                    quoteResp = null
                    showQuoteOverlay = false
                    specFilter = "全部"
                    catFilter = "全部"
                    menuKeyword = ""
                    showExtraDishBar = false
                }
                statusMsg = if (forceRefresh) {
                    "正在强制刷新「${shop.displayName}」最新菜单与实时价格..."
                } else {
                    "正在拉取「${shop.displayName}」三平台整店菜单并匹配杯型..."
                }
                val eng = router.activeEngine()
                engineBadge = eng.engineLabel
                val ids = shop.platforms.mapValues { it.value.shopId }
                runCatching {
                    if (forceRefresh && router.preferLocal) {
                        localEngine.fetchMenu(ids, currentLocation, forceRefresh = true)
                    } else {
                        eng.fetchMenu(ids, currentLocation)
                    }
                }.onSuccess { resp ->
                    val prevItems = menuItems
                    menuItems = resp.items
                    menuNotes = resp.notes
                    if (forceRefresh) {
                        cartQty = remapCartQty(prevItems, resp.items, cartQty)
                        quoteResp = null
                        showQuoteOverlay = false
                    }
                    val multiDishCnt = resp.items.count { it.availablePlatforms.size >= 2 }
                    statusMsg = "已加载 ${resp.items.size} 道菜（${multiDishCnt}道跨平台对齐）${if (resp.fromCache) "·缓存" else ""}"
                    // 若个别平台需登录或验证，直接在菜单顶部提示条提供「去登录/去验证」入口，不强制弹全屏遮挡菜单
                }.onFailure {
                    statusMsg = "菜单拉取失败：${it.message}"
                }
                busy = false
            }
        }
    }

    // 执行一键全网比价
    val triggerCompare: () -> Unit = {
        val shop = selectedShop
        if (shop != null && !busy) {
            scope.launch {
                val selectedItems = cartQty.filterValues { it > 0 }.mapNotNull { (uid, qty) ->
                    val dish = menuItems.find { it.unifiedId == uid } ?: return@mapNotNull null
                    SelectedCartItem(
                        unifiedId = uid,
                        displayName = dish.displayName,
                        quantity = qty,
                        specLabel = dish.specLabel,
                        platformSkus = dish.platformDishes.mapValues { (_, pd) ->
                            CartPlatformSku(pd.skuId, pd.spuId, pd.name, pd.price, pd.packageFee, pd.specLabel)
                        }
                    )
                }
                if (selectedItems.isEmpty()) {
                    statusMsg = "请先加购至少 1 件商品"
                    return@launch
                }
                busy = true
                statusMsg = "正在自动补查缺失平台并核算满减、配送费与神券..."
                val eng = router.activeEngine()
                engineBadge = eng.engineLabel
                val ids = shop.platforms.mapValues { it.value.shopId }
                runCatching { eng.compareQuote(shop.displayName, ids, selectedItems, currentLocation) }
                    .onSuccess { resp ->
                        quoteResp = resp
                        showQuoteOverlay = true
                        statusMsg = "全网比价完成（${resp.totalElapsedMs}ms）"
                    }
                    .onFailure {
                        statusMsg = "比价失败：${it.message}"
                    }
                busy = false
            }
        }
    }

    // 引擎设置弹窗
    if (showEngineDialog) {
        EngineSettingsDialog(
            preferLocal = preferLocal,
            pcUrl = pcUrl,
            engineBadge = engineBadge,
            onDismiss = { showEngineDialog = false },
            onSave = { newLocal, newUrl ->
                preferLocal = newLocal
                pcUrl = newUrl
                enginePrefs.edit()
                    .putBoolean("prefer_local", newLocal)
                    .putString("pc_url", newUrl)
                    .apply()
                router.preferLocal = newLocal
                showEngineDialog = false
                scope.launch { engineBadge = router.activeEngine().engineLabel }
            }
        )
    }

    // DeepSeek 设置弹窗
    if (showAiDialog) {
        DeepSeekSettingsDialog(
            initialConfig = aiConfig,
            onTestConnection = { draft -> deepSeekAligner.testConnection(draft) },
            onDismiss = { showAiDialog = false },
            onSave = { saved ->
                deepSeekAligner.saveConfig(saved)
                aiConfig = saved
                showAiDialog = false
                selectedShop?.let { shop ->
                    if (menuItems.isNotEmpty()) {
                        scope.launch {
                            busy = true
                            statusMsg = if (saved.isReady) "正在用 DeepSeek 重新对齐菜单与杯型..." else "正在用本地规则重新对齐..."
                            runCatching { localEngine.realignCurrentMenu(shop.displayName) }
                                .onSuccess { resp ->
                                    val prevItems = menuItems
                                    menuItems = resp.items
                                    menuNotes = resp.notes
                                    cartQty = remapCartQty(prevItems, resp.items, cartQty)
                                    quoteResp = null
                                    statusMsg = resp.notes.joinToString("；").ifBlank { "重对齐完成" }
                                }
                                .onFailure { statusMsg = "重对齐失败：${it.message}" }
                            busy = false
                        }
                    }
                }
            }
        )
    }

    // 跨平台分店手动绑定弹窗
    bindingShop?.let { targetShop ->
        ShopBranchBindDialog(
            shop = targetShop,
            allCandidates = searchPlatformCandidates,
            onDismiss = { bindingShop = null },
            onApplyAndEnter = { updated ->
                bindingShop = null
                localEngine.registerShopCandidates(updated)
                shops = shops.map { if (it.groupId == targetShop.groupId) updated else it }
                enterShop(updated, false)
            }
        )
    }

    Box(modifier = Modifier.fillMaxSize().background(WaimaiColors.BgCanvas)) {
        // 底层真实尺寸挂载三平台 WebView（屏蔽无障碍树与焦点，确保 SPA 完整渲染且不干扰前景交互）
        if (activeWebViewPlatform == null) {
            AndroidView(
                modifier = Modifier.fillMaxSize().alpha(0.01f),
                factory = { ctx ->
                    FrameLayout(ctx).apply {
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        isFocusable = false
                        isFocusableInTouchMode = false
                        listOf("meituan", "eleme", "jd").forEach { p ->
                            val wv = webViewPool.getOrCreate(p)
                            wv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                            wv.isFocusable = false
                            wv.isFocusableInTouchMode = false
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            addView(
                                wv,
                                FrameLayout.LayoutParams(
                                    FrameLayout.LayoutParams.MATCH_PARENT,
                                    FrameLayout.LayoutParams.MATCH_PARENT
                                )
                            )
                        }
                    }
                },
                update = { container ->
                    container.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    listOf("meituan", "eleme", "jd").forEach { p ->
                        val wv = webViewPool.getOrCreate(p)
                        wv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        wv.isFocusable = false
                        wv.isFocusableInTouchMode = false
                        if (wv.parent != container) {
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            container.addView(
                                wv,
                                FrameLayout.LayoutParams(
                                    FrameLayout.LayoutParams.MATCH_PARENT,
                                    FrameLayout.LayoutParams.MATCH_PARENT
                                )
                            )
                        }
                    }
                }
            )
        }

        // 主界面：首页（搜店） <-> 门店页（选菜比价）
        if (selectedShop == null) {
            // ==================== 首页 · 搜店 ====================
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WaimaiColors.BgCanvas)
            ) {
                // 顶部品牌栏
                Surface(
                    color = WaimaiColors.SurfaceCard,
                    shadowElevation = 0.dp
                ) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .statusBarsPadding()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(RoundedCornerShape(11.dp))
                                        .background(
                                            Brush.linearGradient(
                                                listOf(WaimaiColors.BrandOrange, Color(0xFFFF8338))
                                            )
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Storefront,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                Column {
                                    Text(
                                        text = "WaimaiHub 比价",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = WaimaiColors.TextPrimary
                                    )
                                    Text(
                                        text = "美团 · 饿了么 · 京东秒送",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = WaimaiColors.TextTertiary
                                    )
                                }
                            }

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                // AI 对齐状态胶囊
                                Surface(
                                    shape = RoundedCornerShape(99.dp),
                                    color = if (aiConfig.isReady) WaimaiColors.AiIndigoSoft else WaimaiColors.SurfaceSubtle,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(99.dp))
                                        .clickable { showAiDialog = true }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.AutoAwesome,
                                            contentDescription = null,
                                            tint = if (aiConfig.isReady) WaimaiColors.AiIndigo else WaimaiColors.TextSecondary,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Text(
                                            text = if (aiConfig.isReady) "AI已开" else "AI设置",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (aiConfig.isReady) WaimaiColors.AiIndigo else WaimaiColors.TextSecondary
                                        )
                                    }
                                }

                                // 设置按钮（收纳本机/PC 引擎切换）
                                Box(
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(CircleShape)
                                        .background(WaimaiColors.SurfaceSubtle)
                                        .clickable { showEngineDialog = true },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Tune,
                                        contentDescription = "引擎设置",
                                        tint = WaimaiColors.TextSecondary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                        if (busy) {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().height(2.5.dp),
                                color = WaimaiColors.BrandOrange,
                                trackColor = WaimaiColors.BrandOrangeSoft
                            )
                        } else {
                            HorizontalDivider(color = WaimaiColors.BorderHairline, thickness = 1.dp)
                        }
                    }
                }

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 14.dp,
                        end = 14.dp,
                        top = 14.dp,
                        bottom = 28.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // 搜店英雄卡
                    item {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(20.dp),
                            color = WaimaiColors.SurfaceCard,
                            border = BorderStroke(1.dp, WaimaiColors.BorderHairline)
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedTextField(
                                        value = keyword,
                                        onValueChange = { keyword = it },
                                        placeholder = {
                                            Text(
                                                "输入店铺名，如 古茗 / 霸王茶姬",
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = WaimaiColors.TextTertiary
                                            )
                                        },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Rounded.Search,
                                                contentDescription = null,
                                                tint = WaimaiColors.BrandOrange,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        },
                                        trailingIcon = {
                                            if (keyword.isNotEmpty()) {
                                                IconButton(
                                                    onClick = { keyword = "" },
                                                    modifier = Modifier.size(28.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Rounded.Close,
                                                        contentDescription = "清空",
                                                        tint = WaimaiColors.TextTertiary,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                }
                                            }
                                        },
                                        singleLine = true,
                                        shape = RoundedCornerShape(14.dp),
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedContainerColor = WaimaiColors.BgCanvas,
                                            unfocusedContainerColor = WaimaiColors.BgCanvas,
                                            focusedBorderColor = WaimaiColors.BrandOrange,
                                            unfocusedBorderColor = Color.Transparent
                                        ),
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                        keyboardActions = KeyboardActions(onSearch = { triggerSearch(keyword) }),
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(
                                        enabled = !busy && keyword.isNotBlank(),
                                        onClick = { triggerSearch(keyword) },
                                        shape = RoundedCornerShape(14.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = WaimaiColors.BrandOrange,
                                            disabledContainerColor = WaimaiColors.SurfaceMuted
                                        ),
                                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp)
                                    ) {
                                        Text(
                                            text = if (busy) "采集中" else "搜店",
                                            style = MaterialTheme.typography.labelLarge
                                        )
                                    }
                                }

                                // 热门快捷词
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "常搜",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = WaimaiColors.TextTertiary
                                    )
                                    HOT_KEYWORDS.forEach { hot ->
                                        val isCur = keyword.trim() == hot
                                        Surface(
                                            shape = RoundedCornerShape(99.dp),
                                            color = if (isCur) WaimaiColors.BrandOrangeSoft else WaimaiColors.BgCanvas,
                                            border = BorderStroke(
                                                0.5.dp,
                                                if (isCur) WaimaiColors.BrandOrangeBorder else WaimaiColors.BorderHairline
                                            ),
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(99.dp))
                                                .clickable(enabled = !busy) { triggerSearch(hot) }
                                        ) {
                                            Text(
                                                text = hot,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = if (isCur) WaimaiColors.BrandOrangeDark else WaimaiColors.TextSecondary,
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 三平台账号与定位快捷条
                    item {
                        PlatformAccountStrip(onOpenPlatform = openPlatformDialog)
                    }

                    // 状态轻提示 & 平台提示/异常横幅
                    if (statusMsg.isNotBlank() || searchHints.isNotEmpty() || searchErrors.isNotEmpty()) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (statusMsg.isNotBlank()) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        if (busy) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(13.dp),
                                                strokeWidth = 2.dp,
                                                color = WaimaiColors.BrandOrange
                                            )
                                        } else {
                                            Icon(
                                                imageVector = Icons.Rounded.CheckCircle,
                                                contentDescription = null,
                                                tint = WaimaiColors.DealGreen,
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                        Text(
                                            text = statusMsg,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = WaimaiColors.TextSecondary
                                        )
                                    }
                                }

                                if (searchHints.isNotEmpty() || searchErrors.isNotEmpty()) {
                                    Surface(
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(14.dp),
                                        color = WaimaiColors.WarnAmberSoft,
                                        border = BorderStroke(0.5.dp, WaimaiColors.WarnAmberBorder)
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            searchHints.forEach { (p, msg) ->
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Text(
                                                        text = "[${PlatformBrands.of(p).shortName}] $msg",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = WaimaiColors.WarnAmberDark,
                                                        modifier = Modifier.weight(1f)
                                                    )
                                                    if (p in listOf("meituan", "eleme", "jd")) {
                                                        val actionLabel = when {
                                                            msg.contains("登录") -> "去登录"
                                                            msg.contains("验证") -> "去验证"
                                                            else -> "去处理"
                                                        }
                                                        Text(
                                                            text = actionLabel,
                                                            style = MaterialTheme.typography.labelMedium,
                                                            fontWeight = FontWeight.Bold,
                                                            color = WaimaiColors.BrandOrange,
                                                            modifier = Modifier
                                                                .padding(start = 8.dp)
                                                                .clickable { openPlatformDialog(p) }
                                                        )
                                                    }
                                                }
                                            }
                                            searchErrors.forEach { (p, msg) ->
                                                Text(
                                                    text = "[${PlatformBrands.of(p).shortName}异常] $msg",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = WaimaiColors.ErrorRed
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 门店结果列表 或 空态使用引导
                    if (shops.isEmpty() && !busy) {
                        item {
                            EmptyGuideCard(onPickHot = { triggerSearch(it) })
                        }
                    } else {
                        val hasMultiPlatCandidates = searchPlatformCandidates.values.count { it.isNotEmpty() } >= 2
                        itemsIndexed(shops, key = { idx, shop -> "${shop.groupId}_$idx" }) { _, shop ->
                            ShopResultCard(
                                shop = shop,
                                busy = busy,
                                canAdjustBranches = hasMultiPlatCandidates,
                                onAdjustBranches = { bindingShop = shop },
                                onSelect = { enterShop(shop, false) }
                            )
                        }
                    }

                    item {
                        Spacer(modifier = Modifier.navigationBarsPadding().height(8.dp))
                    }
                }
            }
        } else {
            // ==================== 门店页 · 选菜与比价 ====================
            val shop = selectedShop!!
            BackHandler {
                if (showQuoteOverlay) {
                    showQuoteOverlay = false
                } else {
                    selectedShop = null
                }
            }

            val totalSelectedCount = cartQty.values.sum()
            val selectedMinEstimate = cartQty.entries.sumOf { (uid, q) ->
                val d = menuItems.find { it.unifiedId == uid }
                (d?.minPrice ?: 0.0) * q
            }
            val selectedMaxEstimate = cartQty.entries.sumOf { (uid, q) ->
                val d = menuItems.find { it.unifiedId == uid }
                (d?.maxPrice ?: 0.0) * q
            }

            val availableSpecs = remember(menuItems) {
                buildList {
                    add("全部")
                    add("多平台")
                    listOf("小杯", "中杯", "大杯", "超大杯", "小份", "中份", "大份", "单人", "双人").forEach { sp ->
                        if (menuItems.any { it.specLabel == sp }) add(sp)
                    }
                }
            }
            val availableCats = remember(menuItems) {
                buildList {
                    add("全部")
                    addAll(menuItems.map { it.category }.filter { it.isNotBlank() }.distinct().take(18))
                }
            }
            val filteredMenu = remember(menuItems, catFilter, specFilter, menuKeyword) {
                menuItems
                    .filter { catFilter == "全部" || it.category == catFilter }
                    .filter { item ->
                        when (specFilter) {
                            "全部" -> true
                            "多平台" -> item.availablePlatforms.size >= 2
                            else -> item.specLabel == specFilter
                        }
                    }
                    .filter { item ->
                        val kw = menuKeyword.trim()
                        kw.isBlank() || item.displayName.contains(kw, ignoreCase = true) ||
                            item.category.contains(kw, ignoreCase = true)
                    }
            }

            Box(modifier = Modifier.fillMaxSize().background(WaimaiColors.BgCanvas)) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // 吸顶门店顶栏
                    Surface(color = WaimaiColors.SurfaceCard) {
                        Column {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .statusBarsPadding()
                                    .padding(horizontal = 8.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                IconButton(
                                    onClick = {
                                        selectedShop = null
                                        showQuoteOverlay = false
                                    }
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ArrowBack,
                                        contentDescription = "返回搜店",
                                        tint = WaimaiColors.TextPrimary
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
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        listOf("meituan", "eleme", "jd")
                                            .filter { shop.platforms.containsKey(it) }
                                            .forEach { code ->
                                                val b = PlatformBrands.of(code)
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(6.dp)
                                                            .clip(CircleShape)
                                                            .background(b.accent)
                                                    )
                                                    Text(
                                                        text = b.shortName,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = WaimaiColors.TextTertiary
                                                    )
                                                }
                                            }
                                        Text(
                                            text = "· ${filteredMenu.size}/${menuItems.size}道",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = WaimaiColors.TextTertiary
                                        )
                                    }
                                }

                                // 刷新菜单按钮
                                IconButton(
                                    enabled = !busy,
                                    onClick = { enterShop(shop, true) }
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = "刷新最新菜单",
                                        tint = WaimaiColors.TextSecondary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }

                                // AI 对齐按钮
                                Surface(
                                    shape = RoundedCornerShape(99.dp),
                                    color = if (aiConfig.isReady) WaimaiColors.AiIndigoSoft else WaimaiColors.SurfaceSubtle,
                                    modifier = Modifier
                                        .padding(end = 6.dp)
                                        .clip(RoundedCornerShape(99.dp))
                                        .clickable(enabled = !busy && menuItems.isNotEmpty()) {
                                            if (!aiConfig.isReady) {
                                                showAiDialog = true
                                            } else {
                                                scope.launch {
                                                    busy = true
                                                    statusMsg = "正在调用 DeepSeek 重新拆解规格并跨平台对齐..."
                                                    runCatching { localEngine.realignCurrentMenu(shop.displayName) }
                                                        .onSuccess { resp ->
                                                            val prevItems = menuItems
                                                            menuItems = resp.items
                                                            menuNotes = resp.notes
                                                            cartQty = remapCartQty(prevItems, resp.items, cartQty)
                                                            quoteResp = null
                                                            statusMsg = resp.notes.joinToString("；").ifBlank { "AI 重对齐完成" }
                                                        }
                                                        .onFailure { statusMsg = "AI 重对齐失败：${it.message}" }
                                                    busy = false
                                                }
                                            }
                                        }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.AutoAwesome,
                                            contentDescription = null,
                                            tint = if (aiConfig.isReady) WaimaiColors.AiIndigo else WaimaiColors.TextSecondary,
                                            modifier = Modifier.size(13.dp)
                                        )
                                        Text(
                                            text = "AI对齐",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (aiConfig.isReady) WaimaiColors.AiIndigo else WaimaiColors.TextSecondary
                                        )
                                    }
                                }
                            }

                            if (busy) {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth().height(2.5.dp),
                                    color = WaimaiColors.BrandOrange,
                                    trackColor = WaimaiColors.BrandOrangeSoft
                                )
                            } else {
                                HorizontalDivider(color = WaimaiColors.BorderHairline, thickness = 1.dp)
                            }
                        }
                    }

                    // 紧凑筛选工具区（搜索 + 补查切换 + 杯型 + 分类）
                    Surface(color = WaimaiColors.SurfaceCard) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = menuKeyword,
                                    onValueChange = { menuKeyword = it },
                                    placeholder = {
                                        Text(
                                            "搜索店内菜品（如 杨枝甘露 / 拿铁）",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = WaimaiColors.TextTertiary
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Rounded.Search,
                                            contentDescription = null,
                                            tint = WaimaiColors.TextTertiary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    },
                                    trailingIcon = {
                                        if (menuKeyword.isNotEmpty()) {
                                            IconButton(
                                                onClick = { menuKeyword = "" },
                                                modifier = Modifier.size(24.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Close,
                                                    contentDescription = "清除",
                                                    tint = WaimaiColors.TextTertiary,
                                                    modifier = Modifier.size(15.dp)
                                                )
                                            }
                                        }
                                    },
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedContainerColor = WaimaiColors.BgCanvas,
                                        unfocusedContainerColor = WaimaiColors.BgCanvas,
                                        focusedBorderColor = WaimaiColors.BrandOrange,
                                        unfocusedBorderColor = Color.Transparent
                                    ),
                                    modifier = Modifier.weight(1f)
                                )

                                // 补查单品开关胶囊
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (showExtraDishBar) WaimaiColors.BrandOrangeSoft else WaimaiColors.BgCanvas,
                                    border = BorderStroke(
                                        0.8.dp,
                                        if (showExtraDishBar) WaimaiColors.BrandOrangeBorder else WaimaiColors.BorderHairline
                                    ),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { showExtraDishBar = !showExtraDishBar }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Add,
                                            contentDescription = null,
                                            tint = if (showExtraDishBar) WaimaiColors.BrandOrange else WaimaiColors.TextSecondary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Text(
                                            text = "补查",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (showExtraDishBar) WaimaiColors.BrandOrangeDark else WaimaiColors.TextSecondary
                                        )
                                    }
                                }
                            }

                            // 折叠式跨平台单品补查栏
                            if (showExtraDishBar) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedTextField(
                                        value = extraDishQuery,
                                        onValueChange = { extraDishQuery = it },
                                        placeholder = {
                                            Text(
                                                "输入单品+杯型（如 芝士莓莓 大杯）",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = WaimaiColors.TextTertiary
                                            )
                                        },
                                        singleLine = true,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(
                                        enabled = !busy && extraDishQuery.isNotBlank(),
                                        shape = RoundedCornerShape(12.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.BrandOrange),
                                        onClick = {
                                            focusManager.clearFocus()
                                            scope.launch {
                                                busy = true
                                                statusMsg = "正在跨平台补查「$extraDishQuery」..."
                                                runCatching {
                                                    localEngine.searchExtraDish(shop, extraDishQuery, currentLocation)
                                                }.onSuccess { resp ->
                                                    val prevItems = menuItems
                                                    menuItems = resp.items
                                                    menuNotes = resp.notes
                                                    cartQty = remapCartQty(prevItems, resp.items, cartQty)
                                                    quoteResp = null
                                                    statusMsg = resp.notes.joinToString("；").ifBlank { "补查完成" }
                                                }.onFailure {
                                                    statusMsg = "补查单品失败：${it.message}"
                                                }
                                                busy = false
                                            }
                                        }
                                    ) { Text("补查") }
                                }
                            }

                            // 规格/杯型筛选条
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                availableSpecs.forEach { tag ->
                                    val selected = specFilter == tag
                                    Surface(
                                        shape = RoundedCornerShape(99.dp),
                                        color = if (selected) WaimaiColors.TextPrimary else WaimaiColors.BgCanvas,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(99.dp))
                                            .clickable { specFilter = tag }
                                    ) {
                                        Text(
                                            text = tag,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            color = if (selected) Color.White else WaimaiColors.TextSecondary,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                            }

                            // 分类筛选条
                            if (availableCats.size > 2) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    availableCats.forEach { c ->
                                        val selected = catFilter == c
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = if (selected) WaimaiColors.BrandOrangeSoft else Color.Transparent,
                                            border = BorderStroke(
                                                0.8.dp,
                                                if (selected) WaimaiColors.BrandOrangeBorder else WaimaiColors.BorderHairline
                                            ),
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .clickable { catFilter = c }
                                        ) {
                                            Text(
                                                text = c,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (selected) WaimaiColors.BrandOrangeDark else WaimaiColors.TextSecondary,
                                                maxLines = 1,
                                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = WaimaiColors.BorderHairline, thickness = 1.dp)

                    // 菜品列表
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = 14.dp,
                            end = 14.dp,
                            top = 10.dp,
                            bottom = 112.dp
                        ),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        // 状态与菜单诊断轻条（折叠，不霸屏）
                        if (statusMsg.isNotBlank() || menuNotes.isNotEmpty()) {
                            item {
                                val menuActionEntries = buildList<Triple<String, String, String>> {
                                    listOf("meituan" to "美团", "eleme" to "饿了么", "jd" to "京东").forEach { (code, cn) ->
                                        val note = menuNotes.firstOrNull {
                                            it.contains("${cn}尚未登录") || it.contains("${cn}需要安全滑块验证")
                                        }
                                        if (note != null) {
                                            val label = if (note.contains("尚未登录")) "去${cn}登录" else "去${cn}验证"
                                            add(Triple(code, label, note))
                                        }
                                    }
                                }
                                val primaryAction = menuActionEntries.firstOrNull()
                                val menuPartialWarn = primaryAction?.third ?: menuNotes.firstOrNull {
                                    it.contains("暂未完整返回") || it.contains("暂未抓到完整") || it.contains("限流") || it.contains("回退")
                                }
                                val hasMenuRisk = primaryAction != null || menuPartialWarn != null
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { if (menuNotes.isNotEmpty()) expandMenuNotes = !expandMenuNotes },
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (hasMenuRisk) WaimaiColors.WarnAmberSoft else WaimaiColors.SurfaceCard,
                                    border = BorderStroke(
                                        0.8.dp,
                                        if (hasMenuRisk) WaimaiColors.WarnAmberBorder else WaimaiColors.BorderHairline
                                    )
                                ) {
                                    Column(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = statusMsg.ifBlank { menuNotes.firstOrNull().orEmpty() },
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (hasMenuRisk) WaimaiColors.WarnAmberDark else WaimaiColors.TextSecondary,
                                                maxLines = if (expandMenuNotes) 4 else 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            if (primaryAction != null) {
                                                Text(
                                                    text = primaryAction.second,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.Bold,
                                                    color = WaimaiColors.BrandOrange,
                                                    modifier = Modifier
                                                        .padding(start = 8.dp)
                                                        .clickable { openPlatformDialog(primaryAction.first) }
                                                )
                                            } else if (menuPartialWarn != null && !busy) {
                                                Text(
                                                    text = "重拉",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.Bold,
                                                    color = WaimaiColors.BrandOrange,
                                                    modifier = Modifier
                                                        .padding(start = 8.dp)
                                                        .clickable { enterShop(shop, true) }
                                                )
                                            } else if (menuNotes.isNotEmpty()) {
                                                Icon(
                                                    imageVector = if (expandMenuNotes) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                                    contentDescription = null,
                                                    tint = WaimaiColors.TextTertiary,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }
                                        if (!expandMenuNotes && menuPartialWarn != null) {
                                            Text(
                                                text = menuPartialWarn,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = WaimaiColors.WarnAmberDark,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        if (expandMenuNotes && menuNotes.isNotEmpty()) {
                                            menuNotes.forEach { n ->
                                                Text(
                                                    text = "• $n",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = WaimaiColors.TextTertiary
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (filteredMenu.isEmpty() && !busy) {
                            item {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(16.dp),
                                    color = WaimaiColors.SurfaceCard,
                                    border = BorderStroke(1.dp, WaimaiColors.BorderHairline)
                                ) {
                                    Column(
                                        modifier = Modifier.padding(24.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Search,
                                            contentDescription = null,
                                            tint = WaimaiColors.TextTertiary,
                                            modifier = Modifier.size(28.dp)
                                        )
                                        Text(
                                            text = if (menuItems.isEmpty()) "暂未获取到该店菜单，可点右上刷新重试" else "当前筛选条件下没有匹配菜品",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = WaimaiColors.TextSecondary
                                        )
                                        if (menuItems.isNotEmpty()) {
                                            TextButton(onClick = {
                                                specFilter = "全部"
                                                catFilter = "全部"
                                                menuKeyword = ""
                                            }) {
                                                Text("重置筛选", color = WaimaiColors.BrandOrange)
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            itemsIndexed(filteredMenu, key = { idx, dish -> "${dish.unifiedId}_$idx" }) { _, dish ->
                                val qty = cartQty[dish.unifiedId] ?: 0
                                MenuDishCard(
                                    dish = dish,
                                    qty = qty,
                                    onInc = { cartQty = cartQty + (dish.unifiedId to (qty + 1)) },
                                    onDec = {
                                        if (qty <= 1) cartQty = cartQty - dish.unifiedId
                                        else cartQty = cartQty + (dish.unifiedId to (qty - 1))
                                    }
                                )
                            }
                        }
                    }
                }

                // 底部悬浮购物袋结算条
                FloatingCartDock(
                    totalCount = totalSelectedCount,
                    minEstimate = selectedMinEstimate,
                    maxEstimate = selectedMaxEstimate,
                    busy = busy,
                    hasPreviousQuote = quoteResp != null,
                    onClearCart = {
                        cartQty = emptyMap()
                        quoteResp = null
                    },
                    onOpenPreviousQuote = { showQuoteOverlay = true },
                    onCompare = triggerCompare,
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }
        }

        // ==================== 全网比价沉浸结果页 ====================
        val currentQuote = quoteResp
        val currentShop = selectedShop
        if (showQuoteOverlay && currentQuote != null && currentShop != null) {
            QuoteResultOverlay(
                shopName = currentShop.displayName,
                resp = currentQuote,
                onClose = { showQuoteOverlay = false },
                onOrderPlatform = { r ->
                    val selectedItems = cartQty.filterValues { it > 0 }.mapNotNull { (uid, qty) ->
                        val dish = menuItems.find { it.unifiedId == uid } ?: return@mapNotNull null
                        SelectedCartItem(uid, dish.displayName, qty, dish.specLabel, emptyMap())
                    }
                    val ok = AppLauncher.launchPlatformApp(context, r.platform, r.deepLink, r.shopId, selectedItems)
                    if (!ok) {
                        scope.launch {
                            val targetUrl = r.checkoutUrl?.takeIf { it.startsWith("http") }
                                ?: if (r.platform == "meituan" && !r.shopName.isNullOrBlank()) {
                                    "https://h5.waimai.meituan.com/waimai/mindex/searchresults?queryType=12002&keyword=${java.net.URLEncoder.encode(r.shopName, "UTF-8")}&entranceId=0&qwTypeId=11002&mode=search"
                                } else null
                            if (!targetUrl.isNullOrBlank()) {
                                webViewPool.navigate(r.platform, targetUrl)
                            }
                            activeWebViewPlatform = r.platform
                        }
                    }
                },
                onOpenEmbedded = { r ->
                    scope.launch {
                        val targetUrl = r.checkoutUrl?.takeIf { it.startsWith("http") }
                            ?: if (r.platform == "meituan" && !r.shopName.isNullOrBlank()) {
                                "https://h5.waimai.meituan.com/waimai/mindex/searchresults?queryType=12002&keyword=${java.net.URLEncoder.encode(r.shopName, "UTF-8")}&entranceId=0&qwTypeId=11002&mode=search"
                            } else null
                        if (!targetUrl.isNullOrBlank()) {
                            webViewPool.navigate(r.platform, targetUrl)
                        }
                        activeWebViewPlatform = r.platform
                    }
                }
            )
        }

        // ==================== 平台全屏前台浮层（登录 / 切址 / 平台安全验证） ====================
        activeWebViewPlatform?.let { platform ->
            val brand = PlatformBrands.of(platform)
            // 实时检测登录/滑块验证是否已通过：一旦离开拦截页立即给用户绿色通过提示
            LaunchedEffect(platform, overlayOpenedAtMs) {
                while (activeWebViewPlatform == platform) {
                    delay(900L)
                    val blockedNow = runCatching { webViewPool.isBlockedPage(platform) }.getOrDefault(false)
                    if (blockedNow) {
                        overlayWasBlockedOnOpen = true
                        overlayResolvedBanner = false
                    } else if (overlayWasBlockedOnOpen) {
                        val curU = runCatching { webViewPool.getCurrentUrl(platform) }.getOrDefault("")
                        if (curU.isNotBlank() && curU != "about:blank") {
                            overlayResolvedBanner = true
                        }
                    }
                }
            }
            val closeOverlay: () -> Unit = {
                val closing = activeWebViewPlatform
                val openedAt = overlayOpenedAtMs
                activeWebViewPlatform = null
                overlayResolvedBanner = false
                if (closing != null) {
                    val curShopSnapshot = selectedShop
                    val hadMenuIssue = curShopSnapshot != null && menuNotes.any {
                        it.contains("安全滑块验证") || it.contains("尚未登录") || it.contains("冷却")
                    }
                    val hadSearchHint = curShopSnapshot == null && searchHints.containsKey(closing) && keyword.isNotBlank()
                    scope.launch {
                        val stillBlocked = runCatching { webViewPool.isBlockedPage(closing) }.getOrDefault(false)
                        if (stillBlocked) {
                            statusMsg = "${PlatformBrands.of(closing).shortName}尚未完成登录/验证，已先保留其他平台结果"
                        } else {
                            localEngine.clearPlatformRiskCooldown(closing)
                            if (hadMenuIssue && curShopSnapshot != null && !busy && router.preferLocal) {
                                // 仅单平台补拉菜单，完整保留另两家菜单缓存与用户购物车，避免重刷触发连锁风控
                                busy = true
                                statusMsg = "${PlatformBrands.of(closing).shortName}已完成处理，正在单独补拉该平台菜单..."
                                val prevItems = menuItems
                                val ids = curShopSnapshot.platforms.mapValues { it.value.shopId }
                                runCatching {
                                    localEngine.fetchMenu(
                                        shopIds = ids,
                                        location = currentLocation,
                                        forceRefresh = true,
                                        targetPlatforms = setOf(closing),
                                        reuseRecentSince = openedAt
                                    )
                                }.onSuccess { resp ->
                                    menuItems = resp.items
                                    menuNotes = resp.notes
                                    cartQty = remapCartQty(prevItems, resp.items, cartQty)
                                    quoteResp = null
                                    showQuoteOverlay = false
                                    val multiDishCnt = resp.items.count { it.availablePlatforms.size >= 2 }
                                    statusMsg = "${PlatformBrands.of(closing).shortName}已补齐：共 ${resp.items.size} 道菜（${multiDishCnt}道跨平台对齐）"
                                }.onFailure {
                                    statusMsg = "${PlatformBrands.of(closing).shortName}补拉失败：${it.message}"
                                }
                                busy = false
                            } else if (hadSearchHint && !busy && router.preferLocal) {
                                // 仅单平台补搜门店，绝不重刷另外两家正常平台
                                busy = true
                                statusMsg = "${PlatformBrands.of(closing).shortName}已完成处理，正在单独补查该平台门店..."
                                runCatching {
                                    localEngine.retryPlatformSearch(
                                        platform = closing,
                                        keyword = keyword,
                                        location = currentLocation,
                                        previous = lastSearchResp,
                                        reuseRecentSince = openedAt
                                    )
                                }.onSuccess { resp ->
                                    lastSearchResp = resp
                                    shops = resp.shops
                                    searchPlatformCandidates = resp.platformCandidates
                                    searchHints = resp.platformHints
                                    searchErrors = resp.errors
                                    val multiCnt = resp.shops.count { it.matchedCount >= 2 }
                                    statusMsg = "${PlatformBrands.of(closing).shortName}已同步：共 ${resp.shops.size} 家门店（${multiCnt}家可跨平台比价）"
                                }.onFailure {
                                    statusMsg = "${PlatformBrands.of(closing).shortName}补搜失败：${it.message}"
                                }
                                busy = false
                            } else if (curShopSnapshot != null) {
                                statusMsg = "已从${PlatformBrands.of(closing).shortName}返回"
                            }
                        }
                    }
                }
            }
            BackHandler { closeOverlay() }
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = WaimaiColors.SurfaceCard
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(brand.accent)
                            )
                            Column {
                                Text(
                                    text = brand.cnName,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = WaimaiColors.TextPrimary
                                )
                                Text(
                                    text = "登录 · 切换地址 · 安全验证",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = WaimaiColors.TextTertiary
                                )
                            }
                        }

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(
                                onClick = {
                                    scope.launch {
                                        webViewPool.navigate(
                                            platform,
                                            OffscreenWebViewPool.HOME_URLS[platform] ?: "about:blank"
                                        )
                                    }
                                },
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(WaimaiColors.SurfaceSubtle)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Home,
                                    contentDescription = "回首页",
                                    tint = WaimaiColors.TextSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            IconButton(
                                onClick = { scope.launch { webViewPool.reload(platform) } },
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(WaimaiColors.SurfaceSubtle)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "刷新",
                                    tint = WaimaiColors.TextSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Button(
                                onClick = closeOverlay,
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.DealGreen),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                            ) {
                                Text("完成并返回", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp)
                            .padding(bottom = 8.dp),
                        shape = RoundedCornerShape(10.dp),
                        color = if (overlayResolvedBanner) WaimaiColors.DealGreenSoft else WaimaiColors.WarnAmberSoft,
                        border = BorderStroke(
                            0.5.dp,
                            if (overlayResolvedBanner) WaimaiColors.DealGreen else WaimaiColors.WarnAmberBorder
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = if (overlayResolvedBanner) Icons.Rounded.CheckCircle else Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                tint = if (overlayResolvedBanner) WaimaiColors.DealGreenDark else WaimaiColors.WarnAmber,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = if (overlayResolvedBanner) {
                                    "验证/登录已通过！点击右上角「完成并返回」即可单独同步${brand.shortName}（不会重刷其他平台）"
                                } else {
                                    "在此完成账号登录、切换收货地址或安全验证后，点右上角「完成并返回」即可单独同步价格"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (overlayResolvedBanner) WaimaiColors.DealGreenDark else WaimaiColors.WarnAmberDark
                            )
                        }
                    }

                    HorizontalDivider(color = WaimaiColors.BorderHairline, thickness = 1.dp)

                    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                        AndroidView(
                            factory = {
                                webViewPool.getOrCreate(platform).apply {
                                    (parent as? ViewGroup)?.removeView(this)
                                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                                    isFocusable = true
                                    isFocusableInTouchMode = true
                                    requestFocus()
                                }
                            },
                            update = { wv ->
                                wv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                                wv.isFocusable = true
                                wv.isFocusableInTouchMode = true
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }
    }
}
