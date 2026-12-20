(function () {
  'use strict';

  var isTop = window.top === window;
  if (window.__dmmShellStarted) return;
  window.__dmmShellStarted = true;

  var FALLBACK = {
    host: '',
    crop: false,
    cropAll: false,
    selector: '',
    vpWidth: 0,
    chromeVer: '131.0.0.0',
    cropDelayMs: 2500,
    dpr: 0,
    auto: true
  };

  var CFG = null;
  var ran = false;
  var viewportLocked = false;
  var autoCropEnabled = true;
  var forceCrop = false;
  var styleRecords = [];
  var styleMap = new WeakMap();

  function readCfg() {
    try {
      var bridge = window.__dmmShellNative;
      if (bridge && typeof bridge.getConfig === 'function') {
        var parsed = JSON.parse(bridge.getConfig());
        if (parsed && typeof parsed === 'object') {
          CFG = parsed;
          return true;
        }
      }
    } catch (e) {}
    return false;
  }

  function boot() {
    if (readCfg()) {
      run();
      return;
    }
    var tries = 0;
    (function retry() {
      if (ran) return;
      if (readCfg()) {
        run();
        return;
      }
      if (tries++ < 20) {
        setTimeout(retry, 50);
      } else {
        CFG = FALLBACK;
        run();
      }
    })();
  }

  function run() {
    if (ran) return;
    ran = true;
    if (!CFG) CFG = FALLBACK;
    try { shimUa(); } catch (e) {}
    if (isTop) {
      try { setupOrientationBridge(); } catch (e) {}
    }
    if (!isTop) {
      if (isGameFrame()) {
        try { scheduleGameCrop(); } catch (e) {}
      }
      return;
    }
    if (Number(CFG.vpWidth) > 0) {
      try { startViewport(); } catch (e) {}
    }
    autoCropEnabled = CFG.auto !== false;
    if (CFG.crop) {
      try { scheduleCrop(); } catch (e) {}
    }
  }

  function wantedHost() {
    var h = (location.hostname || '').toLowerCase();
    if (!h) return !!CFG.cropAll;
    if (CFG.host && h === String(CFG.host).toLowerCase()) return true;
    if (/(^|\.)dmmgames\.com$/.test(h)) return true;
    if (/^play\.games\.dmm\.(co\.jp|com)$/.test(h)) return true;
    if (/(^|\.)dmm\.co\.jp$/.test(h) && /^play\./.test(h)) return true;
    return !!CFG.cropAll;
  }

  function isGameFrame() {
    var h = (location.hostname || '').toLowerCase();
    return /(^|\.)crave-saga\.net$/.test(h);
  }

  // The PC client page lays the 375x667 game canvas out in the middle of a wide
  // decorative page. Keep only the canvas and scale it to fill the frame.
  var gameCropStarted = false;
  var gameCropSig = '';
  var observedCanvas = null;
  var canvasObserver = null;

  // Most of the game is portrait, but a few in-game scenes switch the canvas
  // itself to a landscape size. Report that to the host so it can switch the
  // stage/window and CSS viewport to landscape, then restore portrait when the
  // canvas returns. A short debounce keeps scene transitions from flapping.
  var gameOrient = 'portrait';
  var orientPending = null;
  var orientPendingAt = 0;
  var orientTimer = 0;
  var orientReported = false;
  var stagedEl = null;

  // Cocos wraps the canvas in #Cocos2dGameContainer and puts DOM overlays
  // (notably <video class="cocosVideo"> for ADV/movie scenes) next to it.
  // Stage that container so overlays are moved and scaled together with the
  // canvas instead of being hidden as canvas siblings. Before the engine has
  // created the wrapper, fall back to the canvas itself.
  function stageElementFor(canvas) {
    var parent = canvas.parentElement;
    if (parent && parent.id === 'Cocos2dGameContainer') {
      return parent;
    }
    return canvas;
  }

  function setupOrientationBridge() {
    if (window.__dmmShellOrientBridge) return;
    window.__dmmShellOrientBridge = true;
    window.addEventListener('message', function (ev) {
      var data = ev && ev.data;
      if (!data || typeof data !== 'object' || data.__dmmShell !== 'orientation') return;
      try {
        if (window.chrome && window.chrome.webview) {
          window.chrome.webview.postMessage({
            type: 'cs-orientation',
            mode: data.mode,
            aspect: data.aspect,
            width: data.width,
            height: data.height
          });
        }
      } catch (e) {}
    });
  }

  function reportOrientation(cw, ch) {
    var aspect = ch > 0 ? cw / ch : 0;
    var payload = {
      __dmmShell: 'orientation',
      type: 'cs-orientation',
      mode: gameOrient,
      aspect: aspect,
      width: cw,
      height: ch
    };
    try {
      if (window.top && window.top !== window) {
        window.top.postMessage(payload, '*');
      }
    } catch (e) {}
    try {
      if (window.chrome && window.chrome.webview) {
        window.chrome.webview.postMessage(payload);
      }
    } catch (e) {}
  }

  function trackOrientation(cw, ch) {
    if (!cw || !ch) return;
    var want;
    if (gameOrient === 'landscape') {
      want = cw > ch * 0.9 ? 'landscape' : 'portrait';
    } else {
      want = cw > ch * 1.1 ? 'landscape' : 'portrait';
    }
    if (!orientReported && want === gameOrient) {
      orientReported = true;
      reportOrientation(cw, ch);
    }
    if (want === gameOrient) {
      orientPending = null;
      return;
    }
    var now = Date.now();
    if (orientPending !== want) {
      orientPending = want;
      orientPendingAt = now;
    } else if (now - orientPendingAt >= 300) {
      gameOrient = want;
      orientPending = null;
      orientReported = true;
      reportOrientation(cw, ch);
    }
    if (orientPending && !orientTimer) {
      orientTimer = setTimeout(function () {
        orientTimer = 0;
        try { applyGameCrop(); } catch (e) {}
      }, 320);
    }
  }

  // The engine converts pointer events using canvas.getBoundingClientRect() and
  // devicePixelRatio, assuming the canvas is displayed at its layout size. The
  // staged container may be transform-scaled (e.g. the 1186x667 landscape frame
  // fitted into a 667x375 stage), so the on-screen rect is smaller than the
  // layout size and every touch would map to the wrong in-game position. Expand
  // the screen offsets back to layout pixels before the engine's conversion.
  function stageInputScale(rect) {
    var canvas = window.cc && cc.game && cc.game.canvas;
    if (!canvas || !rect || !(rect.height > 0) || !(canvas.offsetHeight > 0)) return 1;
    var k = rect.height / canvas.offsetHeight;
    if (!(k > 0.01) || !isFinite(k)) return 1;
    return 1 / k;
  }

  function patchInputScale() {
    try {
      if (!window.cc || !cc.view || cc.view.__dmmShellInputPatched) return;
      if (typeof cc.view.convertToLocationInView !== 'function') return;
      cc.view.__dmmShellInputPatched = true;
      cc.view.convertToLocationInView = function (x, y, rect, out) {
        var res = out || cc.v2();
        var left = rect.adjustedLeft ? rect.adjustedLeft : rect.left;
        var top = rect.adjustedTop ? rect.adjustedTop : rect.top;
        var grow = stageInputScale(rect);
        var o = this._devicePixelRatio * ((x - left) * grow);
        var c = this._devicePixelRatio * ((top + rect.height - y) * grow);
        if (this._isRotated) {
          res.x = cc.game.canvas.width - c;
          res.y = o;
        } else {
          res.x = o;
          res.y = c;
        }
        return res;
      };
      if (typeof cc.view._convertMouseToLocationInView === 'function') {
        cc.view._convertMouseToLocationInView = function (point, rect) {
          var grow = stageInputScale(rect);
          var viewport = this._viewportRect;
          var dpr = this._devicePixelRatio;
          var ox = point.x;
          var oy = point.y;
          point.x = (dpr * ((ox - rect.left) * grow) - viewport.x) / this._scaleX;
          point.y = (dpr * ((rect.top + rect.height - oy) * grow) - viewport.y) / this._scaleY;
        };
      }
    } catch (e) {}
  }

  function observeCanvas(canvas) {
    if (observedCanvas === canvas) return;
    observedCanvas = canvas;
    if (canvasObserver) {
      try { canvasObserver.disconnect(); } catch (e) {}
      canvasObserver = null;
    }
    if (window.ResizeObserver) {
      try {
        canvasObserver = new ResizeObserver(function () {
          try { applyGameCrop(); } catch (e) {}
        });
        canvasObserver.observe(canvas);
      } catch (e) {
        canvasObserver = null;
      }
    }
  }

  // True/false when the engine reports its design resolution, null when the
  // engine isn't reachable. The Boot scene draws a 375x667 portrait design
  // inside the raw 1186x667 frame (letterboxed), which must not be mistaken
  // for a landscape game screen.
  function designIsPortrait() {
    try {
      if (window.cc && cc.view && typeof cc.view.getDesignResolutionSize === 'function') {
        var d = cc.view.getDesignResolutionSize();
        if (d && d.width > 0 && d.height > 0) return d.height >= d.width;
      }
    } catch (e) {}
    return null;
  }

  function scheduleGameCrop() {
    if (gameCropStarted) return;
    gameCropStarted = true;
    applyGameCrop();
    document.addEventListener('DOMContentLoaded', applyGameCrop);
    window.addEventListener('load', applyGameCrop);
    window.addEventListener('resize', applyGameCrop);
    window.addEventListener('orientationchange', applyGameCrop);
    setInterval(applyGameCrop, 500);
  }

  function applyGameCrop() {
    var canvas = document.getElementById('GameCanvas');
    if (!canvas) return;
    // The static page ships the canvas at a raw 1186x667 size; the engine only
    // sets the inline width/height once the scene applies its design
    // resolution. Ignore the boot window so the raw size doesn't report a
    // bogus landscape and get staged before the game is ready.
    if (!canvas.style || !canvas.style.width) return;
    var cw = canvas.offsetWidth;
    var ch = canvas.offsetHeight;
    var vw = window.innerWidth;
    // window.innerHeight is the full embedded page height (1800px), not the
    // visible stage, so vertical centering against it pushes the canvas
    // off-screen. Anchor to the top-left instead.
    if (!cw || !ch || !vw) return;
    observeCanvas(canvas);
    patchInputScale();
    var landscape = cw > ch && designIsPortrait() !== true;
    var effW = cw;
    var effH = ch;
    if (cw > ch && !landscape) {
      // Portrait design drawn in a wide frame (Boot letterbox): keep portrait.
      effW = ch;
      effH = cw;
    }
    trackOrientation(effW, effH);
    var stage = stageElementFor(canvas);
    if (stage !== stagedEl) {
      if (stagedEl) {
        releaseElement(stagedEl);
      }
      stagedEl = stage;
    }
    var scale;
    var left;
    var top;
    if (landscape) {
      // Landscape canvas (in-game ADV/movie scenes resize the frame to
      // 1186x667). Fit the viewport width from the top-left corner; the host
      // switches the stage to the canvas aspect ratio, so the visible height
      // then matches the scaled canvas height.
      scale = vw / cw;
      left = 0;
      top = 0;
    } else {
      // The client page sometimes draws a wide decoration around the portrait
      // game area; keep only the centered 9:16 strip and scale it to the frame
      // width (the frame is taller than the visible stage).
      var regionW = Math.min(cw, ch * 9 / 16);
      scale = vw / regionW;
      left = -Math.round((cw - regionW) / 2 * scale);
      top = 0;
    }
    var chain = chainTo(stage);
    for (var i = 0; i < chain.length; i++) {
      var node = chain[i];
      var parent = node.parentElement;
      if (!parent) continue;
      var kids = parent.children;
      for (var j = 0; j < kids.length; j++) {
        if (kids[j] !== node) hide(kids[j]);
      }
    }
    var html = document.documentElement;
    var body = document.body;
    if (html) {
      setProp(html, 'overflow', 'hidden');
      setProp(html, 'background', '#000');
    }
    if (body) {
      setProp(body, 'overflow', 'hidden');
      setProp(body, 'background', '#000');
      setProp(body, 'margin', '0');
      setProp(body, 'padding', '0');
    }
    for (var k = 1; k < chain.length; k++) {
      var n = chain[k];
      if (!n || n === body || n === html) continue;
      setProp(n, 'transform', 'none');
      setProp(n, 'filter', 'none');
      setProp(n, 'perspective', 'none');
      setProp(n, 'overflow', 'visible');
      setProp(n, 'background', 'transparent');
    }
    if (stage !== canvas) {
      // Keep the canvas in normal flow inside the staged container so Cocos
      // can keep sizing it and DOM overlays stay aligned to it.
      setProp(canvas, 'display', 'block');
      setProp(canvas, 'margin', '0');
      setProp(canvas, 'padding', '0');
      setProp(canvas, 'border', '0');
    }
    setProp(stage, 'position', 'fixed');
    setProp(stage, 'left', left + 'px');
    setProp(stage, 'top', top + 'px');
    setProp(stage, 'margin', '0');
    setProp(stage, 'padding', '0');
    setProp(stage, 'border', '0');
    setProp(stage, 'max-width', 'none');
    setProp(stage, 'max-height', 'none');
    setProp(stage, 'width', cw + 'px');
    setProp(stage, 'height', ch + 'px');
    setProp(stage, 'transform', 'scale(' + scale + ')');
    setProp(stage, 'transform-origin', '0 0');
    setProp(stage, 'visibility', 'visible');
    setProp(stage, 'opacity', '1');
    setProp(stage, 'z-index', '2147483000');
    setProp(stage, 'background', '#000');
    // The engine caches the canvas bounding rect at init and only refreshes it
    // on window resize; moving the canvas without that event leaves touch
    // hit-testing offset, so nudge it once per geometry change.
    var sig = cw + 'x' + ch + '@' + left + ',' + top + ',' + scale;
    if (sig !== gameCropSig) {
      gameCropSig = sig;
      setTimeout(function () {
        try { window.dispatchEvent(new Event('resize')); } catch (e) {}
      }, 0);
    }
  }

  // The PC stage runs with the desktop WebView2 UA; keep the client hints
  // consistent with it in every frame.
  function shimUa() {
    var ver = String(CFG.chromeVer || '131.0.0.0');
    var major = ver.split('.')[0] || '131';
    var brands = [
      { brand: 'Chromium', version: major },
      { brand: 'Google Chrome', version: major },
      { brand: 'Not=A?Brand', version: '99' }
    ];
    var uaData = {
      brands: brands,
      mobile: false,
      platform: 'Windows',
      getHighEntropyValues: function () {
        return Promise.resolve({
          architecture: 'x86',
          bitness: '64',
          brands: brands,
          fullVersionList: brands,
          mobile: false,
          model: '',
          platform: 'Windows',
          platformVersion: '15.0.0',
          uaFullVersion: ver,
          wow64: false
        });
      },
      toJSON: function () {
        return { brands: brands, mobile: false, platform: 'Windows' };
      }
    };
    try {
      Object.defineProperty(Navigator.prototype, 'userAgentData', {
        get: function () { return uaData; },
        configurable: true
      });
    } catch (e) {}
    try {
      Object.defineProperty(Navigator.prototype, 'platform', {
        get: function () { return 'Win32'; },
        configurable: true
      });
    } catch (e) {}
    try {
      Object.defineProperty(Navigator.prototype, 'vendor', {
        get: function () { return 'Google Inc.'; },
        configurable: true
      });
    } catch (e) {}
    var dpr = Number(CFG.dpr);
    if (!(dpr > 0) || !isGameFrame()) return;
    try {
      Object.defineProperty(window, 'devicePixelRatio', {
        get: function () { return dpr; },
        configurable: true
      });
    } catch (e) {}
  }

  function fixViewport() {
    if (!(Number(CFG.vpWidth) > 0)) return;
    if (!wantedHost()) return;
    var head = document.head;
    if (!head) return;
    var content = 'width=' + String(CFG.vpWidth);
    var metas = document.getElementsByTagName('meta');
    var found = false;
    for (var i = 0; i < metas.length; i++) {
      var name = (metas[i].getAttribute('name') || '').toLowerCase();
      if (name === 'viewport') {
        found = true;
        if (metas[i].getAttribute('content') !== content) {
          metas[i].setAttribute('content', content);
        }
      }
    }
    if (!found) {
      var m = document.createElement('meta');
      m.setAttribute('name', 'viewport');
      m.setAttribute('content', content);
      head.insertBefore(m, head.firstChild);
    }
    viewportLocked = true;
  }

  function startViewport() {
    var ticks = 0;
    function fast() {
      fixViewport();
      if (ticks++ < 120) {
        if (window.requestAnimationFrame) requestAnimationFrame(fast);
        else setTimeout(fast, 16);
      }
    }
    fast();
    document.addEventListener('DOMContentLoaded', fixViewport);
    window.addEventListener('load', fixViewport);
    setTimeout(fixViewport, 300);
    setTimeout(fixViewport, 1000);
    setTimeout(fixViewport, 3000);
    setInterval(fixViewport, 3000);
  }

  var cropStarted = false;

  function scheduleCrop() {
    if (cropStarted) return;
    cropStarted = true;
    var delay = Number(CFG.cropDelayMs) || 2000;
    function arm() {
      setTimeout(tryCrop, delay);
      setInterval(tryCrop, 1000);
      // Fast path for a dialog that opens after the crop: the login/loading UI
      // must never stay hidden behind the promoted game frame.
      setInterval(function () {
        if (!stageEl && styleRecords.length === 0) return;
        if (busy()) revertCrop();
      }, 400);
    }
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', arm, { once: true });
    } else {
      arm();
    }
    window.addEventListener('load', function () {
      setTimeout(tryCrop, 300);
    });
  }

  var stageEl = null;
  var cropObserver = null;

  function isShown(el) {
    var rect = el.getBoundingClientRect();
    if (rect.width < 8 || rect.height < 8) return false;
    var style = window.getComputedStyle(el);
    if (!style) return true;
    if (style.display === 'none' || style.visibility === 'hidden') return false;
    if (style.opacity === '0') return false;
    return true;
  }

  function pickTarget() {
    if (CFG.selector) {
      try {
        var chosen = document.querySelector(CFG.selector);
        if (chosen) return chosen;
      } catch (e) {}
    }
    var vw = window.innerWidth;
    var vh = window.innerHeight;
    if (!vw || !vh) return null;
    var preferred = document.querySelector(
      '#game_frame, iframe[src*="osapi.games.dmm.com"], iframe[src*="gadgets/ifr"]');
    if (preferred && isShown(preferred)) {
      var pr = preferred.getBoundingClientRect();
      if (pr.width >= vw * 0.3 && pr.height >= vh * 0.3) return preferred;
    }
    var nodes = document.querySelectorAll('iframe, canvas, video');
    var best = null;
    var bestScore = 0;
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      if (!isShown(el)) continue;
      var rect = el.getBoundingClientRect();
      if (rect.width < vw * 0.3 || rect.height < vh * 0.3) continue;
      if (el.tagName === 'IFRAME' && !el.getAttribute('src')) continue;
      var score = rect.width * rect.height;
      if (el.tagName === 'IFRAME') score *= 1.2;
      if (score > bestScore) {
        bestScore = score;
        best = el;
      }
    }
    return best;
  }

  function chooseStage(el) {
    if (!el) return null;
    if (el.tagName === 'IFRAME' || el.tagName === 'VIDEO') return el;
    if (CFG.selector) return el;
    var vp = window.innerWidth * window.innerHeight;
    if (!vp) return el;
    var stage = el;
    var node = el;
    while (node && node.parentElement &&
           node.parentElement !== document.body &&
           node.parentElement !== document.documentElement) {
      var parent = node.parentElement;
      var rect = parent.getBoundingClientRect();
      if (rect.width * rect.height >= vp * 0.75) {
        stage = parent;
        node = parent;
      } else {
        break;
      }
    }
    return stage;
  }

  function chainTo(el) {
    var chain = [];
    for (var n = el; n && n !== document.documentElement; n = n.parentElement) {
      chain.push(n);
    }
    return chain;
  }

  function setProp(el, prop, value) {
    if (!el || !el.style) return;
    var rec = styleMap.get(el);
    if (!rec) {
      rec = { el: el, props: {} };
      styleMap.set(el, rec);
      styleRecords.push(rec);
    }
    if (!Object.prototype.hasOwnProperty.call(rec.props, prop)) {
      rec.props[prop] = {
        value: el.style.getPropertyValue(prop),
        priority: el.style.getPropertyPriority(prop)
      };
    }
    el.style.setProperty(prop, value, 'important');
  }

  // Undo only the properties this script still owns (!important). Values that
  // the page or engine has rewritten since (e.g. canvas width/height set by
  // Cocos with normal priority) are left alone.
  function releaseElement(el) {
    if (!el || !el.style) return;
    var rec = styleMap.get(el);
    if (!rec) return;
    for (var p in rec.props) {
      if (!Object.prototype.hasOwnProperty.call(rec.props, p)) continue;
      if (el.style.getPropertyPriority(p) !== 'important') continue;
      var old = rec.props[p];
      if (old.value) {
        el.style.setProperty(p, old.value, old.priority);
      } else {
        el.style.removeProperty(p);
      }
    }
    styleMap.delete(el);
    for (var i = styleRecords.length - 1; i >= 0; i--) {
      if (styleRecords[i] === rec) {
        styleRecords.splice(i, 1);
        break;
      }
    }
  }

  function revertStyles() {
    for (var i = 0; i < styleRecords.length; i++) {
      var rec = styleRecords[i];
      var el = rec.el;
      if (!el || !el.style) continue;
      for (var p in rec.props) {
        if (!Object.prototype.hasOwnProperty.call(rec.props, p)) continue;
        var old = rec.props[p];
        if (old.value) {
          el.style.setProperty(p, old.value, old.priority);
        } else {
          el.style.removeProperty(p);
        }
      }
    }
    styleRecords = [];
    styleMap = new WeakMap();
  }

  function revertCrop() {
    revertStyles();
    if (cropObserver) {
      try { cropObserver.disconnect(); } catch (e) {}
      cropObserver = null;
    }
    stageEl = null;
    forceCrop = false;
  }

  // Never hide the login/loading/confirmation UI: if it is visible, the crop
  // is reverted instead. This also means our own display:none can never mask
  // a dialog that appears after the crop (e.g. an expired session).
  function isProtected(el) {
    if (!el || el.nodeType !== 1) return false;
    var tag = el.tagName;
    if (tag === 'DIALOG') return true;
    if (el.getAttribute) {
      if (el.getAttribute('role') === 'dialog') return true;
      if (el.getAttribute('aria-modal') === 'true') return true;
    }
    if (el.querySelector && el.querySelector('input[type="password"]')) return true;
    return false;
  }

  function busy() {
    var dialogs = document.querySelectorAll('dialog, [role="dialog"], [aria-modal="true"]');
    for (var i = 0; i < dialogs.length; i++) {
      if (isShown(dialogs[i])) return true;
    }
    var pws = document.querySelectorAll('input[type="password"]');
    for (var j = 0; j < pws.length; j++) {
      if (isShown(pws[j])) return true;
    }
    var loaders = document.querySelectorAll(
      '[class*="loading" i], [id*="loading" i], [class*="nowload" i]');
    for (var k = 0; k < loaders.length; k++) {
      var el = loaders[k];
      if (!isShown(el)) continue;
      var r = el.getBoundingClientRect();
      if (r.width * r.height < window.innerWidth * window.innerHeight * 0.4) continue;
      var t = (el.textContent || '').slice(0, 300);
      if (/now\s*loading|nowloading|読み込み中|ロード中|ゲームを起動/i.test(t)) return true;
    }
    return false;
  }

  function hide(el) {
    if (!el || el === document.body || el === document.documentElement) return;
    if (isProtected(el)) return;
    // Re-applied on every pass: pages often rewrite style.display and drop the
    // !important priority, which would bring the element back.
    setProp(el, 'display', 'none');
  }

  function hideOutside(stage) {
    var chain = chainTo(stage);
    for (var i = 0; i < chain.length; i++) {
      var node = chain[i];
      var parent = node.parentElement;
      if (!parent) continue;
      var kids = parent.children;
      for (var j = 0; j < kids.length; j++) {
        if (kids[j] !== node) hide(kids[j]);
      }
    }
  }

  function applyStage(stage) {
    hideOutside(stage);

    var html = document.documentElement;
    var body = document.body;
    if (html) {
      setProp(html, 'overflow', 'hidden');
      setProp(html, 'background', '#000');
    }
    if (body) {
      setProp(body, 'overflow', 'hidden');
      setProp(body, 'background', '#000');
      setProp(body, 'margin', '0');
      setProp(body, 'padding', '0');
    }

    var chain = chainTo(stage);
    for (var i = 0; i < chain.length; i++) {
      var n = chain[i];
      if (n === stage || n === body) continue;
      setProp(n, 'transform', 'none');
      setProp(n, 'filter', 'none');
      setProp(n, 'perspective', 'none');
      setProp(n, 'contain', 'none');
      setProp(n, 'overflow', 'visible');
      setProp(n, 'background', 'transparent');
    }

    setProp(stage, 'position', 'fixed');
    setProp(stage, 'left', '0');
    setProp(stage, 'top', '0');
    setProp(stage, 'right', 'auto');
    setProp(stage, 'bottom', 'auto');
    setProp(stage, 'margin', '0');
    setProp(stage, 'padding', '0');
    setProp(stage, 'border', '0');
    setProp(stage, 'width', '100vw');
    setProp(stage, 'height', '100vh');
    setProp(stage, 'max-width', 'none');
    setProp(stage, 'max-height', 'none');
    setProp(stage, 'min-width', '0');
    setProp(stage, 'min-height', '0');
    setProp(stage, 'transform', 'none');
    setProp(stage, 'opacity', '1');
    setProp(stage, 'visibility', 'visible');
    setProp(stage, 'z-index', '2147483000');
    setProp(stage, 'background', '#000');
    if (stage.tagName === 'IFRAME') {
      stage.setAttribute('scrolling', 'no');
      setProp(stage, 'overflow', 'hidden');
    }
  }

  function watch(stage) {
    if (cropObserver) return;
    if (!document.body || !window.MutationObserver) return;
    cropObserver = new MutationObserver(function () {
      if (stageEl && stageEl.isConnected) {
        hideOutside(stageEl);
      }
    });
    try {
      cropObserver.observe(document.body, { childList: true });
    } catch (e) {}
  }

  function tryCrop() {
    if (!isTop || !CFG || !CFG.crop) return;
    if (!wantedHost() || !document.body) return;
    if (busy()) {
      if (stageEl || styleRecords.length) revertCrop();
      return;
    }
    if (!autoCropEnabled && !forceCrop) return;
    if (stageEl && stageEl.isConnected) {
      applyStage(stageEl);
      watch(stageEl);
      forceCrop = false;
      return;
    }
    if (stageEl) {
      revertCrop();
    }
    stageEl = null;
    var target = pickTarget();
    if (!target) return;
    var stage = chooseStage(target);
    if (!stage) return;
    stageEl = stage;
    applyStage(stage);
    watch(stage);
    forceCrop = false;
  }

  window.__dmmShellCropNow = function () {
    forceCrop = true;
    try { tryCrop(); } catch (e) { window.__dmmShellErr = String(e) + ' ' + (e && e.stack); }
    return true;
  };

  window.__dmmShellDiag = function () {
    var o = {
      isTop: isTop,
      cfg: CFG,
      auto: autoCropEnabled,
      force: forceCrop,
      stage: stageEl ? String(stageEl.tagName) + '#' + (stageEl.id || '') : null,
      records: styleRecords.length,
      cropStarted: cropStarted,
      orient: gameOrient,
      orientReported: orientReported,
      err: window.__dmmShellErr || null
    };
    try { o.busy = busy(); } catch (e) { o.busyErr = String(e); }
    try { var t = pickTarget(); o.target = t ? String(t.tagName) + '#' + (t.id || '') : null; } catch (e) { o.targetErr = String(e); }
    return o;
  };

  window.__dmmShellUncrop = function () {
    try { revertCrop(); } catch (e) {}
    return true;
  };

  boot();
})();
