package com.waimaihub.app.engine

import android.content.Context
import com.waimaihub.app.model.PlatformDish
import com.waimaihub.app.model.PlatformShopCandidate
import com.waimaihub.app.model.ShopSearchResponse
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

/**
 * 30 分钟本地磁盘持久化缓存（模式 A 降风控核心）：
 * 杀 App 重开或短时间复查同一家店/同一关键词时直接秒读磁盘缓存，零网络请求，彻底避免重复刷接口触发风控。
 */
class LocalDiskCache(context: Context) {
    private val cacheDir = File(context.applicationContext.cacheDir, "waimai_disk_cache_v4").apply {
        runCatching {
            listOf("waimai_disk_cache_v1", "waimai_disk_cache_v2", "waimai_disk_cache_v3").forEach { old ->
                val legacy = File(context.applicationContext.cacheDir, old)
                if (legacy.exists()) legacy.deleteRecursively()
            }
        }
        if (!exists()) mkdirs()
    }
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }

    @Serializable
    private data class DiskSearchEntry(
        val timestamp: Long,
        val response: ShopSearchResponse
    )

    @Serializable
    data class DiskMenuTag(
        val tagId: String,
        val tagName: String
    )

    @Serializable
    data class DiskMenuEntry(
        val timestamp: Long,
        val dishes: List<PlatformDish>,
        val notes: List<String>,
        val updatedShop: PlatformShopCandidate? = null,
        val incompleteTags: List<DiskMenuTag> = emptyList()
    )

    private fun hashKey(prefix: String, rawKey: String): File {
        val md = MessageDigest.getInstance("SHA-256").digest(rawKey.toByteArray(Charsets.UTF_8))
        val hex = md.take(12).joinToString("") { "%02x".format(it) }
        return File(cacheDir, "${prefix}_${hex}.json")
    }

    fun getSearch(key: String, ttlMs: Long = 30 * 60 * 1000L): ShopSearchResponse? {
        val f = hashKey("search", key)
        if (!f.exists()) return null
        return runCatching {
            val entry = json.decodeFromString<DiskSearchEntry>(f.readText(Charsets.UTF_8))
            if (System.currentTimeMillis() - entry.timestamp <= ttlMs && entry.response.shops.isNotEmpty()) {
                entry.response
            } else {
                null
            }
        }.getOrNull()
    }

    fun putSearch(key: String, response: ShopSearchResponse) {
        if (response.shops.isEmpty()) return
        runCatching {
            val f = hashKey("search", key)
            f.writeText(json.encodeToString(DiskSearchEntry(System.currentTimeMillis(), response)), Charsets.UTF_8)
        }
    }

    fun getPlatformMenu(key: String, ttlMs: Long = 30 * 60 * 1000L): DiskMenuEntry? {
        val f = hashKey("menu", key)
        if (!f.exists()) return null
        return runCatching {
            val entry = json.decodeFromString<DiskMenuEntry>(f.readText(Charsets.UTF_8))
            if (System.currentTimeMillis() - entry.timestamp <= ttlMs && entry.dishes.isNotEmpty()) {
                entry
            } else {
                null
            }
        }.getOrNull()
    }

    fun putPlatformMenu(
        key: String,
        dishes: List<PlatformDish>,
        notes: List<String>,
        updatedShop: PlatformShopCandidate? = null,
        incompleteTags: List<Pair<String, String>> = emptyList()
    ) {
        if (dishes.isEmpty()) return
        runCatching {
            val f = hashKey("menu", key)
            val tagEntries = incompleteTags.map { DiskMenuTag(it.first, it.second) }
            f.writeText(
                json.encodeToString(DiskMenuEntry(System.currentTimeMillis(), dishes, notes, updatedShop, tagEntries)),
                Charsets.UTF_8
            )
        }
    }

    fun removePlatformMenu(key: String) {
        runCatching { hashKey("menu", key).delete() }
    }

    fun clearAll() {
        runCatching {
            cacheDir.listFiles()?.forEach { it.delete() }
        }
    }

    fun countEntries(): Int = runCatching { cacheDir.listFiles()?.size ?: 0 }.getOrDefault(0)
}
