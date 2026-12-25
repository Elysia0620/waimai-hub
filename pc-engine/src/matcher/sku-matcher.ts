import crypto from 'node:crypto';
import {
  ALL_PLATFORMS,
  AggregatedShop,
  MatchConfidenceLevel,
  PlatformDish,
  PlatformId,
  PlatformShopCandidate,
  UnifiedMenuItem,
} from '../../../shared-protocol/types.js';

const MARKETING_NOISE_RE =
  /(招牌|热销|必点|爆款|人气|推荐|新品|老板推荐|门店同款|超值|特惠|限时|精选|经典|份量足|现做|单人餐|双人餐)/g;
const BRACKET_CONTENT_RE = /[（(【\[][^）)】\]]*[）)】\]]/g;
const WEIGHT_NOISE_RE = /(约?\d+(\.\d+)?\s*(g|kg|ml|l|克|千克|毫升|斤|两|个|只|片|块|串|杯|碗|份))/gi;
const PUNCT_SPACE_RE = /[\s\-_·.,，。!！?？/\\|'"“”‘’+~～:：;；]+/g;

export function normalizeName(raw: string): string {
  return raw
    .trim()
    .toLowerCase()
    .replace(BRACKET_CONTENT_RE, '')
    .replace(MARKETING_NOISE_RE, '')
    .replace(WEIGHT_NOISE_RE, '')
    .replace(PUNCT_SPACE_RE, '');
}

const SHOP_BRANCH_SUFFIX_RE = /[·\-—|/\s]+[^·\-—|/\s]{1,16}(?:分店|旗舰店|直营店|专卖店|店)$/;

export function normalizeShopName(raw: string): string {
  return raw
    .trim()
    .toLowerCase()
    .replace(BRACKET_CONTENT_RE, '')
    .replace(SHOP_BRANCH_SUFFIX_RE, '')
    .replace(PUNCT_SPACE_RE, '');
}

export function levenshteinDistance(a: string, b: string): number {
  if (a === b) return 0;
  if (!a.length) return b.length;
  if (!b.length) return a.length;

  const prev = new Array<number>(b.length + 1);
  const curr = new Array<number>(b.length + 1);
  for (let j = 0; j <= b.length; j++) prev[j] = j;

  for (let i = 1; i <= a.length; i++) {
    curr[0] = i;
    for (let j = 1; j <= b.length; j++) {
      const cost = a[i - 1] === b[j - 1] ? 0 : 1;
      curr[j] = Math.min(curr[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost);
    }
    for (let j = 0; j <= b.length; j++) prev[j] = curr[j];
  }
  return prev[b.length];
}

function bigramSet(text: string): Set<string> {
  const set = new Set<string>();
  if (text.length <= 1) {
    if (text) set.add(text);
    return set;
  }
  for (let i = 0; i < text.length - 1; i++) {
    set.add(text.slice(i, i + 2));
  }
  return set;
}

export function nameSimilarity(rawA: string, rawB: string): number {
  const a = normalizeName(rawA);
  const b = normalizeName(rawB);
  if (!a || !b) return 0;
  if (a === b) return 1;

  const maxLen = Math.max(a.length, b.length);
  const levSim = 1 - levenshteinDistance(a, b) / maxLen;

  const setA = bigramSet(a);
  const setB = bigramSet(b);
  let inter = 0;
  for (const gram of setA) {
    if (setB.has(gram)) inter++;
  }
  const union = setA.size + setB.size - inter;
  const jaccard = union === 0 ? 0 : inter / union;

  // 包含关系加成（如 "香辣鸡腿堡" vs "麦辣香辣鸡腿堡"）
  const containBonus = a.includes(b) || b.includes(a) ? 0.12 : 0;

  return Math.min(1, levSim * 0.55 + jaccard * 0.45 + containBonus);
}

export function dishMatchScore(a: PlatformDish, b: PlatformDish): number {
  const textSim = nameSimilarity(a.name, b.name);
  const maxPrice = Math.max(a.price, b.price, 1);
  const priceDiffRatio = Math.abs(a.price - b.price) / maxPrice;
  const priceSim = Math.max(0, 1 - priceDiffRatio * 1.4);

  return Number((textSim * 0.72 + priceSim * 0.28).toFixed(4));
}

export function aggregateShops(
  candidatesByPlatform: Partial<Record<PlatformId, PlatformShopCandidate[]>>
): AggregatedShop[] {
  const groups: AggregatedShop[] = [];

  for (const platform of ALL_PLATFORMS) {
    const list = candidatesByPlatform[platform] ?? [];
    for (const candidate of list) {
      let bestGroup: AggregatedShop | null = null;
      let bestScore = 0;

      for (const group of groups) {
        if (group.platforms[platform]) continue;
        const sim = nameSimilarity(
          normalizeShopName(group.displayName),
          normalizeShopName(candidate.shopName)
        );
        const distClose =
          group.distanceMeters != null &&
          candidate.distanceMeters != null &&
          Math.abs(group.distanceMeters - candidate.distanceMeters) <= 250;
        const score = sim + (distClose ? 0.1 : 0);
        if (score >= 0.72 && score > bestScore) {
          bestScore = score;
          bestGroup = group;
        }
      }

      if (bestGroup) {
        bestGroup.platforms[platform] = candidate;
        bestGroup.matchedCount = Object.keys(bestGroup.platforms).length;
      } else {
        const norm = normalizeName(candidate.shopName) || candidate.shopId;
        const groupId = crypto
          .createHash('md5')
          .update(`${norm}:${Math.round((candidate.distanceMeters ?? 0) / 100)}`)
          .digest('hex')
          .slice(0, 12);
        groups.push({
          groupId,
          displayName: candidate.shopName,
          addressHint: candidate.address,
          distanceMeters: candidate.distanceMeters,
          platforms: { [platform]: candidate },
          matchedCount: 1,
        });
      }
    }
  }

  return groups.sort((a, b) => {
    if (b.matchedCount !== a.matchedCount) return b.matchedCount - a.matchedCount;
    return (a.distanceMeters ?? 999999) - (b.distanceMeters ?? 999999);
  });
}

export function unifyMenus(
  menusByPlatform: Partial<Record<PlatformId, PlatformDish[]>>
): UnifiedMenuItem[] {
  const clusters: Array<{
    anchor: PlatformDish;
    normalizedName: string;
    dishes: Partial<Record<PlatformId, PlatformDish>>;
    scores: number[];
    alternatives: Partial<Record<PlatformId, PlatformDish[]>>;
  }> = [];

  // 按平台菜品数从多到少作为聚类种子，提高主菜单覆盖度
  const orderedPlatforms = [...ALL_PLATFORMS].sort(
    (a, b) => (menusByPlatform[b]?.length ?? 0) - (menusByPlatform[a]?.length ?? 0)
  );

  for (const platform of orderedPlatforms) {
    const dishes = menusByPlatform[platform] ?? [];
    for (const dish of dishes) {
      let bestCluster: (typeof clusters)[number] | null = null;
      let bestScore = 0;

      for (const cluster of clusters) {
        if (cluster.dishes[platform]) continue;
        const score = dishMatchScore(cluster.anchor, dish);
        if (score >= 0.60 && score > bestScore) {
          bestScore = score;
          bestCluster = cluster;
        }
      }

      if (bestCluster) {
        bestCluster.dishes[platform] = dish;
        bestCluster.scores.push(bestScore);
      } else {
        clusters.push({
          anchor: dish,
          normalizedName: normalizeName(dish.name) || dish.name,
          dishes: { [platform]: dish },
          scores: [1],
          alternatives: {},
        });
      }
    }
  }

  // 为缺失平台补充 Top-3 候选替代品，方便用户在 UI 上一键改绑
  for (const cluster of clusters) {
    for (const platform of ALL_PLATFORMS) {
      if (cluster.dishes[platform]) continue;
      const pool = menusByPlatform[platform] ?? [];
      const ranked = pool
        .map((d) => ({ dish: d, score: dishMatchScore(cluster.anchor, d) }))
        .filter((x) => x.score >= 0.35)
        .sort((a, b) => b.score - a.score)
        .slice(0, 3)
        .map((x) => x.dish);
      if (ranked.length > 0) {
        cluster.alternatives[platform] = ranked;
      }
    }
  }

  return clusters.map((cluster, idx) => {
    const availablePlatforms = ALL_PLATFORMS.filter((p) => Boolean(cluster.dishes[p]));
    const missingPlatforms = ALL_PLATFORMS.filter((p) => !cluster.dishes[p]);
    const prices = availablePlatforms.map((p) => cluster.dishes[p]!.price);
    const avgScore =
      cluster.scores.reduce((sum, s) => sum + s, 0) / Math.max(cluster.scores.length, 1);

    let confidence: MatchConfidenceLevel = 'single';
    if (availablePlatforms.length >= 2) {
      confidence = avgScore >= 0.82 ? 'high' : 'medium';
    }

    const unifiedId = crypto
      .createHash('md5')
      .update(`${cluster.normalizedName}:${idx}`)
      .digest('hex')
      .slice(0, 12);

    return {
      unifiedId,
      displayName: cluster.anchor.name,
      normalizedName: cluster.normalizedName,
      category: cluster.anchor.category || '默认分类',
      imageUrl: cluster.anchor.imageUrl,
      confidence,
      confidenceScore: Number(avgScore.toFixed(3)),
      minPrice: Math.min(...prices),
      maxPrice: Math.max(...prices),
      availablePlatforms,
      missingPlatforms,
      platformDishes: cluster.dishes,
      alternativeCandidates:
        Object.keys(cluster.alternatives).length > 0 ? cluster.alternatives : undefined,
    };
  });
}
