/* Android host adapter: the shared renderer has no bundled character.
 *
 * Also installs window.__bubbleTts, the Android counterpart of Harmony's
 * BUBBLE_SYNC_JS (docs/BUBBLE_TTS_SYNC.md). app.js shows a bubble with a fixed
 * `setTimeout(function () { wrap.classList.add('hidden'); }, 4200)`; that timer
 * is unrelated to TTS playback. We do NOT modify app.js. Instead we wrap
 * window.vits.say / sayBi / sayAccum and, only while one of them is executing
 * synchronously, swallow `setTimeout(fn, 4200)` (return 0). Every other delay
 * and every setTimeout outside those calls is passed through untouched, and
 * window.setTimeout is restored in `finally`. The Kotlin host then hides the
 * bubble via __bubbleTts.hide() when the TTS really finishes (or after the
 * no-speech text fallback / page hide).
 */
(function () {
  'use strict';

  var BUBBLE_AUTO_HIDE_MS = 4200;

  function installBubbleTts() {
    var W = window;
    var G = (typeof globalThis !== 'undefined' && globalThis) || W;
    var previous = W.__bubbleTts;
    // Idempotent: compat.js may be evaluated again without a page reload.
    if (previous && previous.installed && previous.__vits === W.vits) {
      return previous;
    }

    var stats = { shows: 0, swallowed: 0, hides: 0 };
    var depth = 0;
    var savedWindowTimeout = null;
    var savedGlobalTimeout = null;
    var nativeSetTimeout = (typeof W.setTimeout === 'function')
      ? W.setTimeout
      : (typeof G.setTimeout === 'function' ? G.setTimeout : null);

    function swallowedSetTimeout(fn, ms) {
      if (depth > 0 && Number(ms) === BUBBLE_AUTO_HIDE_MS) {
        stats.swallowed++;
        return 0;
      }
      // Only reachable while a wrapped say* is on the stack; forward to the
      // original implementation so unrelated delays keep working.
      if (nativeSetTimeout) {
        return nativeSetTimeout.apply(W, arguments);
      }
      return 0;
    }

    function enter() {
      depth++;
      if (depth !== 1) return;
      savedWindowTimeout = W.setTimeout;
      W.setTimeout = swallowedSetTimeout;
      if (G !== W) {
        savedGlobalTimeout = G.setTimeout;
        G.setTimeout = swallowedSetTimeout;
      }
    }

    function exit() {
      depth--;
      if (depth !== 0) return;
      W.setTimeout = savedWindowTimeout;
      if (G !== W) {
        G.setTimeout = savedGlobalTimeout;
      }
      savedWindowTimeout = null;
      savedGlobalTimeout = null;
    }

    function wrap(name) {
      var v = W.vits;
      var orig = v && v[name];
      if (typeof orig !== 'function' || orig.__bubbleTtsWrapped) return false;
      var wrapped = function () {
        enter();
        stats.shows++;
        try {
          return orig.apply(this, arguments);
        } finally {
          exit();
        }
      };
      wrapped.__bubbleTtsWrapped = true;
      v[name] = wrapped;
      return true;
    }

    var wrappedNames = [];
    if (wrap('say')) wrappedNames.push('say');
    if (wrap('sayBi')) wrappedNames.push('sayBi');
    if (wrap('sayAccum')) wrappedNames.push('sayAccum');

    function bubbleEl() {
      return document.getElementById('bubble');
    }

    function hide() {
      stats.hides++;
      var el = bubbleEl();
      if (el) {
        if (el.classList) el.classList.add('hidden');
        if (el.removeAttribute) el.removeAttribute('data-main');
      }
      var text = document.getElementById('bubble-text');
      if (text) {
        if (text.removeAttribute) {
          text.removeAttribute('data-main');
          text.removeAttribute('data-sub');
        }
        // Clears the main/sub lines and the "AI 生成" tag appended by app.js.
        text.textContent = '';
      }
      return true;
    }

    function visible() {
      var el = bubbleEl();
      return !!(el && el.classList && !el.classList.contains('hidden'));
    }

    function info() {
      return {
        installed: true,
        visible: visible(),
        wrapped: wrappedNames.slice(),
        shows: stats.shows,
        swallowed: stats.swallowed,
        hides: stats.hides
      };
    }

    var api = {
      installed: true,
      version: 1,
      hide: hide,
      visible: visible,
      info: info,
      __vits: W.vits
    };
    W.__bubbleTts = api;
    if (W.console && typeof W.console.info === 'function') {
      W.console.info('bubble-tts: takeover installed (' + wrappedNames.join(',') + ')');
    }
    return api;
  }

  window.__bubbleTts = installBubbleTts();

  // ---- existing adapter: shared renderer without a bundled character ----
  var v = window.vits;
  var loading = document.getElementById('loading');
  if (!v || !window.__probe || !window.__probe.app) {
    loading.textContent = '渲染资源不可用，请导入角色卡或检查安装包';
    return;
  }
  var reload = v.reloadModel;
  v.reloadModel = function (url, hint) {
    window.LIVE2D_MODEL_URL = url;
    loading.classList.remove('hidden');
    return reload(url, hint || window.LIVE2D_VIEW_HINT);
  };
  if (!window.LIVE2D_MODEL_URL && !window.LIVE2D_MODEL_URL_OVERRIDE) {
    loading.textContent = '还没有角色卡 · 请在设置中导入';
    console.info('Live2D: normal empty state; host bridge ready');
    if (window.vitsHost) window.vitsHost.onReady();
  }
})();
