(function () {
  // 0. 浏览器环境隐身：确保 webdriver 为 false、Client Hints 对齐 Chrome、包装函数伪装为 [native code]、内部标记不可枚举
  const setHiddenFlag = (name, val) => {
    try {
      Object.defineProperty(window, name, { value: val, enumerable: false, configurable: true, writable: true });
    } catch (e) {
      window[name] = val;
    }
  };

  const nativeMap = window.__WM_NATIVE_MAP__ || new WeakMap();
  setHiddenFlag('__WM_NATIVE_MAP__', nativeMap);
  if (!window.__WM_TOSTR_HOOKED__) {
    setHiddenFlag('__WM_TOSTR_HOOKED__', true);
    try {
      const origFnToString = Function.prototype.toString;
      const wrappedToString = function () {
        if (nativeMap.has(this)) return nativeMap.get(this);
        return origFnToString.apply(this, arguments);
      };
      nativeMap.set(wrappedToString, 'function toString() { [native code] }');
      Object.defineProperty(Function.prototype, 'toString', {
        value: wrappedToString,
        writable: true,
        configurable: true
      });
    } catch (e) {}
  }
  const maskNative = (fn, name) => {
    try { nativeMap.set(fn, `function ${name}() { [native code] }`); } catch (e) {}
    return fn;
  };

  try {
    if (navigator && navigator.webdriver !== false) {
      Object.defineProperty(navigator, 'webdriver', {
        get: maskNative(function webdriver() { return false; }, 'get webdriver'),
        configurable: true,
      });
    }
  } catch (e) {}

  // 对齐 navigator.userAgentData.brands，消除 Stealth UA（已去 ; wv）与 Client Hints("Android WebView") 冲突
  try {
    const uad = navigator && navigator.userAgentData;
    if (uad && Array.isArray(uad.brands) && uad.brands.some((b) => /WebView/i.test(String(b && b.brand || '')))) {
      const cleanBrands = uad.brands.map((b) =>
        /WebView/i.test(String(b && b.brand || '')) ? { brand: 'Google Chrome', version: b.version } : b
      );
      const origGetHighEntropy = typeof uad.getHighEntropyValues === 'function'
        ? uad.getHighEntropyValues.bind(uad) : null;
      const fakeUad = {
        brands: cleanBrands,
        mobile: uad.mobile !== false,
        platform: uad.platform || 'Android',
        toJSON: maskNative(function toJSON() {
          return { brands: cleanBrands, mobile: uad.mobile !== false, platform: uad.platform || 'Android' };
        }, 'toJSON'),
        getHighEntropyValues: maskNative(async function getHighEntropyValues(hints) {
          const res = origGetHighEntropy ? await origGetHighEntropy(hints) : {};
          const copy = Object.assign({}, res, { brands: cleanBrands });
          if (Array.isArray(copy.fullVersionList)) {
            copy.fullVersionList = copy.fullVersionList.map((b) =>
              /WebView/i.test(String(b && b.brand || '')) ? { brand: 'Google Chrome', version: b.version } : b
            );
          }
          return copy;
        }, 'getHighEntropyValues')
      };
      Object.defineProperty(navigator, 'userAgentData', {
        get: maskNative(function userAgentData() { return fakeUad; }, 'get userAgentData'),
        configurable: true
      });
    }
  } catch (e) {}

  // 1. Geolocation override so H5 pages get reliable coordinates immediately
  if (!window.__WAIMAI_GEO_HOOKED__ && navigator.geolocation) {
    setHiddenFlag('__WAIMAI_GEO_HOOKED__', true);
    const makePos = () => {
      const g = window.__WAIMAI_GEO__ || { lat: 31.230416, lng: 121.473701 };
      return {
        coords: {
          latitude: g.lat,
          longitude: g.lng,
          accuracy: 25,
          altitude: null,
          altitudeAccuracy: null,
          heading: null,
          speed: null,
        },
        timestamp: Date.now(),
      };
    };
    const origGet = navigator.geolocation.getCurrentPosition.bind(navigator.geolocation);
    navigator.geolocation.getCurrentPosition = maskNative(function getCurrentPosition(success, error, opts) {
      try {
        if (window.__WAIMAI_GEO__ && window.__WAIMAI_GEO__.lat) {
          setTimeout(() => success && success(makePos()), 30);
          return;
        }
      } catch (e) {}
      return origGet(success, error, opts);
    }, 'getCurrentPosition');
    navigator.geolocation.watchPosition = maskNative(function watchPosition(success) {
      setTimeout(() => success && success(makePos()), 30);
      return 1;
    }, 'watchPosition');
  }

  // 2. Non-intrusive fetch & XHR network response sniffer
  if (!window.__WAIMAI_NET_HOOKED__) {
    setHiddenFlag('__WAIMAI_NET_HOOKED__', true);
    const shouldCapture = (url) => {
      if (!url || typeof url !== 'string') return false;
      if (/catfront|uranus|metric|monitor|h5speed|behavior_report|gm\.mmstat|owl|crayfish|report\.meituan|dreport|lx0\.meituan|h5Config|yinliu|osake|abtest|getVersionInfo|jsTk/i.test(url)) {
        return false;
      }
      return /openh5\/search\/globalpage|openh5\/v2\/poi\/food|openh5\/poi\/info|openh5\/address\/list|mtop\.|restapi|pizza|daojia\.jd\.com|api\.m\.jd\.com|search_lbsChannelSearch|getShopMainFloor|shop_bpaas_prodlist|shop_bpaas_popup_storeCoupon|deal_bpass_cart_query|address_cmpnt_queryCurrentAddress/i.test(url);
    };

    const reportCapture = (url, status, text) => {
      try {
        if (!text || text.length < 15) return;
        const t = text.trim();
        if (!(t.startsWith('{') || t.startsWith('[') || /^[a-zA-Z0-9_$]+\s*\(\s*[\{\[]/.test(t))) return;
        if (/openh5\/v2\/poi\/food/i.test(String(url)) && Number(status) === 200 && t.startsWith('{')) {
          try {
            const parsed = JSON.parse(t);
            if (parsed && parsed.code === 0 && parsed.data) {
              setHiddenFlag('__WAIMAI_MT_FOOD_CACHE__', {
                href: String(location.href || ''),
                ts: Date.now(),
                json: parsed
              });
            }
          } catch (e) {}
        }
        if (window.WaimaiAndroidBridge && window.WaimaiAndroidBridge.onApiCaptured) {
          window.WaimaiAndroidBridge.onApiCaptured(String(url), Number(status) || 200, t.slice(0, 1500000));
        }
      } catch (e) {}
    };

    const enrichApiUrl = (rawUrl, body) => {
      try {
        const u = String(rawUrl || '');
        if (!u || !/api\.m\.jd\.com/i.test(u) || /functionId=/i.test(u) || !body) return u;
        let bodyStr = '';
        if (typeof body === 'string') {
          bodyStr = body;
        } else if (typeof URLSearchParams !== 'undefined' && body instanceof URLSearchParams) {
          bodyStr = body.toString();
        } else if (typeof FormData !== 'undefined' && body instanceof FormData && body.get) {
          const fnVal = body.get('functionId');
          if (fnVal) bodyStr = 'functionId=' + encodeURIComponent(String(fnVal));
        }
        const m = bodyStr.match(/(?:^|&)functionId=([A-Za-z0-9_.-]+)/) || bodyStr.match(/"functionId"\s*:\s*"([A-Za-z0-9_.-]+)"/);
        if (m && m[1]) {
          return u + (u.includes('?') ? '&' : '?') + '__fn=' + encodeURIComponent(m[1]);
        }
      } catch (e) {}
      return String(rawUrl || '');
    };

    if (window.fetch) {
      const origFetch = window.fetch;
      window.fetch = maskNative(function fetch(input, init) {
        const rawUrl = typeof input === 'string' ? input : (input && input.url) || '';
        const url = enrichApiUrl(rawUrl, init && init.body);
        return origFetch.apply(this, arguments).then((res) => {
          if (shouldCapture(url)) {
            res.clone().text().then((txt) => reportCapture(url, res.status, txt)).catch(() => {});
          }
          return res;
        });
      }, 'fetch');
    }

    const XHR = window.XMLHttpRequest;
    if (XHR && XHR.prototype) {
      const origOpen = XHR.prototype.open;
      const origSend = XHR.prototype.send;
      XHR.prototype.open = maskNative(function open(method, url) {
        this.__wm_url__ = url;
        return origOpen.apply(this, arguments);
      }, 'open');
      XHR.prototype.send = maskNative(function send(body) {
        const capturedUrl = enrichApiUrl(this.__wm_url__, body);
        this.addEventListener('load', function () {
          try {
            if (shouldCapture(capturedUrl)) {
              reportCapture(capturedUrl, this.status, this.responseText || '');
            }
          } catch (e) {}
        });
        return origSend.apply(this, arguments);
      }, 'send');
    }
  }

  // 3. Eleme minisearch input helper (supports Shadow DOM & standard INPUT)
  setHiddenFlag('__waimaiSearchEleme', function (keyword) {
    try {
      let inp = null;
      const walk = (root) => {
        if (!root || inp) return;
        const nodes = root.querySelectorAll ? root.querySelectorAll('*') : [];
        for (const el of nodes) {
          if (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA') {
            inp = el;
            return;
          }
          if (el.shadowRoot) walk(el.shadowRoot);
        }
      };
      walk(document);
      if (inp) {
        const proto = inp.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
        const setter = Object.getOwnPropertyDescriptor(proto, 'value')?.set;
        inp.focus();
        if (setter) setter.call(inp, keyword);
        else inp.value = keyword;
        inp.dispatchEvent(new Event('input', { bubbles: true, composed: true }));
        inp.dispatchEvent(new Event('change', { bubbles: true, composed: true }));
      }
      const searchBtn = Array.from(document.querySelectorAll('*')).find(
        (e) => e.childElementCount === 0 && (e.innerText || '').trim() === '搜索'
      );
      if (searchBtn) {
        searchBtn.click();
        return JSON.stringify({ ok: true, mode: 'btn', hasInput: !!inp });
      }
      if (inp) {
        inp.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', keyCode: 13, which: 13, bubbles: true, composed: true }));
        inp.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', keyCode: 13, which: 13, bubbles: true, composed: true }));
        return JSON.stringify({ ok: true, mode: 'enter', hasInput: true });
      }
      return JSON.stringify({ ok: false, error: 'no input found' });
    } catch (e) {
      return JSON.stringify({ ok: false, error: String(e) });
    }
  });

  // 4. Eleme minisearch/result structured DOM extractor (reliable fallback alongside MTOP)
  setHiddenFlag('__waimaiExtractElemeSearch', function (keyword) {
    try {
      const fullText = (document.body && document.body.innerText || '').replace(/\u00a0/g, ' ');
      const cards = [];
      // Find containers that look like individual shop cards (have 起送 and 配送 or 月售, compact text)
      const allDivs = Array.from(document.querySelectorAll('div, section, article, li'));
      const seenTexts = new Set();
      for (const el of allDivs) {
        const txt = (el.innerText || '').replace(/\s+/g, ' ').trim();
        if (txt.length < 25 || txt.length > 520) continue;
        if (!txt.includes('起送') || !txt.includes('月售')) continue;
        // Skip outer wrappers that hold multiple shop cards
        const qisongCount = (txt.match(/起送/g) || []).length;
        if (qisongCount !== 1) continue;
        if (seenTexts.has(txt)) continue;
        seenTexts.add(txt);

        // Extract shop title: try heading / prominent child or image alt
        let shopName = '';
        const imgs = Array.from(el.querySelectorAll('img[alt]'));
        for (const im of imgs) {
          const alt = (im.getAttribute('alt') || '').trim();
          if (alt.length >= 2 && alt.length <= 36 && !/图标|logo|icon/i.test(alt)) {
            shopName = alt;
            break;
          }
        }
        if (!shopName) {
          const lines = (el.innerText || '').split('\n').map((s) => s.trim()).filter(Boolean);
          for (const ln of lines) {
            if (ln.length >= 2 && ln.length <= 30 && !/^(闪购|月售|起送|配送|综合|品牌|好评|切到|筛选|堂食|30分钟|招牌|¥|\d)/.test(ln)) {
              shopName = ln;
              break;
            }
          }
        }
        if (!shopName) shopName = (keyword || '饿了么门店') + ' (门店#' + (cards.length + 1) + ')';

        const minOrderM = txt.match(/起送\s*[¥￥]?\s*(\d+(?:\.\d+)?)/);
        const delivM = txt.match(/配送\s*(?:约)?\s*[¥￥]?\s*(\d+(?:\.\d+)?)/);
        const origDelivM = txt.match(/配送\s*(?:约)?\s*[¥￥]?\s*\d+(?:\.\d+)?\s*[¥￥]\s*(\d+(?:\.\d+)?)/);
        const freeDeliv = /免配送费/.test(txt);
        const distM = txt.match(/(\d+(?:\.\d+)?)\s*(km|m)\b/i);
        const timeM = txt.match(/(\d+)\s*分钟/);
        const ratingM = txt.match(/(\d\.\d)\s*分/);
        const salesM = txt.match(/月售\s*([\d+万]+)/);

        // Full reduction rules e.g. 50减17, 28减12
        const fullReductions = [];
        const frSeen = new Set();
        const frRe = /(\d+(?:\.\d+)?)\s*减\s*(\d+(?:\.\d+)?)/g;
        let fm;
        while ((fm = frRe.exec(txt)) !== null) {
          const th = parseFloat(fm[1]), dc = parseFloat(fm[2]);
          const key = `${th}-${dc}`;
          if (th > dc && dc > 0 && th <= 500 && !frSeen.has(key)) {
            frSeen.add(key);
            fullReductions.push({ threshold: th, discount: dc });
          }
        }

        // Coupons e.g. 17元, 5元无门槛, 3元店铺红包
        const coupons = [];
        const cpSeen = new Set();
        const cpRe = /(\d+(?:\.\d+)?)\s*元(?:无门槛|店铺红包|红包|神券|店铺券)?/g;
        let cm;
        while ((cm = cpRe.exec(txt)) !== null) {
          const amt = parseFloat(cm[1]);
          if (amt >= 1 && amt <= 40 && !cpSeen.has(amt)) {
            cpSeen.add(amt);
            coupons.push({ title: cm[0], discount: amt, threshold: /无门槛/.test(cm[0]) ? 0 : Math.max(amt + 8, 20) });
          }
        }

        // Preview dishes from cards containing ¥ price
        const dishes = [];
        const dishSeen = new Set();
        const priceNodes = Array.from(el.querySelectorAll('*')).filter(
          (n) => n.childElementCount <= 2 && /[¥￥]\s*\d/.test(n.innerText || '') && !/起送|配送/.test(n.innerText || '')
        );
        for (const pn of priceNodes) {
          const pm = (pn.innerText || '').match(/[¥￥]\s*(\d+(?:\.\d+)?)/);
          if (!pm) continue;
          const pVal = parseFloat(pm[1]);
          if (pVal <= 0 || pVal > 500) continue;
          const box = pn.parentElement;
          let dName = '';
          if (box) {
            const imgAlt = box.querySelector('img[alt]')?.getAttribute('alt');
            if (imgAlt && imgAlt.trim().length >= 2) dName = imgAlt.trim();
            if (!dName) {
              const cand = (box.innerText || '').split('\n').map((s) => s.trim()).find(
                (s) => s.length >= 2 && s.length <= 28 && !/[¥￥]|预估价|招牌|月售|起送|配送|左滑/.test(s)
              );
              if (cand) dName = cand;
            }
          }
          if (!dName) dName = `门店推荐商品#${dishes.length + 1}`;
          if (!dishSeen.has(dName)) {
            dishSeen.add(dName);
            dishes.push({ name: dName, price: pVal });
          }
          if (dishes.length >= 8) break;
        }

        cards.push({
          shopName,
          minOrderPrice: minOrderM ? parseFloat(minOrderM[1]) : 0,
          baseDeliveryFee: freeDeliv ? 0 : (delivM ? parseFloat(delivM[1]) : 2),
          originalDeliveryFee: origDelivM ? parseFloat(origDelivM[1]) : 0,
          distanceMeters: distM ? (distM[2].toLowerCase() === 'km' ? parseFloat(distM[1]) * 1000 : parseFloat(distM[1])) : null,
          deliveryTimeText: timeM ? `${timeM[1]}分钟` : '',
          rating: ratingM ? ratingM[1] : '',
          monthSales: salesM ? `月售${salesM[1]}` : '',
          fullReductions,
          coupons,
          dishes,
          rawSnippet: txt.slice(0, 160),
        });
        if (cards.length >= 8) break;
      }
      return JSON.stringify({ ok: true, href: location.href, count: cards.length, cards, pageText: fullText.slice(0, 260) });
    } catch (e) {
      return JSON.stringify({ ok: false, error: String(e) });
    }
  });

  // 4b. Meituan searchresults DOM fallback extractor (works even if H5guard bypasses XHR hook)
  setHiddenFlag('__waimaiExtractMeituanSearch', function (keyword) {
    try {
      const cards = [];
      const seenNames = new Set();
      let containers = Array.from(document.querySelectorAll('div[class*="shopCard"]'));
      if (containers.length === 0) {
        containers = Array.from(document.querySelectorAll('div, li, section, article')).filter((el) => {
          const t = (el.innerText || '').trim();
          return t.length >= 30 && t.length <= 800 && t.includes('起送') && t.includes('配送') && (t.match(/起送/g) || []).length === 1;
        });
      }
      for (const el of containers) {
        const rawText = (el.innerText || '').replace(/\u00a0/g, ' ').trim();
        if (!rawText || !rawText.includes('起送')) continue;
        const lines = rawText.split('\n').map((s) => s.trim()).filter(Boolean);
        if (lines.length < 4) continue;
        const shopName = lines[0];
        if (!shopName || shopName.length > 42 || seenNames.has(shopName)) continue;
        seenNames.add(shopName);

        const flat = lines.join(' ');
        const ratingM = flat.match(/\b(\d\.\d)\b/);
        const salesM = flat.match(/月售\s*([\d+万]+)/);
        const minOrderM = flat.match(/起送\s*[¥￥]?\s*(\d+(?:\.\d+)?)/);
        const delivM = flat.match(/配送\s*[¥￥]?\s*(\d+(?:\.\d+)?)/);
        const origDelivM = flat.match(/配送\s*[¥￥]?\s*\d+(?:\.\d+)?\s*[¥￥]\s*(\d+(?:\.\d+)?)/);
        const timeM = flat.match(/(\d+)\s*分钟/);
        const distM = flat.match(/(\d+(?:\.\d+)?)\s*(km|m)\b/i);

        const fullReductions = [];
        const frSeen = new Set();
        const frRe = /(\d+(?:\.\d+)?)\s*减\s*(\d+(?:\.\d+)?)/g;
        let fm;
        while ((fm = frRe.exec(flat)) !== null) {
          const th = parseFloat(fm[1]), dc = parseFloat(fm[2]);
          const key = `${th}-${dc}`;
          if (th > dc && dc > 0 && th <= 500 && !frSeen.has(key)) {
            frSeen.add(key);
            fullReductions.push({ threshold: th, discount: dc });
          }
        }

        const coupons = [];
        const cpSeen = new Set();
        const cpRe = /(\d+(?:\.\d+)?)\s*元(?:无门槛|红包|神券|店铺券|券)?/g;
        let cm;
        while ((cm = cpRe.exec(flat)) !== null) {
          const amt = parseFloat(cm[1]);
          if (amt >= 1 && amt <= 40 && !cpSeen.has(amt)) {
            cpSeen.add(amt);
            coupons.push({ title: cm[0], discount: amt, threshold: /无门槛/.test(cm[0]) ? 0 : Math.max(amt + 8, 20) });
          }
        }

        const promoTags = lines.filter((ln) => /折|减|券|红包|满减|配送费|自取|放心吃/.test(ln) && ln.length <= 16).slice(0, 6);

        // Parse dish pairs from lines after 配送: [dishName, "¥", "17"] or [dishName, "¥17"]
        const dishes = [];
        const dishSeen = new Set();
        const delivIdx = lines.findIndex((s) => s.includes('配送'));
        const startIdx = delivIdx >= 0 ? delivIdx + 2 : 4;
        for (let i = startIdx; i < lines.length; i++) {
          const cur = lines[i];
          if (/^[¥￥]$/.test(cur) && i > startIdx && i + 1 < lines.length) {
            const pVal = parseFloat(lines[i + 1]);
            const dName = lines[i - 1];
            if (pVal > 0 && pVal < 500 && dName && dName.length >= 2 && dName.length <= 36 && !/^(起送|配送|月售|票|支持自取|放心吃|\d)/.test(dName) && !dishSeen.has(dName)) {
              dishSeen.add(dName);
              dishes.push({ name: dName, price: pVal });
            }
          } else {
            const pm = cur.match(/^[¥￥]\s*(\d+(?:\.\d+)?)$/);
            if (pm && i > startIdx) {
              const pVal = parseFloat(pm[1]);
              const dName = lines[i - 1];
              if (pVal > 0 && pVal < 500 && dName && dName.length >= 2 && dName.length <= 36 && !/^(起送|配送|月售|票|支持自取|放心吃|\d)/.test(dName) && !dishSeen.has(dName)) {
                dishSeen.add(dName);
                dishes.push({ name: dName, price: pVal });
              }
            }
          }
        }

        cards.push({
          shopName,
          minOrderPrice: minOrderM ? parseFloat(minOrderM[1]) : 0,
          baseDeliveryFee: /免配送/.test(flat) ? 0 : (delivM ? parseFloat(delivM[1]) : 0),
          originalDeliveryFee: origDelivM ? parseFloat(origDelivM[1]) : (delivM ? parseFloat(delivM[1]) : 0),
          distanceMeters: distM ? (distM[2].toLowerCase() === 'km' ? parseFloat(distM[1]) * 1000 : parseFloat(distM[1])) : null,
          deliveryTimeText: timeM ? `${timeM[1]}分钟` : '',
          rating: ratingM ? ratingM[1] : '',
          monthSales: salesM ? `月售${salesM[1]}` : '',
          promoTags,
          fullReductions,
          coupons,
          dishes
        });
        if (cards.length >= 8) break;
      }
      return JSON.stringify({ ok: true, href: location.href, count: cards.length, cards });
    } catch (e) {
      return JSON.stringify({ ok: false, error: String(e) });
    }
  });

  // 5. JD DOM address, login, risk & status check
  setHiddenFlag('__waimaiInspectJdPage', function () {
    try {
      const href = String(location.href || '');
      const txt = (document.body && document.body.innerText || '').replace(/\s+/g, ' ').trim();
      const addrEl = document.querySelector('.address__text, .headerNavigation__left__address');
      let addr = addrEl ? (addrEl.innerText || '').trim() : '';
      if (!addr) {
        const rawCache = localStorage.getItem('first_screen_address_cache') || '';
        if (rawCache.startsWith('{')) {
          try {
            const parsed = JSON.parse(rawCache);
            addr = String(parsed.title || parsed.address || parsed.fullAddress || parsed.poi || '').trim();
          } catch (e) {}
        } else {
          addr = rawCache.trim();
        }
      }
      const loginRequired = /plogin\.m\.jd\.com|passport\.jd\.com|\/user\/login/i.test(href) ||
        /京东登录注册|同意协议并登录|短信验证码登录|手机快速注册/.test(txt);
      const riskBlocked = !loginRequired && (
        /risk_handler|cfe\.m\.jd\.com\/privatedomain|captcha\.jd\.com|aq\.jd\.com/i.test(href) ||
        /安全验证|合规校验|拖动滑块|完成拼图|向右滑动|点击验证|访问人数较多|非常火爆|请稍后再试|操作过于频繁/.test(txt)
      );
      let riskReason = '';
      if (/risk_handler|cfe\.m\.jd\.com\/privatedomain/i.test(href)) riskReason = '京东触发合规安全校验页';
      else if (!loginRequired && /安全验证|合规校验|拖动滑块|完成拼图|向右滑动/.test(txt)) riskReason = '京东触发滑块安全验证';
      else if (!loginRequired && /访问人数较多|非常火爆|请稍后再试|操作过于频繁/.test(txt)) riskReason = '京东接口限流提示非常火爆';
      return JSON.stringify({
        ok: true,
        href,
        address: addr,
        loginRequired,
        riskBlocked,
        riskReason,
        textSample: txt.slice(0, 320),
      });
    } catch (e) {
      return JSON.stringify({ ok: false, error: String(e) });
    }
  });

  if (window.__WAIMAI_BRIDGE_READY__) return;
  setHiddenFlag('__WAIMAI_BRIDGE_READY__', true);

  function emit(reqId, ok, data, error) {
    if (window.WaimaiAndroidBridge && window.WaimaiAndroidBridge.onBridgeResult) {
      window.WaimaiAndroidBridge.onBridgeResult(
        reqId,
        JSON.stringify({ ok: ok, data: data || null, error: error || null })
      );
    }
  }

  // 6. 美团整店全量菜单抓取：通过页面内原生 XHR 调用官方 openh5/v2 接口（由 H5guard 自动附加 _token 签名）
  function wmReadCookieOrLs(key) {
    try {
      const ls = localStorage.getItem(key);
      if (ls) return ls;
      const m = document.cookie.match(new RegExp('(?:^|;\\s*)' + key.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '=([^;]+)'));
      if (m) return decodeURIComponent(m[1]);
    } catch (e) {}
    return '';
  }

  function wmPostForm(path, params, timeoutMs) {
    return new Promise((resolve) => {
      const xhr = new XMLHttpRequest();
      let settled = false;
      const finish = (val) => { if (!settled) { settled = true; resolve(val); } };
      const timer = setTimeout(() => {
        try { xhr.abort(); } catch (e) {}
        finish({ status: 0, json: null, err: 'timeout' });
      }, timeoutMs || 12000);
      try {
        xhr.open('POST', 'https://i.waimai.meituan.com' + path, true);
        xhr.setRequestHeader('Content-Type', 'application/x-www-form-urlencoded');
        xhr.withCredentials = true;
        xhr.onload = () => {
          clearTimeout(timer);
          const txt = xhr.responseText || '';
          try { finish({ status: xhr.status, json: JSON.parse(txt), err: null }); }
          catch (e) { finish({ status: xhr.status, json: null, err: 'bad json len=' + txt.length, sample: txt.slice(0, 120) }); }
        };
        xhr.onerror = () => { clearTimeout(timer); finish({ status: xhr.status, json: null, err: 'network error' }); };
        xhr.ontimeout = () => { clearTimeout(timer); finish({ status: 0, json: null, err: 'xhr timeout' }); };
        const body = new URLSearchParams(Object.entries(params).map(([k, v]) => [k, String(v == null ? '' : v)])).toString();
        xhr.send(body);
      } catch (e) {
        clearTimeout(timer);
        finish({ status: 0, json: null, err: String(e) });
      }
    });
  }

  function wmCompactSpu(s) {
    const attrs = Array.isArray(s.attrs) ? s.attrs
      .filter(a => a && /份量|规格|杯型/.test(a.name || ''))
      .map(a => ({ name: a.name, values: (a.values || []).map(v => v && v.value).filter(Boolean) })) : [];
    const skus = Array.isArray(s.skus) ? s.skus.map(sk => ({
      id: sk && sk.id,
      spec: (sk && sk.spec) || '',
      price: sk && sk.price,
      origin_price: sk && sk.origin_price,
      status: sk && sk.status,
      box_price: sk && sk.box_price
    })) : [];
    return {
      id: s.id,
      name: s.name || '',
      min_price: s.min_price,
      status: s.status,
      realStatus: s.realStatus,
      unit: s.unit || '',
      desc: String(s.description || '').slice(0, 300),
      attrs,
      skus
    };
  }

  setHiddenFlag('__waimaiFetchMeituanFullMenu', async function (poiIdStr, wmPoiId, lat, lng) {
    const t0 = Date.now();
    const sleepMs = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
    // 等待 H5guard 签名脚本就绪（最多 2.5 秒），避免刚切页就发请求拿到 code=1
    for (let w = 0; w < 10 && !window.H5guard; w++) {
      await sleepMs(250);
    }
    const uuid = wmReadCookieOrLs('openh5_uuid') || wmReadCookieOrLs('wm_uuid') || wmReadCookieOrLs('uuid') || wmReadCookieOrLs('_lxsdk');
    const poiStr = String(poiIdStr || '');
    const poiNum = String(wmPoiId || '-100');
    const originUrl = 'https://h5.waimai.meituan.com/waimai/mindex/menu?mtShopId=-100&poi_id_str=' + encodeURIComponent(poiStr);
    const baseParams = {
      optimus_code: 10,
      optimus_risk_level: 71,
      wmUuidDeregistration: 0,
      wmUserIdDeregistration: 0,
      openh5_uuid: uuid,
      wm_poi_id: poiNum,
      poi_id_str: poiStr,
      link_identifier_info: '',
      uuid,
      platform: 3,
      partner: 4,
      originUrl,
      riskLevel: 71,
      optimusCode: 10,
      wm_ctype: 'openapi',
      wm_appversion: '4.0.0',
      wm_order_channel: 'default',
      wm_uuid: uuid,
      wm_latitude: Math.round((Number(lat) || 31.230416) * 1000000),
      wm_longitude: Math.round((Number(lng) || 121.473701) * 1000000)
    };

    // 优先复用门店页原生刚加载好的 openh5/v2/poi/food 响应，避免重复请求触发美团滑块
    let shell = null;
    try {
      const cached = window.__WAIMAI_MT_FOOD_CACHE__;
      if (cached && cached.json && (Date.now() - cached.ts) < 15000 && (!poiStr || String(cached.href || '').includes(poiStr) || String(location.href || '').includes(poiStr))) {
        shell = { status: 200, json: cached.json, err: null };
      }
    } catch (e) {}
    if (!shell) {
      shell = await wmPostForm('/openh5/v2/poi/food', Object.assign({}, baseParams, {
        geoType: 2, product_spu_id: -1, source: ''
      }), 10000);
    }

    const extractVerifyUrl = (obj, sample) => {
      const text = (sample || '') + ' ' + (obj ? JSON.stringify(obj) : '');
      const m = text.match(/https?:\/\/verify\.meituan\.com[^\s"'\\]+/i);
      return m ? m[0] : '';
    };
    const shellVerifyUrl = extractVerifyUrl(shell.json, shell.sample);
    const shellRisk = shell.status === 403 || !!shellVerifyUrl || (shell.sample && /verify\.meituan|yoda/i.test(shell.sample)) ||
      (shell.json && (shell.json.code === 406 || String(shell.json.msg || '').includes('验证')));
    if (!shell.json || shell.json.code !== 0 || !shell.json.data) {
      return {
        error: 'v2/poi/food 返回 code=' + (shell.json ? shell.json.code + ' ' + (shell.json.msg || '') : 'HTTP_' + shell.status) + ' ' + (shell.err || ''),
        riskHit: !!shellRisk,
        verifyUrl: shellVerifyUrl,
        tagResults: [],
        poiInfo: null
      };
    }

    const d0 = shell.json.data;
    const poiInfo = d0.poi_info ? {
      name: d0.poi_info.name || '',
      shipping_fee: d0.poi_info.shipping_fee,
      min_price: d0.poi_info.min_price,
      discounts: Array.isArray(d0.poi_info.discounts2) ? d0.poi_info.discounts2.slice(0, 12).map(d => (d && d.info) || '').filter(Boolean) : []
    } : null;

    const rawTags = Array.isArray(d0.food_spu_tags) ? d0.food_spu_tags : [];
    const tags = rawTags
      .filter(t => t && t.tag != null && (t.name || '') !== '下单须知')
      .slice(0, 26);

    const tagResults = [];
    let riskHit = false;
    let verifyUrl = '';
    const skipPagingRe = /加料|小料|配料|周边|兑换券|代金券|须知|套餐券|纸袋|餐具/;
    // 先把首屏已自带的全部 spus 收集起来，确保即使中途触发风控也能保留已抓商品
    const needFetchQueue = [];
    for (const t of tags) {
      const tagName = t.name || '分类';
      const tagId = t.tag;
      const allSpus = [];
      const seenIds = new Set();
      (Array.isArray(t.spus) ? t.spus : []).forEach(s => {
        if (s && s.id != null && !seenIds.has(s.id)) { seenIds.add(s.id); allSpus.push(s); }
      });
      const entry = { tag: String(tagId), tagName, code: 0, spus: allSpus, seenIds, hasNext: t.has_next_page !== false };
      tagResults.push(entry);
      // 仅对首屏未带齐且非加料/周边/券类的主商品分类补拉 menuproducts，减少高频 POST 触发 yoda 滑块
      if ((entry.hasNext || allSpus.length === 0) && !skipPagingRe.test(tagName)) {
        needFetchQueue.push(entry);
      }
    }

    // 温和串行补拉缺失分类（单路请求 + 420~700ms 随机抖动），最多 12 次翻页，遇到 403/风控立即止损保留已有商品
    let fetchedCalls = 0;
    for (const entry of needFetchQueue) {
      if (riskHit || fetchedCalls >= 12) break;
      let page = 0;
      while (page < 3 && fetchedCalls < 12) {
        if (fetchedCalls > 0) {
          await sleepMs(420 + Math.floor(Math.random() * 280));
        }
        fetchedCalls++;
        const r = await wmPostForm('/openh5/v2/poi/menuproducts', Object.assign({}, baseParams, {
          spu_tag_id: entry.tag,
          page_index: page,
          sort_type: 1,
          tag_type: 1,
          support_new_page_v3: true
        }), 10000);
        const rVerify = extractVerifyUrl(r.json, r.sample);
        if (r.status === 403 || !!rVerify || (r.sample && /verify\.meituan|yoda/i.test(r.sample)) || (r.json && r.json.code === 406)) {
          riskHit = true;
          if (rVerify) verifyUrl = rVerify;
          entry.code = r.json ? r.json.code : 403;
          break;
        }
        const d = r.json && r.json.data;
        entry.code = r.json ? r.json.code : -1;
        if (!d || !Array.isArray(d.product_spu_list)) break;
        d.product_spu_list.forEach(s => {
          if (s && s.id != null && !entry.seenIds.has(s.id)) {
            entry.seenIds.add(s.id);
            entry.spus.push(s);
          }
        });
        if (!d.has_next_page) break;
        page++;
      }
    }

    return {
      error: null,
      riskHit,
      verifyUrl,
      shopName: (poiInfo && poiInfo.name) || '',
      poiInfo,
      tagResults: tagResults.map(e => ({
        tag: e.tag,
        tagName: e.tagName,
        code: e.code,
        spus: e.spus.map(wmCompactSpu)
      })),
      elapsedMs: Date.now() - t0
    };
  });

  setHiddenFlag('__waimaiInvoke', async function (reqId, platform, action, payloadJson) {
    try {
      const payload = JSON.parse(payloadJson || '{}');
      if (platform === 'meituan' && action === 'fetchMeituanFullMenu') {
        try {
          const r = await window.__waimaiFetchMeituanFullMenu(payload.poiIdStr, payload.wmPoiId || '-100', payload.lat, payload.lng);
          if (r && r.error) emit(reqId, false, r, r.error);
          else emit(reqId, true, r, null);
        } catch (err) {
          emit(reqId, false, null, String(err && err.message ? err.message : err));
        }
        return;
      }
      emit(reqId, true, { platform, action, url: location.href, title: document.title, textSample: (document.body && document.body.innerText || '').slice(0, 240) });
    } catch (e) {
      emit(reqId, false, null, String(e && e.message ? e.message : e));
    }
  });
})();
