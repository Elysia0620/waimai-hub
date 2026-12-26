package com.waimaihub.app.xposed

import android.content.Context
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Tier 4 LSPosed 模块运行状态桥：
 * - 若本包在作用域内，WaimaiXposedEntry 会直接 Hook isSelfHooked() 返回 true；
 * - 若仅勾选 6 个官方外卖 App（默认推荐配置），目标 App 加载或推送数据时通过 XposedBridgeProvider 回报心跳，同样自动点亮 Tier 4。
 */
object XposedStatusBridge {
    private const val PREFS = "waimaihub_xposed_status"
    private const val KEY_LAST_PING = "last_ping_ms"
    private const val KEY_LAST_PUSH = "last_push_ms"
    private const val KEY_LAST_PKG = "last_pkg"
    private const val KEY_GEO_LAT = "geo_lat"
    private const val KEY_GEO_LNG = "geo_lng"
    private const val ACTIVE_WINDOW_MS = 24L * 60 * 60 * 1000L

    private val lastPingAt = AtomicLong(0L)
    private val lastPushAt = AtomicLong(0L)
    private val lastPkg = AtomicReference("")
    private val packetCount = AtomicInteger(0)
    @Volatile
    private var geoLat: Double = 0.0
    @Volatile
    private var geoLng: Double = 0.0

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext
        appContext = ctx
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        lastPingAt.set(prefs.getLong(KEY_LAST_PING, 0L))
        lastPushAt.set(prefs.getLong(KEY_LAST_PUSH, 0L))
        lastPkg.set(prefs.getString(KEY_LAST_PKG, "").orEmpty())
        geoLat = prefs.getString(KEY_GEO_LAT, null)?.toDoubleOrNull() ?: 0.0
        geoLng = prefs.getString(KEY_GEO_LNG, null)?.toDoubleOrNull() ?: 0.0
    }

    fun updateCurrentGeo(context: Context?, lat: Double, lng: Double) {
        if (lat == 0.0 && lng == 0.0) return
        geoLat = lat
        geoLng = lng
        val ctx = context?.applicationContext ?: appContext ?: return
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_GEO_LAT, lat.toString())
            .putString(KEY_GEO_LNG, lng.toString())
            .apply()
    }

    fun getCurrentGeo(context: Context? = null): Pair<Double, Double> {
        if (geoLat != 0.0 || geoLng != 0.0) return geoLat to geoLng
        val ctx = context?.applicationContext ?: appContext ?: return 0.0 to 0.0
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val la = prefs.getString(KEY_GEO_LAT, null)?.toDoubleOrNull() ?: 0.0
        val lo = prefs.getString(KEY_GEO_LNG, null)?.toDoubleOrNull() ?: 0.0
        geoLat = la
        geoLng = lo
        return la to lo
    }

    @JvmStatic
    fun isSelfHooked(): Boolean = false

    fun isModuleActive(): Boolean {
        if (isSelfHooked()) return true
        val now = System.currentTimeMillis()
        val latest = maxOf(lastPingAt.get(), lastPushAt.get())
        return latest > 0L && (now - latest) <= ACTIVE_WINDOW_MS
    }

    fun lastPushTimestampMs(): Long = lastPushAt.get()

    fun lastHookedPackage(): String = lastPkg.get()

    fun capturedPacketCount(): Int = packetCount.get()

    fun recordActivity(context: Context?, pkg: String, isDataPacket: Boolean) {
        val now = System.currentTimeMillis()
        lastPingAt.set(now)
        lastPkg.set(pkg)
        if (isDataPacket) {
            lastPushAt.set(now)
            packetCount.incrementAndGet()
        }
        val ctx = context?.applicationContext ?: appContext ?: return
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LAST_PING, now)
            .apply {
                if (isDataPacket) putLong(KEY_LAST_PUSH, now)
                putString(KEY_LAST_PKG, pkg)
            }
            .apply()
    }
}
