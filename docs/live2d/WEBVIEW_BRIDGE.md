# Android Live2D 接入（A10）：WebView 承载 + JS 桥 + 合成黑屏修复

> 负责人：A10。前置阅读：`docs/assets/LIVE2D_BRIDGE.md`（JS⇄原生协议、6 个已修坑）。
> 本文只写 Android 侧新增的东西、移植时踩到的一个新坑（WebGL canvas 不合成），
> 以及取景（bust/full）的实测取舍。
>
> 资产是**只读**的：渲染逻辑仍以 `E:\liveTTS\entry\src\main\resources\rawfile\web\app.js`
> 为准（744 行，2026-12-11 23:56 版）。本工程没有复制、没有改写它。

---

## 0. 结论摘要

1. **ticker bug 在这份资产里已经不存在，不需要打补丁。**
   报上去的 bug 对应 686 行版（`if (app && app.ticker)` 在 `boot()` 之前执行、永远为假）。
   当前 744 行版已经改成在 `loadModelInto()` 里挂 `internalModel.on('beforeModelUpdate')`
   （`app.js:279-300`），正是 `LIVE2D_BRIDGE.md` §6.7 推荐的「更稳」修法。
   真机实测 `ParamMouthOpenY` 随 `setMouth()` 变化（§6.2），所以**没有改源资产**。
2. **真正的新坑是合成**：`<canvas>` 用默认 `static` 定位时，WebGL 画好的内容**不会**被
   Android WebView 合成到屏幕上 —— 气泡（DOM）正常显示、模型整块是底色。
   修复只有一行 CSS：`#stage { position: fixed; ... }`（§5）。
3. **取景默认 `full`**：`Live2DView(hint = "full" | "bust")`，通过页面 URL 的 `?hint=`
   在 app.js 之前生效，首屏就按目标取景加载（不额外重载模型）。竖屏实测 `full` 完整露出角色、
   头顶留 126 CSS px 余量；`bust` 角色整体下移、头顶留 274 CSS px（§6.7）。
4. 真机首次就绪 **277-408 ms**，二次 `reload()` **183 ms**；口型 / 表情 / 点击 zone / 返回键
   全部实测通过（§6）。

---

## 1. 文件清单

新增（全部由 A10 负责）：

| 路径 | 行数 | 作用 |
|---|---|---|
| `app/src/main/java/com/livetts/android/live2d/Live2DView.kt` | 489 | Compose `AndroidView` 包 WebView；设置、桥、就绪握手、超时、生命周期、加载层、取景参数 |
| `app/src/main/java/com/livetts/android/live2d/Live2DController.kt` | 283 | Kotlin 门面：`say` / `setMouth` / `setMood` / `playMotion` / `reloadModel` / `applyViewHint` / 探针 |
| `app/src/main/java/com/livetts/android/live2d/Live2DTestActivity.kt` | 416 | 自测页（面板按钮 + `--es scenario` 脚本 + 结果写文件） |
| `app/src/main/assets/live2d/index.html` | 41 | Android 薄入口页：脚本路径指回 `../web/`，修 canvas 合成，插探针 |
| `app/src/main/assets/live2d/probe.js` | 465 | 只读诊断探针（帧计数 / 参数回读 / 渲染快照 / DOM 状态 / hint） |
| `docs/live2d/WEBVIEW_BRIDGE.md` | 本文件 | 设计、坑、实测数据、复现命令 |
| `docs/live2d/screenshots/*.png` | 25 张 | 证据图（见各节引用） |

修改（只有一处，且已在提交 ca18667 里）：

| 路径 | 改动 |
|---|---|
| `app/src/main/AndroidManifest.xml` | 只加 `.live2d.Live2DTestActivity`（`exported=true`，无 launcher filter；正式版可删） |

**没有改**：`MainActivity.kt`、`tts/`、`chat/`、`reminder/`、`nativellama/`、`native/`、
`app/build.gradle.kts`、Gradle/AGP/Kotlin/Compose 版本、资产目录 `E:\liveTTS`。

---

## 2. 资产只读，补丁机制是什么

### 2.1 为什么不需要打 ticker 补丁

| | 686 行版（文档里那个 bug） | 744 行版（APK 里的实际资产） |
|---|---|---|
| 口型驱动 | `if (app && app.ticker)` 在 `boot()` 前执行 → 永远为假 | `loadModelInto()` 里 `m.internalModel.on('beforeModelUpdate', ...)`（`app.js:293-300`） |
| 结果 | `applyMouth()/applyMood()` 从不执行 | 每帧在 `coreModel.update()` 之前写入 |

