import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { CONFIG } from '../config.js';
import { buildServer } from '../server.js';

describe('pc-engine HTTP API (mock mode)', () => {
  let ctx: ReturnType<typeof buildServer>;

  beforeAll(async () => {
    CONFIG.mockMode = true;
    ctx = buildServer({ dbPath: ':memory:' });
    await ctx.app.ready();
  });

  afterAll(async () => {
    await ctx.app.close();
  });

  it('completes search -> menu -> compare end-to-end flow', async () => {
    const health = await ctx.app.inject({ method: 'GET', url: '/health' });
    expect(health.statusCode).toBe(200);
    expect(health.json().ok).toBe(true);

    const search = await ctx.app.inject({
      method: 'POST',
      url: '/api/shop/search',
      payload: { keyword: '麦当劳', location: { lat: 39.98, lng: 116.31, address: '中关村' } },
    });
    expect(search.statusCode).toBe(200);
    const shop = search.json().shops[0];
    expect(shop.matchedCount).toBe(3);

    const shopIds = {
      meituan: shop.platforms.meituan.shopId,
      eleme: shop.platforms.eleme.shopId,
      jd: shop.platforms.jd.shopId,
    };

    const menuRes = await ctx.app.inject({
      method: 'POST',
      url: '/api/shop/menu',
      payload: { shopIds },
    });
    expect(menuRes.statusCode).toBe(200);
    const menuItems = menuRes.json().items;
    const burger = menuItems.find((i: { displayName: string }) => i.displayName.includes('香辣鸡腿堡'));
    const fries = menuItems.find((i: { displayName: string }) => i.displayName.includes('薯条'));

    const compare = await ctx.app.inject({
      method: 'POST',
      url: '/api/quote/compare',
      payload: {
        shopName: shop.displayName,
        shopIds,
        items: [burger, fries].map((d) => ({
          unifiedId: d.unifiedId,
          displayName: d.displayName,
          quantity: 1,
          platformSkus: {
            meituan: {
              skuId: d.platformDishes.meituan.skuId,
              name: d.platformDishes.meituan.name,
              unitPrice: d.platformDishes.meituan.price,
              packageFee: d.platformDishes.meituan.packageFee,
            },
            eleme: {
              skuId: d.platformDishes.eleme.skuId,
              name: d.platformDishes.eleme.name,
              unitPrice: d.platformDishes.eleme.price,
              packageFee: d.platformDishes.eleme.packageFee,
            },
            jd: {
              skuId: d.platformDishes.jd.skuId,
              name: d.platformDishes.jd.name,
              unitPrice: d.platformDishes.jd.price,
              packageFee: d.platformDishes.jd.packageFee,
            },
          },
        })),
      },
    });

    expect(compare.statusCode).toBe(200);
    const body = compare.json();
    expect(body.results).toHaveLength(3);
    expect(body.cheapestPlatform).toBeDefined();
    expect(body.maxSavings).toBeGreaterThanOrEqual(0);
  });
});
