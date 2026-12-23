// Offline verification for the Android bubble/TTS sync takeover (no network, no npm deps).
//
// Usage: node scripts/verify-bubble-tts.cjs [sharedSourceRoot]
//   - without the argument: static contract checks + fake-DOM/fake-timer behaviour checks;
//   - with the shared source root (the read-only Harmony checkout that stages web/app.js):
//     additionally re-confirms that the shared app.js still has the fixed 4200ms auto-hide
//     that we take over without modifying it.
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const assert = require('node:assert/strict');

const repo = path.resolve(__dirname, '..');
const readRepo = (rel) => fs.readFileSync(path.join(repo, rel), 'utf8');
const compat = readRepo('app/src/main/assets/live2d/compat.js');
const indexHtml = readRepo('app/src/main/assets/live2d/index.html');
const controllerKt = readRepo('app/src/main/java/com/livetts/android/core/ConversationController.kt');
const live2dKt = readRepo('app/src/main/java/com/livetts/android/live2d/Live2DController.kt');
const syncKt = readRepo('app/src/main/java/com/livetts/android/core/bubble/BubbleSync.kt');

let checks = 0;
function check(cond, msg) {
  checks++;
  assert.ok(cond, msg);
}

// ---------------------------------------------------------------- static contract
check(indexHtml.indexOf('../web/app.js') > 0, 'index.html loads the shared app.js');
check(indexHtml.indexOf('../web/app.js') < indexHtml.indexOf('./compat.js'),
  'compat.js is loaded after app.js (so window.vits already exists)');
for (const name of ['say', 'sayBi', 'sayAccum']) {
  check(compat.includes("wrap('" + name + "')"), 'compat.js wraps window.vits.' + name);
}
check(compat.includes('BUBBLE_AUTO_HIDE_MS = 4200'), 'compat.js targets exactly the 4200ms auto-hide');
check(compat.includes('Number(ms) === BUBBLE_AUTO_HIDE_MS'), 'only delay 4200 is swallowed');
check(compat.includes('window.__bubbleTts'), 'compat.js exposes window.__bubbleTts');
check(compat.includes('installed: true'), 'window.__bubbleTts.installed is set');
check(compat.includes('window.__bubbleTts = installBubbleTts()'), 'takeover runs on every page load');
check(compat.includes("getElementById('bubble')"), 'hide()/visible() use #bubble');
check(compat.includes("getElementById('bubble-text')"), 'hide() clears #bubble-text');
check(compat.includes("removeAttribute('data-main')"), 'hide() removes data-main');
check(compat.includes('savedWindowTimeout'), 'temp setTimeout wrapper is restored');

check(live2dKt.includes('fun hideBubble()'), 'Live2DController exposes hideBubble()');
check(live2dKt.includes('window.__bubbleTts && window.__bubbleTts.hide()'),
  'Live2DController.hideBubble evaluates __bubbleTts.hide()');
check(controllerKt.includes('override fun hideBubble()'), 'Live2DSink overrides hideBubble()');
check(controllerKt.includes('const val BUBBLE_TAG = "LivettsBubble"'),
  'bubble lifecycle logs use their own tag LivettsBubble');
check(controllerKt.includes('BubbleSync('), 'ConversationController owns a BubbleSync');
check(controllerKt.includes('bubbleSpeechEnded(speechId, hadAudio)'),
  'Voice.speak / playFiller report audio-end with hadAudio');
check(controllerKt.includes('bubbleSpeechQueued(speechId)'),
  'Voice.speak / playFiller report speech queue entry');

