package com.waimaihub.app.webview

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebMessagePortCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class CapturedApiEvent(
    val platform: String,
    val url: String,
    val status: Int,
    val body: String,
    val timestamp: Long = System.currentTimeMillis()
)

class OffscreenWebViewPool(private val context: Context) {

    companion object {
        private const val TAG = "WaimaiWebView"

        // 美团直接停在 search 页避免首页触发 guideDownload 引导页
        val HOME_URLS = mapOf(
            "meituan" to "https://h5.waimai.meituan.com/waimai/mindex/search",
            "eleme" to "https://h5.ele.me/",
            "jd" to "https://daojia.jd.com/html/index.html"
        )
    }

    private data class PendingAction(
        val platform: String,
        val deferred: CompletableDeferred<String>
    )

    private val webViews = ConcurrentHashMap<String, WebView>()
    val appContext: Context get() = context.applicationContext
    private val pending = ConcurrentHashMap<String, PendingAction>()
    private val pendingVerifyUrls = ConcurrentHashMap<String, String>()
    private val recentEvents = ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedDeque<CapturedApiEvent>>()
    private val _capturedEvents = MutableSharedFlow<CapturedApiEvent>(replay = 24, extraBufferCapacity = 128)
    val capturedEvents: SharedFlow<CapturedApiEvent> = _capturedEvents

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sleepRunnables = ConcurrentHashMap<String, Runnable>()
    private val activePorts = ConcurrentHashMap<String, WebMessagePortCompat>()
    private val msgJson = Json { ignoreUnknownKeys = true; isLenient = true }
    @Volatile
    private var foregroundPlatform: String? = null

    /**
     * 唤醒指定平台 WebView（取消待休眠任务并恢复 JS/渲染），仅在采集中或前台浮层交互期间保持活跃。
     */
    fun wakePlatform(platform: String) {
        sleepRunnables.remove(platform)?.let { mainHandler.removeCallbacks(it) }
        webViews[platform]?.let { wv ->
            mainHandler.post {
                runCatching { wv.onResume() }
            }
        }
    }

    /**
     * 标记当前用户正在前台交互的平台（前台浮层打开时绝不休眠；关闭后延迟休眠释放 GPU 与主线程）。
     */
    fun setForegroundPlatform(platform: String?) {
        val prev = foregroundPlatform
        foregroundPlatform = platform
        if (platform != null) {
            wakePlatform(platform)
        }
        if (prev != null && prev != platform) {
            scheduleIdleSleep(prev, 2200L)
        }
    }

