/*
 * A10 诊断探针（Android WebView 专用）。
 *
 * 存在的理由：app.js 把 model / app / coreModel 全部关在 IIFE 闭包（:14 `(function(){`）里，
 * window.vits 只暴露「写」接口，原生侧无法通过 evaluateJavascript 读回 ParamMouthOpenY。
 * 本文件在 app.js **之前**加载，只做三件只读的事：
 *
 *   1) 包住 PIXI.live2d.Live2DModel.from，拿到模型实例（不改加载行为，原样返回 promise）；
 *   2) 等 app.js 自己的 beforeModelUpdate 监听器注册完之后（setTimeout 0），再挂第二个监听，
 *      于是每次驱动帧里本探针都跑在 applyMouth()/applyMood() **之后**，
 *      getParameterValueById 读到的就是「刚写进 coreModel、即将被 coreModel.update() 应用」的值。
 *      ——这是验证口型是否真的在动唯一可靠的读法：库在一帧末尾还会 coreModel.loadParameters()，
 *        帧与帧之间从外部读到的永远是 motion 留下的值，不是驱动的值。
 *   3) 记录 window.vits.* 的调用次数与最近参数，让「原生确实发过去了」和
 *      「JS 确实写进模型了」两段链路可以分开取证。
 *
 * 探针不修 bug：如果 __probe.frames 一直为 0，说明拿到的是没有 beforeModelUpdate 驱动的旧 asset
 * （686 行版），native 侧会打 MOUTH-DRIVER-DEAD。
 *
 * ★ 接口归属（2026-12-12 补）：
 *   - 业务/编排层请用 `window.vits.setRenderPaused()` / `window.vits.setTargetFps()`
 *     （下面 wrapVits 里挂到标准名字空间，Kotlin 侧对应 Live2DController 的同名方法）；
 *   - `window.__probe.*` 与 `__probe.app` 是**诊断/兜底通道**：A12 的编排层在没有正式接口时
 *     会退回 `__probe.app.ticker.stop()/start()`。**删/改名前先问一声**，别打断别人。
 *
 * 原生侧读法：
 *   evaluateJavascript("JSON.stringify(window.__probe.info())")   // 汇总
 *   evaluateJavascript("JSON.stringify(window.__probe.drain())")  // 取走口型轨迹并清零统计
 */
