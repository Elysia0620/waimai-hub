import { chromium, BrowserContext, Page } from 'playwright';
import { CONFIG, ensureDataDirs } from '../config.js';
import { PlatformId, PlatformStatus } from '../../../shared-protocol/types.js';

export const PLATFORM_HOME_URLS: Record<PlatformId, string> = {
  meituan: 'https://h5.waimai.meituan.com/waimai/mindex/home',
  eleme: 'https://h5.ele.me/',
  jd: 'https://daojia.jd.com/html/index.html',
};

const MOBILE_UA =
  'Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36';

export class BrowserPool {
  private context: BrowserContext | null = null;
  private pages: Partial<Record<PlatformId, Page>> = {};
  private headlessMode = CONFIG.headless;

  async init(headless = this.headlessMode): Promise<void> {
    if (this.context && this.headlessMode === headless) return;
    await this.close();
    ensureDataDirs();
    this.headlessMode = headless;

    this.context = await chromium.launchPersistentContext(CONFIG.profileDir, {
      headless,
      executablePath: CONFIG.browserExecutablePath,
      viewport: { width: 390, height: 844 },
      userAgent: MOBILE_UA,
      locale: 'zh-CN',
      timezoneId: 'Asia/Shanghai',
      args: [
        '--disable-blink-features=AutomationControlled',
        '--no-first-run',
        '--no-default-browser-check',
      ],
    });

    await this.context.addInitScript(() => {
      Object.defineProperty(navigator, 'webdriver', { get: () => undefined });
    });
  }

  async getPage(platform: PlatformId): Promise<Page> {
    await this.init(this.headlessMode);
    let page = this.pages[platform];
    if (page && !page.isClosed()) {
      return page;
    }
    page = await this.context!.newPage();
    this.pages[platform] = page;
    await page.goto(PLATFORM_HOME_URLS[platform], {
      waitUntil: 'domcontentloaded',
      timeout: 15000,
    }).catch(() => undefined);
    return page;
  }

  /**
   * 遇到掉登录或滑块验证码时，重启为有界面窗口并把指定平台标签页提到前台，
   * 让用户 3 秒手滑或扫码登录，Cookie 自动写入持久化 profile 目录。
   */
  async openInteractivePage(platform: PlatformId): Promise<{ url: string }> {
    await this.init(false);
    const page = await this.getPage(platform);
    await page.bringToFront();
    return { url: page.url() };
  }

  async checkLoginStatus(platform: PlatformId): Promise<PlatformStatus> {
    if (CONFIG.mockMode) {
      return {
        platform,
        loggedIn: true,
        needsCaptcha: false,
        accountHint: 'Mock演示账号',
        lastCheckedAt: Date.now(),
      };
    }

    try {
      const page = await this.getPage(platform);
      const cookies = await this.context!.cookies(PLATFORM_HOME_URLS[platform]);
      const cookieNames = new Set(cookies.map((c) => c.name));

      const loggedIn =
        (platform === 'meituan' && (cookieNames.has('token') || cookieNames.has('w_token'))) ||
        (platform === 'eleme' && (cookieNames.has('SID') || cookieNames.has('_m_h5_tk'))) ||
        (platform === 'jd' && (cookieNames.has('pt_key') || cookieNames.has('thor')));

      const pageText = await page.evaluate(() => document.body?.innerText?.slice(0, 400) ?? '').catch(() => '');
      const needsCaptcha = /验证|滑块|安全校验|请完成验证/.test(pageText);

      return {
        platform,
        loggedIn,
        needsCaptcha,
        lastCheckedAt: Date.now(),
        message: loggedIn ? '登录态有效' : '未检测到有效登录态，请先登录',
      };
    } catch (err) {
      return {
        platform,
        loggedIn: false,
        needsCaptcha: false,
        lastCheckedAt: Date.now(),
        message: err instanceof Error ? err.message : String(err),
      };
    }
  }

  async capturePageScreenshot(platform: PlatformId): Promise<Buffer> {
    const page = await this.getPage(platform);
    return page.screenshot({ type: 'jpeg', quality: 75 });
  }

  async close(): Promise<void> {
    if (this.context) {
      await this.context.close().catch(() => undefined);
      this.context = null;
      this.pages = {};
    }
  }
}
