package com.waimaihub.app.xposed

import android.app.Application
import android.content.Context
import android.net.Uri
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
 * 2. 采用通用 org.json.JSONObject / Gson.fromJson 特征快筛 Hook（零硬编码混淆类名，跨版本抗升级）；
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

        // 若用户把 WaimaiHub 自身也勾入作用域，直接点亮自检状态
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

        // 1. 捕获 Application Context 并在加载时向 WaimaiHub 发送一次轻心跳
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

        // 2. 通用 org.json.JSONObject(String) 特征快筛 Hook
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

        // 3. 兼容 Gson 反序列化路径（若目标 App 存在 com.google.gson.Gson）
        runCatching {
            val gsonClass = XposedHelpers.findClassIfExists("com.google.gson.Gson", lpparam.classLoader)
            if (gsonClass != null) {
                XposedBridge.hookAllMethods(
                    gsonClass,
                    "fromJson",
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val raw = param.args.firstOrNull() as? String ?: return
                            inspectAndForward(platform, raw)
                        }
                    }
                )
            }
        }
    }

    private fun inspectAndForward(platform: String, raw: String) {
        val len = raw.length
        if (len < 450 || len > 1_800_000) return
        if (!raw.startsWith("{")) return

        val kind = classifyPayload(platform, raw) ?: return
        val now = System.currentTimeMillis()
        val sig = (len.toLong() shl 32) xor raw.take(128).hashCode().toLong()
        if (sig == lastSentHash.get() && now - lastSentTime.get() < 1500L) return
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
                raw.contains("\"food_spu_tags\"") || raw.contains("\"product_spu_list\"") -> "menu"
                raw.contains("\"module_list\"") && (raw.contains("wm_poi_id") || raw.contains("poi_id_str")) -> "search"
                else -> null
            }
            "eleme" -> when {
                raw.contains("\"itemGroups\"") && raw.contains("\"specFoods\"") -> "menu"
                raw.contains("\"storeHead\"") || (raw.contains("\"shopInfo\"") && raw.contains("\"activities\"")) -> "head"
                raw.contains("\"restaurant\"") && raw.contains("\"foods\"") -> "search"
                else -> null
            }
            "jd" -> when {
                raw.contains("\"searchResultVOList\"") || raw.contains("\"skuList\"") || raw.contains("\"prodList\"") -> "menu"
                raw.contains("\"storeId\"") && raw.contains("\"storeName\"") -> "search"
                else -> null
            }
            else -> null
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