(function () {
  'use strict';

  var P = {
    version: 1,
    startedAtMs: Math.round(performance.now()),
    attachAtMs: 0,
    frames: 0,
    attached: false,
    modelLoaded: false,
    errors: [],
    trace: [],
    lip: { min: 1, max: 0, samples: 0, last: -1 },
    params: {},
    paramCheck: null,
    calls: { setMouth: 0, setMood: 0, sayBi: 0, playMotion: 0, setScale: 0, reset: 0, reloadModel: 0, startLipSync: 0, stopLipSync: 0, lastMouth: -1, moods: [], says: [] }
  };
  window.__probe = P;

  // 取景提示：Live2DView 用 ?hint=full|bust 传进来，必须在 app.js 执行前写进全局量
  // （app.js 开机时 setViewHint(window.LIVE2D_VIEW_HINT) 会归一化它）。
  try {
    var hintMatch = /[?&]hint=(full|bust)/.exec(window.location.search || '');
    if (hintMatch) { window.LIVE2D_VIEW_HINT = hintMatch[1]; }
  } catch (e) { /* 忽略 */ }

  // 目标帧率：Live2DView 用 ?fps=60 传进来；?fps=0 = 无上限（跟随屏幕刷新率，
  // PIXI Ticker.maxFPS=0 时 tick 不再节流）。默认 30：WebView 渲染进程会跟
  // llama.cpp / TTS 抢 CPU（真机 decode 178ms vs 111ms、TTS 1.67s 音频播 3.67s
  // 就是被抢出来的）。说话期间由宿主恢复完整帧率（ConversationController.speaking）。
  var targetFps = 30;
  try {
    var fpsMatch = /[?&]fps=(\d{1,3})/.exec(window.location.search || '');
    if (fpsMatch) {
      var parsedFps = parseInt(fpsMatch[1], 10);
      if (parsedFps === 0) { targetFps = 0; }
      else if (parsedFps > 0) { targetFps = Math.max(1, Math.min(240, parsedFps)); }
    }
  } catch (e) { /* 忽略 */ }
  P.targetFps = targetFps;
  P.paused = false;

  function now() { return Math.round(performance.now()); }
  function err(code) {
    try { if (P.errors.length < 20) { P.errors.push(code); } } catch (e) { /* 忽略 */ }
  }
  function round3(v) { return Math.round(v * 1000) / 1000; }

  function readParam(cm, id) {
    try {
      var v = cm.getParameterValueById(id);
      return (typeof v === 'number') ? round3(v) : null;
    } catch (e) { return null; }
  }

  var lastTraceValue = null;

  // 最近 500ms 窗口的**实际渲染帧率**（诊断用）：info().fps 是「attach 以来平均」，
  // 暂停/降帧后要过很久才看得出来；fpsNow 每 500ms 更新一次，drain() 每 2s 的 LIPTRACE 日志里能直接读。
  var fpsNow = { t0: 0, n: 0, fps: 0 };
  function noteFrame() {
    var t = now();
    if (fpsNow.t0 === 0) { fpsNow.t0 = t; fpsNow.n = 0; return; }
    fpsNow.n++;
    var dt = t - fpsNow.t0;
    if (dt >= 500) { fpsNow.fps = round3(fpsNow.n * 1000 / dt); fpsNow.t0 = t; fpsNow.n = 0; }
  }

  function tick(im) {
    P.frames++;
    noteFrame();
    var cm = im && im.coreModel;
    if (!cm || typeof cm.getParameterValueById !== 'function') { return; }
    var mouth = readParam(cm, 'ParamMouthOpenY');
    if (mouth === null) { return; }
    var lip = P.lip;
    lip.samples++;
    lip.last = mouth;
    if (mouth < lip.min) { lip.min = mouth; }
    if (mouth > lip.max) { lip.max = mouth; }
    P.params['ParamMouthOpenY'] = mouth;
    // 表情用的三个参数：applyMood() 也在本探针之前跑，所以这里同样是「刚写进去」的值
    P.params['ParamBrowRAngle'] = readParam(cm, 'ParamBrowRAngle');
    P.params['ParamMouthForm'] = readParam(cm, 'ParamMouthForm');
    P.params['ParamEyeLOpen'] = readParam(cm, 'ParamEyeLOpen');
    if (lastTraceValue === null || Math.abs(mouth - lastTraceValue) > 0.01) {
      P.trace.push({ t: now(), v: mouth });
      if (P.trace.length > 400) { P.trace.shift(); }
      lastTraceValue = mouth;
    }
  }

  /* 参数存在性探测：写 0.5 再读回，读不到就说明该模型没有这个参数 id（写进去会被静默忽略）。 */
  function probeParam(cm, id) {
    try {
      var before = cm.getParameterValueById(id);
      cm.setParameterValueById(id, 0.5);
      var after = cm.getParameterValueById(id);
      cm.setParameterValueById(id, before);
      return { id: id, before: round3(before), after: round3(after), exists: Math.abs(after - 0.5) < 0.02 };
    } catch (e) {
      return { id: id, error: String(e) };
    }
  }

  function attach(m) {
    if (P.attached) { return; }
    var im = m && m.internalModel;
    P.model = m;
    P.im = im || null;
    P.modelLoaded = !!im;
    P.attachAtMs = now();
    if (!im || typeof im.on !== 'function') { err('no-internal-model-emitter'); return; }
    P.attached = true;
    try {
      P.paramCheck = {
        'ParamMouthOpenY': probeParam(im.coreModel, 'ParamMouthOpenY'),
        'ParamBrowRAngle': probeParam(im.coreModel, 'ParamBrowRAngle'),
        'ParamMouthForm': probeParam(im.coreModel, 'ParamMouthForm')
      };
    } catch (e) { err('param-check-fail'); }
    try {
      im.on('beforeModelUpdate', function () { tick(im); });
    } catch (e) { err('hook-fail'); }
  }

  // ---- 1a) 抓 PIXI.Application 实例（诊断几何/渲染器用，不改变构造行为）----
  try {
    var OrigApp = (window.PIXI && window.PIXI.Application) || null;
    if (!OrigApp) {
      err('pixi-application-missing');
    } else {
      var WrappedApp = function (opts) {
        var a = new OrigApp(opts);
        P.app = a;
        // ★ 帧率上限：PIXI 6 的 Ticker.maxFPS 会在 elapsed < 1000/maxFPS 时直接 return，
        //   跳过模型更新 + 渲染（rAF 本身还在，但那是纳秒级开销）。
        //   注意：maxFPS 的 setter 内部会取 Math.max(minFPS, n)，minFPS 默认 100，所以 30 能生效。
        try { if (a && a.ticker) { a.ticker.maxFPS = targetFps; } } catch (e) { err('fps-apply-fail'); }
        return a;
      };
      WrappedApp.prototype = OrigApp.prototype;
      window.PIXI.Application = WrappedApp;
    }
  } catch (e) { err('wrap-app-fail'); }

  /** 运行时改目标帧率（0 = 无上限；1..240）。 */
  P.setTargetFps = function (n) {
    var v = parseInt(n, 10);
    // NaN（没传/传了非数字）保持当前档位，不要像 Number(null) 那样掉进 0=无上限。
    if (isNaN(v)) { v = P.targetFps; }
    else if (!(v > 0)) { v = 0; }
    else { v = Math.max(1, Math.min(240, v)); }
    P.targetFps = v;
    try {
      if (P.app && P.app.ticker) { P.app.ticker.maxFPS = v; }
    } catch (e) { err('set-fps-fail'); }
    return v;
  };

  /**
   * 暂停/恢复渲染（后台生成时用）。
   * 暂停 = ticker.stop()：不再 requestAnimationFrame，不再更新模型、不再 draw。
   * 画面会保留最后一片（Chromium 的 canvas 合成层保留上一帧），不会黑屏 —— 自测页截图验证过。
   * 恢复 = ticker.start()：PIXI 会把 lastTime 归零，不会有一次巨大的 delta 跳变。
   */
  P.setRenderPaused = function (paused) {
    var t = P.app && P.app.ticker;
    if (!t) { return { ok: false, reason: 'no-ticker' }; }
    try {
      if (paused) { t.stop(); P.paused = true; } else { t.start(); P.paused = false; }
    } catch (e) { err('pause-fail'); }
    return {
      ok: true,
      paused: P.paused,
      running: !!t._requestId,
      maxFPS: t.maxFPS,
      frames: P.frames
    };
  };

  // ---- 1) 抓模型实例：只包一层 from，不改变行为 ----
  try {
    var cls = (window.PIXI && window.PIXI.live2d && window.PIXI.live2d.Live2DModel) || null;
    if (!cls || typeof cls.from !== 'function') {
      err('live2d-class-missing');
    } else {
      var origFrom = cls.from;
      cls.from = function () {
        var p = origFrom.apply(cls, arguments);
        try {
          p.then(function (m) {
            // setTimeout(0) 让 app.js 的 .then（里面注册 applyMouth/applyMood 的监听器）先跑完
            setTimeout(function () { attach(m); }, 0);
          }, function () { /* 加载失败由 app.js 处理 */ });
        } catch (e) { err('from-then-fail'); }
        return p;
      };
    }
  } catch (e) { err('wrap-from-fail'); }

  // ---- 2) 记录原生调用的到达次数（app.js 执行完才有 window.vits）----
  function wrapVits() {
    var v = window.vits;
    if (!v) { err('vits-missing'); return; }
    function wrap(name) {
      var orig = v[name];
      if (typeof orig !== 'function') { return; }
      v[name] = function () {
        try {
          P.calls[name] = (P.calls[name] || 0) + 1;
          if (name === 'setMouth') { P.calls.lastMouth = round3(arguments[0]); }
          if (name === 'setMood') {
            P.calls.moods.push(String(arguments[0]));
            if (P.calls.moods.length > 10) { P.calls.moods.shift(); }
          }
          if (name === 'sayBi') {
            P.calls.says.push({ zh: String(arguments[0] || ''), ja: String(arguments[1] || '') });
            if (P.calls.says.length > 5) { P.calls.says.shift(); }
          }
        } catch (e) { /* 记录失败不影响原调用 */ }
        return orig.apply(v, arguments);
      };
    }
    ['setMouth', 'setMood', 'sayBi', 'say', 'sayAccum', 'playMotion', 'setScale', 'reset', 'reloadModel', 'startLipSync', 'stopLipSync'].forEach(wrap);

    // 渲染节流的**正式接口**挂到 window.vits（业务侧/A12 编排层优先用这个）：
    //   window.vits.setRenderPaused(true|false) -> 'paused' | 'running'
    //   window.vits.setTargetFps(30)            -> 'fps:30'
    // 实现在 __probe 里（诊断通道），这里只是挂到标准名字空间。
    try {
      v.setRenderPaused = function (paused) {
        var r = P.setRenderPaused(paused);
        return (r && r.ok) ? (r.paused ? 'paused' : 'running') : 'unavailable';
      };
      v.setTargetFps = function (n) { return 'fps:' + P.setTargetFps(n); };
    } catch (e) { err('vits-throttle-mount-fail'); }
  }
  setTimeout(wrapVits, 0);

  /**
   * 气泡位置：**下沿固定在模型头顶上方**（用户要求「只需要高于模型头顶」）。
   *
   * 实现注意（踩过两次）：
   *  1. `#stage` 改成 `position: fixed` 后 html/body 盒高是 0，`top: 54%` 百分比会解析成 0；
   *  2. 用 `bottom: Npx` 也不行 —— bottom 是相对包含块**底边**（高度 0）算的，元素会跑到屏幕上方。
   * 所以只能：用 `window.innerHeight` 算出目标下沿，再减去气泡自身高度，写成 `top: Npx`。
   * 气泡内容变化（sayBi 换行 / sayAccum 累积 / 长按的「嗯…？」）会改变高度，所以 600ms
   * 重排一次（开销可忽略），保证下沿始终贴着目标位置、长文本只往上长。
   */
  var bubbleBottomPct = 17.5;
  var bubbleWidthVw = 64;
  try {
    var bm = /[?&]bubbleBottom=(\d{1,2}(\.\d{1,2})?)/.exec(window.location.search || '');
    if (bm) {
      var bp = parseFloat(bm[1]);
      if (bp >= 0 && bp <= 90) { bubbleBottomPct = bp; }
    }
    var wm = /[?&]bubbleWidth=(\d{1,2})/.exec(window.location.search || '');
    if (wm) {
      var wv = parseInt(wm[1], 10);
      if (wv >= 20 && wv <= 96) { bubbleWidthVw = wv; }
    }
  } catch (e) { /* 忽略 */ }

  function bubbleHeight(el) {
    try { return el.getBoundingClientRect().height || 0; } catch (e) { return 0; }
  }

  /** 气泡字号缩放（长文本自动缩小，保证下沿仍贴着头顶、上沿不压右上角按钮）。 */
  var BUBBLE_MAIN_PX = 14;
  var BUBBLE_SUB_PX = 11;
  var BUBBLE_TEXT_PX = 15;
  function applyBubbleScale(scale) {
    var el = document.getElementById('bubble');
    if (!el) { return; }
    el.style.fontSize = Math.round(BUBBLE_TEXT_PX * scale) + 'px';
    el.style.padding = Math.round(10 * scale) + 'px ' + Math.round(16 * scale) + 'px';
    var main = el.querySelector('.bubble-main');
    var sub = el.querySelector('.bubble-sub');
    if (main) { main.style.fontSize = Math.round(BUBBLE_MAIN_PX * scale) + 'px'; }
    if (sub) { sub.style.fontSize = Math.round(BUBBLE_SUB_PX * scale) + 'px'; }
  }

  var lastBubbleKey = '';
  function layoutBubble(forceFit) {
    var el = document.getElementById('bubble');
    if (!el) { return; }
    var h = window.innerHeight || 800;
    var targetBottom = h * bubbleBottomPct / 100;
    // 右上角「对话/设置」按钮下沿约 8.3%；留一点余量，气泡上沿不越过这条线
    var safeTop = h * 0.09;
    el.style.bottom = 'auto';
    el.style.maxWidth = bubbleWidthVw + 'vw';

    var key = (el.textContent || '') + '|' + h + '|' + bubbleBottomPct + '|' + bubbleWidthVw;
    if (forceFit !== true && key === lastBubbleKey) {
      var topNow = Math.max(0, targetBottom - bubbleHeight(el));
      el.style.top = Math.round(topNow) + 'px';
      return;
    }
    lastBubbleKey = key;

    // 先按原字号试；放不下就逐步缩小（下限 0.68），最多 6 档
    var scale = 1;
    applyBubbleScale(scale);
    var height = bubbleHeight(el);
    while (targetBottom - height < safeTop && scale > 0.68) {
      scale -= 0.06;
      applyBubbleScale(scale);
      height = bubbleHeight(el);
    }
    var top = targetBottom - height;
    if (top < safeTop) { top = safeTop; } // 极端长文：宁可压一点头顶，也不压按钮/状态栏
    el.style.top = Math.round(Math.max(0, top)) + 'px';
  }
  P.layoutBubble = layoutBubble;
  window.addEventListener('resize', layoutBubble);
  setTimeout(function () { layoutBubble(true); }, 0);
  setTimeout(function () { layoutBubble(true); }, 1200); // 视口尺寸在 WebView 首帧后可能才稳定
  setInterval(function () { layoutBubble(false); }, 600);

  P.setBubbleBottom = function (pct) {
    var el = document.getElementById('bubble');
    if (!el) { return 'no-bubble'; }
    var v = parseFloat(pct);
    if (!(v >= 0 && v <= 90)) { v = 17.5; }
    bubbleBottomPct = v;
    layoutBubble();
    return el.style.top;
  };

  P.setBubbleWidth = function (vw) {
    var v = parseInt(vw, 10);
    if (!(v >= 20 && v <= 96)) { v = 64; }
    bubbleWidthVw = v;
    layoutBubble();
    var el = document.getElementById('bubble');
    return el ? el.style.maxWidth : 'no-bubble';
  };

  // ---- 3) 对原生暴露的只读接口 ----
  function geom() {
    var m = P.model;
    if (!m) { return null; }
    var b = null;
    try { b = m.getBounds(); } catch (e) { b = null; }
    return {
      x: round3(m.x), y: round3(m.y), scale: round3(m.scale.x),
      pivotX: round3(m.pivot.x), pivotY: round3(m.pivot.y),
      visible: !!m.visible, alpha: m.alpha,
      boundX: b ? round3(b.x) : null,
      boundY: b ? round3(b.y) : null,
      boundW: b ? round3(b.width) : null,
      boundH: b ? round3(b.height) : null,
      imW: P.im ? round3(P.im.width) : -1,
      imH: P.im ? round3(P.im.height) : -1,
      ppu: P.im ? P.im.pixelsPerUnit : -1,
      textures: (m.textures || []).length
    };
  }
  P.geom = geom;

  /** DOM/合成排查：canvas 元素在页面里的真实状态（是否就是 PIXI 的 view、尺寸、样式、父节点）。 */
  P.dom = function () {
    var stage = document.getElementById('stage');
    var app = P.app;
    var cs = stage ? window.getComputedStyle(stage) : null;
    function rect(el) {
      if (!el) { return null; }
      var r = el.getBoundingClientRect();
      return [round3(r.x), round3(r.y), round3(r.width), round3(r.height)];
    }
    var out = {
      canvasCount: document.querySelectorAll('canvas').length,
      appViewIsStage: (app && stage) ? (app.view === stage) : null,
      stage: stage ? {
        attrW: stage.width, attrH: stage.height, clientW: stage.clientWidth, clientH: stage.clientHeight,
        rect: rect(stage), connected: stage.isConnected,
        parent: stage.parentElement ? stage.parentElement.tagName : null,
        display: cs ? cs.display : null,
        visibility: cs ? cs.visibility : null,
        opacity: cs ? cs.opacity : null,
        position: cs ? cs.position : null,
        zIndex: cs ? cs.zIndex : null,
        css: stage.style.cssText
      } : null,
      appView: (app && app.view) ? {
        connected: app.view.isConnected,
        parent: app.view.parentElement ? app.view.parentElement.tagName : null,
        rect: rect(app.view),
        css: app.view.style.cssText
      } : null,
      bodyChildren: Array.prototype.map.call(document.body.children, function (e) {
        return e.tagName + (e.id ? '#' + e.id : '');
      })
    };
    return out;
  };

  /** 实验：把 canvas 挪到 body 末尾并强制 fixed/z-index。
   *  2026-12-12 用它定位到「static 定位的 WebGL canvas 不合成」这个坑（详见
   *  docs/live2d/WEBVIEW_BRIDGE.md §5）；修复已固化在 index.html 的 CSS 里，
   *  这个函数只在排查回归时用。 */
  P.domfix = function () {
    var stage = document.getElementById('stage');
    if (!stage) { return { error: 'no-stage' }; }
    var before = P.dom();
    document.body.appendChild(stage);
    stage.style.position = 'fixed';
    stage.style.left = '0';
    stage.style.top = '0';
    stage.style.zIndex = '9999';
    var after = P.dom();
    return { before: before, after: after };
  };

  P.info = function () {
    var webgl = false;
    try {
      var c = document.createElement('canvas');
      webgl = !!(c.getContext('webgl') || c.getContext('webgl2') || c.getContext('experimental-webgl'));
    } catch (e) { webgl = false; }
    return {
      version: P.version,
      frames: P.frames,
      attached: P.attached,
      modelLoaded: P.modelLoaded,
      errors: P.errors.slice(0),
      hint: window.LIVE2D_VIEW_HINT || '(unset)',
      targetFps: P.targetFps,
      paused: P.paused,
      tickerRunning: !!(P.app && P.app.ticker && P.app.ticker._requestId),
      maxFpsActual: (P.app && P.app.ticker) ? P.app.ticker.maxFPS : -1,
      bubble: (function () {
        var el = document.getElementById('bubble');
        if (!el) { return null; }
        var cs = window.getComputedStyle(el);
        var r = el.getBoundingClientRect();
        return {
          styleTop: el.style.top || '(none)',
          styleBottom: el.style.bottom || '(none)',
          styleMaxWidth: el.style.maxWidth || '(none)',
          computedTop: cs.top,
          computedBottom: cs.bottom,
          rectTop: Math.round(r.top),
          rectBottom: Math.round(r.bottom),
          rectHeight: Math.round(r.height),
          rectWidth: Math.round(r.width),
          viewportH: window.innerHeight,
          viewportW: window.innerWidth,
          bodyH: Math.round(document.body.getBoundingClientRect().height),
          htmlH: Math.round(document.documentElement.getBoundingClientRect().height),
          bodyPosition: window.getComputedStyle(document.body).position,
          compatMode: document.compatMode,
          sheets: Array.prototype.map.call(document.styleSheets, function (s) {
            try {
              return (s.href ? s.href.split('/').pop() : 'inline') + ':' + s.cssRules.length;
            } catch (e) {
              return (s.href ? s.href.split('/').pop() : 'inline') + ':blocked';
            }
          })
        };
      })(),
      lip: { min: P.lip.min, max: P.lip.max, samples: P.lip.samples, last: P.lip.last },
      params: P.params,
      paramCheck: P.paramCheck,
      calls: P.calls,
      geom: geom(),
      webgl: webgl,
      viewport: { w: window.innerWidth, h: window.innerHeight },
      dpr: window.devicePixelRatio || 1,
      elapsedMs: now(),
      attachAtMs: P.attachAtMs,
      startedAtMs: P.startedAtMs,
      fps: (P.attached && P.frames > 0) ? round3(P.frames * 1000 / Math.max(1, now() - P.attachAtMs)) : 0,
      fpsNow: fpsNow.fps
    };
  };

  /**
   * 一次性快照：渲染器/GL 信息 + 模型变换 + 「把 stage 重绘到离屏 canvas 后统计不透明像素」。
   * 用于区分「模型没画出来」和「画了但没合成到屏幕」。开销大，只在排查时调用。
   */
  P.snapshot = function () {
    var out = {};
    try {
      var canvas = document.getElementById('stage');
      out.canvas = canvas ? { attrW: canvas.width, attrH: canvas.height, cssW: canvas.clientWidth, cssH: canvas.clientHeight } : null;
      var app = P.app;
      if (app && app.renderer) {
        out.renderer = {
          w: app.renderer.width, h: app.renderer.height,
          res: app.renderer.resolution, type: app.renderer.type
        };
        try {
          var gl = app.renderer.gl;
          out.gl = {
            version: String(gl.getParameter(gl.VERSION)),
            renderer: String(gl.getParameter(gl.RENDERER)),
            vendor: String(gl.getParameter(gl.VENDOR)),
            maxTex: gl.getParameter(gl.MAX_TEXTURE_SIZE)
          };
        } catch (e) { out.glError = String(e); }
      } else {
        out.renderer = null;
      }
      out.geom = geom();
      if (P.model && P.model.internalModel && P.model.internalModel.coreModel) {
        var cm = P.model.internalModel.coreModel;
        out.drawables = (typeof cm.getDrawableCount === 'function') ? cm.getDrawableCount() : -1;
      }
      if (app && app.renderer && app.renderer.extract && app.stage) {
        try {
          var c2 = app.renderer.extract.canvas(app.stage);
          var ctx2 = c2.getContext('2d');
          var img = ctx2.getImageData(0, 0, c2.width, c2.height);
          var d = img.data;
          var nz = 0, minX = 1e9, minY = 1e9, maxX = -1, maxY = -1;
          for (var i = 0; i < d.length; i += 4 * 7) {
            if (d[i + 3] > 8) {
              nz++;
              var p = (i / 4) | 0, x = p % c2.width, y = (p / c2.width) | 0;
              if (x < minX) { minX = x; }
              if (x > maxX) { maxX = x; }
              if (y < minY) { minY = y; }
              if (y > maxY) { maxY = y; }
            }
          }
          out.pixels = {
            w: c2.width, h: c2.height, opaqueSamples: nz,
            bbox: maxX >= 0 ? { x: minX, y: minY, x2: maxX, y2: maxY } : null
          };
        } catch (e) { out.pixelError = String(e); }
      }
      out.ok = true;
    } catch (e) { out.error = String(e); }
    return out;
  };

  P.drain = function () {
    var out = {
      frames: P.frames,
      fpsNow: fpsNow.fps,
      trace: P.trace.slice(0),
      lip: { min: P.lip.min, max: P.lip.max, samples: P.lip.samples, last: P.lip.last },
      params: P.params,
      calls: P.calls,
      atMs: now()
    };
    P.trace = [];
    P.lip = { min: 1, max: 0, samples: 0, last: -1 };
    lastTraceValue = null;
    return out;
  };
})();
