package com.waimaihub.app.xposed

import android.content.Context
import android.os.Binder
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class JdGeoInfo(
    val lat: Double = 0.0,
    val lng: Double = 0.0,
    val provinceId: Int = 0,
    val provinceName: String = "",
    val cityId: Int = 0,
    val cityName: String = "",
    val countyId: Int = 0,
    val countyName: String = "",
    val townId: Int = 0,
    val townName: String = ""
) {
    val hasCoords: Boolean get() = lat != 0.0 || lng != 0.0
    val hasArea: Boolean get() = provinceId > 0 && cityId > 0
    fun areaStr(sep: String = "-"): String =
        if (hasArea) "$provinceId$sep$cityId$sep$countyId$sep$townId" else ""
}

/**
 * Tier 4 LSPosed 模块运行状态桥：
 * - 若本包在作用域内，WaimaiXposedEntry 会直接 Hook isSelfHooked() 返回 true；
 * - 若仅勾选 6 个官方外卖 App（默认推荐配置），目标 App 加载或推送数据时通过 XposedBridgeProvider 回报心跳，同样自动点亮 Tier 4。
 */
object XposedStatusBridge {
    private const val TAG = "XposedStatusBridge"
    private const val PREFS = "waimaihub_xposed_status"
    private const val KEY_LAST_PING = "last_ping_ms"
    private const val KEY_LAST_PUSH = "last_push_ms"
    private const val KEY_LAST_PKG = "last_pkg"
    private const val KEY_GEO_LAT = "geo_lat"
    private const val KEY_GEO_LNG = "geo_lng"
    private const val KEY_JD_AREA_KEY = "jd_area_key"
    private const val KEY_JD_AREA_JSON = "jd_area_json"
    private const val ACTIVE_WINDOW_MS = 24L * 60 * 60 * 1000L
    // 京东 address.m.jd.com/address/address_cache/core.js 公开静态补齐参数（非用户凭证）
    private const val JD_ADDR_PUBLIC_TOKEN = "Xg0wl6Zq+GFYxZs2lIXEyw=="

