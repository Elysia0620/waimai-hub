import { CONFIG } from '../config.js';
import { BrowserPool } from '../browser/pool.js';
import { calculateBestQuote } from '../pricing/calculator.js';
import {
  GeoLocation,
  PLATFORM_NAMES,
  PlatformDish,
  PlatformQuoteResult,
  PlatformShopCandidate,
  SelectedCartItem,
} from '../../../shared-protocol/types.js';
import { PlatformAdapter, buildCheckoutH5Url, buildShopDeepLink } from './base.js';
import { getMockMenu, getMockPricingMeta, getMockShops } from './mock-data.js';

export class JdAdapter implements PlatformAdapter {
  readonly platform = 'jd' as const;

  constructor(private readonly pool: BrowserPool) {}

  async searchShops(keyword: string, location: GeoLocation): Promise<PlatformShopCandidate[]> {
    if (CONFIG.mockMode) return getMockShops(this.platform, keyword);

    const page = await this.pool.getPage(this.platform);
    const raw = await page.evaluate(
      async ({ kw, lat, lng }) => {
        const body = encodeURIComponent(JSON.stringify({ key: kw, longitude: lng, latitude: lat, page: 1, pageSize: 10 }));
        const res = await fetch(
          `https://daojia.jd.com/client?functionId=homeSearch/searchByStorePostV_230&body=${body}`,
          { credentials: 'include' }
        );
        if (!res.ok) throw new Error(`HTTP_${res.status}`);
        return res.json();
      },
      { kw: keyword, lat: location.lat, lng: location.lng }
    );

    const list = (raw?.result?.storeSkuList ?? []) as Array<Record<string, unknown>>;
    return list.slice(0, 8).map((item) => {
      const store = (item.store ?? item) as Record<string, unknown>;
      const shopId = String(store.storeId ?? '');
      return {
        platform: this.platform,
        shopId,
        shopName: String(store.storeName ?? ''),
        address: String(store.storeAddress ?? ''),
        distanceMeters: Number(store.distance ?? 0) || undefined,
        minOrderPrice: Number(store.minOrderPrice ?? 0),
        baseDeliveryFee: Number(store.freightWords ?? 0) || 3,
        rating: Number(store.scoreAvg ?? 0) || undefined,
        shopUrl: buildCheckoutH5Url(this.platform, shopId),
        deepLink: buildShopDeepLink(this.platform, shopId),
      };
    });
  }

  async fetchMenu(shopId: string, _location: GeoLocation): Promise<PlatformDish[]> {
    if (CONFIG.mockMode) return getMockMenu(this.platform);

    const page = await this.pool.getPage(this.platform);
    const raw = await page.evaluate(async (id) => {
      const body = encodeURIComponent(JSON.stringify({ storeId: id, page: 1, pageSize: 100 }));
      const res = await fetch(
        `https://daojia.jd.com/client?functionId=store/storeDetailV220&body=${body}`,
        { credentials: 'include' }
      );
      if (!res.ok) throw new Error(`HTTP_${res.status}`);
      return res.json();
    }, shopId);

    const skuList = (raw?.result?.skuList ?? []) as Array<Record<string, unknown>>;
    return skuList.map((sku) => ({
      platform: this.platform,
      skuId: String(sku.skuId ?? ''),
      name: String(sku.skuName ?? ''),
      category: String(sku.catName ?? '默认分类'),
      price: Number(sku.realTimePrice ?? sku.basicPrice ?? 0),
      originalPrice: Number(sku.basicPrice ?? 0) || undefined,
      packageFee: Number(sku.packageFee ?? 1),
      inStock: Number(sku.stockCount ?? 1) > 0,
      imageUrl: String(sku.imgUrl ?? '') || undefined,
    }));
  }

  async quoteCart(
    shopId: string,
    shopName: string,
    items: SelectedCartItem[],
    _location: GeoLocation
  ): Promise<PlatformQuoteResult> {
    const t0 = Date.now();
    const missingItems: string[] = [];
    let goodsPrice = 0;
    let packageFee = 0;

    for (const item of items) {
      const sku = item.platformSkus.jd;
      if (!sku) {
        missingItems.push(item.displayName);
        continue;
      }
      goodsPrice += sku.unitPrice * item.quantity;
      packageFee += sku.packageFee * item.quantity;
    }

    if (CONFIG.mockMode) {
      const meta = getMockPricingMeta(this.platform);
      const { breakdown, thresholdTip } = calculateBestQuote({
        goodsPrice,
        packageFee,
        ...meta,
      });
      return {
        platform: this.platform,
        platformName: PLATFORM_NAMES[this.platform],
        status: 'OK',
        shopId,
        shopName,
        missingItems,
        breakdown,
        availableCoupons: meta.coupons,
        thresholdTip,
        checkoutUrl: buildCheckoutH5Url(this.platform, shopId),
        deepLink: buildShopDeepLink(this.platform, shopId),
        elapsedMs: Date.now() - t0,
      };
    }

    const status = await this.pool.checkLoginStatus(this.platform);
    if (!status.loggedIn) {
      return {
        platform: this.platform,
        platformName: PLATFORM_NAMES[this.platform],
        status: 'NEED_LOGIN',
        errorMessage: '京东外卖未登录或登录态已失效，请在控制台点击登录京东',
        shopId,
        shopName,
        missingItems,
        availableCoupons: [],
        checkoutUrl: buildCheckoutH5Url(this.platform, shopId),
        deepLink: buildShopDeepLink(this.platform, shopId),
        elapsedMs: Date.now() - t0,
      };
    }

    const { breakdown, thresholdTip } = calculateBestQuote({
      goodsPrice,
      packageFee,
      deliveryFee: 3,
      deliveryDiscount: 0,
      shopDiscount: 0,
      coupons: [],
    });

    return {
      platform: this.platform,
      platformName: PLATFORM_NAMES[this.platform],
      status: 'OK',
      shopId,
      shopName,
      missingItems,
      breakdown,
      availableCoupons: [],
      thresholdTip,
      checkoutUrl: buildCheckoutH5Url(this.platform, shopId),
      deepLink: buildShopDeepLink(this.platform, shopId),
      elapsedMs: Date.now() - t0,
    };
  }
}
