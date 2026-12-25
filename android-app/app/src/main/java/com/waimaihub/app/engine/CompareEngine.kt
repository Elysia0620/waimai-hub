package com.waimaihub.app.engine

import com.waimaihub.app.model.*

interface CompareEngine {
    val engineLabel: String
    suspend fun searchShops(keyword: String, location: GeoLocation): ShopSearchResponse
    suspend fun fetchMenu(shopIds: Map<String, String>, location: GeoLocation): MenuResponse
    suspend fun compareQuote(
        shopName: String,
        shopIds: Map<String, String>,
        items: List<SelectedCartItem>,
        location: GeoLocation
    ): CompareQuoteResponse
}