验证不是看代码，而是运行时读参数：探针在 `beforeModelUpdate` 里**排到 app.js 的监听器之后**
执行，读到的就是刚写进 `coreModel` 的值。真机序列：

```
ParamMouthOpenY: 761ms=0.0  889ms=0.2  1220ms=0.45  1566ms=0.7  1919ms=1.0  2266ms=0.0
```

（对应 `setMouth(0.0/0.2/0.45/0.7/1.0/0.0)`，时间戳是 `performance.now()` 毫秒。）
如果驱动没挂上，这条序列会是空的、且 `__probe.frames` 恒为 0。

### 2.2 我们实际做的「覆盖层」：两个新文件，不碰资产

```
APK 内布局（A1 的 stageExternalAssets 打的只读资产 + A10 的覆盖层）：
  assets/web/app.js              ← 原样，744 行
  assets/web/lib/*.js            ← 原样
  assets/web/live2d/hk416/**     ← 原样
  assets/web/model_data.js       ← 原样（10.5 MB，base64 内联模型）
  assets/live2d/index.html       ← A10 新增：入口页，脚本路径指向 ../web/
  assets/live2d/probe.js         ← A10 新增：只读探针 + 读 hint
```

入口页为什么不直接用 `web/index.html`：探针必须**抢在 app.js 之前**执行才能包住
`PIXI.live2d.Live2DModel.from` 拿到模型实例（app.js 把 `model` 关在 IIFE 闭包里，
`window.vits` 只有写接口，原生侧读不到 `ParamMouthOpenY`），并且要在 app.js 之前写
`window.LIVE2D_VIEW_HINT`。页面本身不含渲染逻辑。

### 2.3 升级资产时怎么做

资产升级 = 重新跑 `scripts\build-apk.ps1`（`stageExternalAssets` 会把新资产打进包）。
**本工程不需要重新打任何补丁**。只有两种情况要动东西：

1. **资产改了文件名/目录结构** → 只改 `assets/live2d/index.html` 里那 6 条相对路径；
2. **资产回退到 686 行版（ticker bug 复活）** → 构建不会失败，但运行时会自检：
   就绪 2 秒后 `Live2DView.runSelfCheck()` 读 `window.__probe.info().frames`，为 0 就打：
   ```
   E/LivettsLive2D: MOUTH-DRIVER-DEAD: beforeModelUpdate 从未触发（frames=0）
   ```
   看到这行说明拿到的是旧资产，按 `LIVE2D_BRIDGE.md` §6.7 改回 `beforeModelUpdate`
   或退回上一版资产。**这一类回归不需要改 Kotlin。**

> 结论：没有「补丁文件」需要在升级时重新应用；守卫是运行时的 `MOUTH-DRIVER-DEAD`，
> 不是构建脚本里的字符串替换。这样升级资产时不会出现「补丁静默失效」。

---

## 3. 页面结构与启动时序

```
Live2DView（Compose，参数 hint = full | bust）
  └─ AndroidView → WebView
       ├─ settings: JS/domStorage/allowFileAccess/mediaPlaybackRequiresUserGesture=false/NO_CACHE
       ├─ addJavascriptInterface(VitsHostBridge, "vitsHost")   ← 必须在 loadUrl 之前
       ├─ loadUrl("file:///android_asset/live2d/index.html?hint=<full|bust>")
       └─ Compose 加载层盖住 WebView，直到 vitsHost.onReady()
```

取景实现（`hint` 参数）：

- 首屏：`Live2DView` 把 `hint` 拼进页面 URL，`probe.js` 在 app.js 之前写
  `window.LIVE2D_VIEW_HINT = hint`，app.js 开机 `setViewHint(...)` 归一化 → **不重载模型**；
- 运行时切换：`Live2DController.applyViewHint(hint)` 走资产的 `reloadModel(url, hint)`
  （会重载一次模型，真机约 0.2-0.4 s）。

就绪判定与超时（照 `LIVE2D_BRIDGE.md` §7.5）：

| 信号 | 用途 |
|---|---|
| `vitsHost.onReady()` | **唯一**的就绪依据；`controller.onWebReady(ms)` 打开命令队列 |
| `onPageFinished` | 只打日志 + 轮询 `typeof window.vits / __probe / PIXI`（每秒一次，最多 10 次） |
| 30 s 看门狗 | 没收到 `onReady` → 显示错误层 + 日志 `TIMEOUT` |
| 就绪 2 s 后自检 | 读探针 `frames`，判定口型驱动是否活着（`MOUTH-DRIVER-OK/DEAD`） |
| `onError(code)` | `pixi-missing` / `no-webgl` / `model-missing` / `reload-fail:*` 显示在加载层 |

