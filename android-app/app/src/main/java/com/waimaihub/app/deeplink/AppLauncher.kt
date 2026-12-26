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
}
