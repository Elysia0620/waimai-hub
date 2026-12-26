package com.waimaihub.app.xposed

import android.app.Activity
import android.app.ActivityOptions
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
        private const val WEB_PACKET_SEP = "\n__WM_SEP__\n"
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

        // 8. 官方 App 内嵌 WebView（京东 WebActivity/XWebView、美团 KNBWebView、饿了么 WebView）私有 MessagePort 响应直读：
        //    彻底复用官方 App 自身已登录态与原生签名，免 WaimaiHub 外部 H5 登录！
        hookInAppWebViews(platform)
    }

    private fun isTakeoutWebUrl(platform: String, url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val u = url.lowercase()
        return when (platform) {
            "jd" -> u.contains("hour.jd.com") || u.contains("daojia.jd.com")
            "meituan" -> u.contains("waimai.meituan.com") || u.contains("meituan.com/waimai")
            "eleme" -> u.contains("h5.ele.me") || u.contains("ele.me/")
            else -> false
        }
    }

    private fun hookInAppWebViews(platform: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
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
        runCatching {
            XposedBridge.hookAllMethods(
                WebView::class.java,
                "loadUrl",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val wv = param.thisObject as? WebView ?: return
                        val url = param.args.firstOrNull() as? String ?: return
                        if (!isTakeoutWebUrl(platform, url)) return
                        wv.post { injectWebSniffer(platform, wv, url, forceNewPort = true) }
                        wv.postDelayed({ injectWebSniffer(platform, wv, url, forceNewPort = false) }, 850L)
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
                        if (isTakeoutWebUrl(platform, url)) {
                            injectWebSniffer(platform, wv, url, forceNewPort = true)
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
                        if (isTakeoutWebUrl(platform, url)) {
                            injectWebSniffer(platform, wv, url, forceNewPort = false)
                        }
                    }
                }
            )
        }
    }

    private fun attachPortIfNeeded(platform: String, wv: WebView) {
        runCatching {
            val channel = wv.createWebMessageChannel()
            if (channel.size >= 2) {
                val nativePort = channel[0]
                val jsPort = channel[1]
                activeWebPorts.put(wv, nativePort)?.let { old -> runCatching { old.close() } }
                nativePort.setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                    override fun onMessage(port: WebMessagePort?, message: WebMessage?) {
                        val data = message?.data ?: return
                        val idx = data.indexOf(WEB_PACKET_SEP)
                        if (idx <= 0) return
                        val u = data.substring(0, idx)
                        val b = data.substring(idx + WEB_PACKET_SEP.length)
                        inspectAndForward(platform, b, u)
                    }
                })
                wv.postWebMessage(WebMessage("__WM_XP_INIT__", arrayOf(jsPort)), Uri.parse("*"))
            }
        }
    }

    private fun injectWebSniffer(platform: String, wv: WebView, url: String, forceNewPort: Boolean) {
        val dispId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { wv.display?.displayId ?: 0 }.getOrDefault(0)
        } else 0
        val onVirtualDisplay = dispId > 0
        val js = buildWebSnifferJs(platform, onVirtualDisplay, url)
        runCatching {
            wv.evaluateJavascript(js) {
                if (forceNewPort || !activeWebPorts.containsKey(wv)) {
                    attachPortIfNeeded(platform, wv)
                } else {
                    runCatching {
                        wv.evaluateJavascript("Boolean(window.__WM_XP_CH__&&window.__WM_XP_CH__.port)") { res ->
                            if (res != "true") attachPortIfNeeded(platform, wv)
                        }
                    }
                }
            }
        }
    }

    private fun buildWebSnifferJs(platform: String, onVirtualDisplay: Boolean, pageUrl: String): String {
        val autoStepJd = platform == "jd" && onVirtualDisplay && pageUrl.contains("msstore", ignoreCase = true)
        return """
            (function(){
              try{
                if(!window.__WM_XP_CH__){
                  var ch={port:null,pending:[]};
                  Object.defineProperty(window,'__WM_XP_CH__',{value:ch,enumerable:false,configurable:true,writable:true});
                  window.addEventListener('message',function(ev){
                    try{
                      if(ev&&ev.data==='__WM_XP_INIT__'&&ev.ports&&ev.ports[0]){
                        ch.port=ev.ports[0];
                        while(ch.pending.length>0){try{ch.port.postMessage(ch.pending.shift());}catch(e){break;}}
                      }
                    }catch(e){}
                  });
                }
                var sendCap=function(u,b){
                  try{
                    if(!b||b.length<250)return;
                    var t=b.trim();
                    if(!(t[0]==='{'||t[0]==='['||/^[a-zA-Z0-9_${'$'}]+\s*\(\s*[\{\[]/.test(t)))return;
                    var pkt=String(u||'')+'\n__WM_SEP__\n'+t.slice(0,1500000);
                    var ch=window.__WM_XP_CH__;
                    if(ch&&ch.port){ch.port.postMessage(pkt);}
                    else if(ch&&ch.pending.length<48){ch.pending.push(pkt);}
                  }catch(e){}
                };
                var matchUrl=function(u){
                  if(!u||typeof u!=='string')return false;
                  return /search_lbsChannelSearch|getShopMainFloor|shop_bpaas_prodlist|shop_bpaas_popup_storeCoupon|openh5\/search\/globalpage|openh5\/v2\/poi\/food|openh5\/poi\/menuproducts|openh5\/poi\/info|mtop\.relationrecommend|mtop\.alsc\.waimai\.store/i.test(u);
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
                  if(window.fetch){
                    var of=window.fetch;
                    window.fetch=function(input,init){
                      var ru=typeof input==='string'?input:(input&&input.url)||'';
                      var u=enrich(ru,init&&init.body);
                      return of.apply(this,arguments).then(function(res){
                        if(matchUrl(u)){res.clone().text().then(function(txt){sendCap(u,txt);}).catch(function(){});}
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
                      this.addEventListener('load',function(){try{if(matchUrl(u))sendCap(u,this.responseText||'');}catch(e){}});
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
                      if(step<uniq.length&&step<=6){
                        var el=uniq[step];
                        try{el.click();}catch(e){}
                        step++;
                        setTimeout(tick,950);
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
        if (len < 300 || len > 2_000_000) return
        val trimmedStart = raw.firstOrNull { !it.isWhitespace() } ?: return
        if (trimmedStart != '{' && trimmedStart != '[') return

        val kind = classifyPayload(platform, raw, urlHint) ?: return
        val now = System.currentTimeMillis()
        val sig = (len.toLong() shl 32) xor (raw.take(120) + raw.takeLast(120)).hashCode().toLong()
        if (sig == lastSentHash.get() && now - lastSentTime.get() < 900L) return
        lastSentHash.set(sig)
        lastSentTime.set(now)

        val ctx = appRef.get() ?: return
        dispatcher.execute {
            runCatching {
                val bundle = Bundle().apply {
                    putString("platform", platform)
                    putString("kind", kind)
                    putString("json", raw)
                    if (urlHint.isNotBlank()) putString("url", urlHint)
                }
                ctx.contentResolver.call(BRIDGE_URI, XposedBridgeProvider.METHOD_PUSH_JSON, null, bundle)
            }
        }
    }

    private fun classifyPayload(platform: String, raw: String, urlHint: String = ""): String? {
        val u = urlHint.lowercase()
        return when (platform) {
            "meituan" -> when {
                u.contains("openh5/v2/poi/food") || u.contains("openh5/poi/menuproducts") -> "menu"
                u.contains("openh5/search/globalpage") -> "search"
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