加载指示：`model_data.js` 是 10.5 MB 的同步脚本，浏览器在解析期间**不会绘制页面里的
loading 文案**，所以加载层由 Compose 画（`11_loading_overlay.png`），用户不会看到白屏。

生命周期：

- `ON_PAUSE` → `webView.onPause()`；`ON_RESUME` → `webView.onResume()`
- `ON_DESTROY` 与 Compose `onRelease` 都走幂等的 `destroyOnce()`：`removeView` →
  `stopLoading` → `loadUrl("about:blank")` → `clearHistory` → `destroy`
- 控制器 `detach()` 清空待发队列，防止桥回调打到已销毁的 WebView
- 实测：返回键退回首页后 pid 不变、日志出现 `WebView destroyed`（§6.8）

---

## 4. JS 桥协议（与文档逐字一致）

### 4.1 JS → Kotlin：4 个（`@JavascriptInterface`，名字不能改）

| 方法 | 参数 | 我们的处理 |
|---|---|---|
| `onReady()` | 无 | 打开命令队列、记 `lastReadyMs/readyCount`、启动自检 |
| `onError(code)` | String | 忽略历史遗留的 `reload-ok`；其余显示错误层 |
| `onTap(zone)` | `head`/`body` | 记日志 → `onTapZone` 回调（轻点=台词库，由上层接线） |
| `onLongPress(zone)` | `head`/`body` | 记日志 → `onLongPressZone` 回调（长按=LLM） |

线程：这些方法跑在 **JavaBridge 线程**，全部 `Handler(mainLooper).post` 回主线程再动状态。

### 4.2 Kotlin → JS：`Live2DController`（`window.vits.*`）

| 方法 | JS 入口 | 说明 |
|---|---|---|
| `say(jp, zh)` | `sayBi(zh, ja)` | 主行中文、副行日语；zh 空则主行显示 jp |
| `sayWithLip(jp, zh, env, stepMs)` | `sayBi` + `startLipSync` | 气泡 + 口型一起 |
| `sayAccum(jp)` | `sayAccum` | 流式逐句累积（LLM 出词用） |
| `setMouth(level)` | `setMouth` | 0..1，JS 侧 clamp；`applyMouth` 每帧写入 |
| `startLipSync(env, stepMs)` | `startLipSync` | 一次性推整段包络，网页自驱（避免 25 次/秒桥调用） |
| `setMood(name)` | `setMood` | angry/shy/happy/sad/neutral，180 帧后自动回落 |
| `playMotion(group, index)` | `playMotion` | Idle / TapHead / TapBody |
| `setScale(n)` / `reset()` | 同名 | 0.4..4.0 |
| `reloadModel(url, hint, cb)` | `reloadModel` | 唯一有返回值（true/false）的入口 |
| `applyViewHint(hint, cb)` | `reloadModel(LIVE2D_MODEL_URL, hint)` | 运行时切取景（会重载模型） |
| `setRenderPaused(paused, cb)` | `window.vits.setRenderPaused`（优先）→ `__probe.setRenderPaused`（兜底） | 暂停/恢复渲染（`ticker.stop/start`），幂等；暂停保留最后一帧 |
| `setTargetFps(fps, cb)` | `window.vits.setTargetFps` → `__probe.setTargetFps` | 运行时改渲染帧率上限（1..120，默认 30） |
| `reloadBuiltinModel(cb)` | 两条语句 | 清 `LIVE2D_MODEL_URL_OVERRIDE` 再重载 |

约定（都在 `Live2DController` 里实现）：

- 每条表达式都是 `window.vits && window.vits.xxx(...)`，页面未就绪时不会抛错；
- 字符串参数一律 `JSONObject.quote`，不手写转义；
- 所有 `evaluateJavascript` 都 post 到主线程；
- **就绪前的调用进本地队列（上限 64 条），`onReady` 后按序补发** —— 上层不需要关心时序。

诊断接口（只给自测页/排障用，不参与业务）：`probeInfo`、`drainLipTrace`、`snapshot`、
`evalRaw`、`captureWebViewPng`。

---

## 5. 关键坑：static 定位的 WebGL canvas 不合成（模型「黑屏」）

### 5.1 现象

- 页面能加载、`onReady` 正常、`frames` 正常增长、气泡（DOM）能看见；
- **模型整块区域是 App 的底色**，`adb screencap` 出来的图里那一块是纯 `#0E1016`；
- 同一时刻 `renderer.extract.canvas(stage)` 采样到 239,225 个不透明像素（Cubism 确实画了）。

