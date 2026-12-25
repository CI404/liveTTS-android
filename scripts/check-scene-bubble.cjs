// Offline check (Node, no browser / WebView): runs the real scene.js in a vm with a
// minimal DOM / stub engine to check the Android bubble contract:
//   - glTF/Spine page (#message): sayBi/sayAccum/hide/visible/info, AI label, no bubble timers
//   - PMX page (#bubble): window.vits.say* wrapped, pmx.html's 4200ms timer swallowed, hide() works
'use strict';
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const assert = require('node:assert/strict');

const root = path.resolve(__dirname, '..');
const sceneJs = fs.readFileSync(path.join(root, 'app/src/main/assets/character/scene.js'), 'utf8');
const realSetTimeout = setTimeout;

function makeEl(id) {
  const el = {
    id, children: [], className: '',
    attrs: {},
    style: { cssText: '' },
    classList: {
      _s: new Set(),
      add(c) { this._s.add(c); },
      remove(c) { this._s.delete(c); },
      contains(c) { return this._s.has(c); },
    },
    setAttribute(k, v) { this.attrs[k] = String(v); },
    getAttribute(k) { return k in this.attrs ? this.attrs[k] : null; },
    removeAttribute(k) { delete this.attrs[k]; },
    appendChild(c) { this.children.push(c); },
    get firstChild() { return this.children[0] || null; },
  };
  let tc = '';
  Object.defineProperty(el, 'textContent', {
    get() { return tc; },
    set(v) { tc = String(v); if (tc === '') el.children = []; },
  });
  return el;
}
const tick = () => new Promise((r) => realSetTimeout(r, 30));

