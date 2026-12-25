import {
  CouponCandidate,
  PlatformDish,
  PlatformId,
  PlatformShopCandidate,
} from '../../../shared-protocol/types.js';
import { buildCheckoutH5Url, buildShopDeepLink } from './base.js';

export function getMockShops(platform: PlatformId, keyword: string): PlatformShopCandidate[] {
  const kw = keyword.trim() || '麦当劳';
  const baseByPlatform: Record<PlatformId, { shopId: string; suffix: string; delivery: number; minOrder: number }> = {
    meituan: { shopId: `mt_${kw}_01`, suffix: '（中关村广场店）', delivery: 5, minOrder: 20 },
    eleme: { shopId: `elm_${kw}_01`, suffix: '(中关村店)', delivery: 4.5, minOrder: 20 },
    jd: { shopId: `jd_${kw}_01`, suffix: '·中关村广场店', delivery: 3, minOrder: 15 },
  };
  const cfg = baseByPlatform[platform];
  return [
    {
      platform,
      shopId: cfg.shopId,
      shopName: `${kw}${cfg.suffix}`,
      address: '海淀区中关村大街18号',
      distanceMeters: platform === 'jd' ? 860 : 820,
      minOrderPrice: cfg.minOrder,
      baseDeliveryFee: cfg.delivery,
      rating: 4.8,
      monthlySales: platform === 'meituan' ? 3200 : platform === 'eleme' ? 2600 : 1100,
      deliveryTimeMinutes: 32,
      shopUrl: buildCheckoutH5Url(platform, cfg.shopId),
      deepLink: buildShopDeepLink(platform, cfg.shopId),
    },
  ];
}

export function getMockMenu(platform: PlatformId): PlatformDish[] {
  if (platform === 'meituan') {
    return [
      {
        platform,
        skuId: 'mt_sku_1',
        name: '招牌香辣鸡腿堡（人气必点）',
        category: '人气汉堡',
        price: 22.5,
        originalPrice: 25,
        packageFee: 1.5,
        inStock: true,
      },
      {
        platform,
        skuId: 'mt_sku_2',
        name: '经典大份薯条(约130g)',
        category: '小食炸鸡',
        price: 13.5,
        packageFee: 1,
        inStock: true,
      },
      {
        platform,
        skuId: 'mt_sku_3',
        name: '冰镇可口可乐(中杯)',
        category: '饮品',
        price: 8.5,
        packageFee: 1,
        inStock: true,
      },
      {
        platform,
        skuId: 'mt_sku_4',
        name: '麦乐鸡5块装',
        category: '小食炸鸡',
        price: 14,
        packageFee: 1,
        inStock: true,
      },
    ];
  }
  if (platform === 'eleme') {
    return [
      {
        platform,
        skuId: 'elm_sku_1',
        name: '香辣鸡腿堡 约180g',
        category: '主打汉堡',
        price: 23,
        originalPrice: 25,
        packageFee: 2,
        inStock: true,
      },
      {
        platform,
        skuId: 'elm_sku_2',
        name: '大份薯条',
        category: '配餐小食',
        price: 13,
        packageFee: 1,
        inStock: true,
      },
      {
        platform,
        skuId: 'elm_sku_3',
        name: '可口可乐 冰镇',
        category: '饮料',
        price: 9,
        packageFee: 0.5,
        inStock: true,
      },
      {
        platform,
        skuId: 'elm_sku_4',
        name: '香骨鸡腿(单只)',
        category: '配餐小食',
        price: 12.5,
        packageFee: 1,
        inStock: true,
      },
    ];
  }
  return [
    {
      platform,
      skuId: 'jd_sku_1',
      name: '热销香辣鸡腿堡',
      category: '汉堡主食',
      price: 21.9,
      originalPrice: 25,
      packageFee: 1,
      inStock: true,
    },
    {
      platform,
      skuId: 'jd_sku_2',
      name: '爆款大份薯条',
      category: '小食',
      price: 12.9,
      packageFee: 1,
      inStock: true,
    },
    {
      platform,
      skuId: 'jd_sku_3',
      name: '可口可乐(中杯)',
      category: '饮品',
      price: 8,
      packageFee: 0.5,
      inStock: true,
    },
  ];
}

export function getMockPricingMeta(platform: PlatformId): {
  deliveryFee: number;
  deliveryDiscount: number;
  shopDiscount: number;
  coupons: CouponCandidate[];
} {
  if (platform === 'meituan') {
    return {
      deliveryFee: 5,
      deliveryDiscount: 3,
      shopDiscount: 4,
      coupons: [
        { couponId: 'mt_c1', title: '美团神券 满25减7', discount: 7, threshold: 25, usable: true },
        { couponId: 'mt_c2', title: '神券膨胀 满40减14', discount: 14, threshold: 40, usable: true },
      ],
    };
  }
  if (platform === 'eleme') {
    return {
      deliveryFee: 4.5,
      deliveryDiscount: 4.5,
      shopDiscount: 5,
      coupons: [
        { couponId: 'elm_c1', title: '超级吃货卡 满20减6', discount: 6, threshold: 20, usable: true },
        { couponId: 'elm_c2', title: '爆红包 满35减12', discount: 12, threshold: 35, usable: true },
      ],
    };
  }
  return {
    deliveryFee: 3,
    deliveryDiscount: 3,
    shopDiscount: 2,
    coupons: [
      { couponId: 'jd_c1', title: '京东百亿补贴 满20减9', discount: 9, threshold: 20, usable: true },
      { couponId: 'jd_c2', title: 'PLUS专享 满38减15', discount: 15, threshold: 38, usable: true },
    ],
  };
}
