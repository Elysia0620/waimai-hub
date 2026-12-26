package com.waimaihub.app.xposed

import android.app.Activity
import android.app.ActivityOptions
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import org.json.JSONObject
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

    private fun inspectAndForward(platform: String, raw: String) {
        val len = raw.length
        if (len < 450 || len > 2_000_000) return
        val trimmedStart = raw.firstOrNull { !it.isWhitespace() } ?: return
        if (trimmedStart != '{') return

        val kind = classifyPayload(platform, raw) ?: return
        val now = System.currentTimeMillis()
        val sig = (len.toLong() shl 32) xor raw.take(160).hashCode().toLong()
        if (sig == lastSentHash.get() && now - lastSentTime.get() < 1200L) return
        lastSentHash.set(sig)
        lastSentTime.set(now)

        val ctx = appRef.get() ?: return
        dispatcher.execute {
            runCatching {
                val bundle = Bundle().apply {
                    putString("platform", platform)
                    putString("kind", kind)
                    putString("json", raw)
                }
                ctx.contentResolver.call(BRIDGE_URI, XposedBridgeProvider.METHOD_PUSH_JSON, null, bundle)
            }
        }
    }

    private fun classifyPayload(platform: String, raw: String): String? {
        return when (platform) {
            "meituan" -> when {
                raw.contains("\"food_spu_tags\"") || raw.contains("\"product_spu_list\"") ||
                    (raw.contains("\"spus\"") && raw.contains("\"skus\"")) -> "menu"
                raw.contains("\"module_list\"") && (raw.contains("wm_poi_id") || raw.contains("poi_id_str")) -> "search"
                else -> null
            }
            "eleme" -> when {
                raw.contains("\"itemGroups\"") && (raw.contains("\"specFoods\"") || raw.contains("\"items\"")) -> "menu"
                raw.contains("\"storeHead\"") || (raw.contains("\"shopInfo\"") && raw.contains("\"activities\"")) -> "head"
                raw.contains("\"restaurant\"") && raw.contains("\"foods\"") -> "search"
                else -> null
            }
            "jd" -> when {
                // 严格限定京东秒送 / 到家门店菜单接口，绝不拦截京东主站网购商品推荐流（防止索尼耳机/手机污染外卖菜单）
                raw.contains("\"prodList\"") && (raw.contains("\"cateName\"") || raw.contains("\"skuId\"")) -> "menu"
                raw.contains("shop_bpaas_prodlist", ignoreCase = true) -> "menu"
                raw.contains("\"storeId\"") && raw.contains("\"venderId\"") && raw.contains("\"realTimePrice\"") && raw.contains("\"packageFee\"") -> "menu"
                raw.contains("\"storeBestCouponVO\"") || (raw.contains("\"storeId\"") && raw.contains("\"storeName\"") && raw.contains("\"productVOList\"")) -> "search"
                else -> null
            }
            else -> null
        }
    }

    private fun hookVirtualDisplayLock() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            XposedHelpers.findAndHookMethod(
                Activity::class.java,
                "startActivityForResult",
                Intent::class.java,
                Int::class.javaPrimitiveType,
                Bundle::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val act = param.thisObject as? Activity ?: return
                        val dispId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            runCatching { act.display?.displayId ?: 0 }.getOrDefault(0)
                        } else {
                            @Suppress("DEPRECATION")
                            runCatching { act.windowManager?.defaultDisplay?.displayId ?: 0 }.getOrDefault(0)
                        }
                        if (dispId <= 0) return

                        val existingBundle = param.args[2] as? Bundle
                        val opts = ActivityOptions.makeBasic().apply {
                            setLaunchDisplayId(dispId)
                        }.toBundle()
                        if (existingBundle != null) {
                            opts.putAll(existingBundle)
                            opts.putInt("android.activity.launchDisplayId", dispId)
                        }
                        param.args[2] = opts

                        val intent = param.args[0] as? Intent
                        if (intent != null) {
                            intent.flags = intent.flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT.inv()
                        }
                    }
                }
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
