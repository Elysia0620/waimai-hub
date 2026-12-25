import { DatabaseSync } from 'node:sqlite';
import { CONFIG, ensureDataDirs } from '../config.js';

export class LocalCacheStore {
  private db: DatabaseSync;

  constructor(dbPath = CONFIG.dbPath) {
    ensureDataDirs();
    this.db = new DatabaseSync(dbPath);
    this.initSchema();
  }

  private initSchema(): void {
    this.db.exec(`
      CREATE TABLE IF NOT EXISTS kv_cache (
        cache_key TEXT PRIMARY KEY,
        payload TEXT NOT NULL,
        expires_at INTEGER NOT NULL
      );

      CREATE TABLE IF NOT EXISTS shop_bindings (
        group_id TEXT PRIMARY KEY,
        display_name TEXT NOT NULL,
        meituan_shop_id TEXT,
        eleme_shop_id TEXT,
        jd_shop_id TEXT,
        updated_at INTEGER NOT NULL
      );

      CREATE TABLE IF NOT EXISTS compare_history (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        shop_name TEXT NOT NULL,
        cheapest_platform TEXT,
        max_savings REAL NOT NULL,
        payload TEXT NOT NULL,
        created_at INTEGER NOT NULL
      );
    `);
  }

  getJson<T>(key: string): T | null {
    const row = this.db
      .prepare('SELECT payload, expires_at FROM kv_cache WHERE cache_key = ?')
      .get(key) as { payload: string; expires_at: number } | undefined;

    if (!row) return null;
    if (Date.now() > row.expires_at) {
      this.db.prepare('DELETE FROM kv_cache WHERE cache_key = ?').run(key);
      return null;
    }
    return JSON.parse(row.payload) as T;
  }

  setJson<T>(key: string, value: T, ttlMs: number): void {
    const expiresAt = Date.now() + ttlMs;
    this.db
      .prepare(
        `INSERT INTO kv_cache (cache_key, payload, expires_at)
         VALUES (?, ?, ?)
         ON CONFLICT(cache_key) DO UPDATE SET payload = excluded.payload, expires_at = excluded.expires_at`
      )
      .run(key, JSON.stringify(value), expiresAt);
  }

  saveHistory(shopName: string, cheapestPlatform: string | undefined, maxSavings: number, payload: unknown): void {
    this.db
      .prepare(
        `INSERT INTO compare_history (shop_name, cheapest_platform, max_savings, payload, created_at)
         VALUES (?, ?, ?, ?, ?)`
      )
      .run(shopName, cheapestPlatform ?? null, maxSavings, JSON.stringify(payload), Date.now());
  }

  listHistory(limit = 20): Array<{
    id: number;
    shopName: string;
    cheapestPlatform: string | null;
    maxSavings: number;
    createdAt: number;
  }> {
    return this.db
      .prepare(
        `SELECT id, shop_name as shopName, cheapest_platform as cheapestPlatform,
                max_savings as maxSavings, created_at as createdAt
         FROM compare_history ORDER BY id DESC LIMIT ?`
      )
      .all(limit) as Array<{
      id: number;
      shopName: string;
      cheapestPlatform: string | null;
      maxSavings: number;
      createdAt: number;
    }>;
  }

  close(): void {
    this.db.close();
  }
}