    private val lastPingAt = AtomicLong(0L)
    private val lastPushAt = AtomicLong(0L)
    private val lastPkg = AtomicReference("")
    private val packetCount = AtomicInteger(0)
    private val geoResolveLock = Any()
    private val geoExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "waimaihub-jd-geo").apply { isDaemon = true }
    }
    private val httpExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "waimaihub-jd-geo-http").apply { isDaemon = true }
    }
    @Volatile
    private var geoLat: Double = 0.0
    @Volatile
    private var geoLng: Double = 0.0
    @Volatile
    private var cachedJdAreaKey: String = ""
    @Volatile
    private var cachedJdGeo: JdGeoInfo = JdGeoInfo()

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
        cachedJdAreaKey = prefs.getString(KEY_JD_AREA_KEY, "").orEmpty()
        prefs.getString(KEY_JD_AREA_JSON, null)?.let { raw ->
            parseCachedJdGeo(raw, geoLat, geoLng)?.let { cachedJdGeo = it }
        }
    }

    private fun coordKey(lat: Double, lng: Double): String =
        String.format(Locale.US, "%.3f,%.3f", lat, lng)

    private fun parseCachedJdGeo(raw: String, lat: Double, lng: Double): JdGeoInfo? = runCatching {
        val o = JSONObject(raw)
        val pid = o.optInt("provinceId", 0)
        val cid = o.optInt("cityId", 0)
        if (pid <= 0 || cid <= 0) return null
        JdGeoInfo(
            lat = if (lat != 0.0) lat else o.optDouble("lat", 0.0),
            lng = if (lng != 0.0) lng else o.optDouble("lng", 0.0),
            provinceId = pid,
            provinceName = o.optString("provinceName", ""),
            cityId = cid,
            cityName = o.optString("cityName", ""),
            countyId = o.optInt("countyId", 0),
            countyName = o.optString("countyName", ""),
            townId = o.optInt("townId", 0),
            townName = o.optString("townName", "")
        )
    }.getOrNull()

    fun updateCurrentGeo(context: Context?, lat: Double, lng: Double) {
        if (lat == 0.0 && lng == 0.0) return
        geoLat = lat
        geoLng = lng
        val ctx = context?.applicationContext ?: appContext
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()
            ?.putString(KEY_GEO_LAT, lat.toString())
            ?.putString(KEY_GEO_LNG, lng.toString())
            ?.apply()
        val key = coordKey(lat, lng)
        if (cachedJdAreaKey != key || !cachedJdGeo.hasArea) {
            geoExecutor.execute {
                runCatching { ensureJdGeoResolved(ctx, lat, lng) }
            }
        }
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

    /**
     * 通过京东公开的 m_address_cmpnt_completionAddressInfo 将真实 GPS 补齐为四级行政区划
     * （provinceId / cityId / countyId / townId），按小数点后 3 位坐标本地缓存，全中国任意城市通用。
     */
    fun ensureJdGeoResolved(context: Context?, lat: Double, lng: Double): JdGeoInfo {
        if (lat == 0.0 && lng == 0.0) return cachedJdGeo
        val ctx = context?.applicationContext ?: appContext
        geoLat = lat
        geoLng = lng
        val key = coordKey(lat, lng)
        val cur = cachedJdGeo
        if (cachedJdAreaKey == key && cur.hasArea) {
            return cur.copy(lat = lat, lng = lng)
        }
        synchronized(geoResolveLock) {
            val again = cachedJdGeo
            if (cachedJdAreaKey == key && again.hasArea) {
                return again.copy(lat = lat, lng = lng)
            }
            if (ctx != null) {
                val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                if (prefs.getString(KEY_JD_AREA_KEY, "") == key) {
                    prefs.getString(KEY_JD_AREA_JSON, null)?.let { raw ->
                        parseCachedJdGeo(raw, lat, lng)?.let { loaded ->
                            cachedJdAreaKey = key
                            cachedJdGeo = loaded
                            return loaded
                        }
                    }
                }
            }
            // 关键：跨进程 ContentProvider.call() 会继承调用方 UI 线程的 Binder StrictMode，
            // 直接在 Binder 线程发网络会抛 NetworkOnMainThreadException(message=null)；必须切到独立工作线程执行！
            val resolved = runCatching {
                val token = Binder.clearCallingIdentity()
                try {
                    httpExecutor.submit(Callable { fetchJdAreaCompletion(lat, lng) })
                        .get(3500L, TimeUnit.MILLISECONDS)
                } finally {
                    Binder.restoreCallingIdentity(token)
                }
            }.onFailure {
                Log.w(TAG, "ensureJdGeoResolved submit failed: ${it.javaClass.simpleName}: ${it.message}")
            }.getOrNull()
            if (resolved != null && resolved.hasArea) {
                cachedJdAreaKey = key
                cachedJdGeo = resolved
                if (ctx != null) {
                    val savedJson = JSONObject().apply {
                        put("lat", resolved.lat)
                        put("lng", resolved.lng)
                        put("provinceId", resolved.provinceId)
                        put("provinceName", resolved.provinceName)
                        put("cityId", resolved.cityId)
                        put("cityName", resolved.cityName)
                        put("countyId", resolved.countyId)
                        put("countyName", resolved.countyName)
                        put("townId", resolved.townId)
                        put("townName", resolved.townName)
                    }.toString()
                    ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putString(KEY_GEO_LAT, lat.toString())
                        .putString(KEY_GEO_LNG, lng.toString())
                        .putString(KEY_JD_AREA_KEY, key)
                        .putString(KEY_JD_AREA_JSON, savedJson)
                        .apply()
                }
                Log.i(TAG, "Resolved JD area for ($key): ${resolved.areaStr("-")} ${resolved.provinceName}${resolved.cityName}${resolved.countyName}${resolved.townName}")
                return resolved
            }
            return JdGeoInfo(lat = lat, lng = lng)
        }
    }

    private fun fetchJdAreaCompletion(lat: Double, lng: Double): JdGeoInfo? {
        var conn: HttpURLConnection? = null
        return try {
            val latStr = String.format(Locale.US, "%.6f", lat)
            val lngStr = String.format(Locale.US, "%.6f", lng)
            val bodyJson = JSONObject().apply {
                put("keyId", "1")
                put("token", JD_ADDR_PUBLIC_TOKEN)
                put("longitude", lng)
                put("latitude", lat)
                put("longitudeString", lngStr)
                put("latitudeString", latStr)
            }.toString()
            val form = "loginType=2&appid=m_core&functionId=m_address_cmpnt_completionAddressInfo&body=" +
                URLEncoder.encode(bodyJson, "UTF-8")
            conn = (URL("https://api.m.jd.com/client.action").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 2800
                readTimeout = 2800
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                setRequestProperty("Origin", "https://hour.jd.com")
                setRequestProperty("Referer", "https://hour.jd.com/")
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
            }
            conn.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                Log.w(TAG, "fetchJdAreaCompletion http=$code body=${respText.take(180)}")
                return null
            }
            val root = JSONObject(respText)
            if (root.optString("code") != "0") {
                Log.w(TAG, "fetchJdAreaCompletion code=${root.optString("code")} body=${respText.take(180)}")
                return null
            }
            val b = root.optJSONObject("body")
            if (b == null) {
                Log.w(TAG, "fetchJdAreaCompletion missing body: ${respText.take(180)}")
                return null
            }
            val pid = b.optInt("provinceId", 0)
            val cid = b.optInt("cityId", 0)
            if (pid <= 0 || cid <= 0) {
                Log.w(TAG, "fetchJdAreaCompletion empty ids pid=$pid cid=$cid body=${respText.take(180)}")
                return null
            }
            JdGeoInfo(
                lat = lat,
                lng = lng,
                provinceId = pid,
                provinceName = b.optString("provinceName", ""),
                cityId = cid,
                cityName = b.optString("cityName", ""),
                countyId = b.optInt("countyId", 0),
                countyName = b.optString("countyName", ""),
                townId = b.optInt("townId", 0),
                townName = b.optString("townName", "")
            )
        } catch (t: Throwable) {
            Log.w(TAG, "fetchJdAreaCompletion failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        } finally {
            conn?.disconnect()
        }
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
