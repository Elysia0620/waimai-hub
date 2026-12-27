package com.waimaihub.app.xposed

import android.app.Activity
import android.app.ActivityOptions
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Base64
import android.view.View
import android.webkit.ValueCallback
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView
import android.webkit.WebViewClient
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.net.URLEncoder
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Tier 4 · 内嵌 LSPosed 协议直读模块入口（xposed_init）：
 * 1. 严格白名单：仅在美团 / 饿了么 / 淘宝 / 京东 6 个官方外卖 App（及自身状态自检）生效；
 * 2. 多引擎通用快筛 Hook：同时覆盖 org.json.JSONObject、Gson、Alibaba FastJson/FastJson2、
 *    JDJSON、MtopResponse.getBytedata() 与 OkHttp3 ResponseBody.string()，跨版本抗混淆；
 * 3. 所有 IPC 均在单线程守护线程池异步推送，绝不阻塞目标 App 主线程。
 */
class WaimaiXposedEntry : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "WaimaiXposed"
        private val BRIDGE_URI = Uri.parse("content://${XposedBridgeProvider.AUTHORITY}")

        private val PKG_TO_PLATFORM = mapOf(
            "com.sankuai.meituan" to "meituan",
            "com.sankuai.meituan.takeoutnew" to "meituan",
            "me.ele" to "eleme",
            "com.taobao.taobao" to "eleme",
            "com.jingdong.app.mall" to "jd",
            "com.jingdong.pdj" to "jd"
        )

        private val appRef = AtomicReference<Context?>(null)
        private val lastSentHash = AtomicLong(0L)
        private val lastSentTime = AtomicLong(0L)
        private val hookedWebClientClasses = ConcurrentHashMap.newKeySet<String>()
        private val activeWebPorts = Collections.synchronizedMap(WeakHashMap<WebView, WebMessagePort>())
        private val activePollSeq = Collections.synchronizedMap(WeakHashMap<Any, AtomicInteger>())
        @Volatile
        private var cachedGeoLat: Double = 0.0
        @Volatile
        private var cachedGeoLng: Double = 0.0
        @Volatile
        private var cachedGeoAt: Long = 0L
        @Volatile
        private var cachedGeoProvId: Int = 0
        @Volatile
        private var cachedGeoProvName: String = ""
        @Volatile
        private var cachedGeoCityId: Int = 0
        @Volatile
        private var cachedGeoCityName: String = ""
        @Volatile
        private var cachedGeoCountyId: Int = 0
        @Volatile
        private var cachedGeoCountyName: String = ""
        @Volatile
        private var cachedGeoTownId: Int = 0
        @Volatile
        private var cachedGeoTownName: String = ""
        @Volatile
        private var lastVdJdWebView: WeakReference<Any>? = null
        @Volatile
        private var lastVdJdAt: Long = 0L
        private const val WEB_PACKET_SEP = "\n__WM_SEP__\n"
        // 对应 hour.jd.com 前端公开模块 52492 的 AES-128-CBC 坐标封包参数（非用户密钥）
        private const val JD_GEO_AES_KEY = "8y/B?E(H+MbQeThW"
        private const val JD_GEO_AES_IV = "hWmZq4t7w!z%C*F)"
        private val dispatcher = Executors.newSingleThreadExecutor { r ->
            Thread(r, "waimaihub-xposed-ipc").apply { isDaemon = true }
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val pkg = lpparam.packageName ?: return

        if (pkg == "com.waimaihub.app") {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    "com.waimaihub.app.xposed.XposedStatusBridge",
                    lpparam.classLoader,
                    "isSelfHooked",
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            param.result = true
                        }
                    }
                )
            }
            return
        }

        val platform = PKG_TO_PLATFORM[pkg] ?: return
        val cl = lpparam.classLoader

        // 0. 后台虚拟屏跳板锁屏保护：仅当目标 Activity 正运行在无头虚拟屏（displayId > 0）时，
        //    自动将其内部 startActivityForResult 跳转锁定在同一个 displayId，彻底杜绝美团/饿了么/京东跳板切回主屏前台！
        //    （正常在主屏 displayId=0 使用官方 App 时完全零干预）
        hookVirtualDisplayLock()

        // 1. 捕获 Application Context 并上报心跳
        runCatching {
            XposedHelpers.findAndHookMethod(
                Application::class.java,
                "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val app = param.thisObject as? Context ?: return
                        if (appRef.compareAndSet(null, app.applicationContext)) {
                            sendPing(app.applicationContext)
                        }
                    }
                }
            )
        }

        // 2. org.json.JSONObject(String)
        runCatching {
            XposedHelpers.findAndHookConstructor(
                JSONObject::class.java,
                String::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val raw = param.args.firstOrNull() as? String ?: return
                        inspectAndForward(platform, raw)
                    }
                }
            )
        }

        // 3. Gson.fromJson(String, ...)
        hookStringArgMethods(cl, "com.google.gson.Gson", "fromJson", platform)

        // 4. Alibaba FastJson / FastJson2（饿了么 / 淘宝 / 京东主力 JSON 引擎）
        hookStringArgMethods(cl, "com.alibaba.fastjson.JSON", "parseObject", platform)
        hookStringArgMethods(cl, "com.alibaba.fastjson.JSON", "parse", platform)
        hookStringArgMethods(cl, "com.alibaba.fastjson2.JSON", "parseObject", platform)

        // 5. 京东自研 JDJSON
        hookStringArgMethods(cl, "com.jd.framework.json.JDJSON", "parseObject", platform)

        // 6. 阿里 MTOP 响应体（饿了么 / 淘宝闪购）
        runCatching {
            val mtopResp = XposedHelpers.findClassIfExists("mtopsdk.mtop.domain.MtopResponse", cl)
            if (mtopResp != null) {
                XposedBridge.hookAllMethods(
                    mtopResp,
                    "getBytedata",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val bytes = param.result as? ByteArray ?: return
                            if (bytes.size in 450..2_000_000) {
                                inspectAndForward(platform, String(bytes, Charsets.UTF_8))
                            }
                        }
                    }
                )
            }
        }

        // 7. OkHttp3 ResponseBody.string()（美团 / 京东 / 通用网络层）
        runCatching {
            val respBody = XposedHelpers.findClassIfExists("okhttp3.ResponseBody", cl)
            if (respBody != null) {
                XposedBridge.hookAllMethods(
                    respBody,
                    "string",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val raw = param.result as? String ?: return
                            inspectAndForward(platform, raw)
                        }
                    }
                )
            }
        }

        // 7b. 美团自研 Retrofit 与 NVNetwork/Shark 原生网络层直读：
        //     美团 native 外卖菜单走 v8/v9/v10 poi/food、原生搜店走 v11/search/globalpage，
        //     响应类是 com.sankuai.meituan.retrofit2.ResponseBody 与 com.dianping.nvnetwork.Response，
        //     不经过标准 okhttp3.ResponseBody 或 org.json.JSONObject，因此此前 LSPosed 一条 native 菜单都没抓到。
        if (platform == "meituan") {
            // 虚拟屏内的输入框禁止弹软键盘（副屏 EditText.requestFocus 会触发主屏 IME 弹窗与焦点抢占，软键盘也根本投不到副屏）
            runCatching {
                val immCls = android.view.inputmethod.InputMethodManager::class.java
                val immHook = object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val view = param.args.firstOrNull() as? android.view.View ?: return
                        if (isViewOnVirtualDisplay(view)) {
                            param.result = false
                        }
                    }
                }
                immCls.declaredMethods.filter { it.name == "showSoftInput" }.forEach { m ->
                    runCatching { XposedBridge.hookMethod(m, immHook) }
                }
            }
            runCatching {
                val mtBody = XposedHelpers.findClassIfExists("com.sankuai.meituan.retrofit2.ResponseBody", cl)
                if (mtBody != null) {
                    XposedBridge.hookAllMethods(
                        mtBody,
                        "string",
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                val raw = param.result as? String ?: return
                                if (raw.length >= 200) inspectAndForward(platform, raw)
                            }
                        }
                    )
                }
            }.onFailure { XposedBridge.log("$TAG hook mt retrofit body err: ${it.message}") }

            runCatching {
                val nvResp = XposedHelpers.findClassIfExists("com.dianping.nvnetwork.Response", cl)
                if (nvResp != null) {
                    val originalUrlMethod = runCatching { nvResp.getMethod("originalUrl") }.getOrNull()
                    val recentNvObjIds = ConcurrentHashMap<Int, Long>()
                    val nvHook = object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val bytes = param.result as? ByteArray ?: return
                            if (bytes.size < 200 || bytes.size > 4_000_000) return
                            val thisObj = param.thisObject
                            var urlHint = ""
                            if (originalUrlMethod != null && thisObj != null) {
                                runCatching {
                                    urlHint = (originalUrlMethod.invoke(thisObj) as? String).orEmpty()
                                }
                            }
                            // 先按 URL 预筛再解压 GZIP：避免美团前台正常浏览时把首页/团购/埋点等无关 GZIP 响应全量同步解压造成卡顿
                            if (urlHint.isNotBlank()) {
                                val u = urlHint.lowercase()
                                val relevant = u.contains("poi/food") ||
                                    u.contains("menuproducts") ||
                                    u.contains("search/globalpage") ||
                                    u.contains("waimai") ||
                                    u.contains("takeout")
                                if (!relevant) return
                            }
                            // 同一 Response 对象被 result()/rawData() 连续调用时，3 秒内只解压一次
                            if (thisObj != null) {
                                val objId = System.identityHashCode(thisObj)
                                val now = System.currentTimeMillis()
                                val prevTs = recentNvObjIds.put(objId, now)
                                if (prevTs != null && now - prevTs < 3000L) return
                                if (recentNvObjIds.size > 128) {
                                    recentNvObjIds.entries.removeIf { now - it.value > 10_000L }
                                }
                            }
                            val text = extractJsonFromBytes(bytes) ?: return
                            inspectAndForward(platform, text, urlHint)
                        }
                    }
                    XposedBridge.hookAllMethods(nvResp, "result", nvHook)
                    XposedBridge.hookAllMethods(nvResp, "rawData", nvHook)
                }
            }.onFailure { XposedBridge.log("$TAG hook nvnetwork Response err: ${it.message}") }
        }

        // 8. 官方 App 全内核内嵌 WebView 统一嗅探：
        //    覆盖标准 android.webkit.WebView + 京东 DongCore (XWebView / JDWebView) + 美团 TitansWebView / MTWebView + 饿了么 AppUCWebView！
        //    采用通用 evaluateJavascript 队列拉取（零 addJavascriptInterface、不依赖 WebMessageChannel），彻底兼容自研内核！
        hookInAppWebViews(platform, cl)

        // 9. 京东虚拟屏专用地址桥 Hook：拦截 JDAddressCacheModule/getAddressCache 与 JDAddressModule/getLocationAddress，
        //    防止虚拟屏上原生地址桥超时 5 秒后跌入 hour.jd.com 硬编码北京朝阳公园（1-72-55674-0）兜底。
        if (platform == "jd") {
            hookJdRouterBridge(cl)
        }
    }

    private data class ResolvedJdGeo(
        val lat: Double,
        val lng: Double,
        val provinceId: Int,
        val provinceName: String,
        val cityId: Int,
        val cityName: String,
        val countyId: Int,
        val countyName: String,
        val townId: Int,
        val townName: String
    ) {
        val hasArea: Boolean get() = provinceId > 0 && cityId > 0
        fun area(sep: String): String = if (hasArea) "$provinceId$sep$cityId$sep$countyId$sep$townId" else ""
    }

    private fun computeJdGeoAes(lat: Double, lng: Double): String = runCatching {
        val plain = """{"lat":$lat,"lng":$lng}"""
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(JD_GEO_AES_KEY.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec(JD_GEO_AES_IV.toByteArray(Charsets.UTF_8))
        )
        val b64 = Base64.encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        URLEncoder.encode(b64, "UTF-8")
    }.getOrDefault("")

    private fun reflectField(obj: Any?, name: String): Any? {
        if (obj == null) return null
        var c: Class<*>? = obj.javaClass
        while (c != null && c != Any::class.java) {
            runCatching {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                return f.get(obj)
            }
            c = c.superclass
        }
        return null
    }

    private fun resolveRouterTargetView(bridgeObj: Any?): Any? {
        reflectField(bridgeObj, "xWinView")?.let { return it }
        reflectField(bridgeObj, "webView")?.let { return it }
        val binder = reflectField(bridgeObj, "webUiBinder")
        if (binder != null) {
            runCatching {
                val m = binder.javaClass.getMethod("getJdWebView")
                m.invoke(binder)?.let { return it }
            }
        }
        return lastVdJdWebView?.get()
    }

    private fun hookJdRouterBridge(cl: ClassLoader) {
        val classes = listOf(
            "com.jingdong.common.web.javainterface.impl.JDAppUnite",
            "com.jd.libs.xwin.interfaces.plugin.JDAppUnite2"
        )
        for (clsName in classes) {
            runCatching {
                val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return@runCatching
                val hook = object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val jsonStr = param.args?.firstOrNull() as? String ?: return
                        if (!jsonStr.contains("JDAddressCacheModule/getAddressCache") &&
                            !jsonStr.contains("JDAddressModule/getLocationAddress")
                        ) return
                        val targetView = resolveRouterTargetView(param.thisObject)
                        val recentVd = (System.currentTimeMillis() - lastVdJdAt) < 18_000L
                        if (!isViewOnVirtualDisplay(targetView) && !recentVd) return

                        val reqObj = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return
                        val rawCb = reqObj.optString("callBackName", "").ifBlank {
                            reqObj.optString("callBackId", "")
                        }.removePrefix("window.")
                        if (rawCb.isBlank()) return

                        val view = (targetView as? View) ?: (lastVdJdWebView?.get() as? View) ?: return
                        view.context?.applicationContext?.let { appCtx ->
                            appRef.compareAndSet(null, appCtx)
                        }
                        val geo = resolveGeoForUrl("") ?: return
                        if (!geo.hasArea) return
                        val evalTarget: Any = view

                        val shortAddr = geo.townName.ifBlank { geo.countyName }.ifBlank { geo.cityName }
                        val detailAddr = (geo.countyName + geo.townName).ifBlank { shortAddr }
                        val fullAddr = geo.provinceName + geo.cityName + geo.countyName + geo.townName
                        val respPayload = JSONObject().apply {
                            put("status", "0")
                            put("data", JSONObject().apply {
                                put("provinceId", geo.provinceId)
                                put("provinceName", geo.provinceName)
                                put("cityId", geo.cityId)
                                put("cityName", geo.cityName)
                                put("countyId", geo.countyId)
                                put("countyName", geo.countyName)
                                put("townId", geo.townId)
                                put("townName", geo.townName)
                                put("latitude", geo.lat)
                                put("longitude", geo.lng)
                                put("lat", geo.lat)
                                put("lng", geo.lng)
                                put("latitudeString", geo.lat.toString())
                                put("longitudeString", geo.lng.toString())
                                put("addressDetail", detailAddr)
                                put("shortAddress", shortAddr)
                                put("shortAddressName", shortAddr)
                                put("fullAddress", fullAddr)
                                put("area", geo.area("_"))
                                put("addressId", 0)
                            })
                        }.toString()

                        val cbLit = JSONObject.quote(rawCb)
                        val respLit = JSONObject.quote(respPayload)
                        val invokeJs = "(function(){try{var fn=window[$cbLit];if(typeof fn==='function'){fn($respLit);}}catch(e){}})()"
                        param.result = null
                        view.post { evalJsUniversal(evalTarget, invokeJs, null) }

                        val diag = JSONObject().apply {
                            put("bridge", clsName.substringAfterLast('.'))
                            put("cb", rawCb)
                            put("area", geo.area("-"))
                            put("lat", geo.lat)
                            put("lng", geo.lng)
                        }.toString()
                        inspectAndForward("jd", diag, "__DIAG__:ROUTER")
                    }
                }
                XposedBridge.hookAllMethods(cls, "callRouterModuleWithParams", hook)
                XposedBridge.hookAllMethods(cls, "callSyncRouterModuleWithParams", hook)
            }
        }
    }

    private fun isTakeoutWebUrl(platform: String, url: String?, onVirtualDisplay: Boolean = false): Boolean {
        if (url.isNullOrBlank()) return false
        val u = url.lowercase()
        if (onVirtualDisplay && (u.startsWith("http://") || u.startsWith("https://"))) {
            if (u.contains("jd.com") || u.contains("meituan.com") || u.contains("ele.me")) return true
        }
        return when (platform) {
            "jd" -> u.contains("hour.jd.com") || u.contains("daojia.jd.com")
            "meituan" -> u.contains("waimai.meituan.com") || u.contains("meituan.com/waimai")
            "eleme" -> u.contains("h5.ele.me") || u.contains("ele.me/")
            else -> false
        }
    }

    private fun isViewOnVirtualDisplay(viewObj: Any?): Boolean {
        val v = viewObj as? View ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val d1 = runCatching { v.display?.displayId ?: 0 }.getOrDefault(0)
            if (d1 > 0) return true
            var ctx: Context? = v.context
            var hops = 0
            while (ctx != null && hops < 8) {
                val d = runCatching { ctx.display?.displayId ?: 0 }.getOrDefault(0)
                if (d > 0) return true
                ctx = if (ctx is ContextWrapper) ctx.baseContext else null
                hops++
            }
        }
        return false
    }

    private fun hookInAppWebViews(platform: String, cl: ClassLoader) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        // A. 标准 android.webkit.WebView
        runCatching {
            XposedHelpers.findAndHookMethod(
                WebView::class.java,
                "setWebViewClient",
                WebViewClient::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val client = param.args.firstOrNull() as? WebViewClient ?: return
                        hookWebClientClass(platform, client.javaClass)
                    }
                }
            )
        }
        hookWebContainerLoadUrl(platform, WebView::class.java)

        // B. 京东 DongCore (XWebView / JDWebView)、美团 (TitansWebView / MTWebView)、饿了么 (AppUCWebView)
        val customWebClasses = when (platform) {
            "jd" -> listOf(
                "com.jd.libs.xwin.widget.XWebView",
                "com.jingdong.sdk.jweb.JDWebView"
            )
            "meituan" -> listOf(
                "com.dianping.titans.widget.TitansWebView",
                "com.meituan.mtwebkit.MTWebView"
            )
            "eleme" -> listOf(
                "me.ele.component.webcontainer.view.AppUCWebView"
            )
            else -> emptyList()
        }
        for (clsName in customWebClasses) {
            runCatching {
                val cls = XposedHelpers.findClassIfExists(clsName, cl)
                if (cls != null) {
                    hookWebContainerLoadUrl(platform, cls)
                }
            }
        }
    }

    private fun hookWebContainerLoadUrl(platform: String, cls: Class<*>) {
        runCatching {
            XposedBridge.hookAllMethods(
                cls,
                "loadUrl",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val target = param.thisObject ?: return
                        val url = param.args?.firstOrNull() as? String ?: return
                        (target as? View)?.context?.applicationContext?.let { appCtx ->
                            if (appRef.compareAndSet(null, appCtx)) {
                                sendPing(appCtx)
                            }
                        }
                        val onVd = isViewOnVirtualDisplay(target)
                        if (platform == "jd" && (onVd || url.contains("_wmlat="))) {
                            lastVdJdWebView = WeakReference(target)
                            lastVdJdAt = System.currentTimeMillis()
                        }
                        if (!isTakeoutWebUrl(platform, url, onVd)) return
                        startUniversalWebSniffer(platform, target, url, onVd)
                    }
                }
            )
        }
    }

    private fun hookWebClientClass(platform: String, cls: Class<*>) {
        val key = "$platform:${cls.name}"
        if (!hookedWebClientClasses.add(key)) return
        runCatching {
            XposedHelpers.findAndHookMethod(
                cls,
                "onPageStarted",
                WebView::class.java,
                String::class.java,
                Bitmap::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val wv = param.args[0] as? WebView ?: return
                        val url = param.args[1] as? String ?: return
                        val onVd = isViewOnVirtualDisplay(wv)
                        if (isTakeoutWebUrl(platform, url, onVd)) {
                            startUniversalWebSniffer(platform, wv, url, onVd)
                        }
                    }
                }
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                cls,
                "onPageFinished",
                WebView::class.java,
                String::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val wv = param.args[0] as? WebView ?: return
                        val url = param.args[1] as? String ?: return
                        val onVd = isViewOnVirtualDisplay(wv)
                        if (isTakeoutWebUrl(platform, url, onVd)) {
                            injectSnifferOnce(platform, wv, url, onVd)
                        }
                    }
                }
            )
        }
    }

    private fun evalJsUniversal(target: Any, js: String, callback: ((String?) -> Unit)? = null) {
        val cb = ValueCallback<String> { res -> callback?.invoke(res) }
        if (target is WebView) {
            runCatching { target.evaluateJavascript(js, cb) }
            return
        }
        val twoArgOk = runCatching {
            val m = target.javaClass.getMethod("evaluateJavascript", String::class.java, ValueCallback::class.java)
            m.invoke(target, js, cb)
            true
        }.getOrDefault(false)
        if (!twoArgOk && callback == null) {
            runCatching {
                val m = target.javaClass.getMethod("evaluateJavascript", String::class.java)
                m.invoke(target, js)
            }
        }
    }

    private fun injectSnifferOnce(platform: String, target: Any, url: String, onVirtualDisplay: Boolean) {
        val js = buildWebSnifferJs(platform, onVirtualDisplay, url)
        evalJsUniversal(target, js, null)
    }

    private fun startUniversalWebSniffer(platform: String, target: Any, url: String, onVirtualDisplay: Boolean) {
        val view = target as? View ?: return
        val seqCounter = synchronized(activePollSeq) {
            activePollSeq.getOrPut(target) { AtomicInteger(0) }
        }
        val mySeq = seqCounter.incrementAndGet()
        val ref = WeakReference(target)

        // 精准命中 DongCore / Chromium 的 commitReceived(~87ms) -> DOMContentLoaded(~448ms) 窗口，确保在首屏搜索/菜单 XHR 发出前挂载钩子
        val injectDelays = longArrayOf(0L, 60L, 160L, 360L, 750L, 1500L, 2800L)
        for (delayMs in injectDelays) {
            view.postDelayed({
                val cur = ref.get() ?: return@postDelayed
                if (seqCounter.get() != mySeq) return@postDelayed
                val vdNow = onVirtualDisplay || isViewOnVirtualDisplay(cur) || url.contains("_wmlat=")
                injectSnifferOnce(platform, cur, url, vdNow)
            }, delayMs)
        }

        val popJs = "(function(){try{var q=window.__WM_XP_Q__;return (q&&q.length)?q.shift():'';}catch(e){return '';}})()"
        val deadline = System.currentTimeMillis() + if (onVirtualDisplay) 14000L else 10000L

        fun schedulePoll(delayMs: Long) {
            view.postDelayed({
                val cur = ref.get() ?: return@postDelayed
                if (seqCounter.get() != mySeq || System.currentTimeMillis() > deadline) return@postDelayed
                evalJsUniversal(cur, popJs) { rawVal ->
                    val decoded = unquoteJsJsonString(rawVal)
                    if (decoded.isNotEmpty()) {
                        val idx = decoded.indexOf(WEB_PACKET_SEP)
                        if (idx > 0) {
                            val u = decoded.substring(0, idx)
                            val b = decoded.substring(idx + WEB_PACKET_SEP.length)
                            inspectAndForward(platform, b, u)
                        }
                        schedulePoll(80L)
                    } else {
                        schedulePoll(360L)
                    }
                }
            }, delayMs)
        }
        schedulePoll(240L)
    }

    private fun unquoteJsJsonString(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null" || raw == "\"\"") return ""
        val s = raw.trim()
        if (s.length < 2 || s.first() != '"' || s.last() != '"') return ""
        val sb = StringBuilder(s.length)
        var i = 1
        val end = s.length - 1
        while (i < end) {
            val c = s[i]
            if (c == '\\' && i + 1 < end) {
                when (val n = s[i + 1]) {
                    '"' -> { sb.append('"'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    '/' -> { sb.append('/'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'b' -> { sb.append('\b'); i += 2 }
                    'f' -> { sb.append('\u000C'); i += 2 }
                    'u' -> {
                        if (i + 5 < end) {
                            val hex = s.substring(i + 2, i + 6)
                            val code = hex.toIntOrNull(16)
                            if (code != null) {
                                sb.append(code.toChar())
                                i += 6
                            } else {
                                sb.append(c); i++
                            }
                        } else {
                            sb.append(c); i++
                        }
                    }
                    else -> { sb.append(n); i += 2 }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    private fun resolveGeoForUrl(url: String): ResolvedJdGeo? {
        val latM = Regex("""_wmlat=(-?\d+(?:\.\d+)?)""").find(url)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        val lngM = Regex("""_wmlng=(-?\d+(?:\.\d+)?)""").find(url)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        val now = System.currentTimeMillis()
        val hasFreshArea = cachedGeoProvId > 0 && cachedGeoCityId > 0 && (now - cachedGeoAt < 30_000L)
        if (latM != null && lngM != null && (latM != 0.0 || lngM != 0.0)) {
            val sameCoord = kotlin.math.abs(latM - cachedGeoLat) < 0.001 && kotlin.math.abs(lngM - cachedGeoLng) < 0.001
            if (sameCoord && hasFreshArea) {
                return ResolvedJdGeo(
                    lat = latM, lng = lngM,
                    provinceId = cachedGeoProvId, provinceName = cachedGeoProvName,
                    cityId = cachedGeoCityId, cityName = cachedGeoCityName,
                    countyId = cachedGeoCountyId, countyName = cachedGeoCountyName,
                    townId = cachedGeoTownId, townName = cachedGeoTownName
                )
            }
        } else if ((cachedGeoLat != 0.0 || cachedGeoLng != 0.0) && hasFreshArea) {
            return ResolvedJdGeo(
                lat = cachedGeoLat, lng = cachedGeoLng,
                provinceId = cachedGeoProvId, provinceName = cachedGeoProvName,
                cityId = cachedGeoCityId, cityName = cachedGeoCityName,
                countyId = cachedGeoCountyId, countyName = cachedGeoCountyName,
                townId = cachedGeoTownId, townName = cachedGeoTownName
            )
        }

        val ctx = appRef.get()
        if (ctx != null) {
            val arg = if (latM != null && lngM != null && (latM != 0.0 || lngM != 0.0)) "$latM,$lngM" else null
            val b = runCatching {
                ctx.contentResolver.call(BRIDGE_URI, XposedBridgeProvider.METHOD_GET_GEO, arg, null)
            }.getOrNull()
            val la = latM ?: (b?.getDouble("lat", 0.0) ?: 0.0)
            val lo = lngM ?: (b?.getDouble("lng", 0.0) ?: 0.0)
            if (la != 0.0 || lo != 0.0) {
                cachedGeoLat = la
                cachedGeoLng = lo
                cachedGeoProvId = b?.getInt("provinceId", 0) ?: cachedGeoProvId
                cachedGeoProvName = b?.getString("provinceName").orEmpty().ifBlank { cachedGeoProvName }
                cachedGeoCityId = b?.getInt("cityId", 0) ?: cachedGeoCityId
                cachedGeoCityName = b?.getString("cityName").orEmpty().ifBlank { cachedGeoCityName }
                cachedGeoCountyId = b?.getInt("countyId", 0) ?: cachedGeoCountyId
                cachedGeoCountyName = b?.getString("countyName").orEmpty().ifBlank { cachedGeoCountyName }
                cachedGeoTownId = b?.getInt("townId", 0) ?: cachedGeoTownId
                cachedGeoTownName = b?.getString("townName").orEmpty().ifBlank { cachedGeoTownName }
                cachedGeoAt = now
                return ResolvedJdGeo(
                    lat = la, lng = lo,
                    provinceId = cachedGeoProvId, provinceName = cachedGeoProvName,
                    cityId = cachedGeoCityId, cityName = cachedGeoCityName,
                    countyId = cachedGeoCountyId, countyName = cachedGeoCountyName,
                    townId = cachedGeoTownId, townName = cachedGeoTownName
                )
            }
        }
        if (latM != null && lngM != null && (latM != 0.0 || lngM != 0.0)) {
            cachedGeoLat = latM
            cachedGeoLng = lngM
            cachedGeoAt = now
            return ResolvedJdGeo(latM, lngM, cachedGeoProvId, cachedGeoProvName, cachedGeoCityId, cachedGeoCityName, cachedGeoCountyId, cachedGeoCountyName, cachedGeoTownId, cachedGeoTownName)
        }
        return null
    }

    private fun buildWebSnifferJs(platform: String, onVirtualDisplay: Boolean, pageUrl: String): String {
        val fromWmVd = onVirtualDisplay || pageUrl.contains("_wmlat=")
        val autoStepJd = platform == "jd" && fromWmVd && pageUrl.contains("msstore", ignoreCase = true)
        val geo = if (fromWmVd) resolveGeoForUrl(pageUrl) else null
        val wmLat = geo?.lat ?: 0.0
        val wmLng = geo?.lng ?: 0.0
        val enableGeoSync = fromWmVd && wmLat != 0.0 && wmLng != 0.0
        val userInBeijing = wmLat in 39.4..40.6 && wmLng in 115.7..117.2
        val wmGeoAes = if (enableGeoSync && platform == "jd") computeJdGeoAes(wmLat, wmLng) else ""
        val wmAreaDash = if (geo != null && geo.hasArea) geo.area("-") else ""
        val wmAreaUnder = if (geo != null && geo.hasArea) geo.area("_") else ""
        val wmAreaComma = if (geo != null && geo.hasArea) geo.area(",") else ""
        val wmProvId = geo?.provinceId ?: 0
        val wmCityId = geo?.cityId ?: 0
        val wmCountyId = geo?.countyId ?: 0
        val wmTownId = geo?.townId ?: 0
        val wmProvLit = JSONObject.quote(geo?.provinceName.orEmpty())
        val wmCityLit = JSONObject.quote(geo?.cityName.orEmpty())
        return """
            (function(){
              try{
                if(!window.__WM_XP_Q__){
                  Object.defineProperty(window,'__WM_XP_Q__',{value:[],enumerable:false,configurable:true,writable:true});
                }
                var sendCap=function(u,b){
                  try{
                    var isDiag=String(u||'').indexOf('__DIAG__')===0;
                    if(!b||(!isDiag&&b.length<80))return;
                    var t=b.trim();
                    if(!(t[0]==='{'||t[0]==='['||/^[a-zA-Z0-9_${'$'}]+\s*\(\s*[\{\[]/.test(t)))return;
                    var pkt=String(u||'')+'\n__WM_SEP__\n'+t.slice(0,3000000);
                    var q=window.__WM_XP_Q__;
                    if(q&&q.length<48){q.push(pkt);}
                  }catch(e){}
                };
                if(${if (enableGeoSync) "true" else "false"}){
                  var wmLat=$wmLat, wmLng=$wmLng, userInBj=${if (userInBeijing) "true" else "false"};
                  if(!window.__WM_XP_GEO__ && navigator && navigator.geolocation){
                    Object.defineProperty(window,'__WM_XP_GEO__',{value:true,enumerable:false,configurable:true});
                    var mkPos=function(){return {coords:{latitude:wmLat,longitude:wmLng,accuracy:25,altitude:null,altitudeAccuracy:null,heading:null,speed:null},timestamp:Date.now()};};
                    try{
                      navigator.geolocation.getCurrentPosition=function(ok){setTimeout(function(){ok&&ok(mkPos());},20);};
                      navigator.geolocation.watchPosition=function(ok){setTimeout(function(){ok&&ok(mkPos());},20);return 1;};
                    }catch(e){}
                  }
                  if('${platform}'==='jd' && !userInBj && !window.__WM_XP_STR__){
                    Object.defineProperty(window,'__WM_XP_STR__',{value:true,enumerable:false,configurable:true});
                    // 清理京东默认北京 ipLoc-djd=1-72-... Cookie 及本地缓存的北京默认地址，防止 hour.jd.com 沿用 1-72-55674-0
                    try{
                      var hadBjCk=!!(document.cookie && /ipLoc-djd=1[-_]72/.test(document.cookie));
                      if(hadBjCk){
                        document.cookie='ipLoc-djd=; path=/; domain=.jd.com; expires=Thu, 01 Jan 1970 00:00:00 GMT';
                        document.cookie='ipLoc-djd=; path=/; expires=Thu, 01 Jan 1970 00:00:00 GMT';
                      }
                      var clearedLs=[];
                      var cleanSt=function(st,pfx){
                        try{
                          if(!st)return;
                          for(var si=st.length-1;si>=0;si--){
                            var sk=st.key(si);
                            if(!sk)continue;
                            var sv=String(st.getItem(sk)||'');
                            if(/1[-_]72[-_]55674|39\.944|朝阳区/.test(sv)){
                              st.removeItem(sk);
                              clearedLs.push(pfx+sk);
                            }
                          }
                        }catch(e){}
                      };
                      cleanSt(window.localStorage,'L:');
                      cleanSt(window.sessionStorage,'S:');
                      if(hadBjCk||clearedLs.length){
                        sendCap('__DIAG__:CLEAN',JSON.stringify({hadBjCk:hadBjCk,cleared:clearedLs.slice(0,12)}));
                      }
                    }catch(e){}
                    var origStr=JSON.stringify;
                    var wmGeoAes='$wmGeoAes';
                    var wmAreaDash='$wmAreaDash', wmAreaUnder='$wmAreaUnder', wmAreaComma='$wmAreaComma';
                    var wmProvId=$wmProvId, wmCityId=$wmCityId, wmCountyId=$wmCountyId, wmTownId=$wmTownId;
                    var wmProvName=$wmProvLit, wmCityName=$wmCityLit;
                    var latKeys=['latitude','lat','userLat','geoLat','lbsLat'];
                    var lngKeys=['longitude','lng','lon','userLng','geoLng','lbsLng'];
                    var isBj=function(la,lo){var a=Number(la),o=Number(lo);return isFinite(a)&&isFinite(o)&&a>39.4&&a<40.6&&o>115.7&&o<117.2;};
                    var isEmptyC=function(v){return v===null||v===undefined||v===''||Number(v)===0;};
                    var isBjArea=function(v){return typeof v==='string' && /^1[-_,]72/.test(v);};
                    var fmtArea=function(orig){
                      if(!wmAreaDash)return orig;
                      var s=String(orig||'');
                      if(s.indexOf('_')>=0)return wmAreaUnder;
                      if(s.indexOf(',')>=0)return wmAreaComma;
                      return wmAreaDash;
                    };
                    var patchObj=function(obj,d){
                      if(!obj||typeof obj!=='object'||Array.isArray(obj)||d>4)return obj;
                      var laK=null,loK=null;
                      for(var i=0;i<latKeys.length;i++){if(latKeys[i] in obj){laK=latKeys[i];break;}}
                      for(var j=0;j<lngKeys.length;j++){if(lngKeys[j] in obj){loK=lngKeys[j];break;}}
                      var cp=null;
                      if(laK&&loK&&(isBj(obj[laK],obj[loK])||(isEmptyC(obj[laK])&&isEmptyC(obj[loK])))){
                        cp=Object.assign({},obj);
                        cp[laK]=typeof obj[laK]==='string'?String(wmLat):wmLat;
                        cp[loK]=typeof obj[loK]==='string'?String(wmLng):wmLng;
                        if('geo' in cp && wmGeoAes)cp.geo=wmGeoAes;
                        if('area' in cp && isBjArea(cp.area) && wmAreaDash)cp.area=fmtArea(cp.area);
                        if('posAreaId' in cp && isBjArea(cp.posAreaId) && wmAreaDash)cp.posAreaId=fmtArea(cp.posAreaId);
                        if('areaCode' in cp && isBjArea(cp.areaCode) && wmAreaDash)cp.areaCode=fmtArea(cp.areaCode);
                        if('provinceId' in cp && String(cp.provinceId)==='1' && wmProvId>0)cp.provinceId=typeof cp.provinceId==='string'?String(wmProvId):wmProvId;
                        if('cityId' in cp && String(cp.cityId)==='72' && wmCityId>0)cp.cityId=typeof cp.cityId==='string'?String(wmCityId):wmCityId;
                        if('countyId' in cp && String(cp.countyId)==='55674' && wmCountyId>0)cp.countyId=typeof cp.countyId==='string'?String(wmCountyId):wmCountyId;
                        if('townId' in cp && wmTownId>0)cp.townId=typeof cp.townId==='string'?String(wmTownId):wmTownId;
                        if('provinceName' in cp && /北京/.test(String(cp.provinceName)) && wmProvName)cp.provinceName=wmProvName;
                        if('cityName' in cp && /北京|朝阳/.test(String(cp.cityName)) && wmCityName)cp.cityName=wmCityName;
                        if('city' in cp && /北京|朝阳/.test(String(cp.city)) && wmCityName)cp.city=wmCityName;
                        if('addressId' in cp && (String(cp.addressId)==='0'||String(cp.addressId)==='4551928385'))delete cp.addressId;
                      } else if((('area' in obj && isBjArea(obj.area)) || ('posAreaId' in obj && isBjArea(obj.posAreaId))) && wmAreaDash){
                        cp=Object.assign({},obj);
                        if('area' in cp && isBjArea(cp.area))cp.area=fmtArea(cp.area);
                        if('posAreaId' in cp && isBjArea(cp.posAreaId))cp.posAreaId=fmtArea(cp.posAreaId);
                      }
                      var src=cp||obj;
                      var ks=Object.keys(src);
                      for(var k=0;k<ks.length;k++){
                        var v=src[ks[k]];
                        if(v&&typeof v==='object'&&!Array.isArray(v)){
                          var nv=patchObj(v,d+1);
                          if(nv!==v){if(!cp)cp=Object.assign({},obj);cp[ks[k]]=nv;}
                        }
                      }
                      return cp||obj;
                    };
                    JSON.stringify=function(val,rep,sp){
                      try{
                        if(val&&typeof val==='object'&&!Array.isArray(val)){
                          var p=patchObj(val,0);
                          if(p!==val)return origStr.call(this,p,rep,sp);
                        }
                      }catch(e){}
                      return origStr.apply(this,arguments);
                    };
                  }
                }
                var matchUrl=function(u){
                  if(!u||typeof u!=='string')return false;
                  return /search_lbsChannelSearch|getShopMainFloor|shop_bpaas_prodlist|shop_bpaas_popup_storeCoupon|address_cmpnt_queryCurrentAddress|m_address_cmpnt_completionAddressInfo|openh5\/search\/globalpage|openh5\/v2\/poi\/food|openh5\/poi\/menuproducts|openh5\/poi\/info|mtop\.relationrecommend|mtop\.alsc\.waimai\.store/i.test(u);
                };
                var enrich=function(rawUrl,body){
                  try{
                    var u=String(rawUrl||'');
                    if(!/api\.m\.jd\.com/i.test(u)||/functionId=/i.test(u)||!body)return u;
                    var bs='';
                    if(typeof body==='string')bs=body;
                    else if(typeof URLSearchParams!=='undefined'&&body instanceof URLSearchParams)bs=body.toString();
                    else if(typeof FormData!=='undefined'&&body instanceof FormData&&body.get){var fv=body.get('functionId');if(fv)bs='functionId='+encodeURIComponent(String(fv));}
                    var m=bs.match(/(?:^|&)functionId=([A-Za-z0-9_.-]+)/)||bs.match(/"functionId"\s*:\s*"([A-Za-z0-9_.-]+)"/);
                    if(m&&m[1])return u+(u.indexOf('?')>=0?'&':'?')+'__fn='+encodeURIComponent(m[1]);
                  }catch(e){}
                  return String(rawUrl||'');
                };
                if(!window.__WM_XP_NET__){
                  Object.defineProperty(window,'__WM_XP_NET__',{value:true,enumerable:false,configurable:true});
                    var bodyPreview=function(b){
                      try{
                        if(!b)return '';
                        if(typeof b==='string')return b.slice(0,380);
                        if(typeof URLSearchParams!=='undefined'&&b instanceof URLSearchParams)return b.toString().slice(0,380);
                      }catch(e){}
                      return '';
                    };
                    if(window.fetch){
                      var of=window.fetch;
                      window.fetch=function(input,init){
                        var ru=typeof input==='string'?input:(input&&input.url)||'';
                        var bRaw=init&&init.body;
                        var u=enrich(ru,bRaw);
                        if(/search_lbsChannelSearch/i.test(u)){
                          sendCap('__DIAG__:'+u,JSON.stringify({via:'fetch',geoOn:${if (enableGeoSync) "true" else "false"},lat:$wmLat,lng:$wmLng,req:bodyPreview(bRaw)}));
                        }
                        return of.apply(this,arguments).then(function(res){
                          if(matchUrl(u)||/search_lbsChannelSearch/i.test(u)){
                            res.clone().text().then(function(txt){
                              if(/search_lbsChannelSearch/i.test(u)){
                                sendCap('__DIAG__:RESP:'+u,JSON.stringify({via:'fetch',st:res.status,len:(txt||'').length,head:(txt||'').slice(0,280)}));
                              }
                              if(matchUrl(u))sendCap(u,txt);
                            }).catch(function(){});
                          }
                          return res;
                        });
                      };
                    }
                    var X=window.XMLHttpRequest;
                    if(X&&X.prototype){
                      var oo=X.prototype.open,os=X.prototype.send;
                      X.prototype.open=function(m,u){this.__wmxu=u;return oo.apply(this,arguments);};
                      X.prototype.send=function(body){
                        var u=enrich(this.__wmxu,body);
                        if(/search_lbsChannelSearch/i.test(u)){
                          sendCap('__DIAG__:'+u,JSON.stringify({via:'xhr',geoOn:${if (enableGeoSync) "true" else "false"},lat:$wmLat,lng:$wmLng,req:bodyPreview(body)}));
                        }
                        this.addEventListener('load',function(){
                          try{
                            var rt=this.responseText||'';
                            if(/search_lbsChannelSearch/i.test(u)){
                              sendCap('__DIAG__:RESP:'+u,JSON.stringify({via:'xhr',st:this.status,len:rt.length,area:'$wmAreaDash',req:bodyPreview(body).slice(0,220),head:rt.slice(0,220)}));
                            }
                            if(matchUrl(u))sendCap(u,rt);
                          }catch(e){}
                        });
                        this.addEventListener('error',function(){
                          try{
                            if(/search_lbsChannelSearch/i.test(u)){
                              sendCap('__DIAG__:ERR:'+u,JSON.stringify({via:'xhr',st:this.status}));
                            }
                          }catch(e){}
                        });
                        return os.apply(this,arguments);
                      };
                    }
                }
                if(${if (autoStepJd) "true" else "false"} && !window.__WM_XP_JD_STEPPER__){
                  Object.defineProperty(window,'__WM_XP_JD_STEPPER__',{value:true,enumerable:false,configurable:true});
                  var step=1;
                  var tick=function(){
                    try{
                      var vw=window.innerWidth||390,vh=window.innerHeight||844;
                      var all=Array.prototype.slice.call(document.querySelectorAll('div,li,span,p'));
                      var cands=all.filter(function(el){
                        var r=el.getBoundingClientRect();
                        if(r.left<-2||r.left>52||r.width<42||r.width>vw*0.36||r.height<22||r.height>84||r.top<110||r.bottom>vh-50)return false;
                        var tx=(el.innerText||'').replace(/\s+/g,' ').trim();
                        if(tx.length<2||tx.length>16)return false;
                        if(/^(全部分类|搜店内|搜索|门店|评价|商家|去结算|购物车|起送|配送|月售)$/.test(tx))return false;
                        return el.children.length<=4;
                      });
                      var uniq=[],tops=[];
                      for(var i=0;i<cands.length;i++){
                        var tp=Math.round(cands[i].getBoundingClientRect().top);
                        if(tops.every(function(x){return Math.abs(x-tp)>20;})){tops.push(tp);uniq.push(cands[i]);}
                      }
                      uniq.sort(function(a,b){return a.getBoundingClientRect().top-b.getBoundingClientRect().top;});
                      if(step<uniq.length&&step<=8){
                        var el=uniq[step];
                        try{el.click();}catch(e){}
                        step++;
                        setTimeout(tick,850);
                      }
                    }catch(e){}
                  };
                  setTimeout(tick,1300);
                }
              }catch(e){}
            })();
        """.trimIndent()
    }

    private fun hookStringArgMethods(cl: ClassLoader, className: String, methodName: String, platform: String) {
        runCatching {
            val cls = XposedHelpers.findClassIfExists(className, cl) ?: return
            XposedBridge.hookAllMethods(
                cls,
                methodName,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val first = param.args?.firstOrNull() ?: return
                        when (first) {
                            is String -> inspectAndForward(platform, first)
                            is ByteArray -> if (first.size in 450..2_000_000) {
                                inspectAndForward(platform, String(first, Charsets.UTF_8))
                            }
                        }
                    }
                }
            )
        }
    }

    private fun inspectAndForward(platform: String, raw: String, urlHint: String = "") {
        val len = raw.length
        val isDiag = urlHint.startsWith("__DIAG__:")
        if ((!isDiag && len < 60) || len > 4_000_000) return
        val trimmedStart = raw.firstOrNull { !it.isWhitespace() } ?: return
        if (trimmedStart != '{' && trimmedStart != '[') return

        val kind = classifyPayload(platform, raw, urlHint) ?: return
        val now = System.currentTimeMillis()
        val sig = (len.toLong() shl 32) xor (raw.take(120) + raw.takeLast(120)).hashCode().toLong()
        // 多网络层同时钩住时（NVNetwork result/rawData + Retrofit string 会对同一响应各回调一次），2 秒内同签名只推一次
        val prev = recentSentSigs.put(sig, now)
        if (prev != null && now - prev < 2000L) return
        if (recentSentSigs.size > 160) {
            recentSentSigs.entries.removeIf { now - it.value > 10_000L }
        }

        val ctx = appRef.get() ?: return
        dispatcher.execute {
            runCatching {
                var clientPipeRead: ParcelFileDescriptor? = null
                val bundle = Bundle().apply {
                    putString("platform", platform)
                    putString("kind", kind)
                    if (urlHint.isNotBlank()) putString("url", urlHint)
                    if (raw.length > 32_000) {
                        val bos = ByteArrayOutputStream(minOf(raw.length / 4, 65536))
                        GZIPOutputStream(bos).use { it.write(raw.toByteArray(Charsets.UTF_8)) }
                        val gz = bos.toByteArray()
                        if (gz.size <= 240_000) {
                            putByteArray("json_gz", gz)
                        } else {
                            val pipe = ParcelFileDescriptor.createPipe()
                            clientPipeRead = pipe[0]
                            Thread {
                                runCatching {
                                    ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(gz) }
                                }
                            }.apply { isDaemon = true }.start()
                            putParcelable("json_fd", pipe[0])
                        }
                    } else {
                        putString("json", raw)
                    }
                }
                val res = ctx.contentResolver.call(BRIDGE_URI, XposedBridgeProvider.METHOD_PUSH_JSON, null, bundle)
                runCatching { clientPipeRead?.close() }
                if (res == null) {
                    XposedBridge.log("$TAG push null [$platform/$kind] len=$len")
                }
            }.onFailure {
                XposedBridge.log("$TAG push err [$platform/$kind] len=$len: ${it.message}")
            }
        }
    }

    private val recentSentSigs = ConcurrentHashMap<Long, Long>()

    private fun extractJsonFromBytes(bytes: ByteArray): String? {
        if (bytes.size < 200 || bytes.size > 4_000_000) return null
        var firstIdx = -1
        for (i in 0 until minOf(bytes.size, 64)) {
            val b = bytes[i].toInt() and 0xFF
            if (b != 32 && b != 9 && b != 10 && b != 13) { firstIdx = i; break }
        }
        if (firstIdx < 0) return null
        val firstByte = bytes[firstIdx].toInt() and 0xFF
        return when {
            firstByte == 0x7B || firstByte == 0x5B -> String(bytes, Charsets.UTF_8)
            firstByte == 0x1F && firstIdx + 1 < bytes.size && bytes[firstIdx + 1].toInt() and 0xFF == 0x8B -> runCatching {
                java.io.ByteArrayInputStream(bytes, firstIdx, bytes.size - firstIdx).use { bis ->
                    GZIPInputStream(bis).use { gz ->
                        val out = ByteArrayOutputStream(minOf(bytes.size * 4, 262144))
                        val buf = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val n = gz.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > 4_000_000) return@runCatching null
                            out.write(buf, 0, n)
                        }
                        val s = out.toString(Charsets.UTF_8.name())
                        val c = s.firstOrNull { !it.isWhitespace() }
                        if (c == '{' || c == '[') s else null
                    }
                }
            }.getOrNull()
            else -> null
        }
    }

    private fun classifyPayload(platform: String, raw: String, urlHint: String = ""): String? {
        val u = urlHint.lowercase()
        return when (platform) {
            "meituan" -> when {
                u.contains("poi/food") || u.contains("openh5/poi/menuproducts") -> "menu"
                u.contains("search/globalpage") -> "search"
                raw.contains("\"food_spu_tags\"") || raw.contains("\"product_spu_list\"") ||
                    (raw.contains("\"spus\"") && raw.contains("\"skus\"")) -> "menu"
                (raw.contains("\"module_list\"") || raw.contains("\"search_poi_list\"")) &&
                    (raw.contains("wm_poi_id") || raw.contains("poi_id_str")) -> "search"
                else -> null
            }
            "eleme" -> when {
                u.contains("store.detail.body") -> "menu"
                u.contains("store.detail.head") -> "head"
                u.contains("relationrecommend") -> "search"
                raw.contains("\"itemGroups\"") && (raw.contains("\"specFoods\"") || raw.contains("\"items\"")) -> "menu"
                raw.contains("\"storeHead\"") || (raw.contains("\"shopInfo\"") && raw.contains("\"activities\"")) -> "head"
                raw.contains("\"restaurant\"") && (raw.contains("\"foods\"") || raw.contains("\"min_order_amount\"")) -> "search"
                else -> null
            }
            "jd" -> when {
                u.startsWith("__diag__:") || u.contains("address_cmpnt_querycurrentaddress") || u.contains("m_address_cmpnt_completionaddressinfo") -> "diag"
                u.contains("search_lbschannelsearch") -> "search"
                u.contains("shop_bpaas_prodlist") || u.contains("getshopmainfloor") || u.contains("shop_bpaas_popup_storecoupon") -> "menu"
                // 严格限定京东秒送 / 到家门店菜单接口，绝不拦截京东主站网购商品推荐流（防止索尼耳机/手机污染外卖菜单）
                raw.contains("\"prodList\"") && (raw.contains("\"cateName\"") || raw.contains("\"skuId\"")) -> "menu"
                raw.contains("shop_bpaas_prodlist", ignoreCase = true) -> "menu"
                raw.contains("\"storeId\"") && raw.contains("\"venderId\"") && raw.contains("\"realTimePrice\"") && raw.contains("\"packageFee\"") -> "menu"
                raw.contains("\"storeBestCouponVO\"") ||
                    (raw.contains("\"storeId\"") && raw.contains("\"storeName\"") && (raw.contains("\"productVOList\"") || raw.contains("\"freightWords\""))) -> "search"
                else -> null
            }
            else -> null
        }
    }

    private fun hookVirtualDisplayLock() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val lockHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val act = param.thisObject as? Activity ?: return
                val dispId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching { act.display?.displayId ?: 0 }.getOrDefault(0)
                } else {
                    @Suppress("DEPRECATION")
                    runCatching { act.windowManager?.defaultDisplay?.displayId ?: 0 }.getOrDefault(0)
                }
                if (dispId <= 0) return

                val bundleIdx = param.args.indexOfLast { it is Bundle? }
                if (bundleIdx >= 0) {
                    val existingBundle = param.args[bundleIdx] as? Bundle
                    val opts = ActivityOptions.makeBasic().apply {
                        setLaunchDisplayId(dispId)
                    }.toBundle()
                    if (existingBundle != null) {
                        opts.putAll(existingBundle)
                        opts.putInt("android.activity.launchDisplayId", dispId)
                    }
                    param.args[bundleIdx] = opts
                }

                val intent = param.args.firstOrNull() as? Intent
                if (intent != null) {
                    intent.flags = intent.flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT.inv()
                }
            }
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                Activity::class.java,
                "startActivityForResult",
                Intent::class.java,
                Int::class.javaPrimitiveType,
                Bundle::class.java,
                lockHook
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                Activity::class.java,
                "startActivity",
                Intent::class.java,
                Bundle::class.java,
                lockHook
            )
        }
    }

    private fun sendPing(ctx: Context) {
        dispatcher.execute {
            runCatching {
                ctx.contentResolver.call(BRIDGE_URI, XposedBridgeProvider.METHOD_PING, null, null)
            }.onFailure {
                XposedBridge.log("$TAG ping failed: ${it.message}")
            }
        }
    }
}