证据：`01_real_device_black_before_fix.png`（真机）、`02_emulator_black_before_fix.png`（模拟器）。

### 5.2 排查（按顺序，每步的结论）

| # | 实验 | 结果 | 结论 |
|---|---|---|---|
| 1 | WebView `draw()` 到 Bitmap（绕开系统合成器） | 只有气泡，没有模型 | DOM 走了软件绘制；WebGL 不在这条路径上，**不能用来判定黑屏**（`03_webview_self_draw_dom_only.png`） |
| 2 | 页面里新增一个**独立的最小 WebGL canvas**（绿色，rAF 清屏） | 屏幕上出现绿色方块 | **WebGL 本身能合成**，问题在 Live2D 那个 canvas 上（`04_webgl_canvas_works.png`） |
| 3 | 给 `#stage` 加 CSS `background:#ff00ff` | 屏幕上没有品红 | canvas 元素**整块没有参与绘制**（不是 GL 内容透明）（`05_canvas_bg_invisible.png`） |
| 4 | 读 DOM 状态（`__probe.dom()`） | `app.view === #stage`、`connected=true`、`display=block`、`opacity=1`、`visible`、`rect=[0,0,412,843]`、父节点 BODY；页面里只有 1 个 canvas | DOM 层完全正常，排除被遮挡/隐藏（`06_dom_state_before_fix.png`） |
| 5 | 运行时把 `#stage` 改成 `position:fixed; left:0; top:0; z-index:9999` 并挪到 body 末尾 | **模型立刻出现**（同一次运行、同一帧） | 根因是 canvas 的**合成层**：static 定位时 Chrome 不把它的 GL 内容放进合成树 |

### 5.3 根因与修复

Android WebView（真机 WebView 158 / Adreno，模拟器 WebView 101 / SwiftShader，**两边都复现**）
对「处于普通文档流里的 WebGL canvas」不生成/不更新合成层：DOM 照常绘制，GL 内容丢失。
把 canvas 提升为独立合成层（`position: fixed`，或等价地 `will-change: transform`）后立刻正常。

最终修复在 `assets/live2d/index.html`（资产只读，所以放覆盖页里）：

```html
#stage { position: fixed; left: 0; top: 0; width: 100%; height: 100%; z-index: 0; }
#bubble, #loading { z-index: 2; }
```

`z-index` 是为了让气泡/loading（`position:absolute`）压在 canvas 之上。
修复后截图：`07_domfix_runtime_visible.png`（运行时验证根因）、
`08_emulator_model_visible_clean.png`、`10_emulator_model_and_bubble.png`、
`15_real_device_full_bubble.png`（真机）。

### 5.4 验收标准（重要，写给下一个人）

- 判定「模型是否显示」**只认整屏截图里能看到角色**；
- **不要**用 `webView.draw(Canvas(bitmap))` 判定 WebGL 是否显示 —— 它对 WebGL 必然为空；
- `screencap` 对普通 WebView 是可信的（气泡能截到就说明这条路径在抓）；
- 模拟器（SwiftShader）与真机（Adreno）现象一致，说明不是某个 GPU 驱动的特例；
- 如果以后又出现「气泡在、模型黑」，先看 `__probe.snapshot()`：
  `pixels.opaqueSamples > 0` 说明画了但没合成 → 检查 canvas 的 CSS 是否还是 `fixed`。

### 5.5 顺带排除的两个假设

- **透明背景**：`webView.setBackgroundColor(TRANSPARENT)` + 页面透明不是原因（改成不透明后
  黑屏照旧）；不过最终仍改成不透明 `#0E1016`（与资产 style.css 同色），少一层合成变量。
- **WebGL 不可用**：`__probe.info().webgl=true`，`gl.VERSION=WebGL 2.0 (OpenGL ES 3.0 Chromium)`，
  `MAX_TEXTURE_SIZE=8192`，4096x4096 贴图正常上传。

---

## 6. 实测数据

### 6.1 环境

| | 真机 | 模拟器 |
|---|---|---|
| 设备 | Xiaomi 24129PN74G | sdk_phone64_x86_64 |
| Android | 16（API 36） | 13（API 33） |
| WebView | 158.0.8127.92 | 101.0.4951.61 |
| GPU | Adreno（硬件） | SwiftShader（软件） |
| 视口 / dpr | 369x762 CSS / 3.25 | 412x843 CSS / 2.625 |

