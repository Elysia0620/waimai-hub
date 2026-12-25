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

export class ElemeAdapter implements PlatformAdapter {
  readonly platform = 'eleme' as const;

  constructor(private readonly pool: BrowserPool) {}

  async searchShops(keyword: string, location: GeoLocation): Promise<PlatformShopCandidate[]> {
    if (CONFIG.mockMode) return getMockShops(this.platform, keyword);

    const page = await this.pool.getPage(this.platform);
    const raw = await page.evaluate(
      async ({ kw, lat, lng }) => {
        const res = await fetch(
          `/restapi/shopping/v2/restaurants/search?keyword=${encodeURIComponent(
            kw
          )}&latitude=${lat}&longitude=${lng}&offset=0&limit=10`,
          { credentials: 'include' }
        );
        if (!res.ok) throw new Error(`HTTP_${res.status}`);
        return res.json();
      },
      { kw: keyword, lat: location.lat, lng: location.lng }
    );

    const list = (raw?.inside?.['0']?.restaurant_with_foods ?? []) as Array<Record<string, unknown>>;
    return list.slice(0, 8).map((entry) => {
      const r = (entry.restaurant ?? entry) as Record<string, unknown>;
      const shopId = String(r.id ?? '');
      return {
        platform: this.platform,
        shopId,
        shopName: String(r.name ?? ''),
        address: String(r.address ?? ''),
        distanceMeters: Number(r.distance ?? 0) || undefined,
        minOrderPrice: Number(r.float_minimum_order_amount ?? 0),
        baseDeliveryFee: Number(r.float_delivery_fee ?? 0),
        rating: Number(r.rating ?? 0) || undefined,
        shopUrl: buildCheckoutH5Url(this.platform, shopId),
        deepLink: buildShopDeepLink(this.platform, shopId),
      };
    });
  }

  async fetchMenu(shopId: string, _location: GeoLocation): Promise<PlatformDish[]> {
    if (CONFIG.mockMode) return getMockMenu(this.platform);

    const page = await this.pool.getPage(this.platform);
    const raw = await page.evaluate(async (id) => {
      const res = await fetch(
        `/shopping/v2/menu?restaurant_id=${encodeURIComponent(id)}&terminal=h5`,
        { credentials: 'include' }
      );
      if (!res.ok) throw new Error(`HTTP_${res.status}`);
      return res.json();
    }, shopId);

    const categories = (Array.isArray(raw) ? raw : []) as Array<Record<string, unknown>>;
    const dishes: PlatformDish[] = [];
    for (const cat of categories) {
      const catName = String(cat.name ?? '默认分类');
      const foods = (cat.foods ?? []) as Array<Record<string, unknown>>;
      for (const food of foods) {
        const specs = (food.specfoods ?? []) as Array<Record<string, unknown>>;
        const first = specs[0] ?? food;
        dishes.push({
          platform: this.platform,
          skuId: String(first.sku_id ?? first.food_id ?? food.item_id ?? ''),
          spuId: String(food.item_id ?? ''),
          name: String(food.name ?? ''),
          category: catName,
          price: Number(first.price ?? 0),
          originalPrice: Number(first.original_price ?? 0) || undefined,
          packageFee: Number(first.packing_fee ?? 0),
          inStock: Number(first.stock ?? 1) > 0,
        });
      }
    }
    return dishes;
  }

  async quoteCart(
    shopId: string,
    shopName: string,
    items: SelectedCartItem[],
    location: GeoLocation
  ): Promise<PlatformQuoteResult> {
    const t0 = Date.now();
    const missingItems: string[] = [];
    let goodsPrice = 0;
    let packageFee = 0;

    for (const item of items) {
      const sku = item.platformSkus.eleme;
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
        errorMessage: '饿了么未登录或登录态已失效，请在控制台点击登录饿了么',
        shopId,
        shopName,
        missingItems,
        availableCoupons: [],
        checkoutUrl: buildCheckoutH5Url(this.platform, shopId),
        deepLink: buildShopDeepLink(this.platform, shopId),
        elapsedMs: Date.now() - t0,
      };
    }
    if (status.needsCaptcha) {
      return {
        platform: this.platform,
        platformName: PLATFORM_NAMES[this.platform],
        status: 'CAPTCHA_REQUIRED',
        errorMessage: '饿了么触发安全校验，请打开验证窗口完成人机验证',
        shopId,
        shopName,
        missingItems,
        availableCoupons: [],
        checkoutUrl: buildCheckoutH5Url(this.platform, shopId),
        deepLink: buildShopDeepLink(this.platform, shopId),
        elapsedMs: Date.now() - t0,
        captchaTicketId: `elm_${Date.now()}`,
      };
    }

    const page = await this.pool.getPage(this.platform);
    const preview = await page
      .evaluate(
        async ({ id, lat, lng, entities }) => {
          const res = await fetch('/restapi/booking/v1/cart_client', {
            method: 'POST',
            credentials: 'include',
            headers: { 'content-type': 'application/json' },
            body: JSON.stringify({
              restaurant_id: id,
              latitude: lat,
              longitude: lng,
              entities: [entities],
            }),
          });
          if (!res.ok) throw new Error(`HTTP_${res.status}`);
          return res.json();
        },
        {
          id: shopId,
          lat: location.lat,
          lng: location.lng,
          entities: items
            .filter((i) => i.platformSkus.eleme)
            .map((i) => ({
              id: i.platformSkus.eleme!.skuId,
              quantity: i.quantity,
            })),
        }
      )
      .catch(() => null);

    const deliveryFee = Number(preview?.cart?.deliver_amount ?? 4);
    const deliveryDiscount = Number(preview?.cart?.delivery_discount ?? 0);
    const shopDiscount = Number(preview?.cart?.discount_amount ?? 0);
    const coupons = ((preview?.hongbao_list ?? []) as Array<Record<string, unknown>>).map((c) => ({
      couponId: String(c.sn ?? ''),
      title: String(c.name ?? '饿了么红包'),
      discount: Number(c.amount ?? 0),
      threshold: Number(c.sum_condition ?? 0),
      usable: Boolean(c.is_valid ?? true),
    }));

    const { breakdown, thresholdTip } = calculateBestQuote({
      goodsPrice,
      packageFee,
      deliveryFee,
      deliveryDiscount,
      shopDiscount,
      coupons,
    });

    return {
      platform: this.platform,
      platformName: PLATFORM_NAMES[this.platform],
      status: 'OK',
      shopId,
      shopName,
      missingItems,
      breakdown,
      availableCoupons: coupons,
      thresholdTip,
      checkoutUrl: buildCheckoutH5Url(this.platform, shopId),
      deepLink: buildShopDeepLink(this.platform, shopId),
      elapsedMs: Date.now() - t0,
    };
  }
}
