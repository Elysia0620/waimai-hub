import { describe, expect, it } from 'vitest';
import { calculateBestQuote } from '../pricing/calculator.js';

describe('calculateBestQuote', () => {
  it('selects optimal usable coupon and computes exact final price', () => {
    const res = calculateBestQuote({
      goodsPrice: 36,
      packageFee: 3,
      deliveryFee: 5,
      deliveryDiscount: 3,
      shopDiscount: 4,
      coupons: [
        { couponId: 'c1', title: '满25减7', discount: 7, threshold: 25, usable: true },
        { couponId: 'c2', title: '满38减14', discount: 14, threshold: 38, usable: true },
      ],
    });

    // couponBase = 36 + 3 - 4 = 35 -> 只能用 c1(满25减7)，且差 3 元可用 c2(满38减14，净省 4 元)
    expect(res.breakdown.selectedCoupon?.couponId).toBe('c1');
    expect(res.breakdown.finalPrice).toBe(30); // 36 + 3 + (5 - 3) - 4 - 7 = 30
    expect(res.thresholdTip).toBeDefined();
    expect(res.thresholdTip?.gapAmount).toBe(3);
    expect(res.thresholdTip?.netSavings).toBe(4);
  });

  it('never drops final price below zero', () => {
    const res = calculateBestQuote({
      goodsPrice: 10,
      packageFee: 0,
      deliveryFee: 2,
      deliveryDiscount: 2,
      shopDiscount: 5,
      coupons: [{ couponId: 'c1', title: '无门槛15', discount: 15, threshold: 0, usable: true }],
    });
    expect(res.breakdown.finalPrice).toBe(0);
  });
});
