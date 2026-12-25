import { describe, expect, it } from 'vitest';
import { aggregateShops, nameSimilarity, normalizeName, unifyMenus } from '../matcher/sku-matcher.js';
import { getMockMenu, getMockShops } from '../adapters/mock-data.js';

describe('sku-matcher', () => {
  it('normalizes marketing noise, brackets, and weights', () => {
    expect(normalizeName('招牌香辣鸡腿堡（人气必点）')).toBe('香辣鸡腿堡');
    expect(normalizeName('香辣鸡腿堡 约180g')).toBe('香辣鸡腿堡');
    expect(nameSimilarity('招牌香辣鸡腿堡（人气必点）', '香辣鸡腿堡 约180g')).toBe(1);
  });

  it('aggregates same shop across three platforms', () => {
    const groups = aggregateShops({
      meituan: getMockShops('meituan', '麦当劳'),
      eleme: getMockShops('eleme', '麦当劳'),
      jd: getMockShops('jd', '麦当劳'),
    });
    expect(groups).toHaveLength(1);
    expect(groups[0].matchedCount).toBe(3);
    expect(groups[0].platforms.meituan?.shopId).toContain('mt_');
    expect(groups[0].platforms.eleme?.shopId).toContain('elm_');
    expect(groups[0].platforms.jd?.shopId).toContain('jd_');
  });

  it('unifies menus with high confidence for common items and marks single-platform items', () => {
    const unified = unifyMenus({
      meituan: getMockMenu('meituan'),
      eleme: getMockMenu('eleme'),
      jd: getMockMenu('jd'),
    });

    const burger = unified.find((u) => u.normalizedName.includes('香辣鸡腿堡'));
    expect(burger).toBeDefined();
    expect(burger?.availablePlatforms).toEqual(['meituan', 'eleme', 'jd']);
    expect(burger?.confidence).toBe('high');

    const mcnuggets = unified.find((u) => u.displayName.includes('麦乐鸡'));
    expect(mcnuggets?.confidence).toBe('single');
    expect(mcnuggets?.availablePlatforms).toEqual(['meituan']);
  });
});
