import {
  GeoLocation,
  PlatformDish,
  PlatformId,
  PlatformQuoteResult,
  PlatformShopCandidate,
  SelectedCartItem,
} from '../../../shared-protocol/types.js';

export interface PlatformAdapter {
  readonly platform: PlatformId;
  searchShops(keyword: string, location: GeoLocation): Promise<PlatformShopCandidate[]>;
  fetchMenu(shopId: string, location: GeoLocation): Promise<PlatformDish[]>;
  quoteCart(
    shopId: string,
    shopName: string,
    items: SelectedCartItem[],
    location: GeoLocation
  ): Promise<PlatformQuoteResult>;
}

export function buildShopDeepLink(platform: PlatformId, shopId: string): string {
  switch (platform) {
    case 'meituan':
      return `imeituan://www.meituan.com/takeout/food/menu?poi_id=${encodeURIComponent(shopId)}`;
    case 'eleme':
      return `eleme://restaurant?restaurant_id=${encodeURIComponent(shopId)}`;
    case 'jd':
      return `openapp.jdmobile://virtual?params=${encodeURIComponent(
        JSON.stringify({ category: 'jump', des: 'jddj', storeId: shopId })
      )}`;
  }
}

export function buildCheckoutH5Url(platform: PlatformId, shopId: string): string {
  switch (platform) {
    case 'meituan':
      return `https://h5.waimai.meituan.com/waimai/mindex/menu?dpShopId=${encodeURIComponent(shopId)}`;
    case 'eleme':
      return `https://h5.ele.me/shop/#id=${encodeURIComponent(shopId)}`;
    case 'jd':
      return `https://daojia.jd.com/html/index.html#storeHome/storeId:${encodeURIComponent(shopId)}`;
  }
}
