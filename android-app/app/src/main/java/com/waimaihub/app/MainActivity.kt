package com.waimaihub.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.waimaihub.app.companion.OfficialAppCompanionStore
import com.waimaihub.app.companion.WaimaiCompanionService
import com.waimaihub.app.deeplink.AppLauncher
import com.waimaihub.app.engine.DeepSeekAligner
import com.waimaihub.app.engine.HybridEngineRouter
import com.waimaihub.app.engine.LocalWebViewEngine
import com.waimaihub.app.engine.RemotePcEngine
import com.waimaihub.app.model.AggregatedShop
import com.waimaihub.app.model.CartPlatformSku
import com.waimaihub.app.model.CompareQuoteResponse
import com.waimaihub.app.model.GeoLocation
import com.waimaihub.app.model.PlatformAuthState
import com.waimaihub.app.model.PlatformQuoteResult
import com.waimaihub.app.model.PlatformStageStatus
import com.waimaihub.app.model.SelectedCartItem
import com.waimaihub.app.model.ShopSearchResponse
import com.waimaihub.app.model.UnifiedMenuItem
import com.waimaihub.app.privileged.ChannelCapabilityManager
import com.waimaihub.app.privileged.ChannelPreferenceStore
import com.waimaihub.app.privileged.ChannelTier
import com.waimaihub.app.privileged.ShizukuShellBridge
import com.waimaihub.app.privileged.VirtualDisplayCollector
import com.waimaihub.app.privileged.WirelessAdbManager
import com.waimaihub.app.ui.components.ChannelCenterDialog
import com.waimaihub.app.ui.components.DeepSeekSettingsDialog
import com.waimaihub.app.ui.components.EngineSettingsDialog
import com.waimaihub.app.ui.components.QuoteResultOverlay
import com.waimaihub.app.ui.components.ShopBranchBindDialog
import com.waimaihub.app.ui.screens.HomeSearchScreen
import com.waimaihub.app.ui.screens.ShopMenuScreen
import com.waimaihub.app.ui.theme.PlatformBrands
import com.waimaihub.app.ui.theme.WaimaiColors
import com.waimaihub.app.ui.theme.WaimaiHubTheme
import com.waimaihub.app.webview.OffscreenWebViewPool
import com.waimaihub.app.xposed.XposedStatusBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.Executors

private const val APP_PREFS = "waimaihub_app_prefs"
private const val KEY_USE_PC = "use_pc_engine"
private const val KEY_PC_URL = "pc_base_url"
private const val KEY_LAST_LAT = "last_lat"
private const val KEY_LAST_LNG = "last_lng"
private const val KEY_LAST_LOC_NAME = "last_loc_name"
private const val KEY_SEARCH_HISTORY = "search_history"
private const val KEY_ENABLED_PLATFORMS = "enabled_platforms"

class MainActivity : ComponentActivity() {
    private lateinit var webViewPool: OffscreenWebViewPool
    private lateinit var deepSeekAligner: DeepSeekAligner
    private lateinit var localEngine: LocalWebViewEngine
    private lateinit var router: HybridEngineRouter
    @Volatile
    private var pcBaseUrlValue: String = "http://127.0.0.1:3721"

    private val locationState = mutableStateOf(GeoLocation(39.908823, 116.39747, "点击刷新当前定位"))
    private val locatingState = mutableStateOf(false)
    private val resumeTickState = mutableStateOf(0)
    private var locationCancelSignal: CancellationSignal? = null

