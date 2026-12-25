import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const PROJECT_ROOT = path.resolve(__dirname, '..');

function detectSystemBrowser(): string | undefined {
  const candidates = [
    process.env.WAIMAI_BROWSER_PATH,
    'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
    'C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe',
    'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
  ].filter(Boolean) as string[];

  return candidates.find((p) => fs.existsSync(p));
}

export const CONFIG = {
  host: process.env.WAIMAI_HOST ?? '0.0.0.0',
  port: Number(process.env.WAIMAI_PORT ?? 3721),
  authToken: process.env.WAIMAI_API_TOKEN ?? '',
  /** mock=true 时不依赖真实登录态即可演示与全链路联调；默认 live 模式 */
  mockMode: process.env.WAIMAI_MOCK === '1',
  dataDir: path.resolve(PROJECT_ROOT, 'data'),
  profileDir: path.resolve(PROJECT_ROOT, 'data', 'browser-profile'),
  dbPath: path.resolve(PROJECT_ROOT, 'data', 'cache.sqlite'),
  browserExecutablePath: detectSystemBrowser(),
  headless: process.env.WAIMAI_HEADLESS !== '0',
  menuCacheTtlMs: 10 * 60 * 1000,
  platformTimeoutMs: 6500,
};

export function ensureDataDirs(): void {
  fs.mkdirSync(CONFIG.dataDir, { recursive: true });
  fs.mkdirSync(CONFIG.profileDir, { recursive: true });
}
