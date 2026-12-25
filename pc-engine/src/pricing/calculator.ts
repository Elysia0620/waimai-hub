import {
  CouponCandidate,
  QuoteBreakdown,
  ThresholdTip,
} from '../../../shared-protocol/types.js';

export interface RawPricingInput {
  goodsPrice: number;
  packageFee: number;
  deliveryFee: number;
  deliveryDiscount?: number;
  shopDiscount?: number;
  coupons: CouponCandidate[];
}

function roundMoney(v: number): number {
  return Math.max(0, Math.round(v * 100) / 100);
}

/**
 * 结合商品原价、打包费、配送费、店铺满减与账号下所有可用红包，
 * 自动挑选最优红包组合并生成“再凑几元可用更大券”的省钱提示。
 */
export function calculateBestQuote(input: RawPricingInput): {
  breakdown: QuoteBreakdown;
  thresholdTip?: ThresholdTip;
} {
  const goodsPrice = roundMoney(input.goodsPrice);
  const packageFee = roundMoney(input.packageFee);
  const deliveryFee = roundMoney(input.deliveryFee);
  const deliveryDiscount = Math.min(deliveryFee, roundMoney(input.deliveryDiscount ?? 0));
  const shopDiscount = roundMoney(input.shopDiscount ?? 0);

  // 多数外卖平台神券/红包门槛按 (商品+打包-店铺满减) 或商品小计校验，这里取常规口径
  const couponBaseAmount = Math.max(0, roundMoney(goodsPrice + packageFee - shopDiscount));

  const usableCoupons = input.coupons.filter(
    (c) => c.usable && couponBaseAmount >= c.threshold
  );

  // 选出抵扣面额最大的红包（相同面额优先非 appOnly）
  usableCoupons.sort((a, b) => {
    if (b.discount !== a.discount) return b.discount - a.discount;
    return Number(Boolean(a.appOnly)) - Number(Boolean(b.appOnly));
  });

  const bestCoupon = usableCoupons[0];
  const platformCouponDiscount = bestCoupon ? roundMoney(bestCoupon.discount) : 0;

  const finalPrice = roundMoney(
    goodsPrice +
      packageFee +
      (deliveryFee - deliveryDiscount) -
      shopDiscount -
      platformCouponDiscount
  );

  // 计算凑单提示：找门槛略高（差额 <= 6 元）且净省 > 0 的更大红包
  let thresholdTip: ThresholdTip | undefined;
  const nearHigherCoupons = input.coupons
    .filter((c) => c.threshold > couponBaseAmount && c.discount > platformCouponDiscount)
    .map((c) => {
      const gapAmount = roundMoney(c.threshold - couponBaseAmount);
      const extraDiscount = roundMoney(c.discount - platformCouponDiscount);
      const netSavings = roundMoney(extraDiscount - gapAmount);
      return { coupon: c, gapAmount, extraDiscount, netSavings };
    })
    .filter((x) => x.gapAmount <= 6 && x.netSavings > 0)
    .sort((a, b) => b.netSavings - a.netSavings);

  if (nearHigherCoupons.length > 0) {
    const top = nearHigherCoupons[0];
    thresholdTip = {
      gapAmount: top.gapAmount,
      extraDiscount: top.extraDiscount,
      netSavings: top.netSavings,
      description: `再凑 ¥${top.gapAmount} 可用「${top.coupon.title}」(满${top.coupon.threshold}减${top.coupon.discount})，预计再省 ¥${top.netSavings}`,
    };
  }

  return {
    breakdown: {
      goodsPrice,
      packageFee,
      deliveryFee,
      deliveryDiscount,
      shopDiscount,
      platformCouponDiscount,
      selectedCoupon: bestCoupon,
      finalPrice,
    },
    thresholdTip,
  };
}