    private val locationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            refreshLocation(forceFresh = true)
        } else {
            Toast.makeText(this, "未授予定位权限，将沿用上次位置", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val prefs = getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
        val savedLat = prefs.getFloat(KEY_LAST_LAT, Float.NaN)
        val savedLng = prefs.getFloat(KEY_LAST_LNG, Float.NaN)
        val savedLocName = prefs.getString(KEY_LAST_LOC_NAME, null)
        if (!savedLat.isNaN() && !savedLng.isNaN()) {
            locationState.value = GeoLocation(savedLat.toDouble(), savedLng.toDouble(), savedLocName ?: "上次定位")
        }

        OfficialAppCompanionStore.init(applicationContext)
        XposedStatusBridge.init(applicationContext)
        ChannelCapabilityManager.init(applicationContext)
        webViewPool = OffscreenWebViewPool(applicationContext)
        deepSeekAligner = DeepSeekAligner(applicationContext)
        localEngine = LocalWebViewEngine(webViewPool, deepSeekAligner)
        pcBaseUrlValue = prefs.getString(KEY_PC_URL, "http://127.0.0.1:3721") ?: "http://127.0.0.1:3721"
        val pcEngine = RemotePcEngine(baseUrlProvider = { pcBaseUrlValue })
        router = HybridEngineRouter(pcEngine, localEngine).apply {
            preferLocal = !prefs.getBoolean(KEY_USE_PC, false)
        }

        refreshLocation(forceFresh = false)

        setContent {
            WaimaiHubTheme {
                WaimaiHubAppRoot(
                    activity = this,
                    webViewPool = webViewPool,
                    localEngine = localEngine,
                    router = router,
                    deepSeekAligner = deepSeekAligner,
                    initialPcUrl = pcBaseUrlValue,
                    onUpdatePcUrl = { pcBaseUrlValue = it },
                    location = locationState.value,
                    locating = locatingState.value,
                    resumeTick = resumeTickState.value,
                    onRefreshLocation = { ensureLocationPermissionAndRefresh() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeTickState.value = resumeTickState.value + 1
    }

    override fun onPause() {
        super.onPause()
        // App 切后台立即冻结 WebView，零耗电
        webViewPool.scheduleIdleSleepAll(0L)
    }

    override fun onDestroy() {
        locationCancelSignal?.cancel()
        webViewPool.destroyAll()
        super.onDestroy()
    }

    private fun ensureLocationPermissionAndRefresh() {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (fine || coarse) {
            refreshLocation(forceFresh = true)
        } else {
            locationPermLauncher.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun refreshLocation(forceFresh: Boolean) {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return

        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        locatingState.value = true

        // 先尝试读最近一次有效定位，秒级落坐标
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }
        val lastBest = providers.mapNotNull { p ->
            runCatching { lm.getLastKnownLocation(p) }.getOrNull()
        }.maxByOrNull { it.time }

        if (lastBest != null) {
            applyLocation(lastBest)
        }

        if (!forceFresh && lastBest != null && (System.currentTimeMillis() - lastBest.time) < 10 * 60 * 1000L) {
            locatingState.value = false
            return
        }

        // API 30+ 异步获取新鲜定位
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val activeProvider = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && runCatching { lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }.getOrDefault(false) ->
                    LocationManager.FUSED_PROVIDER
                runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false) ->
                    LocationManager.NETWORK_PROVIDER
                else -> LocationManager.GPS_PROVIDER
            }
            locationCancelSignal?.cancel()
            val signal = CancellationSignal()
            locationCancelSignal = signal
            runCatching {
                lm.getCurrentLocation(activeProvider, signal, Executors.newSingleThreadExecutor()) { loc ->
                    runOnUiThread {
                        if (loc != null) applyLocation(loc)
                        locatingState.value = false
                    }
                }
            }.onFailure { locatingState.value = false }
        } else {
            locatingState.value = false
        }
    }

    private fun applyLocation(loc: Location) {
        val lat = loc.latitude
        val lng = loc.longitude
        webViewPool.updateLocation(lat, lng)
        val fallbackLabel = "${"%.4f".format(lat)}, ${"%.4f".format(lng)}"
        locationState.value = GeoLocation(lat, lng, fallbackLabel)

        Executors.newSingleThreadExecutor().execute {
            val resolvedName = runCatching {
                @Suppress("DEPRECATION")
                val list = Geocoder(this, Locale.CHINA).getFromLocation(lat, lng, 1)
                val addr = list?.firstOrNull()
                listOfNotNull(addr?.subLocality, addr?.thoroughfare, addr?.featureName)
                    .distinct()
                    .joinToString("")
                    .take(18)
                    .ifBlank { addr?.locality ?: fallbackLabel }
            }.getOrDefault(fallbackLabel)

            getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE).edit()
                .putFloat(KEY_LAST_LAT, lat.toFloat())
                .putFloat(KEY_LAST_LNG, lng.toFloat())
                .putString(KEY_LAST_LOC_NAME, resolvedName)
                .apply()

            runOnUiThread {
                locationState.value = GeoLocation(lat, lng, resolvedName)
            }
        }
    }
}

@Composable
private fun OffscreenWebViewHost(
    webViewPool: OffscreenWebViewPool,
    foregroundPlatform: String?,
    enabledPlatforms: Set<String>
) {
    // 独立 Composable，绝不随购物车/筛选/列表滚动重组；仅按需创建已启用平台的 WebView，省内存且减少冷启动指纹暴露
    if (foregroundPlatform == null) {
        AndroidView(
            modifier = Modifier.fillMaxSize().alpha(0.01f),
            factory = { ctx ->
                FrameLayout(ctx).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    isFocusable = false
                    isFocusableInTouchMode = false
                    listOf("meituan", "eleme", "jd").filter { it in enabledPlatforms }.forEach { p ->
                        val wv = webViewPool.getOrCreate(p)
                        wv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        wv.isFocusable = false
                        wv.isFocusableInTouchMode = false
                        (wv.parent as? ViewGroup)?.removeView(wv)
                        addView(
                            wv,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                    }
                }
            },
            update = { container ->
                listOf("meituan", "eleme", "jd").filter { it in enabledPlatforms }.forEach { p ->
                    val wv = webViewPool.getOrCreate(p)
                    if (wv.parent !== container) {
                        wv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        wv.isFocusable = false
                        wv.isFocusableInTouchMode = false
                        (wv.parent as? ViewGroup)?.removeView(wv)
                        container.addView(
                            wv,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                    }
                }
            }
        )
    }
}

@Composable
private fun WaimaiHubAppRoot(
    activity: ComponentActivity,
    webViewPool: OffscreenWebViewPool,
    localEngine: LocalWebViewEngine,
    router: HybridEngineRouter,
    deepSeekAligner: DeepSeekAligner,
    initialPcUrl: String,
    onUpdatePcUrl: (String) -> Unit,
    location: GeoLocation,
    locating: Boolean,
    resumeTick: Int,
    onRefreshLocation: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val prefs = remember { activity.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE) }

    // 全局核心状态
    var aiConfig by remember { mutableStateOf(deepSeekAligner.loadConfig()) }
    var authStates by remember { mutableStateOf(localEngine.getPlatformAuthStates()) }
    var enabledPlatforms by remember {
        val raw = prefs.getString(KEY_ENABLED_PLATFORMS, "meituan,eleme,jd").orEmpty()
        val parsed = raw.split(",").map { it.trim() }.filter { it in listOf("meituan", "eleme", "jd") }.toSet()
        mutableStateOf(parsed.ifEmpty { setOf("meituan", "eleme", "jd") })
    }
    var companionEnabled by remember { mutableStateOf(WaimaiCompanionService.isServiceEnabled(activity)) }
    val channelCaps by ChannelCapabilityManager.capabilities.collectAsState()
    val companionSnapshots by OfficialAppCompanionStore.snapshots.collectAsState()
    val companionShops = remember(companionSnapshots) { OfficialAppCompanionStore.buildAggregatedShops() }
    var pcUrlState by remember { mutableStateOf(initialPcUrl) }
    var keyword by remember { mutableStateOf("") }
    var searchHistory by remember {
        mutableStateOf(
            prefs.getString(KEY_SEARCH_HISTORY, "")
                .orEmpty()
                .split("|")
                .map { it.trim() }
                .filter { it.isNotBlank() }
        )
    }

    // 搜店与菜单协程会话句柄（切换关键词、快速切店或返回首页时立即取消旧协程，杜绝旧店流式回调串店覆盖）
    var activeSearchJob by remember { mutableStateOf<Job?>(null) }
    var searchSessionSeq by remember { mutableStateOf(0L) }
    var activeMenuJob by remember { mutableStateOf<Job?>(null) }
    var menuSessionSeq by remember { mutableStateOf(0L) }

    // 搜店状态
    var searching by remember { mutableStateOf(false) }
    var searchStages by remember { mutableStateOf<Map<String, PlatformStageStatus>>(emptyMap()) }
    var searchResp by remember { mutableStateOf<ShopSearchResponse?>(null) }

    // 门店与菜单状态
    var selectedShop by remember { mutableStateOf<AggregatedShop?>(null) }
    var loadingMenu by remember { mutableStateOf(false) }
    var aiRefining by remember { mutableStateOf(false) }
    var menuStages by remember { mutableStateOf<Map<String, PlatformStageStatus>>(emptyMap()) }
    var menuNotes by remember { mutableStateOf<List<String>>(emptyList()) }
    var menuItems by remember { mutableStateOf<List<UnifiedMenuItem>>(emptyList()) }
    var incompleteMeituanTags by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var loadingCategoryName by remember { mutableStateOf<String?>(null) }
    var cartQty by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }

    // 比价账单状态
    var comparing by remember { mutableStateOf(false) }
    var quoteResp by remember { mutableStateOf<CompareQuoteResponse?>(null) }

    // 弹窗与前台 WebView 验证浮层状态
    var showEngineSettings by remember { mutableStateOf(false) }
    var showChannelCenter by remember { mutableStateOf(false) }
    var showAiSettings by remember { mutableStateOf(false) }
    var adjustingShop by remember { mutableStateOf<AggregatedShop?>(null) }
    var activeWebViewPlatform by remember { mutableStateOf<String?>(null) }
    var overlayOpenedAt by remember { mutableStateOf(0L) }
    var overlayAutoPassed by remember { mutableStateOf(false) }

    fun saveHistory(kw: String) {
        val clean = kw.trim()
        if (clean.isBlank()) return
        val next = (listOf(clean) + searchHistory.filterNot { it.equals(clean, ignoreCase = true) }).take(10)
        searchHistory = next
        prefs.edit().putString(KEY_SEARCH_HISTORY, next.joinToString("|")).apply()
    }

    // 当菜单流式刷新或 AI 精排更新 unifiedId 时，无缝保住用户已选购物车数量
    fun remapCartQty(oldItems: List<UnifiedMenuItem>, newItems: List<UnifiedMenuItem>, currentCart: Map<String, Int>): Map<String, Int> {
        if (currentCart.isEmpty()) return currentCart
        val newIdSet = newItems.map { it.unifiedId }.toSet()
        val oldById = oldItems.associateBy { it.unifiedId }
        val next = LinkedHashMap<String, Int>()
        currentCart.forEach { (oldId, qty) ->
            if (qty <= 0) return@forEach
            if (oldId in newIdSet) {
                next[oldId] = (next[oldId] ?: 0) + qty
            } else {
                val oldItem = oldById[oldId]
                val matched = oldItem?.let { oi ->
                    newItems.firstOrNull { ni ->
                        oi.platformDishes.any { (p, d) -> ni.platformDishes[p]?.skuId == d.skuId }
                    } ?: newItems.firstOrNull { ni ->
                        ni.normalizedName == oi.normalizedName && ni.specLabel == oi.specLabel
                    }
                }
                if (matched != null) {
                    next[matched.unifiedId] = (next[matched.unifiedId] ?: 0) + qty
                }
            }
        }
        return next
    }

    fun togglePlatform(platform: String) {
        val next = if (platform in enabledPlatforms) {
            if (enabledPlatforms.size <= 1) {
                Toast.makeText(activity, "至少保留一个参与比价的平台", Toast.LENGTH_SHORT).show()
                return
            }
            enabledPlatforms - platform
        } else {
            enabledPlatforms + platform
        }
        enabledPlatforms = next
        prefs.edit().putString(KEY_ENABLED_PLATFORMS, next.joinToString(",")).apply()
    }

    fun enableCompanionViaRoot() {
        scope.launch {
            val ok = withContext(Dispatchers.IO) { WaimaiCompanionService.tryEnableViaRoot(activity) }
            companionEnabled = WaimaiCompanionService.isServiceEnabled(activity)
            if (ok) {
                Toast.makeText(activity, "已通过 Root 开启官方 App 伴侣（0风控）", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(activity, "未获取到 Root 权限，请在系统无障碍页手动开启「WaimaiHub 官方App比价伴侣」", Toast.LENGTH_LONG).show()
                WaimaiCompanionService.openAccessibilitySettings(activity)
            }
        }
    }

    fun relayOfficialApp(platform: String, shop: AggregatedShop? = null) {
        val targetName = shop?.displayName?.ifBlank { keyword } ?: keyword
        val cand = shop?.platforms?.get(platform)
        scope.launch {
            val caps = ChannelCapabilityManager.refresh(activity)
            val vdBackend = ChannelCapabilityManager.resolvePreferredShellBackend(caps)
            // Tier 3 (单Root) / Tier 2 (内置无线ADB) / Tier 1 (Shizuku)：优先在后台虚拟屏自动翻页抄价，主屏全程留在 WaimaiHub
            if (caps.effectiveTier != ChannelTier.TIER4_LSPOSED && vdBackend != null && shop != null) {
                Toast.makeText(
                    activity,
                    "正在通过 ${caps.effectiveTier.shortBadge} 后台虚拟屏自动采集，主屏不受干扰...",
                    Toast.LENGTH_SHORT
                ).show()
                val res = VirtualDisplayCollector.collectShopInBackground(
                    context = activity,
                    backend = vdBackend,
                    platform = platform,
                    shopName = targetName,
                    shopId = cand?.shopId,
                    venderId = cand?.venderId,
                    shopUrl = cand?.shopUrl,
                    deepLink = cand?.deepLink,
                    lsposedActive = caps.effectiveTier == ChannelTier.TIER4_LSPOSED
                )
                Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                if (res.success) return@launch
            }

            if (!WaimaiCompanionService.isServiceEnabled(activity)) {
                val rootOk = withContext(Dispatchers.IO) { WaimaiCompanionService.tryEnableViaRoot(activity) }
                companionEnabled = WaimaiCompanionService.isServiceEnabled(activity)
                if (!rootOk) {
                    Toast.makeText(activity, "提示：请先开启「官方 App 伴侣」以便滑看后自动同步价格", Toast.LENGTH_LONG).show()
                }
            }
            if (caps.effectiveTier == ChannelTier.TIER4_LSPOSED) {
                Toast.makeText(activity, "Tier 4 LSPosed 直读已就绪：进店 1 秒自动回传全量菜单（无需划屏）", Toast.LENGTH_SHORT).show()
            }
            OfficialAppCompanionStore.setActiveRelay(platform, targetName, cand?.shopId)
            AppLauncher.launchOfficialAppForRelay(
                context = activity,
                platform = platform,
                shopName = targetName,
                deepLink = cand?.deepLink,
                shopId = cand?.shopId,
                venderId = cand?.venderId,
                shopUrl = cand?.shopUrl
            )
        }
    }

    fun triggerSearch(rawKw: String, forceRefresh: Boolean = false) {
        val kw = rawKw.trim()
        if (kw.isBlank()) return
        if (searching && !forceRefresh && kw.equals(keyword, ignoreCase = true)) return
        activeSearchJob?.cancel()
        val mySeq = searchSessionSeq + 1L
        searchSessionSeq = mySeq
        keyword = kw
        saveHistory(kw)
        searching = true
        searchResp = null
        activeSearchJob = scope.launch {
            try {
                runCatching {
                    if (router.preferLocal) {
                        localEngine.searchShopsStreaming(
                            keyword = kw,
                            location = location,
                            enabledPlatforms = enabledPlatforms,
                            forceRefresh = forceRefresh
                        ) { partial, stages ->
                            if (searchSessionSeq == mySeq) {
                                searchResp = partial
                                searchStages = stages
                            }
                        }
                    } else {
                        val eng = router.activeEngine()
                        val res = eng.searchShops(kw, location)
                        if (searchSessionSeq == mySeq) {
                            searchResp = res
                            searchStages = emptyMap()
                        }
                    }
                }.onFailure { e ->
                    if (e !is kotlinx.coroutines.CancellationException && searchSessionSeq == mySeq) {
                        Toast.makeText(activity, "搜店异常：${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                if (searchSessionSeq == mySeq) {
                    authStates = localEngine.getPlatformAuthStates()
                    searching = false
                }
            }
        }
    }

    fun openShop(
        shop: AggregatedShop,
        forceRefresh: Boolean = false,
        targetPlatforms: Set<String>? = null,
        reuseRecentSince: Long = 0L
    ) {
        activeMenuJob?.cancel()
        val mySeq = menuSessionSeq + 1L
        menuSessionSeq = mySeq
        val switchingShop = selectedShop?.groupId != shop.groupId
        selectedShop = shop
        localEngine.registerShopCandidates(shop)
        if (switchingShop) {
            cartQty = emptyMap()
            menuItems = emptyList()
            menuNotes = emptyList()
            menuStages = emptyMap()
            incompleteMeituanTags = emptyMap()
            quoteResp = null
        }
        loadingMenu = true
        aiRefining = false
        val shopIds = shop.platforms.mapValues { it.value.shopId }
        activeMenuJob = scope.launch {
            try {
                runCatching {
                    if (router.preferLocal) {
                        localEngine.fetchMenu(
                            shopIds = shopIds,
                            location = location,
                            forceRefresh = forceRefresh,
                            targetPlatforms = targetPlatforms,
                            reuseRecentSince = reuseRecentSince
                        ) { partialMenu, stages, isFinal ->
                            if (menuSessionSeq != mySeq || selectedShop?.groupId != shop.groupId) return@fetchMenu
                            val prev = menuItems
                            menuItems = partialMenu.items
                            menuNotes = partialMenu.notes
                            menuStages = stages
                            if (prev.isNotEmpty() && cartQty.isNotEmpty()) {
                                cartQty = remapCartQty(prev, partialMenu.items, cartQty)
                            }
                            aiRefining = !isFinal && partialMenu.notes.any { it.contains("DeepSeek 正在后台精排") }
                            if (partialMenu.items.isNotEmpty() && !isFinal) {
                                loadingMenu = false
                            }
                        }
                    } else {
                        val res = router.activeEngine().fetchMenu(shopIds, location)
                        if (menuSessionSeq == mySeq && selectedShop?.groupId == shop.groupId) {
                            menuItems = res.items
                            menuNotes = res.notes
                            menuStages = emptyMap()
                        }
                    }
                }.onFailure { e ->
                    if (e !is kotlinx.coroutines.CancellationException && menuSessionSeq == mySeq) {
                        Toast.makeText(activity, "加载菜单异常：${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                if (menuSessionSeq == mySeq) {
                    authStates = localEngine.getPlatformAuthStates()
                    incompleteMeituanTags = shop.platforms["meituan"]?.shopId?.let { localEngine.getIncompleteMeituanTags(it) }.orEmpty()
                    loadingMenu = false
                    aiRefining = false
                }
            }
        }
    }

    fun openPlatformOverlay(platform: String) {
        overlayOpenedAt = System.currentTimeMillis()
        overlayAutoPassed = false
        activeWebViewPlatform = platform
        webViewPool.setForegroundPlatform(platform)
        scope.launch {
            val pendingUrl = webViewPool.getPendingVerifyUrl(platform)
            val curUrl = runCatching { webViewPool.getCurrentUrl(platform) }.getOrDefault("")
            val alreadyBlocked = webViewPool.isBlockedPage(platform)
            when {
                !pendingUrl.isNullOrBlank() && !alreadyBlocked -> webViewPool.navigate(platform, pendingUrl)
                curUrl.isBlank() || curUrl == "about:blank" -> webViewPool.navigate(platform, platformHomeUrl(platform))
                platform == "meituan" && !alreadyBlocked && curUrl.contains("/waimai/mindex/menu") ->
                    webViewPool.navigate(platform, platformHomeUrl(platform))
            }
        }
    }

    fun closePlatformOverlay() {
        val closing = activeWebViewPlatform ?: return
        val openedAt = overlayOpenedAt
        activeWebViewPlatform = null
        overlayAutoPassed = false
        webViewPool.setForegroundPlatform(null)
        localEngine.clearPlatformRiskCooldown(closing)
        webViewPool.clearPendingVerifyUrl(closing)
        authStates = localEngine.getPlatformAuthStates()

        val curShop = selectedShop
        if (curShop != null && curShop.platforms.containsKey(closing)) {
            openShop(curShop, forceRefresh = true, targetPlatforms = setOf(closing), reuseRecentSince = openedAt)
        } else if (keyword.isNotBlank() && searchResp != null) {
            searching = true
            scope.launch {
                runCatching {
                    val updated = localEngine.retryPlatformSearch(
                        platform = closing,
                        keyword = keyword,
                        location = location,
                        previous = searchResp,
                        reuseRecentSince = openedAt,
                        enabledPlatforms = enabledPlatforms
                    )
                    searchResp = updated
                    searchStages = listOf("meituan", "eleme", "jd").associateWith { p ->
                        if (p !in enabledPlatforms) {
                            PlatformStageStatus(p, "已关闭", done = true, isWarning = false, count = 0)
                        } else {
                            val cnt = updated.platformCandidates[p]?.size ?: 0
                            val hint = updated.platformHints[p]
                            val hasErr = updated.errors.containsKey(p)
                            val warn = (hasErr || !hint.isNullOrBlank()) && cnt == 0
                            val lbl = when {
                                cnt > 0 -> "${cnt}店"
                                hint?.contains("登录") == true -> "未登录"
                                hint?.contains("验证") == true || hint?.contains("冷却") == true -> "需验证"
                                hasErr -> "超时"
                                else -> "0店"
                            }
                            PlatformStageStatus(p, lbl, done = true, isWarning = warn, count = cnt)
                        }
                    }
                }
                authStates = localEngine.getPlatformAuthStates()
                searching = false
            }
        }
    }

    fun buildCartText(shopName: String, items: List<Pair<UnifiedMenuItem, Int>>, preferredPlatform: String? = null): String = buildString {
        append("【$shopName】外卖清单\n")
        items.forEach { (item, qty) ->
            val platName = preferredPlatform?.let { item.platformDishes[it]?.name?.trim() }
            val lineTitle = if (!platName.isNullOrBlank() && platName != item.displayName) {
                "${item.displayName}（平台原名：$platName）"
            } else {
                item.displayName
            }
            append("- $lineTitle ×$qty\n")
        }
    }

    fun copyToClipboard(text: String, tip: String) {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("WaimaiHub", text))
        Toast.makeText(activity, tip, Toast.LENGTH_SHORT).show()
    }

    // 监听 Shizuku 授权回调并刷新五档通道状态
    DisposableEffect(Unit) {
        ShizukuShellBridge.setStateListener {
            scope.launch {
                if (ShizukuShellBridge.hasPermission()) {
                    withContext(Dispatchers.IO) { ShizukuShellBridge.bootstrapAfterAuthorized(activity) }
                }
                ChannelCapabilityManager.refresh(activity)
            }
        }
        onDispose { ShizukuShellBridge.setStateListener(null) }
    }

    // 切回前台时刷新伴侣状态与五档能力（具备 Root/ADB/Shizuku 时自动静默开启无障碍伴侣），并把官方 App 抄到的报价无缝合流进当前门店
    LaunchedEffect(resumeTick, companionSnapshots) {
        val refreshedCaps = ChannelCapabilityManager.refresh(activity)
        companionEnabled = refreshedCaps.companionEnabled || WaimaiCompanionService.isServiceEnabled(activity)
        authStates = localEngine.getPlatformAuthStates()
        val curShop = selectedShop
        if (curShop != null && companionSnapshots.isNotEmpty()) {
            val merged = runCatching { localEngine.mergeCompanionIntoCurrentMenu(curShop) }.getOrNull()
            if (merged != null) {
                val prev = menuItems
                selectedShop = merged.shop
                menuItems = merged.menu.items
                val syncedNames = merged.syncedPlatforms.keys.map { PlatformBrands.of(it).cnName }
                val cleanedOldNotes = menuNotes.filterNot { note ->
                    syncedNames.any { cn -> note.contains(cn) } &&
                        (note.contains("验证") || note.contains("滑块") || note.contains("尚未登录") || note.contains("601") || note.contains("暂未完整") || note.contains("暂未抓到"))
                }
                menuNotes = (merged.menu.notes + cleanedOldNotes).distinct().take(6)
                val nextStages = menuStages.toMutableMap()
                merged.syncedPlatforms.forEach { (p, totalCnt) ->
                    nextStages[p] = PlatformStageStatus(p, "官方App·${totalCnt}道", done = true, isWarning = false, count = totalCnt)
                }
                menuStages = nextStages
                if (prev.isNotEmpty() && cartQty.isNotEmpty()) {
                    cartQty = remapCartQty(prev, merged.menu.items, cartQty)
                }
                Toast.makeText(activity, "已自动同步官方 App 伴侣价格（0风控）", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // 前台验证浮层打开时，每 800ms 监听是否已经自动滑过验证或登录成功，第一时间给绿色确认条
    LaunchedEffect(activeWebViewPlatform, overlayOpenedAt) {
        val p = activeWebViewPlatform ?: return@LaunchedEffect
        val wasBlocked = webViewPool.isBlockedPage(p) || !webViewPool.hasLoginCookie(p)
        delay(1200L)
        while (activeWebViewPlatform == p) {
            val curBlocked = webViewPool.isBlockedPage(p)
            val freshData = webViewPool.findRecentApi(p, overlayOpenedAt) { ev ->
                !ev.body.contains("verify.meituan.com") && !ev.body.contains("rgv587_flag")
            } != null
            val nowLoggedIn = webViewPool.hasLoginCookie(p)
            if ((wasBlocked && !curBlocked && nowLoggedIn) || freshData) {
                overlayAutoPassed = true
            }
            delay(800L)
        }
    }

    // 系统物理返回键分层响应：账单 -> 验证浮层 -> 门店页回首页
    BackHandler(enabled = quoteResp != null || activeWebViewPlatform != null || selectedShop != null) {
        when {
            quoteResp != null -> quoteResp = null
            activeWebViewPlatform != null -> closePlatformOverlay()
            selectedShop != null -> {
                activeMenuJob?.cancel()
                menuSessionSeq += 1L
                loadingMenu = false
                aiRefining = false
                selectedShop = null
                cartQty = emptyMap()
                menuItems = emptyList()
                menuStages = emptyMap()
                incompleteMeituanTags = emptyMap()
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // 底层 WebView 宿主（完全独立 Composable，绝不随业务状态重组，按启用平台懒挂载，空闲自动休眠）
        OffscreenWebViewHost(
            webViewPool = webViewPool,
            foregroundPlatform = activeWebViewPlatform,
            enabledPlatforms = enabledPlatforms
        )

        // 主界面平滑切换：首页搜店 <-> 店内选菜
        AnimatedContent(
            targetState = selectedShop,
            transitionSpec = {
                if (targetState != null) {
                    (slideInHorizontally { it / 3 } + fadeIn()) togetherWith (slideOutHorizontally { -it / 4 } + fadeOut())
                } else {
                    (slideInHorizontally { -it / 3 } + fadeIn()) togetherWith (slideOutHorizontally { it / 4 } + fadeOut())
                }
            },
            label = "mainScreenNav"
        ) { curShop ->
            if (curShop == null) {
                HomeSearchScreen(
                    locationName = location.address,
                    locating = locating,
                    aiConfig = aiConfig,
                    channelCaps = channelCaps,
                    authStates = authStates,
                    enabledPlatforms = enabledPlatforms,
                    companionEnabled = companionEnabled,
                    companionShops = companionShops,
                    keyword = keyword,
                    searching = searching,
                    searchStages = searchStages,
                    searchResp = searchResp,
                    searchHistory = searchHistory,
                    onKeywordChange = { keyword = it },
                    onSearch = { triggerSearch(it, forceRefresh = false) },
                    onForceSearch = { triggerSearch(it, forceRefresh = true) },
                    onRefreshLocation = onRefreshLocation,
                    onOpenChannelCenter = { showChannelCenter = true },
                    onOpenAiSettings = { showAiSettings = true },
                    onOpenEngineSettings = { showEngineSettings = true },
                    onOpenPlatform = { p ->
                        if (authStates[p] == PlatformAuthState.VIRTUAL_DISPLAY_READY) {
                            showChannelCenter = true
                        } else {
                            openPlatformOverlay(p)
                        }
                    },
                    onTogglePlatform = { togglePlatform(it) },
                    onEnableCompanionRoot = { enableCompanionViaRoot() },
                    onOpenCompanionSettings = { WaimaiCompanionService.openAccessibilitySettings(activity) },
                    onClearCompanion = {
                        OfficialAppCompanionStore.clearAll()
                        Toast.makeText(activity, "已清空官方 App 伴侣收录", Toast.LENGTH_SHORT).show()
                    },
                    onRelayOfficialApp = { plat -> relayOfficialApp(plat, null) },
                    onClearHistory = {
                        searchHistory = emptyList()
                        prefs.edit().remove(KEY_SEARCH_HISTORY).apply()
                    },
                    onSelectShop = { openShop(it) },
                    onAdjustBranch = { adjustingShop = it }
                )
            } else {
                ShopMenuScreen(
                    shop = curShop,
                    loadingMenu = loadingMenu,
                    aiRefining = aiRefining,
                    aiReady = aiConfig.isReady,
                    menuStages = menuStages,
                    menuNotes = menuNotes,
                    menuItems = menuItems,
                    cartQty = cartQty,
                    comparing = comparing,
                    incompleteMeituanTags = incompleteMeituanTags,
                    loadingCategoryName = loadingCategoryName,
                    onBack = {
                        activeMenuJob?.cancel()
                        menuSessionSeq += 1L
                        loadingMenu = false
                        aiRefining = false
                        selectedShop = null
                        cartQty = emptyMap()
                        menuItems = emptyList()
                        menuStages = emptyMap()
                        incompleteMeituanTags = emptyMap()
                    },
                    onForceRefresh = { openShop(curShop, forceRefresh = true) },
                    onTriggerAiAlign = {
                        if (!aiConfig.isReady) {
                            showAiSettings = true
                        } else if (!aiRefining) {
                            aiRefining = true
                            scope.launch {
                                Toast.makeText(activity, "DeepSeek 正在深度语义对齐三端菜品...", Toast.LENGTH_SHORT).show()
                                val resp = runCatching {
                                    localEngine.realignCurrentMenu(curShop.displayName)
                                }.getOrNull()
                                if (resp != null && resp.items.isNotEmpty()) {
                                    val prev = menuItems
                                    menuItems = resp.items
                                    menuNotes = resp.notes
                                    cartQty = remapCartQty(prev, resp.items, cartQty)
                                    val msg = resp.notes.firstOrNull { it.contains("AI") || it.contains("对齐") } ?: "AI 深度对齐完成"
                                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(activity, "AI 对齐失败，请检查右上角 API Key 与地址连通性", Toast.LENGTH_LONG).show()
                                }
                                aiRefining = false
                            }
                        }
                    },
                    onOpenPlatform = { openPlatformOverlay(it) },
                    onRelayOfficialApp = { plat -> relayOfficialApp(plat, curShop) },
                    onLoadMeituanCategory = { tagId, tagName ->
                        val mtSid = curShop.platforms["meituan"]?.shopId ?: return@ShopMenuScreen
                        if (loadingCategoryName != null) return@ShopMenuScreen
                        loadingCategoryName = tagName
                        scope.launch {
                            val resp = runCatching {
                                localEngine.fetchMeituanCategoryOnDemand(mtSid, tagId, tagName, location, curShop.displayName)
                            }.getOrNull()
                            if (resp != null && resp.items.isNotEmpty()) {
                                val prev = menuItems
                                menuItems = resp.items
                                menuNotes = resp.notes
                                cartQty = remapCartQty(prev, resp.items, cartQty)
                                incompleteMeituanTags = localEngine.getIncompleteMeituanTags(mtSid)
                                val mtCount = resp.items.count { it.platformDishes.containsKey("meituan") }
                                menuStages = menuStages + (
                                    "meituan" to PlatformStageStatus("meituan", "${mtCount}道", done = true, isWarning = false, count = mtCount)
                                    )
                            }
                            authStates = localEngine.getPlatformAuthStates()
                            loadingCategoryName = null
                        }
                    },
                    onAddCart = { id -> cartQty = cartQty + (id to ((cartQty[id] ?: 0) + 1)) },
                    onRemoveCart = { id ->
                        val next = (cartQty[id] ?: 0) - 1
                        cartQty = if (next <= 0) cartQty - id else cartQty + (id to next)
                    },
                    onClearCart = { cartQty = emptyMap() },
                    onSearchMissingDish = { dish ->
                        scope.launch {
                            Toast.makeText(activity, "正在补查「${dish.displayName}」缺失平台价格...", Toast.LENGTH_SHORT).show()
                            val resp = runCatching {
                                localEngine.searchExtraDish(curShop, dish.displayName, location)
                            }.getOrNull()
                            if (resp != null && resp.items.isNotEmpty()) {
                                val prev = menuItems
                                menuItems = resp.items
                                menuNotes = resp.notes
                                cartQty = remapCartQty(prev, resp.items, cartQty)
                                Toast.makeText(activity, "单品补查完成", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(activity, "暂未补查到更多平台同款", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onCompareQuote = {
                        val byId = menuItems.associateBy { it.unifiedId }
                        val selectedItems = cartQty.entries
                            .filter { it.value > 0 }
                            .mapNotNull { (id, qty) ->
                                val u = byId[id] ?: return@mapNotNull null
                                SelectedCartItem(
                                    unifiedId = u.unifiedId,
                                    displayName = u.displayName,
                                    quantity = qty,
                                    specLabel = u.specLabel,
                                    platformSkus = u.platformDishes.mapValues { (_, d) ->
                                        CartPlatformSku(
                                            skuId = d.skuId,
                                            spuId = d.spuId,
                                            name = d.name,
                                            unitPrice = d.price,
                                            originalPrice = d.originalPrice,
                                            packageFee = d.packageFee,
                                            specLabel = d.specLabel
                                        )
                                    }
                                )
                            }
                        if (selectedItems.isEmpty()) return@ShopMenuScreen
                        comparing = true
                        scope.launch {
                            runCatching {
                                router.activeEngine().compareQuote(
                                    shopName = curShop.displayName,
                                    shopIds = curShop.platforms.mapValues { it.value.shopId },
                                    items = selectedItems,
                                    location = location
                                )
                            }.onSuccess { resp ->
                                quoteResp = resp
                            }.onFailure { e ->
                                Toast.makeText(activity, "比价计算失败：${e.message}", Toast.LENGTH_SHORT).show()
                            }
                            comparing = false
                        }
                    }
                )
            }
        }

        // 全网比价账单浮层
        val activeQuote = quoteResp
        val curShopForQuote = selectedShop
        if (activeQuote != null && curShopForQuote != null) {
            val byId = remember(menuItems) { menuItems.associateBy { it.unifiedId } }
            val pairs = remember(cartQty, byId) {
                cartQty.entries.filter { it.value > 0 }.mapNotNull { (id, q) -> byId[id]?.let { it to q } }
            }
            QuoteResultOverlay(
                quote = activeQuote,
                shopName = curShopForQuote.displayName,
                onDismiss = { quoteResp = null },
                onCopyOnly = {
                    copyToClipboard(
                        buildCartText(curShopForQuote.displayName, pairs, activeQuote.cheapestPlatform),
                        "已复制点单清单"
                    )
                },
                onCopyAndGo = { res: PlatformQuoteResult ->
                    val selectedForLaunch = pairs.map { (u, q) ->
                        SelectedCartItem(
                            unifiedId = u.unifiedId,
                            displayName = u.displayName,
                            quantity = q,
                            specLabel = u.specLabel,
                            platformSkus = u.platformDishes.mapValues { (_, d) ->
                                CartPlatformSku(
                                    skuId = d.skuId,
                                    spuId = d.spuId,
                                    name = d.name,
                                    unitPrice = d.price,
                                    originalPrice = d.originalPrice,
                                    packageFee = d.packageFee,
                                    specLabel = d.specLabel
                                )
                            }
                        )
                    }
                    val platCand = curShopForQuote.platforms[res.platform]
                    val launched = AppLauncher.launchPlatformApp(
                        context = activity,
                        platform = res.platform,
                        deepLink = res.deepLink,
                        shopId = res.shopId,
                        items = selectedForLaunch,
                        venderId = platCand?.venderId,
                        shopUrl = platCand?.shopUrl
                    )
                    if (!launched) {
                        quoteResp = null
                        openPlatformOverlay(res.platform)
                    }
                }
            )
        }

        // 前台登录 / 安全验证 WebView 浮层
        val overlayPlat = activeWebViewPlatform
        if (overlayPlat != null) {
            PlatformWebViewOverlay(
                platform = overlayPlat,
                webViewPool = webViewPool,
                autoPassed = overlayAutoPassed,
                onGoHome = {
                    scope.launch { webViewPool.navigate(overlayPlat, platformHomeUrl(overlayPlat)) }
                },
                onReload = {
                    scope.launch { webViewPool.reload(overlayPlat) }
                },
                onDoneAndReturn = { closePlatformOverlay() }
            )
        }

        // 跨平台分店微调弹窗
        val bindTarget = adjustingShop
        if (bindTarget != null) {
            ShopBranchBindDialog(
                shop = bindTarget,
                allCandidates = searchResp?.platformCandidates.orEmpty(),
                onDismiss = { adjustingShop = null },
                onApplyAndEnter = { updated ->
                    adjustingShop = null
                    openShop(updated)
                }
            )
        }

        // 运行引擎与双模式防风控设置弹窗
        if (showEngineSettings) {
            EngineSettingsDialog(
                initialUsePc = !router.preferLocal,
                initialPcUrl = pcUrlState,
                activeTierLabel = channelCaps.effectiveTier.title,
                diskCacheCount = localEngine.getDiskCacheCount(),
                companionEnabled = companionEnabled,
                companionShopCount = companionShops.size,
                onOpenChannelCenter = {
                    showEngineSettings = false
                    showChannelCenter = true
                },
                onClearDiskCache = {
                    localEngine.clearAllDiskCache()
                    Toast.makeText(activity, "已清空 30 分钟本地磁盘缓存", Toast.LENGTH_SHORT).show()
                },
                onEnableCompanionRoot = { enableCompanionViaRoot() },
                onOpenCompanionSettings = { WaimaiCompanionService.openAccessibilitySettings(activity) },
                onClearCompanion = {
                    OfficialAppCompanionStore.clearAll()
                    Toast.makeText(activity, "已清空官方 App 伴侣收录", Toast.LENGTH_SHORT).show()
                },
                onDismiss = { showEngineSettings = false },
                onSave = { usePc, url ->
                    val cleanUrl = url.ifBlank { "http://127.0.0.1:3721" }
                    router.preferLocal = !usePc
                    pcUrlState = cleanUrl
                    onUpdatePcUrl(cleanUrl)
                    prefs.edit()
                        .putBoolean(KEY_USE_PC, usePc)
                        .putString(KEY_PC_URL, cleanUrl)
                        .apply()
                    showEngineSettings = false
                    Toast.makeText(activity, if (usePc) "已切换至 PC 加速模式" else "已切换至纯本地模式", Toast.LENGTH_SHORT).show()
                }
            )
        }

        // DeepSeek AI 设置弹窗
        if (showAiSettings) {
            DeepSeekSettingsDialog(
                initialConfig = aiConfig,
                onDismiss = { showAiSettings = false },
                onTestConnection = { draft -> deepSeekAligner.testConnection(draft) },
                onSave = { saved ->
                    deepSeekAligner.saveConfig(saved)
                    aiConfig = saved
                    showAiSettings = false
                    Toast.makeText(activity, if (saved.isReady) "AI 对齐配置已保存生效" else "已关闭 AI 对齐", Toast.LENGTH_SHORT).show()
                }
            )
        }

        // v1.3.0 五档权限自动检测与通道中心弹窗
        if (showChannelCenter) {
            ChannelCenterDialog(
                caps = channelCaps,
                onSelectMode = { mode ->
                    ChannelPreferenceStore.setSelectedMode(activity, mode)
                    scope.launch {
                        ChannelCapabilityManager.refresh(activity)
                        authStates = localEngine.getPlatformAuthStates()
                    }
                },
                onToggleBootRecover = { enabled ->
                    ChannelPreferenceStore.setBootAutoRecoverEnabled(activity, enabled)
                    scope.launch { ChannelCapabilityManager.refresh(activity) }
                },
                onRefreshCaps = {
                    scope.launch {
                        ChannelCapabilityManager.refresh(activity, forceRootProbe = true)
                        authStates = localEngine.getPlatformAuthStates()
                        Toast.makeText(activity, "已刷新五档通道状态", Toast.LENGTH_SHORT).show()
                    }
                },
                onPairWirelessAdb = { code, port ->
                    WirelessAdbManager.pairAndConnect(activity, pairingCode = code, pairingPort = port)
                },
                onConnectWirelessAdb = {
                    WirelessAdbManager.autoConnect(activity)
                },
                onRequestShizuku = {
                    val ok = ShizukuShellBridge.requestPermission()
                    if (!ok) {
                        Toast.makeText(activity, "未检测到运行中的 Shizuku 服务，请先启动 Shizuku", Toast.LENGTH_SHORT).show()
                    }
                },
                onEnableCompanionRoot = { enableCompanionViaRoot() },
                onDismiss = { showChannelCenter = false }
            )
        }
    }
}

@Composable
private fun PlatformWebViewOverlay(
    platform: String,
    webViewPool: OffscreenWebViewPool,
    autoPassed: Boolean,
    onGoHome: () -> Unit,
    onReload: () -> Unit,
    onDoneAndReturn: () -> Unit
) {
    val brand = PlatformBrands.of(platform)

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = WaimaiColors.BgCanvas
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = WaimaiColors.BgHeader,
                shadowElevation = 2.dp
            ) {
                Column(modifier = Modifier.fillMaxWidth().statusBarsPadding()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            IconButton(onClick = onDoneAndReturn) {
                                Icon(Icons.Rounded.Close, "关闭", tint = WaimaiColors.TextPrimary)
                            }
                            Column {
                                Text(
                                    text = "${brand.cnName} · 登录 / 验证",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = WaimaiColors.TextPrimary
                                )
                                Text(
                                    text = "仅单平台刷新，不会波及另外两家",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = WaimaiColors.TextTertiary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            IconButton(onClick = onGoHome) {
                                Icon(Icons.Rounded.Home, "首页", tint = WaimaiColors.TextSecondary, modifier = Modifier.size(20.dp))
                            }
                            IconButton(onClick = onReload) {
                                Icon(Icons.Rounded.Refresh, "刷新", tint = WaimaiColors.TextSecondary, modifier = Modifier.size(20.dp))
                            }
                            Button(
                                onClick = onDoneAndReturn,
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (autoPassed) WaimaiColors.DealGreen else WaimaiColors.BrandOrange
                                ),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("完成并返回", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }

                    if (autoPassed) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(10.dp),
                            color = WaimaiColors.DealGreenSoft,
                            border = BorderStroke(0.8.dp, WaimaiColors.DealGreenBorder)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(Icons.Rounded.CheckCircle, null, tint = WaimaiColors.DealGreen, modifier = Modifier.size(16.dp))
                                Text(
                                    text = "已检测到验证/登录通过，点右上角「完成并返回」即可单独补齐数据",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = WaimaiColors.DealGreenDark
                                )
                            }
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .navigationBarsPadding()
            ) {
                val wv = remember(platform) { webViewPool.getOrCreate(platform) }
                DisposableEffect(platform) {
                    onDispose {
                        (wv.parent as? ViewGroup)?.removeView(wv)
                    }
                }
                AndroidView(
                    factory = { ctx ->
                        FrameLayout(ctx).apply {
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            addView(
                                wv,
                                FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                            )
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

private fun platformHomeUrl(platform: String): String = when (platform) {
    "meituan" -> "https://h5.waimai.meituan.com/waimai/mindex/home"
    "eleme" -> "https://h5.ele.me/"
    else -> "https://hour.jd.com/"
}
