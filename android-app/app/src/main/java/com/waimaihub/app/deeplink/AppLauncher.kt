package com.waimaihub.app.deeplink

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.waimaihub.app.model.SelectedCartItem

object AppLauncher {
    fun copyCartSummary(
        context: Context,
        items: List<SelectedCartItem>,
        targetPlatform: String? = null,
        toastMsg: String = "已复制菜品清单，正在跳转下单"
    ) {
        val text = items.joinToString("\n") { item ->
            val platSku = targetPlatform?.let { item.platformSkus[it] }
            val realName = platSku?.name?.trim()?.takeIf { it.isNotBlank() } ?: item.displayName
            val spec = (platSku?.specLabel?.ifBlank { item.specLabel } ?: item.specLabel).trim()
            val fullTitle = if (spec.isNotBlank() && !realName.contains(spec)) "$realName（$spec）" else realName
            val missTag = if (targetPlatform != null && platSku == null) " [该平台待店内搜]" else ""
            "$fullTitle x${item.quantity}$missTag"
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("WaimaiHub清单", text))
        Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
    }

    fun isOfficialAppInstalled(context: Context, platform: String): Boolean {
        val pkgs = when (platform) {
            "meituan" -> listOf("com.sankuai.meituan.takeoutnew", "com.sankuai.meituan")
            "eleme" -> listOf("me.ele")
            "jd" -> listOf("com.jingdong.app.mall", "com.jingdong.pdj")
            else -> emptyList()
        }
        return pkgs.any { pkg ->
            runCatching { context.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)
        }
    }

    /**
     * 构建三平台官方 App 搜店 DeepLink（全部经真机虚拟屏实测验证）：
     * - 饿了么：eleme://xsearchresult?keyword=...（原生 XSearchActivity，LSPosed 3 秒直出完整门店 + 神券 JSON）
     * - 京东秒送：openapp.jdmobile://virtual?params={"category":"jump","des":"m","url":"https://hour.jd.com/mscenter/mssearch/result?..."}
     * - 美团：imeituan://www.meituan.com/web?url=https://h5.waimai.meituan.com/waimai/mindex/searchresults?keyword=...（复用官方已登录 KNBWebView）
     */
    fun buildSearchDeepLinks(
        platform: String,
        keyword: String,
        lat: Double = 0.0,
        lng: Double = 0.0
    ): List<String> = buildList {
        val kw = keyword.trim()
        if (kw.isBlank()) return@buildList
        val enc = java.net.URLEncoder.encode(kw, "UTF-8")
        val hashGeo = if (lat != 0.0 && lng != 0.0) {
            String.format(java.util.Locale.US, "&_wmlat=%.6f&_wmlng=%.6f", lat, lng)
        } else ""
        when (platform) {
            "eleme" -> {
                add("eleme://xsearchresult?keyword=$enc")
                add("eleme://search?keyword=$enc")
            }
            "jd" -> {
                val searchUrl = "https://hour.jd.com/mscenter/mssearch/result?keyword=$enc&extParams=%7B%22hourlyGoChannelStyle%22%3A%221%22%7D$hashGeo"
                val escapedUrl = searchUrl.replace("\\", "\\\\").replace("\"", "\\\"")
                val params = java.net.URLEncoder.encode(
                    """{"category":"jump","des":"m","url":"$escapedUrl"}""",
                    "UTF-8"
                )
                add("openapp.jdmobile://virtual?params=$params")
            }
            "meituan" -> {
                // 首选原生外卖搜店路由 /takeout/poi/search（原生接口 v11/search/globalpage 由 NVNetwork/Retrofit 钩子直读，零 H5 请求）；
                // 不再回退到到店团购 foodsearch（避免误进 SearchActivity 非外卖店列表）
                add("imeituan://www.meituan.com/takeout/poi/search?keyword=$enc&key_word=$enc&openKeyboard=false&popup_keyboard=false$hashGeo")
                val h5Search = "https://h5.waimai.meituan.com/waimai/mindex/searchresults?keyword=$enc$hashGeo"
                add("imeituan://www.meituan.com/web?url=${java.net.URLEncoder.encode(h5Search, "UTF-8")}")
            }
        }
    }.distinct()

