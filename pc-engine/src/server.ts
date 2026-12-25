import crypto from 'node:crypto';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import Fastify, { FastifyInstance } from 'fastify';
import cors from '@fastify/cors';
import fastifyStatic from '@fastify/static';
import { CONFIG } from './config.js';
import { LocalCacheStore } from './store/cache.js';
import { BrowserPool } from './browser/pool.js';
import { PlatformAdapter } from './adapters/base.js';
import { MeituanAdapter } from './adapters/meituan.js';
import { ElemeAdapter } from './adapters/eleme.js';
import { JdAdapter } from './adapters/jd.js';
import { aggregateShops, unifyMenus } from './matcher/sku-matcher.js';
import {
  ALL_PLATFORMS,
  CompareQuoteResponse,
  GeoLocation,
  PLATFORM_NAMES,
  PlatformDish,
  PlatformId,
  PlatformQuoteResult,
  PlatformShopCandidate,
  SelectedCartItem,
} from '../../shared-protocol/types.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));

function withTimeout<T>(promise: Promise<T>, ms: number, label: string): Promise<T> {
  return new Promise<T>((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`${label}_TIMEOUT`)), ms);
    promise.then(
      (v) => {
        clearTimeout(timer);
        resolve(v);
      },
      (err) => {
        clearTimeout(timer);
        reject(err);
      }
    );
  });
}