// The pure state machine must not even mention any way to stop speech / audio / generation.
// Strip comments first: the KDoc intentionally explains that those capabilities are absent.
const syncCode = syncKt
  .replace(/\/\*[\s\S]*?\*\//g, '')
  .replace(/\/\/[^\n]*/g, '');
for (const forbidden of [
  'AudioOut', 'speechGen', 'LlmSession', 'requestStop', 'interrupt', '.stop(', 'Voice.speak', 'stopLipSync',
]) {
  check(!syncCode.includes(forbidden), 'BubbleSync.kt code must not reference ' + forbidden);
}
check(/interface Renderer\s*\{\s*fun show\(jp: String, zh: String\)\s*fun hide\(\)\s*\}/.test(syncCode),
  'BubbleSync.Renderer exposes only show() and hide()');

const extra = [];
if (process.argv[2]) {
  const appJs = fs.readFileSync(
    path.join(process.argv[2], 'entry/src/main/resources/rawfile/web/app.js'), 'utf8');
  check(appJs.includes("setTimeout(function () { wrap.classList.add('hidden'); }, 4200)"),
    'shared app.js still has the fixed 4200ms hide (we take it over without editing it)');
  check(appJs.includes('sayBi: function (zh, ja)') && appJs.includes('sayAccum: function (ja)'),
    'shared app.js still defines vits.sayBi / sayAccum');
  extra.push('shared app.js root cause re-confirmed');
}

// ---------------------------------------------------------------- VM behaviour
function makeClassList(initial) {
  const set = new Set(initial || []);
  return {
    add(c) { set.add(c); },
    remove(c) { set.delete(c); },
    contains(c) { return set.has(c); },
  };
}

const timers = [];
const rawSetTimeout = function (fn, ms) {
  timers.push({ fn, ms });
  return timers.length;
};
function clearTimeout() {}

const loading = { textContent: '', classList: makeClassList() };
const bubble = { classList: makeClassList(['hidden']), attrs: {}, removeAttribute(n) { delete this.attrs[n]; } };
const bubbleText = {
  textContent: '',
  attrs: { 'data-main': '旧', 'data-sub': 'old' },
  removeAttribute(n) { delete this.attrs[n]; },
};
const document = {
  getElementById(id) {
    if (id === 'bubble') return bubble;
    if (id === 'bubble-text') return bubbleText;
    if (id === 'loading') return loading;
    return null;
  },
};

const sandbox = {
  console: { info() {} },
  document,
  setTimeout: rawSetTimeout,
  clearTimeout,
  __probe: { app: {} },
  vits: { reloadModel() { return true; } },
};
sandbox.window = sandbox;
const ctx = vm.createContext(sandbox);
// Mirrors app.js showBubble(): fixed 4200ms auto-hide; say*/sayAccum are the public wrappers.
vm.runInContext([
  'var bubbleTimer = null;',
  'function showBubble(text, sub) {',
  "  document.getElementById('bubble-text').textContent = text;",
  "  document.getElementById('bubble').classList.remove('hidden');",
  '  if (bubbleTimer) { clearTimeout(bubbleTimer); }',
  '  bubbleTimer = setTimeout(function () {',
  "    document.getElementById('bubble').classList.add('hidden');",
  '  }, 4200);',
  '}',
  'window.vits.say = function (text) { showBubble(text, ""); setTimeout(function () {}, 100); };',
  'window.vits.sayBi = function (zh, ja) {',
  '  showBubble(ja && !zh ? ja : (zh || ja), zh ? ja : "");',
  '  setTimeout(function () {}, 100);',
  '};',
  'window.vits.sayAccum = function (ja) { showBubble(ja, ""); setTimeout(function () {}, 100); };',
].join('\n'), ctx);

check(vm.runInContext('window === globalThis', ctx) === true,
  'test sandbox behaves like a browser (window === globalThis)');
vm.runInContext(compat, ctx);
const api = vm.runInContext('window.__bubbleTts', ctx);
check(api && api.installed === true, '__bubbleTts.installed === true after compat.js');
check(api.info().wrapped.join(',') === 'say,sayBi,sayAccum', 'all three vits entry points are wrapped');
check(vm.runInContext('window.setTimeout', ctx) === rawSetTimeout, 'setTimeout untouched at install');

timers.length = 0;
vm.runInContext('window.vits.sayBi("你好", "こんにちは")', ctx);
check(timers.filter((t) => t.ms === 4200).length === 0, 'sayBi: the 4200ms auto-hide is swallowed');
check(timers.length === 1 && timers[0].ms === 100, 'sayBi: other delays (100ms) pass through');
check(api.visible() === true, 'bubble is visible after sayBi');
check(bubbleText.textContent === '你好', 'bubble text was rendered');
check(vm.runInContext('window.setTimeout', ctx) === rawSetTimeout, 'window.setTimeout restored in finally');

timers.length = 0;
vm.runInContext(
  'setTimeout(function () { document.getElementById("bubble").classList.add("hidden"); }, 4200)',
  ctx
);
check(timers.length === 1 && timers[0].ms === 4200, 'outside vits.say* a 4200ms timer still works');
vm.runInContext('setTimeout(function () {}, 4199); setTimeout(function () {}, 4201)', ctx);
check(timers.filter((t) => t.ms === 4199 || t.ms === 4201).length === 2,
  'neighbouring delays are never swallowed inside or outside say*');
const outside4200 = timers[0];

timers.length = 0;
vm.runInContext('window.vits.say("hello"); window.vits.sayAccum("あ");', ctx);
check(timers.length === 2 && timers.every((t) => t.ms === 100),
  'say and sayAccum swallow only the 4200ms auto-hide');

check(api.hide() === true, 'hide() returns true');
check(api.visible() === false && bubble.classList.contains('hidden'), 'hide() adds hidden class');
check(bubbleText.textContent === '', 'hide() clears bubble text (main/sub/AI tag)');
check(!('data-main' in bubbleText.attrs) && !('data-sub' in bubbleText.attrs),
  'hide() removes data-main / data-sub');

vm.runInContext('window.vits.sayBi("再显示", "また")', ctx);
check(api.visible() === true, 'new sayBi shows the bubble again after hide()');
outside4200.fn();
check(api.visible() === false, 'a real (non-swallowed) 4200ms timer still hides the DOM as before');

// Idempotent re-installation (e.g. compat.js evaluated again on the same page).
const beforeReinstall = api;
vm.runInContext(compat, ctx);
const afterReinstall = vm.runInContext('window.__bubbleTts', ctx);
check(afterReinstall === beforeReinstall, 're-running compat.js is idempotent (same API object)');
timers.length = 0;
vm.runInContext('window.vits.sayBi(" ещё", "もう一度")', ctx);
check(timers.length === 1 && timers[0].ms === 100, 'still swallows exactly once after re-install');

// Existing compat.js behaviour must survive when there is no #bubble DOM and no say* functions.
const loadingB = { textContent: '', classList: { remove() {} } };
let readyB = 0;
const sandboxB = {
  console: { info() {} },
  document: { getElementById: (id) => (id === 'loading' ? loadingB : null) },
  setTimeout: rawSetTimeout,
  clearTimeout,
  __probe: { app: {} },
  vits: { reloadModel() { return true; } },
  vitsHost: { onReady() { readyB++; } },
};
sandboxB.window = sandboxB;
const ctxB = vm.createContext(sandboxB);
vm.runInContext(compat, ctxB);
check(readyB === 1, 'compat.js still signals vitsHost.onReady() in the empty state');
check(loadingB.textContent.indexOf('还没有角色卡') >= 0, 'compat.js still sets the empty-state text');
check(vm.runInContext('window.__bubbleTts.installed', ctxB) === true,
  '__bubbleTts is installed even without bubble DOM / say* functions');
check(vm.runInContext('window.__bubbleTts.hide()', ctxB) === true,
  'hide() is safe when #bubble does not exist');

console.log(
  'PASS: ' + checks + ' checks — JS takeover (4200ms swallowed only inside say/sayBi/sayAccum, ' +
  'other timers intact, setTimeout restored, hide/visible, idempotent re-install, empty-state ' +
  'adapter intact) + Kotlin wiring/static contract' +
  (extra.length ? ' + ' + extra.join('; ') : '')
);
