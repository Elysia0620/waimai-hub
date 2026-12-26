package com.waimaihub.app.deeplink

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.waimaihub.app.model.SelectedCartItem

object AppLauncher {
    fun copyCartSummary(context: Context, items: List<SelectedCartItem>, toastMsg: String = "已复制菜品清单，正在跳转下单") {
        val text = items.joinToString("\n") { "${it.displayName} x${it.quantity}" }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("WaimaiHub清单", text))
        Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
    }

    /**
     * 优先通过官方 DeepLink 唤起对应外卖 App 直达店铺（美团兼容主App与美团外卖App），失败则返回 false 由外层切入内嵌 H5 WebView。
     */
    fun launchPlatformApp(
        context: Context,
        platform: String,
        deepLink: String?,
        shopId: String?,
        items: List<SelectedCartItem>
    ): Boolean {
        val candidates = buildList {
            if (!deepLink.isNullOrBlank()) add(deepLink)
            if (platform == "meituan" && !shopId.isNullOrBlank() && !shopId.startsWith("mt_dom_")) {
                add("meituanwaimai://waimai.meituan.com/menu?poi_id_str=${java.net.URLEncoder.encode(shopId, "UTF-8")}")
            }
            if (platform == "eleme" && !shopId.isNullOrBlank() && !shopId.startsWith("ele_dom_")) {
                add("eleme://restaurant?restaurant_id=$shopId")
            }
            if (platform == "jd" && !shopId.isNullOrBlank()) {
                val params = java.net.URLEncoder.encode("""{"category":"jump","des":"jddj","storeId":"$shopId"}""", "UTF-8")
                add("openapp.jdmobile://virtual?params=$params")
            }
        }
        for (link in candidates) {
            val launched = runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(link)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) {
                copyCartSummary(context, items, "已复制菜品清单，正在跳转下单")
                return true
            }
        }
        copyCartSummary(context, items, "未检测到对应客户端，已复制清单并在内嵌页打开")
        return false
    }

    /**
     * 模式 B 接力跳转官方 App 抄价（0 H5 风控）：
     * 优先通过门店 DeepLink 直达店铺；若暂无 shopId（如搜索阶段已被风控），则直接拉起官方客户端并把店名复制到剪贴板方便一键粘贴搜店。
     */
    fun launchOfficialAppForRelay(
        context: Context,
        platform: String,
        shopName: String,
        deepLink: String? = null,
        shopId: String? = null
    ): Boolean {
        if (shopName.isNotBlank()) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("WaimaiHub店名", shopName))
        }
        val deepLinks = buildList {
            if (!deepLink.isNullOrBlank()) add(deepLink)
            val cleanSid = shopId?.takeIf { !it.startsWith("mt_dom_") && !it.startsWith("ele_dom_") && !it.startsWith("cmp_") }
            if (platform == "meituan" && !cleanSid.isNullOrBlank()) {
                add("meituanwaimai://waimai.meituan.com/menu?poi_id_str=${java.net.URLEncoder.encode(cleanSid, "UTF-8")}")
            }
            if (platform == "eleme" && !cleanSid.isNullOrBlank()) {
                add("eleme://restaurant?restaurant_id=$cleanSid")
            }
            if (platform == "jd" && !cleanSid.isNullOrBlank()) {
                val params = java.net.URLEncoder.encode("""{"category":"jump","des":"jddj","storeId":"$cleanSid"}""", "UTF-8")
                add("openapp.jdmobile://virtual?params=$params")
            }
        }
        for (link in deepLinks) {
            val ok = runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(link)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (ok) {
                Toast.makeText(context, "已切到官方 App，滑看 1-2 屏后返回自动同步价格", Toast.LENGTH_LONG).show()
                return true
            }
        }
        val packages = when (platform) {
            "meituan" -> listOf("com.sankuai.meituan.takeoutnew", "com.sankuai.meituan")
            "eleme" -> listOf("me.ele", "com.taobao.taobao")
            "jd" -> listOf("com.jingdong.app.mall", "com.jingdong.pdj")
            else -> emptyList()
        }
        val pm = context.packageManager
        for (pkg in packages) {
            val launchIntent = pm.getLaunchIntentForPackage(pkg)
            if (launchIntent != null) {
                val ok = runCatching {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launchIntent)
                    true
                }.getOrDefault(false)
                if (ok) {
                    val tip = if (shopName.isNotBlank()) "已复制「$shopName」并打开官方 App，进店滑看 1-2 屏返回即同步" else "已打开官方 App，进店滑看 1-2 屏返回即同步"
                    Toast.makeText(context, tip, Toast.LENGTH_LONG).show()
                    return true
                }
            }
        }
        Toast.makeText(context, "未检测到对应官方客户端，请先安装或使用内嵌验证", Toast.LENGTH_SHORT).show()
        return false
    }
}