export function buildServer(options?: { dbPath?: string }): {
  app: FastifyInstance;
  pool: BrowserPool;
  store: LocalCacheStore;
} {
  const app = Fastify({ logger: false });
  const store = new LocalCacheStore(options?.dbPath);
  const pool = new BrowserPool();

  const adapters: Record<PlatformId, PlatformAdapter> = {
    meituan: new MeituanAdapter(pool),
    eleme: new ElemeAdapter(pool),
    jd: new JdAdapter(pool),
  };

  app.register(cors, { origin: true });
  app.register(fastifyStatic, {
    root: path.resolve(__dirname, '..', 'public'),
    prefix: '/',
  });

  // 可选 Token 鉴权（供手机经 Tailscale/局域网接入时保护 PC 引擎）
  app.addHook('onRequest', async (req, reply) => {
    if (!CONFIG.authToken) return;
    if (req.url === '/health' || req.url === '/' || req.url.startsWith('/assets/')) return;
    const token = req.headers['x-waimai-token'] ?? (req.query as Record<string, string>)?.token;
    if (token !== CONFIG.authToken) {
      reply.code(401).send({ error: 'UNAUTHORIZED' });
    }
  });

  app.get('/health', async () => ({
    ok: true,
    engine: 'pc',
    mockMode: CONFIG.mockMode,
    timestamp: Date.now(),
  }));

  app.get('/api/auth/status', async () => {
    const statuses = await Promise.all(ALL_PLATFORMS.map((p) => pool.checkLoginStatus(p)));
    return { platforms: statuses, mockMode: CONFIG.mockMode };
  });

  app.post<{ Body: { platform: PlatformId } }>('/api/auth/login', async (req, reply) => {
    const platform = req.body?.platform;
    if (!ALL_PLATFORMS.includes(platform)) {
      return reply.code(400).send({ error: 'INVALID_PLATFORM' });
    }
    if (CONFIG.mockMode) {
      return { ok: true, message: '当前处于 Mock 模式，无需真实登录' };
    }
    const opened = await pool.openInteractivePage(platform);
    return { ok: true, platform, openedUrl: opened.url };
  });

  app.get<{ Params: { platform: PlatformId } }>('/api/captcha/:platform/screenshot', async (req, reply) => {
    const platform = req.params.platform;
    if (!ALL_PLATFORMS.includes(platform)) {
      return reply.code(400).send({ error: 'INVALID_PLATFORM' });
    }
    const buf = await pool.capturePageScreenshot(platform);
    reply.type('image/jpeg').send(buf);
  });

  app.post<{ Body: { keyword: string; location: GeoLocation } }>('/api/shop/search', async (req, reply) => {
    const { keyword, location } = req.body ?? {};
    if (!keyword?.trim()) {
      return reply.code(400).send({ error: 'KEYWORD_REQUIRED' });
    }
    const loc: GeoLocation = location ?? { lat: 39.984154, lng: 116.30749, address: '默认位置' };
    const t0 = Date.now();

    const settled = await Promise.allSettled(
      ALL_PLATFORMS.map(async (p) => ({
        platform: p,
        shops: await withTimeout(adapters[p].searchShops(keyword, loc), CONFIG.platformTimeoutMs, p),
      }))
    );

    const byPlatform: Partial<Record<PlatformId, PlatformShopCandidate[]>> = {};
    const errors: Partial<Record<PlatformId, string>> = {};
    settled.forEach((res, idx) => {
      const p = ALL_PLATFORMS[idx];
      if (res.status === 'fulfilled') {
        byPlatform[p] = res.value.shops;
      } else {
        errors[p] = res.reason instanceof Error ? res.reason.message : String(res.reason);
      }
    });

    const shops = aggregateShops(byPlatform);
    return {
      elapsedMs: Date.now() - t0,
      shops,
      errors,
    };
  });

  app.post<{
    Body: {
      shopIds: Partial<Record<PlatformId, string>>;
      location?: GeoLocation;
      forceRefresh?: boolean;
    };
  }>('/api/shop/menu', async (req) => {
    const { shopIds = {}, location, forceRefresh } = req.body ?? {};
    const loc: GeoLocation = location ?? { lat: 39.984154, lng: 116.30749, address: '默认位置' };
    const cacheKey = `menu:${JSON.stringify(shopIds)}`;

    if (!forceRefresh) {
      const cached = store.getJson<{ items: ReturnType<typeof unifyMenus>; errors: Record<string, string> }>(cacheKey);
      if (cached) {
        return { ...cached, fromCache: true };
      }
    }

    const t0 = Date.now();
    const targetPlatforms = ALL_PLATFORMS.filter((p) => Boolean(shopIds[p]));
    const settled = await Promise.allSettled(
      targetPlatforms.map(async (p) => ({
        platform: p,
        dishes: await withTimeout(adapters[p].fetchMenu(shopIds[p]!, loc), CONFIG.platformTimeoutMs, p),
      }))
    );

    const menusByPlatform: Partial<Record<PlatformId, PlatformDish[]>> = {};
    const errors: Partial<Record<PlatformId, string>> = {};
    settled.forEach((res, idx) => {
      const p = targetPlatforms[idx];
      if (res.status === 'fulfilled') {
        menusByPlatform[p] = res.value.dishes;
      } else {
        errors[p] = res.reason instanceof Error ? res.reason.message : String(res.reason);
      }
    });

    const items = unifyMenus(menusByPlatform);
    const payload = { items, errors, elapsedMs: Date.now() - t0 };
    store.setJson(cacheKey, payload, CONFIG.menuCacheTtlMs);
    return { ...payload, fromCache: false };
  });

  app.post<{
    Body: {
      shopName: string;
      shopIds: Partial<Record<PlatformId, string>>;
      items: SelectedCartItem[];
      location?: GeoLocation;
    };
  }>('/api/quote/compare', async (req, reply) => {
    const { shopName = '目标店铺', shopIds = {}, items = [], location } = req.body ?? {};
    if (!items.length) {
      return reply.code(400).send({ error: 'ITEMS_REQUIRED' });
    }
    const loc: GeoLocation = location ?? { lat: 39.984154, lng: 116.30749, address: '默认位置' };
    const t0 = Date.now();

    const settled = await Promise.allSettled(
      ALL_PLATFORMS.map(async (p): Promise<PlatformQuoteResult> => {
        const sid = shopIds[p];
        if (!sid) {
          return {
            platform: p,
            platformName: PLATFORM_NAMES[p],
            status: 'SHOP_NOT_FOUND',
            errorMessage: '该平台未匹配到此门店',
            missingItems: items.map((i) => i.displayName),
            availableCoupons: [],
            elapsedMs: 0,
          };
        }
        return withTimeout(
          adapters[p].quoteCart(sid, shopName, items, loc),
          CONFIG.platformTimeoutMs,
          p
        );
      })
    );

    const results: PlatformQuoteResult[] = settled.map((res, idx) => {
      const p = ALL_PLATFORMS[idx];
      if (res.status === 'fulfilled') return res.value;
      return {
        platform: p,
        platformName: PLATFORM_NAMES[p],
        status: 'TIMEOUT',
        errorMessage: res.reason instanceof Error ? res.reason.message : String(res.reason),
        missingItems: [],
        availableCoupons: [],
        elapsedMs: Date.now() - t0,
      };
    });

    const validQuotes = results
      .filter((r) => r.status === 'OK' && r.breakdown && r.missingItems.length === 0)
      .sort((a, b) => a.breakdown!.finalPrice - b.breakdown!.finalPrice);

    const cheapest = validQuotes[0];
    const mostExpensive = validQuotes[validQuotes.length - 1];
    const maxSavings =
      cheapest && mostExpensive
        ? Math.max(0, Math.round((mostExpensive.breakdown!.finalPrice - cheapest.breakdown!.finalPrice) * 100) / 100)
        : 0;

    const response: CompareQuoteResponse = {
      requestId: crypto.randomUUID(),
      engineSource: 'pc',
      totalElapsedMs: Date.now() - t0,
      cheapestPlatform: cheapest?.platform,
      maxSavings,
      results,
    };

    store.saveHistory(shopName, response.cheapestPlatform, maxSavings, response);
    return response;
  });

  app.get('/api/history', async () => ({
    items: store.listHistory(20),
  }));

  app.addHook('onClose', async () => {
    await pool.close();
    store.close();
  });

  return { app, pool, store };
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const { app } = buildServer();
  app
    .listen({ host: CONFIG.host, port: CONFIG.port })
    .then((address) => {
      console.log(
        `[WaimaiHub PC Engine] listening on ${address} (mockMode=${CONFIG.mockMode}, browser=${
          CONFIG.browserExecutablePath ?? 'playwright-bundled'
        })`
      );
    })
    .catch((err) => {
      console.error(err);
      process.exit(1);
    });
}
