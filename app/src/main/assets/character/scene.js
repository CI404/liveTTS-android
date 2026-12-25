'use strict';
(async function () {
  const params = new URLSearchParams(location.search);
  const id = params.get('card');
  if (!/^[a-z0-9_-]{1,32}$/.test(id)) throw Error("无效角色");
  const base = 'https://livetts.card/' + id + '/';
  const url = path => {
    const u = new URL(path.split('/').map(encodeURIComponent).join('/'),base);
    if (!u.href.startsWith(base)) throw Error('资源超出角色目录');
    return u.href;
  };
  async function read(path, method='json') {
    const r = await fetch(url(path));
    if (!r.ok) throw Error('缺少文件 ' + path);
    return r[method]();
  }
  window.androidFps = Number(params.get('fps')) || 30;
  window.__probe = {setTargetFps(n) { window.androidFps = Math.max(1,n); }};
  const pause = b => {window.androidPaused = b;};

  // pmx.html 自带气泡（#bubble > #bubble-text）并在 showBubble() 里写死 4200ms 自动隐藏。
  // Android 主库的语义是「气泡跟随 TTS 播放结束」：这里与 assets/live2d/compat.js 一样接管
  // window.vits.say / sayBi / sayAccum，仅在这三个调用同步执行期间吞掉那个 4200ms 定时器，
  // 对外暴露 window.__bubbleTts，由宿主的 BubbleSync 调 hide() 隐藏。必须在第一个 await
  // 之前装好（就绪后的第一个气泡可能立刻到来），且不依赖 pmx.html 自身的 4.2s 定时隐藏。
  if (document.getElementById('bubble') && window.vits) {
    // 渲染暂停/帧率：场景引擎循环读 window.androidPaused / window.androidFps。
    window.vits.setRenderPaused = pause;
    const bubbleEl = document.getElementById('bubble');
    const bubbleText = document.getElementById('bubble-text');
    const bubbleStats = {shows: 0, hides: 0, swallowed: 0};
    function bubbleHide() {
      bubbleStats.hides++;
      if (bubbleEl) {
        if (bubbleEl.classList) bubbleEl.classList.add('hidden');
        if (bubbleEl.removeAttribute) bubbleEl.removeAttribute('data-main');
      }
      if (bubbleText) {
        if (bubbleText.removeAttribute) {
          bubbleText.removeAttribute('data-main');
          bubbleText.removeAttribute('data-sub');
        }
        // 清掉主行 / 副行 / 「AI 生成」标识（showBubble 写入的子节点）。
        bubbleText.textContent = '';
      }
      return true;
    }
    function bubbleVisible() {
      return !!(bubbleEl && bubbleEl.classList && !bubbleEl.classList.contains('hidden'));
    }
    window.__bubbleTts = {
      installed: true,
      version: 1,
      hide: bubbleHide,
      visible: bubbleVisible,
      info() {
        return {installed: true, visible: bubbleVisible(), wrapped: ['say','sayBi','sayAccum'],
          shows: bubbleStats.shows, swallowed: bubbleStats.swallowed, hides: bubbleStats.hides};
      },
      __vits: window.vits,
    };
    (function wrapBubble() {
      const W = window;
      const nativeSetTimeout = W.setTimeout.bind(W);
      let depth = 0;
      W.setTimeout = function (fn, ms) {
        if (depth > 0 && Number(ms) === 4200) { bubbleStats.swallowed++; return 0; }
        return nativeSetTimeout(fn, ms);
      };
      for (const name of ['say','sayBi','sayAccum']) {
        const orig = W.vits[name];
        if (typeof orig !== 'function' || orig.__bubbleTtsWrapped) continue;
        const wrapped = function () {
          depth++;
          bubbleStats.shows++;
          try { return orig.apply(this, arguments); } finally { depth--; }
        };
        wrapped.__bubbleTtsWrapped = true;
        W.vits[name] = wrapped;
      }
    })();
  }

  const {contents} = await read('manifest.json');
  const a = contents.anim || contents.avatar;
  const model = a.model || a.entry;
  const folder = model.substring(0,model.lastIndexOf('/')+1);
  const paths = await read('__images__');
  if (a.type.toLowerCase() === 'pmx') {
    const b64 = async path => {
      if (!path) return '';
      const blob = await read(path,'blob');
      return new Promise((resolve,reject)=>{
        const f = new FileReader();
        f.onload = () => resolve(f.result.split(',')[1]);
        f.onerror = () => reject(f.error);
        f.readAsDataURL(blob);
      });
    };
    const baked = {};
    for (const [key,path] of Object.entries({rig:a.rig,expressions:a.expressions,materials:a.materials,idle:a.idleBaked}))
      if (path) baked[key] = await read(path).catch(()=>null);
    window.__ZIYAN_PMX_PATHS = paths;
    window.__ZIYAN_PMX_DATA = {pmx:await b64(model),tex:paths.map(url),baked,
      idle:await b64(a.idleVmd),motion:await b64(a.motionVmd)};
    for (let tries=0; !window.ZiYanHost.ready && tries<200; tries++) await new Promise(r=>setTimeout(r,50));
    if (!window.ZiYanHost.ready) throw Error('引擎初始化超时');
    window.vits.setRenderPaused = pause;
    window.ZiYanHost.loadModel({type:'pmx',baseDir:folder,modelName:model,viewHint:a.viewHint || 'full'});
    return;
  }
  const canvas = document.querySelector('canvas'), message=document.querySelector('#message');
  const spine = a.type.toLowerCase() === 'spine';
  const adapter = spine ? new ZiYanEngine.SpineAdapter() : new ZiYanEngine.GltfAdapter();
  const dpr = Math.min(devicePixelRatio,1.5);
  await adapter.init({canvas,width:innerWidth,height:innerHeight,dpr});
  const resize = () => adapter.resize(innerWidth,innerHeight,dpr);
  resize();
  addEventListener('resize',resize);
  if (spine) {
    const textures = Object.create(null);
    for (const path of paths) {
      const img = new Image();
      img.crossOrigin = "anonymous";
      img.src = url(path);
      try { await img.decode(); } catch { continue; }
      textures[path] = textures[path.split('/').pop()] = img;
    }
    const atlas = a.atlas ? await read(a.atlas,'text') : undefined;
    await adapter.load({skeleton:await read(model),atlas,textures,animation:a.animation});
  } else {
    const json = /\.gltf$/i.test(model);
    const source = await read(model,json?'json':'arrayBuffer');
    const buffers = {};
    for (const [i,b] of (source.buffers || []).entries()) {
      if (b.uri && !b.uri.startsWith('data:')) buffers[b.uri] = buffers[i] = new Uint8Array(await read(folder+b.uri,'arrayBuffer'));
    }
    await adapter.load({source,buffers,animation:a.animation});
  }
  // ---- 气泡（#message）----
  // 不设自动隐藏定时器：宿主 BubbleSync 在语音真正播完 / 无语音兜底 / 非角色页时
  // 调 window.__bubbleTts.hide()。主行 / 副行 / 「AI 生成」标识与 assets/web/app.js 一致。
  const bubbleUi = {main: '', sub: ''};
  const bubbleStats = {shows: 0, hides: 0};
  function bubbleRender() {
    message.textContent = '';
    const main = document.createElement('div');
    main.className = 'bubble-main';
    main.textContent = bubbleUi.main;
    message.appendChild(main);
    if (bubbleUi.sub) {
      const sub = document.createElement('div');
      sub.className = 'bubble-sub';
      sub.textContent = bubbleUi.sub;
      message.appendChild(sub);
    }
    // AI 生成内容标识（与 assets/web/app.js、pmx.html 相同，独立 HTML 也必须显式标注）。
    const aiTag = document.createElement('div');
    aiTag.className = 'bubble-ai';
    aiTag.textContent = 'AI 生成';
    aiTag.style.cssText = 'margin-top:4px;font-size:10px;line-height:1.2;opacity:.45;letter-spacing:.5px;';
    message.appendChild(aiTag);
  }
  function hideBubble() {
    bubbleStats.hides++;
    bubbleUi.main = '';
    bubbleUi.sub = '';
    message.textContent = '';
    return true;
  }
  function visibleBubble() { return bubbleUi.main !== '' || bubbleUi.sub !== ''; }
  function showBubble(main, sub) {
    main = main || '';
    sub = sub || '';
    if (!main && !sub) return;
    bubbleUi.main = main;
    bubbleUi.sub = sub;
    bubbleStats.shows++;
    bubbleRender();
  }
  function sayBi(first, second) {
    // 宿主 Live2DController.say(jp, zh) → sayBi(主行, 副行)：主行 = zh（zh 为空时 jp），
    // 副行 = 两行都有时的 jp；与 app.js 的 sayBi 语义一致。参数顺序不能换。
    showBubble(first || second, first ? second : '');
  }
  function sayAccum(ja) {
    if (bubbleUi.sub) return; // 双语气泡已是最终版，不再累积（同 app.js）
    showBubble(bubbleUi.main ? bubbleUi.main + '　' + ja : ja, '');
  }
  let last=0, lip=[], start=0, step=20, hold;
  window.vits = {say: t => showBubble(t, ''), sayBi, sayAccum, setRenderPaused:pause,
    startLipSync(env,ms){lip=typeof env==='string'?JSON.parse(env):env;start=performance.now();step=ms||20;},
    stopLipSync(){lip=[];},setMood(m){adapter.setExpression?.(m);},playMotion(m){adapter.playAnimation?.(m);}};
  window.__bubbleTts = {installed:true, version:1, hide:hideBubble, visible:visibleBubble,
    info(){return {installed:true, visible:visibleBubble(), wrapped:['say','sayBi','sayAccum'],
      shows:bubbleStats.shows, swallowed:0, hides:bubbleStats.hides};},
    __vits: window.vits};
  canvas.onpointerdown=e=>{
    const zone=e.clientY<innerHeight*0.44?'head':'body';
    hold=setTimeout(()=>{hold=null;vitsHost.onLongPress(zone);},500);
    canvas.onpointerup=()=>{if(hold){clearTimeout(hold);hold=null;vitsHost.onTap(zone);}};
  };
  canvas.onpointercancel=()=>{clearTimeout(hold);hold=null;};
  function frame(now) {
    if (!window.androidPaused && now-last>=1000/Math.min(window.androidFps,30)-1) {
      const mouthOpen=lip[Math.floor((now-start)/step)]||0;
      adapter.update(Math.min(100,now-last),{mouthOpen,speaking:mouthOpen>0});
      adapter.render();
      last=now;
    }
    requestAnimationFrame(frame);
  }
  message.textContent='';
  frame(performance.now());
  vitsHost.onReady();
})().catch(e=>{console.error(e);vitsHost.onError('角色加载失败：'+e.message);});
