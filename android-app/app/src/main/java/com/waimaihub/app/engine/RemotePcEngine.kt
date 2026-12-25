package com.waimaihub.app.engine

import com.waimaihub.app.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

class RemotePcEngine(
    private val baseUrlProvider: () -> String,
    private val tokenProvider: () -> String = { "" }
) : CompareEngine {

    override val engineLabel: String = "PC 高速引擎"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mediaType = "application/json; charset=utf-8".toMediaType()

    private val healthClient = OkHttpClient.Builder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(1500, TimeUnit.MILLISECONDS)
        .build()

    private val apiClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    suspend fun isHealthy(): Boolean = withContext(Dispatchers.IO) {
        val base = baseUrlProvider().trimEnd('/')
        if (base.isBlank()) return@withContext false
        runCatching {
            val req = Request.Builder().url("$base/health").get().build()
            healthClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    private fun buildPost(path: String, bodyJson: String): Request {
        val base = baseUrlProvider().trimEnd('/')
        val builder = Request.Builder()
            .url("$base$path")
            .post(bodyJson.toRequestBody(mediaType))
        val token = tokenProvider().trim()
        if (token.isNotEmpty()) {
            builder.addHeader("x-waimai-token", token)
        }
        return builder.build()
    }

    @Serializable
    private data class SearchReq(val keyword: String, val location: GeoLocation)

    @Serializable
    private data class MenuReq(val shopIds: Map<String, String>, val location: GeoLocation)

    @Serializable
    private data class QuoteReq(
        val shopName: String,
        val shopIds: Map<String, String>,
        val items: List<SelectedCartItem>,
        val location: GeoLocation
    )

    override suspend fun searchShops(keyword: String, location: GeoLocation): ShopSearchResponse =
        withContext(Dispatchers.IO) {
            val req = buildPost("/api/shop/search", json.encodeToString(SearchReq(keyword, location)))
            apiClient.newCall(req).execute().use { res ->
                require(res.isSuccessful) { "PC 引擎搜店失败: HTTP ${res.code}" }
                json.decodeFromString(res.body!!.string())
            }
        }

    override suspend fun fetchMenu(shopIds: Map<String, String>, location: GeoLocation): MenuResponse =
        withContext(Dispatchers.IO) {
            val req = buildPost("/api/shop/menu", json.encodeToString(MenuReq(shopIds, location)))
            apiClient.newCall(req).execute().use { res ->
                require(res.isSuccessful) { "PC 引擎拉取菜单失败: HTTP ${res.code}" }
                json.decodeFromString(res.body!!.string())
            }
        }

    override suspend fun compareQuote(
        shopName: String,
        shopIds: Map<String, String>,
        items: List<SelectedCartItem>,
        location: GeoLocation
    ): CompareQuoteResponse = withContext(Dispatchers.IO) {
        val req = buildPost("/api/quote/compare", json.encodeToString(QuoteReq(shopName, shopIds, items, location)))
        apiClient.newCall(req).execute().use { res ->
            require(res.isSuccessful) { "PC 引擎比价失败: HTTP ${res.code}" }
            json.decodeFromString(res.body!!.string())
        }
    }
}
