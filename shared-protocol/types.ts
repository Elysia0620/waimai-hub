export type PlatformId = 'meituan' | 'eleme' | 'jd';

export const ALL_PLATFORMS: PlatformId[] = ['meituan', 'eleme', 'jd'];

export const PLATFORM_NAMES: Record<PlatformId, string> = {
  meituan: '美团外卖',
  eleme: '饿了么',
  jd: '京东外卖',
};

export interface GeoLocation {
  lat: number;
  lng: number;
  address: string;
}

export type PlatformErrorCode =
  | 'OK'
  | 'NEED_LOGIN'
  | 'CAPTCHA_REQUIRED'
  | 'SHOP_NOT_FOUND'
  | 'TIMEOUT'
  | 'NETWORK_ERROR'
  | 'PARSE_ERROR';

export interface PlatformStatus {
  platform: PlatformId;
  loggedIn: boolean;
  needsCaptcha: boolean;
  accountHint?: string;
  lastCheckedAt: number;
  message?: string;
}

export interface PlatformShopCandidate {
  platform: PlatformId;
  shopId: string;
  shopName: string;
  address?: string;
  distanceMeters?: number;
  minOrderPrice: number;
  baseDeliveryFee: number;
  rating?: number;
  monthlySales?: number;
  deliveryTimeMinutes?: number;
  logoUrl?: string;
  shopUrl?: string;
  deepLink?: string;
}

export interface AggregatedShop {
  groupId: string;
  displayName: string;
  addressHint?: string;
  distanceMeters?: number;
  platforms: Partial<Record<PlatformId, PlatformShopCandidate>>;
  matchedCount: number;
}

export interface DishSpecOption {
  specId: string;
  name: string;
  priceDelta: number;
}

export interface DishSpecGroup {
  groupName: string;
  required: boolean;
  multiSelect: boolean;
  options: DishSpecOption[];
}

export interface PlatformDish {
  platform: PlatformId;
  skuId: string;
  spuId?: string;
  name: string;
  category: string;
  price: number;
  originalPrice?: number;
  packageFee: number;
  inStock: boolean;
  imageUrl?: string;
  description?: string;
  specGroups?: DishSpecGroup[];
}

export type MatchConfidenceLevel = 'high' | 'medium' | 'single';

export interface UnifiedMenuItem {
  unifiedId: string;
  displayName: string;
  normalizedName: string;
  category: string;
  imageUrl?: string;
  confidence: MatchConfidenceLevel;
  confidenceScore: number;
  minPrice: number;
  maxPrice: number;
  availablePlatforms: PlatformId[];
  missingPlatforms: PlatformId[];
  platformDishes: Partial<Record<PlatformId, PlatformDish>>;
  alternativeCandidates?: Partial<Record<PlatformId, PlatformDish[]>>;
}

export interface SelectedCartItem {
  unifiedId: string;
  displayName: string;
  quantity: number;
  /** 每个平台实际命中的 SKU（允许用户手动改绑覆盖） */
  platformSkus: Partial<Record<PlatformId, {
    skuId: string;
    spuId?: string;
    name: string;
    unitPrice: number;
    packageFee: number;
    selectedSpecs?: string[];
  }>>;
}

export interface CouponCandidate {
  couponId: string;
  title: string;
  discount: number;
  threshold: number;
  usable: boolean;
  appOnly?: boolean;
  stackable?: boolean;
}

export interface ThresholdTip {
  gapAmount: number;
  extraDiscount: number;
  netSavings: number;
  description: string;
}

export interface QuoteBreakdown {
  goodsPrice: number;
  packageFee: number;
  deliveryFee: number;
  deliveryDiscount: number;
  shopDiscount: number;
  platformCouponDiscount: number;
  selectedCoupon?: CouponCandidate;
  finalPrice: number;
}

export interface PlatformQuoteResult {
  platform: PlatformId;
  platformName: string;
  status: PlatformErrorCode;
  errorMessage?: string;
  shopId?: string;
  shopName?: string;
  missingItems: string[];
  breakdown?: QuoteBreakdown;
  availableCoupons: CouponCandidate[];
  thresholdTip?: ThresholdTip;
  checkoutUrl?: string;
  deepLink?: string;
  elapsedMs: number;
  captchaTicketId?: string;
}

export interface CompareQuoteResponse {
  requestId: string;
  engineSource: 'pc' | 'android-local';
  totalElapsedMs: number;
  cheapestPlatform?: PlatformId;
  maxSavings: number;
  results: PlatformQuoteResult[];
}