    /**
     * 采集完成后延迟冻结后台 WebView 的动画、倒计时与合成层重绘，彻底释放 GPU/CPU（Cookie 与页面状态完整保留）。
     */
    fun scheduleIdleSleep(platform: String, delayMs: Long = 2500L) {
        sleepRunnables.remove(platform)?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (foregroundPlatform == platform) return@Runnable
            if (pending.values.any { it.platform == platform }) return@Runnable
            webViews[platform]?.let { wv ->
                runCatching { wv.onPause() }
            }
        }
        sleepRunnables[platform] = r
        mainHandler.postDelayed(r, delayMs)
    }

    fun scheduleIdleSleepAll(delayMs: Long = 2200L) {
        listOf("meituan", "eleme", "jd").forEach { scheduleIdleSleep(it, delayMs) }
    }

    @Volatile
    var currentLat: Double = 31.230416
    @Volatile
    var currentLng: Double = 121.473701

    private val bridgeJs: String by lazy {
        context.assets.open("bridge/platform-bridge.js").bufferedReader().use { it.readText() }
    }

    init {
        // 仅 Debug 构建开启 WebView DevTools 调试；Release 包关闭，减少风控侧环境检测暴露面
        val isDebuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        WebView.setWebContentsDebuggingEnabled(isDebuggable)
        CookieManager.getInstance().setAcceptCookie(true)
    }

    fun updateLocation(lat: Double, lng: Double) {
        currentLat = lat
        currentLng = lng
        val js = "try{Object.defineProperty(window,'__WAIMAI_GEO__',{value:{lat:$lat,lng:$lng},enumerable:false,configurable:true,writable:true});}catch(e){window.__WAIMAI_GEO__={lat:$lat,lng:$lng};}"
        webViews.values.forEach { wv ->
            wv.post { wv.evaluateJavascript(js, null) }
        }
    }

    fun setPendingVerifyUrl(platform: String, url: String?) {
        val clean = url?.trim().orEmpty()
        if (clean.startsWith("http://") || clean.startsWith("https://")) {
            pendingVerifyUrls[platform] = clean
        } else {
            pendingVerifyUrls.remove(platform)
        }
    }

    fun getPendingVerifyUrl(platform: String): String? = pendingVerifyUrls[platform]

    fun clearPendingVerifyUrl(platform: String) {
        pendingVerifyUrls.remove(platform)
    }

    /**
     * 基于 CookieManager 检查该平台是否持有基础登录态凭证，防止未登录经 risk_handler 跳 plogin 时误判为风控滑块。
     */
    fun hasLoginCookie(platform: String): Boolean {
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return true
        return when (platform) {
            "jd" -> {
                val c1 = cm.getCookie("https://hour.jd.com").orEmpty()
                val c2 = cm.getCookie("https://m.jd.com").orEmpty()
                val c3 = cm.getCookie("https://daojia.jd.com").orEmpty()
                val merged = "$c1; $c2; $c3"
                Regex("""(?:^|;\s*)(?:pt_key|pt_pin|pwdt_id|thor|wskey|jd_pin|sfstoken)=([^;\s]+)""")
                    .containsMatchIn(merged)
            }
            "meituan" -> {
                val c1 = cm.getCookie("https://h5.waimai.meituan.com").orEmpty()
                val c2 = cm.getCookie("https://i.waimai.meituan.com").orEmpty()
                val merged = "$c1; $c2"
                merged.contains("token=") || merged.contains("userId=") || merged.contains("wm_user_id=")
            }
            "eleme" -> {
                val c1 = cm.getCookie("https://h5.ele.me").orEmpty()
                val c2 = cm.getCookie("https://m.taobao.com").orEmpty()
                val merged = "$c1; $c2"
                merged.contains("cookie2=") || merged.contains("USERID=") || merged.contains("_tb_token_=") || merged.contains("SID=")
            }
            else -> true
        }
    }

    fun findRecentApi(
        platform: String,
        sinceTimestamp: Long,
        predicate: (CapturedApiEvent) -> Boolean
    ): CapturedApiEvent? {
        val dq = recentEvents[platform] ?: return null
        return dq.descendingIterator().asSequence().firstOrNull { ev ->
            ev.timestamp >= sinceTimestamp && predicate(ev)
        }
    }

    /**
     * 通过 WebViewCompat.createWebMessageChannel 建立私有 MessagePort 通信隧道：
     * 彻底移除明文 window.WaimaiAndroidBridge 全局注入对象，让风控脚本无法枚举扫描原生 JavaBridge。
     */
    private fun attachPrivateMessageChannel(platform: String, view: WebView?) {
        if (view == null) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.CREATE_WEB_MESSAGE_CHANNEL) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.POST_WEB_MESSAGE)
        ) {
            return
        }
        runCatching {
            activePorts.remove(platform)?.let { old -> runCatching { old.close() } }
            val channel = WebViewCompat.createWebMessageChannel(view)
            val nativePort = channel[0]
            val jsPort = channel[1]
            nativePort.setWebMessageCallback(object : WebMessagePortCompat.WebMessageCallbackCompat() {
                override fun onMessage(port: WebMessagePortCompat, message: WebMessageCompat?) {
                    val raw = message?.data ?: return
                    handleBridgeMessage(platform, raw)
                }
            })
            activePorts[platform] = nativePort
            WebViewCompat.postWebMessage(
                view,
                WebMessageCompat("__WM_PORT_INIT__", arrayOf(jsPort)),
                Uri.parse("*")
            )
        }.onFailure { e ->
            Log.w(TAG, "[$platform] attachPrivateMessageChannel failed", e)
        }
    }

    /**
     * 先注入 envJs 与 bridgeJs，并在 JS 渲染线程确认监听器注册完成后再投递 __WM_PORT_INIT__，
     * 彻底杜绝 postWebMessage 抢跑丢失与 onPageFinished 误关在途健康端口的问题。
     */
    private fun injectBridgeAndEnsurePort(
        platform: String,
        view: WebView?,
        forceNewPort: Boolean = false,
        onReady: (() -> Unit)? = null
    ) {
        if (view == null) {
            onReady?.invoke()
            return
        }
        val envJs = "try{Object.defineProperty(window,'__WAIMAI_PLATFORM__',{value:'$platform',enumerable:false,configurable:true,writable:true});Object.defineProperty(window,'__WAIMAI_GEO__',{value:{lat:$currentLat,lng:$currentLng},enumerable:false,configurable:true,writable:true});}catch(e){window.__WAIMAI_PLATFORM__='$platform';window.__WAIMAI_GEO__={lat:$currentLat,lng:$currentLng};}"
        view.evaluateJavascript(envJs, null)
        view.evaluateJavascript(bridgeJs) {
            if (forceNewPort || !activePorts.containsKey(platform)) {
                attachPrivateMessageChannel(platform, view)
                onReady?.invoke()
            } else {
                view.evaluateJavascript("Boolean(window.__WM_PORT_OK__)") { okRes ->
                    if (okRes != "true") {
                        attachPrivateMessageChannel(platform, view)
                    }
                    onReady?.invoke()
                }
            }
        }
    }

    private fun handleBridgeMessage(platform: String, raw: String) {
        runCatching {
            val obj = msgJson.parseToJsonElement(raw).jsonObject
            when (obj["t"]?.jsonPrimitive?.contentOrNull) {
                "api" -> {
                    val url = obj["u"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val status = obj["s"]?.jsonPrimitive?.intOrNull ?: 200
                    val body = obj["b"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (body.length > 10) {
                        Log.d(TAG, "[$platform][$status][${body.length}B] ${url.take(140)}")
                        val ev = CapturedApiEvent(platform, url, status, body)
                        val dq = recentEvents.getOrPut(platform) { java.util.concurrent.ConcurrentLinkedDeque() }
                        dq.addLast(ev)
                        while (dq.size > 64) dq.pollFirst()
                        _capturedEvents.tryEmit(ev)
                    }
                }
                "res" -> {
                    val reqId = obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val payload = obj["p"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (reqId.isNotBlank()) {
                        pending.remove(reqId)?.deferred?.complete(payload)
                    }
                }
            }
        }
    }

    private fun buildStealthChromeUserAgent(rawUa: String): String {
        // 移除 Android WebView 特征 "; wv" 和 "Version/x.x "，伪装为系统原生 Mobile Chrome
        val cleaned = rawUa
            .replace(Regex(";\\s*wv(?=\\))"), "")
            .replace(Regex(";\\s*wv;"), ";")
            .replace(Regex("\\s*Version/\\d+\\.\\d+\\s*"), " ")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
        return if (cleaned.contains("Chrome/")) {
            cleaned
        } else {
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun getOrCreate(platform: String): WebView {
        return webViews.getOrPut(platform) {
            WebView(context).apply {
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    setGeolocationEnabled(true)
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    javaScriptCanOpenWindowsAutomatically = true
                    mediaPlaybackRequiresUserGesture = false
                    userAgentString = buildStealthChromeUserAgent(userAgentString)
                    // 彻底抹除所有 HTTP/XHR/Fetch 请求头里的 X-Requested-With: com.waimaihub.app
                    runCatching {
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(this, emptySet())
                        }
                    }
                }
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                // 不再调用 addJavascriptInterface("WaimaiAndroidBridge")，彻底消除 window 全局原生对象暴露
                webChromeClient = object : WebChromeClient() {
                    override fun onGeolocationPermissionsShowPrompt(
                        origin: String?,
                        callback: GeolocationPermissions.Callback?
                    ) {
                        callback?.invoke(origin, true, false)
                    }
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val url = request?.url?.toString() ?: return false
                        if (!url.startsWith("http://") && !url.startsWith("https://") && !url.startsWith("about:")) {
                            Log.d(TAG, "[$platform] blocked scheme redirect: ${url.take(100)}")
                            return true
                        }
                        if (platform == "meituan" && url.contains("guideDownload")) {
                            Log.d(TAG, "[meituan] blocked guideDownload redirect")
                            return true
                        }
                        return false
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        val u = url.orEmpty()
                        if (isLoginUrl(platform, u)) {
                            Log.d(TAG, "[$platform] login page detected, fail-fast pending actions: ${u.take(100)}")
                            failFastPending(platform, riskHit = false, loginHit = true, blockedUrl = u)
                        } else if (isRiskUrl(platform, u)) {
                            // 京东未登录时会先 302 经过 risk_handler 再跳 plogin，未持 pt_key/pt_pin 时绝不误判为风控滑块
                            if (platform == "jd" && !hasLoginCookie("jd")) {
                                Log.d(TAG, "[jd] risk_handler without login cookie, treating as login redirect: ${u.take(100)}")
                            } else {
                                Log.d(TAG, "[$platform] risk page detected, fail-fast pending actions: ${u.take(100)}")
                                failFastPending(platform, riskHit = true, loginHit = false, blockedUrl = u)
                            }
                        }
                        injectBridgeAndEnsurePort(platform, view, forceNewPort = true)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        injectBridgeAndEnsurePort(platform, view, forceNewPort = false)
                        CookieManager.getInstance().flush()
                    }
                }
                // 按需加载：冷启动时不主动并发请求三平台首页，避免开机白白消耗京东/美团风控配额
            }
        }
    }

    private fun failFastPending(platform: String, riskHit: Boolean, loginHit: Boolean, blockedUrl: String) {
        val safeUrl = blockedUrl.replace("\\", "\\\\").replace("\"", "\\\"")
        val err = if (riskHit) "risk_blocked" else "login_required"
        val payload = """{"ok":false,"data":{"riskHit":$riskHit,"loginHit":$loginHit,"blockedUrl":"$safeUrl"},"error":"$err"}"""
        pending.entries.filter { it.value.platform == platform }.forEach { entry ->
            pending.remove(entry.key)?.deferred?.complete(payload)
        }
    }

    private fun isRiskUrl(platform: String, rawUrl: String): Boolean {
        val url = rawUrl.lowercase()
        if (url.isBlank() || url == "about:blank") return false
        return when (platform) {
            "jd" -> url.contains("risk_handler") ||
                url.contains("cfe.m.jd.com/privatedomain") ||
                url.contains("captcha.jd.com") ||
                url.contains("aq.jd.com")
            "meituan" -> url.contains("verify.meituan.com") ||
                (url.contains("yoda") && (url.contains("verify") || url.contains("slider") || url.contains("captcha"))) ||
                url.contains("sec_verify") ||
                url.contains("meituan.com/v2/ext_api/page_data")
            "eleme" -> url.contains("baxia") ||
                url.contains("_____tmd_____") ||
                url.contains("punish") ||
                url.contains("sec.taobao.com")
            else -> false
        }
    }

    private fun isLoginUrl(platform: String, rawUrl: String): Boolean {
        val url = rawUrl.lowercase()
        if (url.isBlank() || url == "about:blank") return false
        return when (platform) {
            "jd" -> url.contains("plogin.m.jd.com") ||
                url.contains("passport.jd.com") ||
                url.contains("/user/login")
            "meituan" -> url.contains("passport.meituan.com") ||
                url.contains("account/unitivelogin") ||
                url.contains("/account/login")
            "eleme" -> url.contains("login.m.taobao.com") ||
                url.contains("login.taobao.com") ||
                url.contains("h5.ele.me/login") ||
                url.contains("passport.ele.me")
            else -> false
        }
    }

    /**
     * 检测指定平台 WebView 当前是否停留在风控/合规校验/滑块验证页
     */
    suspend fun isRiskPage(platform: String): Boolean = isRiskUrl(platform, getCurrentUrl(platform))

    /**
     * 检测指定平台 WebView 当前是否停留在登录/注册页（与风控滑块严格区分）
     */
    suspend fun isLoginPage(platform: String): Boolean = isLoginUrl(platform, getCurrentUrl(platform))

    suspend fun isBlockedPage(platform: String): Boolean = isRiskPage(platform) || isLoginPage(platform)

    suspend fun navigate(platform: String, url: String) {
        withContext(Dispatchers.Main) {
            wakePlatform(platform)
            val wv = getOrCreate(platform)
            wv.onResume()
            wv.loadUrl(url)
        }
    }

    suspend fun reload(platform: String) {
        withContext(Dispatchers.Main) {
            wakePlatform(platform)
            val wv = getOrCreate(platform)
            wv.onResume()
            wv.reload()
        }
    }

    suspend fun getCurrentUrl(platform: String): String = withContext(Dispatchers.Main) {
        getOrCreate(platform).url ?: ""
    }

    suspend fun evalJs(platform: String, js: String): String {
        val deferred = CompletableDeferred<String>()
        withContext(Dispatchers.Main) {
            wakePlatform(platform)
            val wv = getOrCreate(platform)
            wv.onResume()
            wv.evaluateJavascript(bridgeJs, null)
            wv.evaluateJavascript(js) { res ->
                deferred.complete(res ?: "null")
            }
        }
        return withTimeoutOrNull(6000L) { deferred.await() } ?: "null"
    }

    /**
     * 先记录起始时间戳再触发导航/动作，精准等待该平台匹配指定 URL 特征的最新一次 API 响应。
     */
    suspend fun awaitNextApi(
        platform: String,
        sinceTimestamp: Long,
        timeoutMs: Long = 9000L,
        urlPredicate: (String) -> Boolean
    ): CapturedApiEvent? = awaitNextApiEvent(platform, sinceTimestamp, timeoutMs) { ev ->
        urlPredicate(ev.url)
    }

    suspend fun awaitNextApiEvent(
        platform: String,
        sinceTimestamp: Long,
        timeoutMs: Long = 9000L,
        predicate: (CapturedApiEvent) -> Boolean
    ): CapturedApiEvent? {
        // 先检查 recentEvents 环形缓存，彻底消除两次 await 之间或解析/evalJs 期间到达的报文被 SharedFlow(replay=0) 丢弃的竞态！
        val buffered = recentEvents[platform]?.firstOrNull { ev ->
            ev.timestamp >= sinceTimestamp && predicate(ev)
        }
        if (buffered != null) return buffered

        return withTimeoutOrNull(timeoutMs) {
            capturedEvents
                .filter { ev ->
                    ev.platform == platform &&
                        ev.timestamp >= sinceTimestamp &&
                        predicate(ev)
                }
                .first()
        }
    }

    suspend fun invokeAction(
        platform: String,
        action: String,
        payloadJson: String,
        timeoutMs: Long = 12000L
    ): String {
        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<String>()
        pending[reqId] = PendingAction(platform, deferred)

        withContext(Dispatchers.Main) {
            wakePlatform(platform)
            val wv = getOrCreate(platform)
            wv.onResume()
            val escaped = payloadJson.replace("\\", "\\\\").replace("'", "\\'")
            injectBridgeAndEnsurePort(platform, wv, forceNewPort = false) {
                wv.evaluateJavascript("window.__waimaiInvoke('$reqId','$platform','$action','$escaped')", null)
            }
        }

        return try {
            withTimeout(timeoutMs) { deferred.await() }
        } finally {
            pending.remove(reqId)
        }
    }

    fun destroyAll() {
        sleepRunnables.values.forEach { mainHandler.removeCallbacks(it) }
        sleepRunnables.clear()
        activePorts.values.forEach { runCatching { it.close() } }
        activePorts.clear()
        webViews.values.forEach { it.destroy() }
        webViews.clear()
        pending.clear()
    }
}
