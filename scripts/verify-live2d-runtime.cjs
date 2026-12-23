// Usage: node scripts/verify-live2d-runtime.cjs <shared-source-root>
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const shared = fs.readFileSync(path.join(process.argv[2], 'entry/src/main/resources/rawfile/web/app.js'), 'utf8');
const signatures = {
  sayBi: 'zh, ja', sayAccum: 'ja', setMouth: 'v', startLipSync: 'envJson, stepMs',
  stopLipSync: '', setMood: 'name', playMotion: 'group, index', setScale: 'n'
};
for (const [name, args] of Object.entries(signatures)) {
  assert(shared.includes(`${name}: function (${args})`), `shared bridge signature: ${name}`);
}
assert(shared.includes('function reloadModel(dataUrl, hint)'));
const timers = [];
const pending = [];
const loading = {textContent: '', classList: {remove() {}}};
let ready = 0;
const window = {
  location: {search: '?hint=full&fps=60'}, addEventListener() {},
  vitsHost: {onReady() { ready++; }},
  PIXI: {Application: function () { this.ticker = {maxFPS: 0, stop() {}, start() {}}; },
    live2d: {Live2DModel: {from() { return new Promise(resolve => pending.push(resolve)); }}}}
};
const ctx = vm.createContext({window, console, performance: {now: () => 100},
  document: {getElementById: id => id === 'loading' ? loading : null},
  setTimeout: fn => timers.push(fn), setInterval() {}});
vm.runInContext(fs.readFileSync('app/src/main/assets/live2d/probe.js', 'utf8'), ctx);
new window.PIXI.Application();
let reloadArgs;
window.vits = {reloadModel(...args) {reloadArgs = args; return true;}};
while (timers.length) timers.shift()();
vm.runInContext(fs.readFileSync('app/src/main/assets/live2d/compat.js', 'utf8'), ctx);
assert.equal(ready, 1);
assert(loading.textContent.length > 0);
assert.equal(window.LIVE2D_VIEW_HINT, 'full');
assert.equal(window.__probe.app.ticker.maxFPS, 60);
assert.equal(window.vits.setRenderPaused(true), 'paused');
assert.equal(window.vits.setRenderPaused(false), 'running');
assert.equal(window.vits.reloadModel('https://livetts.card/test/live2d/a.model3.json', 'full'), true);
assert.deepEqual(reloadArgs, ['https://livetts.card/test/live2d/a.model3.json', 'full']);
(async () => {
  const model = () => ({internalModel: {on() {}, coreModel: {}}});
  const first = model(), second = model();
  window.PIXI.live2d.Live2DModel.from('first');
  window.PIXI.live2d.Live2DModel.from('second');
  pending[1](second); pending[0](first);
  await Promise.resolve();
  while (timers.length) timers.shift()();
  assert.equal(window.__probe.model, second);
  const third = model();
  window.PIXI.live2d.Live2DModel.from('third'); pending[2](third);
  await Promise.resolve();
  while (timers.length) timers.shift()();
  assert.equal(window.__probe.model, third);
  console.log('PASS: 9 shared bridge signatures; empty-state readiness, hint/fps, pause, card URL, stale-load rejection and probe reattachment');
})().catch(e => { console.error(e); process.exitCode = 1; });
