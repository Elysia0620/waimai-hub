package com.waimaihub.app.deeplink

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.waimaihub.app.model.SelectedCartItem

object AppLauncher {
    fun copyCartSummary(context: Context, items: List<SelectedCartItem>) {
        val text = items.joinToString("\n") { "${it.displayName} x${it.quantity}" }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("WaimaiHub清单", text))
        Toast.makeText(context, "已复制菜品清单，正在跳转下单", Toast.LENGTH_SHORT).show()
    }

    /**
     * 优先通过官方 DeepLink 唤起对应外卖 App 直达店铺，失败则返回 false 由外层切入内嵌 H5 WebView。
     */
    fun launchPlatformApp(context: Context, deepLink: String?, items: List<SelectedCartItem>): Boolean {
        if (deepLink.isNullOrBlank()) return false
        copyCartSummary(context, items)
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLink)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
