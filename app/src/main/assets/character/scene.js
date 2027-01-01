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
  const {contents} = await read('manifest.json');
  const a = contents.anim || contents.avatar;
  const model = a.model || a.entry;
  const folder = model.substring(0,model.lastIndexOf('/')+1);
  const paths = await read('__images__');
  // 帧率：?fps=0 = 无上限（跟随屏幕刷新率，帧循环不节流）；未传 = 30。
  // Number(null) === 0：未传 fps 参数时绝不能落入「无上限」，必须走默认 30。
  var fpsRaw = params.get('fps');
  var fpsParam = (fpsRaw === null || fpsRaw === '') ? NaN : Number(fpsRaw);
  // 合法档位 0（无上限）/1..240，与 Live2DController.setTargetFps / probe.js 的钳制一致。
  window.androidFps = isNaN(fpsParam) ? 30 : (fpsParam > 0 ? Math.min(240, fpsParam) : 0);
  // Android 宿主每 2s 调一次 __probe.drain()（Live2D 页由 probe.js 提供）；3D 页没有 probe.js，
  // 缺了这些方法 evaluateJavascript 每 2s 抛一次 TypeError（日志只剩 LIPTRACE null）。
  // 3D 页没有口型/渲染探针，返回 null 即可，宿主走同一条「无数据」分支。
  window.__probe = {
    setTargetFps(n) { n = n|0; window.androidFps = (n > 0) ? Math.min(240, n) : 0; },
    drain() { return null; }, info() { return null; }, snapshot() { return null; },
  };
  const pause = b => {window.androidPaused = b;};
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
  let last=0, lip=[], start=0, step=20, timer, hold;
  function sayBi(zh,jp) {
    clearTimeout(timer);
    message.textContent=[zh,jp].filter(Boolean).join('\n');
    timer=setTimeout(()=>message.textContent='',6000);
  }
  window.vits = {sayBi,sayAccum:t=>sayBi(t),setRenderPaused:pause,
    startLipSync(env,ms){lip=typeof env==='string'?JSON.parse(env):env;start=performance.now();step=ms||20;},
    stopLipSync(){lip=[];},setMood(m){adapter.setExpression?.(m);},playMotion(m){adapter.playAnimation?.(m);}};
  canvas.onpointerdown=e=>{
    const zone=e.clientY<innerHeight*0.44?'head':'body';
    hold=setTimeout(()=>{hold=null;vitsHost.onLongPress(zone);},500);
    canvas.onpointerup=()=>{if(hold){clearTimeout(hold);hold=null;vitsHost.onTap(zone);}};
  };
  canvas.onpointercancel=()=>{clearTimeout(hold);hold=null;};
  function frame(now) {
    if (!window.androidPaused) {
      const cap = window.androidFps;
      const period = cap > 0 ? 1000 / cap : 0;
      const gap = now - last;
      if (!period || gap >= period - 1) {
        const mouthOpen=lip[Math.floor((now-start)/step)]||0;
        adapter.update(Math.min(100,gap),{mouthOpen,speaking:mouthOpen>0});
        adapter.render();
        // 相位累加（与 PIXI Ticker 的 _lastFrame 同法）：把这一帧多等的时间留给下一帧。
        // 只看「距上次渲染 >= period-1」时，90fps 在 120Hz 屏上每帧 8.33ms < 10.11ms 被整帧跳过
        // → 实际只有 60fps（45fps@120Hz 同理掉到 40fps）。0 = 无上限，不节流、last=now。
        // gap 落在 [period-1, period) 的容差带里时按「整一个周期」推进相位，
        // 否则 gap % period == gap 会把 last 留在原地，下一帧就会提前渲染（帧率翻倍）。
        last = period ? (gap >= period ? now - (gap % period) : last + period) : now;
      }
    }
    requestAnimationFrame(frame);
  }
  message.textContent='';
  frame(performance.now());
  vitsHost.onReady();
})().catch(e=>{console.error(e);vitsHost.onError('角色加载失败：'+e.message);});