### 6.2 口型（`ParamMouthOpenY` 数值序列）

`setMouth()` 阶梯（真机，`docs/live2d/screenshots/real_device_all.log`）：

```
TRACE[mouth-sweep] n=6 lip={min:0, max:1, samples:241}
  vals = 761ms:0.0  889ms:0.2  1220ms:0.45  1566ms:0.7  1919ms:1.0  2266ms:0.0
```

包络自驱（真机，一次 `startLipSync(100 格正弦, 20ms)`，桥只调 1 次）：

```
TRACE[envelope] n=53 lip={min:0, max:0.987}
  vals = 9517ms:0.5  9542ms:0.717  9556ms:0.891  9582ms:0.987  9622ms:0.891
         9640ms:0.717  9663ms:0.5  9679ms:0.283  9696ms:0.109  9721ms:0.013 ...
```

模拟器同一套（`emulator_all.log`）：

```
TRACE[mouth-sweep] n=5 lip={min:0, max:1, samples:29}
  vals = 2331ms:0.2  2927ms:0.45  3186ms:0.7  3502ms:1.0  3883ms:0.0
```

> 读法：探针的 `beforeModelUpdate` 监听器注册在 app.js 之后，所以读到的是 `applyMouth()`
> 刚写进 `coreModel`、即将被 `coreModel.update()` 应用的值。帧与帧之间从外部读永远读到
> motion 留下的值（库在一帧末尾 `loadParameters()` 会恢复），所以只能用这个钩子取证。

### 6.3 表情（`setMood("shy")`）

真机（+400ms 读参数，+4000ms 再读）：

| 参数 | 空闲 | shy +400ms | +4000ms（回落） |
|---|---|---|---|
| `ParamBrowRAngle` | 0.85 | **0.5** | 0.85 |
| `ParamMouthForm` | -1 | **0.3** | -1 |
| `ParamEyeLOpen` | 0.8 | **0.6** | 0.8 |

模拟器（15 fps 下 180 帧约 12 s，所以 +4000ms 时还没回落）：

| 参数 | 空闲 | shy +400ms | +4000ms |
|---|---|---|---|
| `ParamBrowRAngle` | 0.85 | **0.5** | 0.5 |
| `ParamMouthForm` | -1 | **0.3** | 0.3 |
| `ParamEyeLOpen` | 0.8 | **0.6** | 0.6 |

> 表情衰减是**按帧**计（`moodFrames = 180`），不是按时间 —— 真机 120 fps 下约 1.5 s，
> 模拟器 15 fps 下约 12 s。这是资产行为，没有改。

### 6.4 点击 / 长按 zone（模拟器实测，真机同一套代码路径）

```
16:48:18.082 TAP zone=head  (轻点=台词库)        ← adb input tap 540 1100
16:48:18.832 TAP zone=body  (轻点=台词库)        ← adb input tap 540 1950
16:48:20.016 LONG-PRESS zone=head  (长按=LLM)    ← adb input swipe 540 1100 540 1100 700
```

分区阈值来自资产：`localY < ch*0.40` → `head`，否则 `body`（HK416 的 `HitAreas` 为空，
`hitTest` 失败时用 `getBounds()` 兜底）。

### 6.5 加载耗时

计时口径：`onPageStarted` → `vitsHost.onReady()`（含 10.5 MB `model_data.js` 解析、
模型 data URL 加载、贴图上传、首帧）。

| | 首次 | 二次（`webView.reload()`） |
|---|---|---|
| 真机（WebView 158，hint=full） | **277 / 358 / 360 / 381 / 408 ms**（5 次） | **183 ms** |
| 模拟器（WebView 101） | 857 / 1342 / 1372 / 1379 / 1396 / 1461 / 1532 / 1569 / 1663 / 1746 / 1896 ms | **748 ms** |

> 真机比模拟器快一个数量级，主要是 SwiftShader 上传 4096x4096 贴图很慢。
> 二次加载更快是因为 Chromium 的 code cache / 文件缓存命中。

### 6.6 内存（`dumpsys meminfo com.livetts.android`）

真机（同一进程：先 MainActivity，再叠 Live2DTestActivity）：

| 状态 | TOTAL PSS | TOTAL RSS |
|---|---|---|
| 首页 MainActivity（无 WebView） | 129,519 KB | 248,984 KB |
| 叠加 Live2D 页（模型已加载） | 357,729 KB | 549,176 KB |
| **增量** | **+228,210 KB（约 +223 MB）** | **+299,192 KB（约 +292 MB）** |
| 返回首页、WebView 已销毁 | 211,410 KB | 370,732 KB |