    /**
     * 统一构建各平台官方 App 门店 DeepLink 列表（全部经真机 dumpsys package 实测验证）：
     * - 美团：imeituan://www.meituan.com/takeout/foods（美团主 App TransferActivity 精确匹配）+ meituanwaimai://
     * - 饿了么：eleme://web?url=... + eleme://restaurants?restaurant_id=...（复数）+ eleme://catering?restaurant_id=...
     * - 京东秒送：openapp.jdmobile://virtual?params={"category":"jump","des":"m","url":"https://hour.jd.com/msstore/index?..."}
     *   （彻底弃用会跳进京东普通网购首页的旧 des="jddj"）
     */
    fun buildShopDeepLinks(
        platform: String,
        shopId: String?,
        deepLink: String? = null,
        venderId: String? = null,
        shopUrl: String? = null,
        lat: Double = 0.0,
        lng: Double = 0.0
    ): List<String> = buildList {
        val cleanSid = shopId?.takeIf {
            !it.startsWith("mt_dom_") && !it.startsWith("ele_dom_") && !it.startsWith("cmp_")
        }
        val cleanVender = venderId?.takeIf { it.isNotBlank() && it != "-100" }

        when (platform) {
            "meituan" -> {
                if (!cleanSid.isNullOrBlank()) {
                    val enc = java.net.URLEncoder.encode(cleanSid, "UTF-8")
                    add("imeituan://www.meituan.com/takeout/foods?poi_id_str=$enc")
                    add("meituanwaimai://waimai.meituan.com/menu?poi_id_str=$enc")
                    add("imeituan://www.meituan.com/waimai/detail?poi_id_str=$enc")
                }
                if (!deepLink.isNullOrBlank() && !deepLink.startsWith("meituanwaimai://")) add(deepLink)
            }
            "eleme" -> {
                val targetWeb = shopUrl?.takeIf { it.startsWith("https://h5.ele.me/") }
                    ?: cleanSid?.let { "https://h5.ele.me/2021001185671035/pages/ele-takeout-index/ele-takeout-index?shopId=${java.net.URLEncoder.encode(it, "UTF-8")}" }
                if (!targetWeb.isNullOrBlank()) {
                    add("eleme://web?url=${java.net.URLEncoder.encode(targetWeb, "UTF-8")}")
                }
                if (!cleanSid.isNullOrBlank()) {
                    add("eleme://restaurants?restaurant_id=$cleanSid")
                    add("eleme://catering?restaurant_id=$cleanSid")
                }
            }
            "jd" -> {
                val baseMsstore = shopUrl?.takeIf { it.contains("hour.jd.com/msstore") }
                    ?: cleanSid?.let { sid ->
                        val vPart = if (!cleanVender.isNullOrBlank()) "venderId=$cleanVender&" else ""
                        "https://hour.jd.com/msstore/index?${vPart}storeId=$sid"
                    }
                val hashGeo = if (lat != 0.0 && lng != 0.0) {
                    String.format(java.util.Locale.US, "&_wmlat=%.6f&_wmlng=%.6f", lat, lng)
                } else ""
                val msstoreUrl = baseMsstore?.let { u ->
                    if (hashGeo.isNotBlank() && !u.contains("_wmlat=")) {
                        val sep = if (u.contains("?")) "&" else "?"
                        "$u$sep${hashGeo.removePrefix("&")}"
                    } else u
                }
                if (!msstoreUrl.isNullOrBlank()) {
                    val escapedUrl = msstoreUrl.replace("\\", "\\\\").replace("\"", "\\\"")
                    val params = java.net.URLEncoder.encode(
                        """{"category":"jump","des":"m","url":"$escapedUrl"}""",
                        "UTF-8"
                    )
                    add("openapp.jdmobile://virtual?params=$params")
                }
            }
            else -> {
                if (!deepLink.isNullOrBlank()) add(deepLink)
            }
        }
    }.distinct()

    /**
     * 优先通过官方 DeepLink 唤起对应外卖 App 直达店铺（美团兼容主App与美团外卖App），失败则返回 false 由外层切入内嵌 H5 WebView。
     */
    fun launchPlatformApp(
        context: Context,
        platform: String,
        deepLink: String?,
        shopId: String?,
        items: List<SelectedCartItem>,
        venderId: String? = null,
        shopUrl: String? = null
    ): Boolean {
        val candidates = buildShopDeepLinks(platform, shopId, deepLink, venderId, shopUrl)
        for (link in candidates) {
            val launched = runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(link)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) {
                copyCartSummary(context, items, targetPlatform = platform, toastMsg = "已复制该平台真实菜名清单，正在跳转下单")
                return true
            }
        }
        copyCartSummary(context, items, targetPlatform = platform, toastMsg = "未检测到对应客户端，已复制清单并在内嵌页打开")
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
        shopId: String? = null,
        venderId: String? = null,
        shopUrl: String? = null
    ): Boolean {
        if (shopName.isNotBlank()) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("WaimaiHub店名", shopName))
        }
        val deepLinks = buildShopDeepLinks(platform, shopId, deepLink, venderId, shopUrl)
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