async function gltfCase() {
  const message = makeEl('message');
  const canvas = {};
  const timers = [];
  const ready = { n: 0, errors: [], taps: [], longPresses: [] };
  const sandbox = {
    console, URL, URLSearchParams,
    setTimeout: (fn, ms, ...a) => { timers.push(ms); return realSetTimeout(fn, ms, ...a); },
    clearTimeout: (id) => clearTimeout(id),
    performance: { now: () => 0 },
    innerWidth: 360, innerHeight: 640, devicePixelRatio: 1,
    location: { search: '?card=test&fps=25' },
    addEventListener: () => {},
    requestAnimationFrame: () => 0,
    document: {
      getElementById: (id) => (id === 'message' ? message : null),
      querySelector: (sel) => (sel === 'canvas' ? canvas : sel === '#message' ? message : null),
      createElement: () => makeEl('div'),
    },
    vitsHost: {
      onReady() { ready.n++; },
      onError(m) { ready.errors.push(m); },
      onTap(z) { ready.taps.push(z); },
      onLongPress(z) { ready.longPresses.push(z); },
    },
    fetch: async (url) => {
      const u = new URL(url).pathname;
      if (u.endsWith('/manifest.json')) {
        return { ok: true, json: async () => ({ version: 3, contents: { anim: { type: 'gltf', model: 'avatar/a.gltf' } } }) };
      }
      if (u.endsWith('/__images__')) return { ok: true, json: async () => [] };
      if (u.endsWith('/avatar/a.gltf')) return { ok: true, json: async () => ({ asset: { version: '2.0' }, buffers: [] }) };
      return { ok: false, status: 404 };
    },
    ZiYanEngine: {
      GltfAdapter: class {
        async init() {} async load() {} resize() {} update() {} render() {} dispose() {}
      },
    },
    __timers: timers,
  };
  sandbox.window = sandbox;
  sandbox.globalThis = sandbox;
  const ctx = vm.createContext(sandbox);
  vm.runInContext(sceneJs, ctx, { filename: 'scene.js' });
  await tick();

  assert.equal(ready.n, 1, 'onReady called once');
  assert.deepEqual(ready.errors, [], 'no onError');
  assert.equal(sandbox.androidFps, 25, 'fps from URL');
  assert.equal(typeof sandbox.vits.sayBi, 'function');
  assert.equal(typeof sandbox.vits.sayAccum, 'function');
  assert.equal(typeof sandbox.vits.setRenderPaused, 'function');
  const b = sandbox.__bubbleTts;
  assert.equal(b.installed, true);
  assert.equal(b.version, 1);
  assert.equal(b.visible(), false, 'empty bubble initially');
  assert.equal(b.info().installed, true);
  assert.deepEqual(Array.from(b.info().wrapped), ['say', 'sayBi', 'sayAccum']);
  assert.deepEqual(timers, [], 'scene.js must not schedule any bubble timer');

  // bilingual bubble: main zh, sub ja, AI label
  sandbox.vits.sayBi('你好', 'こんにちは');
  assert.equal(b.visible(), true);
  assert.equal(message.children.length, 3);
  assert.equal(message.children[0].className, 'bubble-main');
  assert.equal(message.children[0].textContent, '你好');
  assert.equal(message.children[1].className, 'bubble-sub');
  assert.equal(message.children[1].textContent, 'こんにちは');
  assert.equal(message.children[2].className, 'bubble-ai');
  assert.equal(message.children[2].textContent, 'AI 生成');
  assert.equal(b.info().shows, 1);
  assert.deepEqual(timers, [], 'no auto-hide timer after sayBi');

  // host BubbleSync hide
  assert.equal(b.hide(), true);
  assert.equal(b.visible(), false);
  assert.equal(message.children.length, 0);
  assert.equal(message.textContent, '');
  assert.equal(b.info().hides, 1);

  // main-only line: no sub, still AI label
  sandbox.vits.sayBi('こんにちは', '');
  assert.equal(message.children.length, 2);
  assert.equal(message.children[0].textContent, 'こんにちは');
  assert.equal(message.children[1].className, 'bubble-ai');
  assert.ok(!message.children.some((c) => c.className === 'bubble-sub'));

  // sayAccum mirrors app.js: append unless a bilingual (sub) bubble is showing
  b.hide();
  sandbox.vits.sayAccum('あ');
  sandbox.vits.sayAccum('い');
  assert.equal(message.children[0].textContent, 'あ　い');
  assert.ok(!message.children.some((c) => c.className === 'bubble-sub'));
  sandbox.vits.sayBi('中文', '日本語');
  sandbox.vits.sayAccum('え'); // ignored: bilingual final state
  assert.equal(message.children[0].textContent, '中文');
  assert.equal(message.children[1].textContent, '日本語');
  assert.deepEqual(timers, [], 'still no bubble timers');

  // plain say()
  sandbox.vits.say('只有主行');
  assert.equal(message.children[0].textContent, '只有主行');
  assert.equal(message.children[1].className, 'bubble-ai');

  // render pause / fps hooks used by Live2DSink + Live2DController
  sandbox.vits.setRenderPaused(true);
  assert.equal(sandbox.androidPaused, true);
  sandbox.vits.setRenderPaused(false);
  assert.equal(sandbox.androidPaused, false);
  sandbox.__probe.setTargetFps(45);
  assert.equal(sandbox.androidFps, 45);

  // touch zones (head = top 44%, body otherwise), tap on pointerup, 500ms long-press
  canvas.onpointerdown({ clientY: 10 });
  canvas.onpointerup();
  assert.deepEqual(ready.taps, ['head']);
  assert.deepEqual(ready.longPresses, []);
  canvas.onpointerdown({ clientY: 500 });
  await new Promise((r) => realSetTimeout(r, 600));
  assert.deepEqual(ready.longPresses, ['body']);
  canvas.onpointerup();
  assert.deepEqual(ready.taps, ['head'], 'long-press must not also fire tap');
  console.log('gltf/spine #message bubble contract OK');
}