模拟器：

| 状态 | TOTAL PSS | TOTAL RSS |
|---|---|---|
| 首页 MainActivity | 95,461 KB | 168,228 KB |
| 叠加 Live2D 页 | 178,719 KB | 326,860 KB |
| **增量** | **+83,258 KB（约 +81 MB）** | **+158,632 KB** |

说明：

- WebView 的渲染进程是独立 isolated 进程（`com.android.webview:sandboxed_process0`），
  `dumpsys meminfo <包名>` 不包含它；真机上该进程 RSS 约 320 MB（含 4096x4096 贴图与
  Chromium 引擎），所以「Live2D + WebView」的完整代价要按 **app 进程增量 + 渲染进程** 一起看。
- 返回首页后 app 进程 PSS 回落到 211 MB（比基线高约 82 MB），这是 WebView 引擎/GL 缓冲的
  延迟回收，Android 会在内存压力下再回收；`WebView destroyed` 日志证明生命周期已正确结束。
- 真机数字比模拟器大很多，与设备 GPU 驱动、Chromium 版本、页面 dpr 3.25（vs 2.625）都有关。

### 6.7 取景对比：bust vs full（竖屏，真机）

| | `full`（默认） | `bust` |
|---|---|---|
| 截图 | `13_real_device_hint_full.png`、`15_real_device_full_bubble.png` | `14_real_device_hint_bust.png` |
| `boundY` / 高度 | 126.4 / 509.2 CSS px（垂直居中，上下各留约 126 px） | 241.7 / 520.3 CSS px（底边贴屏幕底） |
| 角色内容顶部（截图实测） | 574/2670 像素（约 21.5% 屏高） | 892/2670 像素（约 33.4% 屏高） |
| 头部/帽子 | 完整可见，头顶留白充足 | 完整可见，但角色整体偏下 |
| 适合 | 角色伴侣主界面：头顶留白放气泡/状态，底部留白可放输入框 | 需要角色贴近底部、上方留给内容的布局 |

**推荐默认 `full`**（已按 lead 要求设为默认）：竖屏 1080x2400 下角色完整、居中、头顶有余量，
气泡（top 8%）不会压住帽子；`bust` 只是把角色整体下移，并没有更"特写"（两种取景的模型宽度
都是 92-94% 屏宽）。若某张卡本身就是全身立绘（canvas 高/宽 ≥ 1.65），资产的 `bust` 分支会
放大取上半身 —— 那才是真正需要 `bust` 的场景，留给角色卡级别配置。

> 两种取景下，角色两侧的长发都会贴到屏幕左右边缘（模型的头发绘制范围比 canvas 宽）；
> 如果要求两侧也留白，用 `Live2DController.setScale(0.9)` 或后续把 canvas 宽度纳入取景计算。

### 6.8 返回键 / 生命周期（真机）

```
... I LivettsLive2D: READY in 277 ms (JS onReady)
... I LivettsLive2D: READY#1 277ms
（按返回键）
... I LivettsLive2D: WebView destroyed
```

- 返回后 `mCurrentFocus = com.livetts.android/.MainActivity`，**pid 不变**（13230 → 13230）；
- `WebView destroyed` 说明 `destroyOnce()` 走到了 `onRelease`/`ON_DESTROY` 分支。

### 6.9 模型/渲染快照（真机 `__probe.snapshot()`）

```
gl: WebGL 2.0 (OpenGL ES 3.0 Chromium), MAX_TEXTURE_SIZE=8192
canvas: 1199x2477 (dpr 3.25), renderer 1199x2477
model(hint=full): x=184.5 y=635.6 scale=0.085 pivot=(2000,6000)
internalModel: 4000x6000, textures=1, drawables=223
bounds: (14.76, 126.39) 339.48x509.22
extract: opaqueSamples=239225, bbox=(0,11)-(1120,1690)
```

`bounds` 落在视口内 + `extract` 有大量不透明像素 + 屏幕全黑，就是 §5 那条结论的直接证据。

---

### 6.10 渲染节流（30fps 上限 + 暂停渲染）

**为什么必须做**：角色页常驻全屏 Live2D 时，WebView 渲染进程全速跑（真机 98-120fps）会跟
llama.cpp / TTS 抢 CPU —— lead 实测同一台小米 15/4B：decode 从 111-130 ms/token 掉到
**178 ms/token**，1.672 s 的音频播了 **3674 ms**（AudioTrack 饿死）。

实现（两层）：

