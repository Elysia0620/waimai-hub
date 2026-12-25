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

export class MeituanAdapter implements PlatformAdapter {
  readonly platform = 'meituan' as const;

  constructor(private readonly pool: BrowserPool) {}

  async searchShops(keyword: string, location: GeoLocation): Promise<PlatformShopCandidate[]> {
    if (CONFIG.mockMode) return getMockShops(this.platform, keyword);

    const page = await this.pool.getPage(this.platform);
    const raw = await page.evaluate(
      async ({ kw, lat, lng }) => {
        const res = await fetch(
          `/openh5/search/globalpage?keyword=${encodeURIComponent(kw)}&wm_latitude=${Math.round(
            lat * 1e6
          )}&wm_longitude=${Math.round(lng * 1e6)}`,
          { credentials: 'include' }
        );
        if (!res.ok) throw new Error(`HTTP_${res.status}`);
        return res.json();
      },
      { kw: keyword, lat: location.lat, lng: location.lng }
    );

    const list = (raw?.data?.search_poi_list ?? []) as Array<Record<string, unknown>>;
    return list.slice(0, 8).map((item) => {
      const shopId = String(item.wm_poi_id ?? item.poi_id ?? '');
      return {
        platform: this.platform,
        shopId,
        shopName: String(item.name ?? ''),
        address: String(item.address ?? ''),
        distanceMeters: Number(item.distance_num ?? 0) || undefined,
        minOrderPrice: Number(item.min_price ?? 0),
        baseDeliveryFee: Number(item.shipping_fee ?? 0),
        rating: Number(item.wm_poi_score ?? 0) || undefined,
        shopUrl: buildCheckoutH5Url(this.platform, shopId),
        deepLink: buildShopDeepLink(this.platform, shopId),
      };
    });
  }

  async fetchMenu(shopId: string, _location: GeoLocation): Promise<PlatformDish[]> {
    if (CONFIG.mockMode) return getMockMenu(this.platform);

    const page = await this.pool.getPage(this.platform);
    const raw = await page.evaluate(async (id) => {
      const res = await fetch(`/openh5/poi/food?wm_poi_id=${encodeURIComponent(id)}`, {
        credentials: 'include',
      });
      if (!res.ok) throw new Error(`HTTP_${res.status}`);
      return res.json();
    }, shopId);

    const tags = (raw?.data?.food_spu_tags ?? []) as Array<Record<string, unknown>>;
    const dishes: PlatformDish[] = [];
    for (const tag of tags) {
      const cat = String(tag.name ?? '默认分类');
      const spus = (tag.spus ?? []) as Array<Record<string, unknown>>;
      for (const spu of spus) {
        const skus = (spu.skus ?? []) as Array<Record<string, unknown>>;
        const firstSku = skus[0] ?? spu;
        dishes.push({
          platform: this.platform,
          skuId: String(firstSku.id ?? spu.id ?? ''),
          spuId: String(spu.id ?? ''),
          name: String(spu.name ?? ''),
          category: cat,
          price: Number(firstSku.price ?? spu.min_price ?? 0),
          originalPrice: Number(firstSku.origin_price ?? 0) || undefined,
          packageFee: Number(firstSku.box_price ?? 0),
          inStock: Number(firstSku.status ?? 0) === 0,
          imageUrl: String(spu.picture ?? '') || undefined,
        });
      }
    }
    return dishes;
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
      const sku = item.platformSkus.meituan;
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
        errorMessage: '美团外卖未登录或登录态已失效，请在控制台点击登录美团',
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
        errorMessage: '美团外卖触发滑块验证，请打开验证窗口完成人机校验',
        shopId,
        shopName,
        missingItems,
        availableCoupons: [],
        checkoutUrl: buildCheckoutH5Url(this.platform, shopId),
        deepLink: buildShopDeepLink(this.platform, shopId),
        elapsedMs: Date.now() - t0,
        captchaTicketId: `mt_${Date.now()}`,
      };
    }

    // 真实环境调用 H5 试算接口（携带页面内签名与账号神券）
    const page = await this.pool.getPage(this.platform);
    const preview = await page
      .evaluate(
        async ({ id, cart }) => {
          const res = await fetch('/openh5/order/preview', {
            method: 'POST',
            credentials: 'include',
            headers: { 'content-type': 'application/json' },
            body: JSON.stringify({ wm_poi_id: id, food_list: cart }),
          });
          if (!res.ok) throw new Error(`HTTP_${res.status}`);
          return res.json();
        },
        {
          id: shopId,
          cart: items
            .filter((i) => i.platformSkus.meituan)
            .map((i) => ({
              sku_id: i.platformSkus.meituan!.skuId,
              spu_id: i.platformSkus.meituan!.spuId,
              count: i.quantity,
            })),
        }
      )
      .catch(() => null);

    const deliveryFee = Number(preview?.data?.shipping_fee ?? 4);
    const deliveryDiscount = Number(preview?.data?.shipping_fee_discount ?? 0);
    const shopDiscount = Number(preview?.data?.shop_discount ?? 0);
    const coupons = ((preview?.data?.coupons ?? []) as Array<Record<string, unknown>>).map((c) => ({
      couponId: String(c.coupon_view_id ?? ''),
      title: String(c.title ?? '美团红包'),
      discount: Number(c.amount ?? 0),
      threshold: Number(c.price_limit ?? 0),
      usable: Boolean(c.usable ?? true),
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