async function pmxCase() {
  const bubbleEl = makeEl('bubble');
  bubbleEl.classList.add('hidden');
  const bubbleText = makeEl('bubble-text');
  const timers = [];
  const ready = { n: 0, errors: [] };
  const sandbox = {
    console, URL, URLSearchParams,
    setTimeout: (fn, ms, ...a) => { timers.push(ms); return realSetTimeout(fn, ms, ...a); },
    clearTimeout: (id) => clearTimeout(id),
    performance: { now: () => 0 },
    innerWidth: 360, innerHeight: 640, devicePixelRatio: 1,
    location: { search: '?card=test&fps=20' },
    addEventListener: () => {},
    requestAnimationFrame: () => 0,
    document: {
      getElementById: (id) => (id === 'bubble' ? bubbleEl : id === 'bubble-text' ? bubbleText : null),
      querySelector: () => null,
      createElement: () => makeEl('div'),
    },
    vitsHost: { onReady() { ready.n++; }, onError(m) { ready.errors.push(m); }, onTap() {}, onLongPress() {} },
    // Fail the manifest read: the PMX takeover must already be installed before the first await.
    fetch: async () => ({ ok: false, status: 404 }),
    __timers: timers,
  };
  sandbox.window = sandbox;
  sandbox.globalThis = sandbox;
  const ctx = vm.createContext(sandbox);
  // Emulate pmx.html's window.vits bubble shim (showBubble sets a fixed 4200ms hide timer).
  vm.runInContext(`
    (function () {
      var el = document.getElementById('bubble');
      var text = document.getElementById('bubble-text');
      function showBubble(main, sub) {
        if (!main && !sub) return;
        text.setAttribute('data-main', main);
        text.textContent = '';
        var d1 = document.createElement('div'); d1.className = 'bubble-main'; d1.textContent = main; text.appendChild(d1);
        if (sub) { var d2 = document.createElement('div'); d2.className = 'bubble-sub'; d2.textContent = sub; text.appendChild(d2); }
        var ai = document.createElement('div'); ai.className = 'bubble-ai'; ai.textContent = 'AI 生成'; text.appendChild(ai);
        el.classList.remove('hidden');
        setTimeout(function () { el.classList.add('hidden'); text.removeAttribute('data-main'); }, 4200);
      }
      window.vits = {
        say: function (t) { showBubble(t, ''); },
        sayBi: function (zh, ja) { showBubble(ja && !zh ? ja : (zh || ja), zh ? ja : ''); },
        sayAccum: function (ja) { showBubble(ja, '', true); },
        startLipSync: function () {}, stopLipSync: function () {},
      };
    })();
  `, ctx);
  vm.runInContext(sceneJs, ctx, { filename: 'scene.js' });
  await tick();

  assert.deepEqual(ready.errors, ['角色加载失败：缺少文件 manifest.json'], 'manifest failure surfaces via onError');
  const b = sandbox.__bubbleTts;
  assert.equal(b.installed, true);
  assert.equal(b.version, 1);
  assert.equal(b.__vits, sandbox.vits);
  assert.equal(typeof sandbox.vits.setRenderPaused, 'function');
  assert.equal(sandbox.vits.say.__bubbleTtsWrapped, true);
  assert.equal(sandbox.vits.sayBi.__bubbleTtsWrapped, true);
  assert.equal(sandbox.vits.sayAccum.__bubbleTtsWrapped, true);
  assert.equal(b.visible(), false);
  assert.deepEqual(timers, [], 'no timer before any bubble');

  sandbox.vits.sayBi('你好', 'こんにちは');
  assert.equal(b.visible(), true);
  assert.deepEqual(timers, [], 'pmx 4200ms auto-hide timer must be swallowed');
  assert.equal(b.info().swallowed, 1);
  assert.equal(b.info().shows, 1);
  assert.equal(bubbleText.getAttribute('data-main'), '你好');
  assert.equal(bubbleText.children.length, 3);
  assert.equal(bubbleText.children[0].className, 'bubble-main');
  assert.equal(bubbleText.children[0].textContent, '你好');
  assert.equal(bubbleText.children[1].className, 'bubble-sub');
  assert.equal(bubbleText.children[1].textContent, 'こんにちは');
  assert.equal(bubbleText.children[2].className, 'bubble-ai');
  assert.equal(bubbleText.children[2].textContent, 'AI 生成');

  // stay visible past 4.2s (we do not wait: the timer was never scheduled; timers stayed empty)
  assert.equal(b.hide(), true);
  assert.equal(b.visible(), false);
  assert.equal(bubbleEl.classList.contains('hidden'), true);
  assert.equal(bubbleText.textContent, '');
  assert.equal(bubbleText.children.length, 0);
  assert.equal(bubbleText.getAttribute('data-main'), null);
  assert.equal(b.info().hides, 1);

  // unrelated timeouts still pass through while wrapped vits calls run
  let fired = 0;
  sandbox.setTimeout(() => { fired++; }, 123);
  assert.deepEqual(timers, [123], 'non-4200 timers are forwarded');
  await new Promise((r) => realSetTimeout(r, 180));
  assert.equal(fired, 1);

  // plain say and sayAccum go through showBubble + wrapper and stay without timers
  sandbox.vits.say('主行');
  assert.equal(b.visible(), true);
  assert.deepEqual(timers, [123]);
  assert.equal(b.info().swallowed, 2);
  sandbox.vits.sayAccum('続き');
  assert.deepEqual(timers, [123]);
  assert.equal(b.info().swallowed, 3);

  // setRenderPaused hook set before first await (pmx loop reads window.androidPaused)
  sandbox.vits.setRenderPaused(true);
  assert.equal(sandbox.androidPaused, true);
  sandbox.__probe.setTargetFps(15);
  assert.equal(sandbox.androidFps, 15);
  console.log('pmx #bubble takeover contract OK');
}

(async () => {
  await gltfCase();
  await pmxCase();
  console.log('scene.js bubble contract checks passed');
})().catch((e) => { console.error(e && e.stack || e); process.exitCode = 1; });