1. **帧率上限**：`PIXI` 的 `Ticker.maxFPS`（v6 内置节流：`elapsed < 1000/maxFPS` 时直接
   return，跳过模型更新 + 渲染）。`Live2DView(targetFps = 30)` 通过页面 URL `?fps=30` 在
   `PIXI.Application` 构造后立刻设置；运行时 `setTargetFps()`。
2. **暂停渲染**：`ticker.stop()` / `ticker.start()`（PIXI 的 stop 会取消 rAF），幂等。
   暂停期间画面保留最后一帧（Chromium 合成层保留上一帧），恢复后口型/表情继续。

接口归属（2026-12-12）：正式接口挂在 **`window.vits.setRenderPaused` / `setTargetFps`**
（Kotlin 侧同名的 `Live2DController` 方法），`window.__probe.*` 与 `__probe.app` 是
**诊断/兜底通道**（A12 的编排层依赖它，删改前先问）。

实测（真机，app 进程 `top -b -n 2 -d 1`，同一台小米 15）：

| 状态 | 探针 fps | app 进程 CPU% |
|---|---|---|
| `--ei fps 120` | 98.3 | **106%** |
| 默认 30fps | 29.3-30.2 | **45%** |
| `setRenderPaused(true)` | 0（frames 冻结） | **6%** |

暂停的帧计数证据（`scenario pause`，`frames` 是 `beforeModelUpdate` 次数）：

```
before-pause  frames=1    tickerRunning=true    paused=false
PAUSE -> {frames:10, maxFPS:30, ok:true, paused:true, running:false}
paused-early  frames=10   （5.5 s 后）
paused        frames=10   tickerRunning=false  params 冻结在 0.657/-0.546/0.97
RESUME -> {frames:10, maxFPS:30, ok:true, paused:false, running:true}
resumed       frames=68   （约 2 s 后 = 29 fps，恢复渲染）
```

暂停时画面保留（截图 `16_paused_keeps_frame.png`：模型正常、面板显示
`PAUSE -> {paused:true, running:false}`，没有黑屏）。

**30fps 下口型仍然正常**（真机 `scenario all`）：

```
TRACE[mouth-sweep] n=6 lip={max:1, samples:63} vals=724=0.0 876=0.2 1234=0.45 1579=0.7 1933=1.0 2254=0.0
TRACE[envelope]   n=36 lip={max:0.987} vals=9512=0.5 9551=0.891 9577=0.987 9611=0.891 9644=0.5 9676=0.283 ...
```

**端到端（真机，4B，30fps 默认）**：

| 指标 | 120fps（lead 基线） | 30fps（本次） |
|---|---|---|
| decode | 178 ms/token | **134 ms/token** |
| TTS 播放 | 1.672 s 音频播了 3674 ms | **0.708 s 音频播了 694 ms**（≈实时，playWall 730 ms） |

> 这一轮 4B 的 prefill 是 14.6 s（warm=build，A9 的 warm 快照没命中），不影响 decode/播放两项对比。
> 「暂停期间 decode 是否回到 111 ms」需要编排层在生成时真的暂停（A12 正在接），本次没测到；
> 但 CPU 从 106% → 45% → 6% 已经说明抢 CPU 的源头被掐掉了。

### 6.11 气泡位置（用户反馈「对话框太上面」）

资产 `style.css:12` 的 `.bubble { top: 8% }` 是桌面/横屏的设计，手机竖屏 full 取景下贴在屏幕
最上面。覆盖层 `index.html` 用 `#bubble { top: 58%; }` 覆盖（只改 top，`.bubble.hidden` 的
`translateY(-6px)` 淡出动画保持原样）。

**实现坑**：把 `#stage` 改成 `position: fixed` 之后，实测 `document.documentElement/body` 的
盒高是 0（`__probe.info().bubble` 里 `htmlH:0 bodyH:0`），于是 `top: 54%` 会解析成 0px ——
气泡又贴回屏幕顶上。所以 JS 用 `window.innerHeight` 算成 **px** 再写 `style.top`
（`probe.js` 的 `layoutBubble()`，监听 resize，`?bubble=` / `setBubbleTop()` 可调）。

三个候选（模拟器 1080x2400，read_image 已看过）：

| 候选 | 截图 | 观感 |
|---|---|---|
| 54% | `bubble_54.png` | 气泡顶边压住下巴，蝴蝶结只被压到顶边；离脸最近 |
| **58%（默认）** | `bubble_58.png`、`bubble_default_58.png` | 气泡顶边刚好在下巴下方，不压脸；覆盖领口与蝴蝶结上半 |
| 64% | `bubble_64.png` | 离脸更远，覆盖蝴蝶结更多，像"飘在胸前" |

