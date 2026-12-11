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

  function tick(im) {
    P.frames++;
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
        return a;
      };
      WrappedApp.prototype = OrigApp.prototype;
      window.PIXI.Application = WrappedApp;
    }
  } catch (e) { err('wrap-app-fail'); }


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
  }
  setTimeout(wrapVits, 0);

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
      fps: (P.attached && P.frames > 0) ? round3(P.frames * 1000 / Math.max(1, now() - P.attachAtMs)) : 0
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