**推荐 58%**：不压脸（54% 会切到下巴）、比 64% 更贴近角色（读起来像对她说的）、长文本
（40 个汉字，`bubble_58_long.png`）气泡高 165 px，从 58% 长到 77.6%，离底部输入区（约 88%）
还有余量、不会顶出屏幕。一行的改法：`probe.js` 的 `bubblePct` 与 `index.html` 的
`#bubble { top: ... }` 同一个数。

---

## 7. 已知限制

1. **模拟器性能不代表真机**：SwiftShader 下 14-15 fps，贴图上传慢；真机 117-120 fps。
   `moodFrames=180` 的衰减在模拟器上会拖到约 12 s。
2. **模拟器 WebView 版本旧**（101）：`async function` / `PointerEvent` / `ResizeObserver` 都支持，
   实测可用；更老的镜像（API 21-24 自带 WebView 37-44）会整页语法错误，需先升级 WebView。
3. **渲染进程崩溃后可能白屏一次**：排查过程中模拟器 WebView 渲染进程崩溃过一次
   （`Render process (…)'s crash wasn't handled…`），同一进程内后续 WebView 页面不渲染。
   `force-stop` 重开即恢复；正式代码里没有对此做自动恢复（要的话监听
   `onRenderProcessGone` 后重建 WebView 即可）。
4. **切卡（`reloadModel`）已实现接口但本阶段没有角色卡资产**，只做了「回内置模型」路径与
   `reloadModel` 的返回值回调；没有多卡实测。
5. **页面是 `assets/live2d/index.html` 而不是 `assets/web/index.html`**（为了探针 + CSS 修复 +
   hint 注入），两者引用同一套 `assets/web/` 资产。如果别的模块直接加载 `assets/web/index.html`，
   **会重新踩到 §5 的黑屏**，需要把 `#stage{position:fixed}` 那条 CSS 也带过去。
6. 只做竖屏取景验证；横屏/分屏未测（资产的 `layout()` 有 1.5 s 轮询兜底，理论上可用）。
7. `hint=full` 在 1080x2400 上角色完整但两侧长发贴边；需要更多留白时用 `setScale(0.9)`。
8. 正式 App 接入时建议删掉 `AndroidManifest.xml` 里的 `Live2DTestActivity`（exported=true 的测试入口）。
9. **`window.__probe.*` 与 `__probe.app` 是诊断/兜底通道**：A12 的编排层在正式接口缺席时会退回
   `__probe.app.ticker.stop()/start()`，删/改名前先确认没人依赖（2026-12-12 已发生过一次）。
10. 气泡默认 `58%` 是按 1080x2400 竖屏调的；更矮/更宽的屏幕如果要重调，改
    `probe.js` 的 `bubblePct` 与 `index.html` 的 `#bubble { top }` 两处（同一个数）。

---

## 8. 复现命令

```powershell
# 构建（沿用 A1 的脚本，资产自动 stage）
powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts\build-apk.ps1

# 装包（真机 53abbb42 / 模拟器 emulator-5554）
adb -s 53abbb42 install -r -d app\build\outputs\apk\debug\app-debug.apk

# 自测页：--es scenario mouth|lip|mood|say|diag|reload|pause|shot|bubble|all|dom|snap|capture|webglprobe|canvasbg
#         --es hint full|bust   --ei fps 30   --es bubble 54|58|64   --ez long true
adb -s 53abbb42 shell am start -n com.livetts.android/.live2d.Live2DTestActivity --es scenario all --es hint full

# 渲染节流的临时控制（debuggable 构建里的动态广播；A12 正式接线后就不需要了）
adb -s 53abbb42 shell am broadcast -a com.livetts.android.DEBUG_RENDER_PAUSE --ez paused true
adb -s 53abbb42 shell am broadcast -a com.livetts.android.DEBUG_RENDER_FPS --ei fps 120

# 看日志（结果也会写进应用私有目录，logcat 被清也能取回）
adb -s 53abbb42 logcat -s LivettsLive2D
adb -s 53abbb42 exec-out run-as com.livetts.android cat files/live2d-test.log

# 点击 / 长按（先跑 scenario shot 把面板藏起来）
adb -s 53abbb42 shell input tap 540 1100
adb -s 53abbb42 shell input tap 540 1950
adb -s 53abbb42 shell input swipe 540 1100 540 1100 700

# 内存对比
adb -s 53abbb42 shell dumpsys meminfo com.livetts.android | Select-String 'TOTAL PSS|TOTAL RSS'
```
