# Android Live2D 接入（A10）：WebView 承载 + JS 桥 + 合成黑屏修复

> 负责人：A10。前置阅读：`docs/assets/LIVE2D_BRIDGE.md`（JS⇄原生协议、6 个已修坑）。
> 本文只写 Android 侧新增的东西、以及移植时踩到的一个新坑（WebGL canvas 不合成）。
>
> 资产是**只读**的：渲染逻辑仍以 `E:\liveTTS\entry\src\main\resources\rawfile\web\app.js`
> 为准（744 行，2026-12-11 23:56 版）。本工程没有复制、没有改写它。

---

## 0. 结论摘要

1. **ticker bug 在这份资产里已经不存在，不需要打补丁。**
   报上去的 bug 对应 686 行版（`if (app && app.ticker)` 在 `boot()` 之前执行、永远为假）。
   当前 744 行版已经改成在 `loadModelInto()` 里挂 `internalModel.on('beforeModelUpdate')`
   （`app.js:279-300`），正是 `LIVE2D_BRIDGE.md` §6.7 推荐的「更稳」修法。
   实测 `ParamMouthOpenY` 确实随 `setMouth()` 变化（见 §6.2），所以**没有改源资产**。
2. **真正的新坑是合成**：`<canvas>` 用默认 `static` 定位时，WebGL 画好的内容**不会**被
   Android WebView 合成到屏幕上 —— 气泡（DOM）正常显示、模型整块是底色。
   修复只有一行 CSS：`#stage { position: fixed; ... }`（详见 §5）。
3. 真机与模拟器都能跑：真机首次就绪 **371-558 ms**，模拟器 **0.86-1.90 s**；
   口型 / 表情 / 点击 zone 全部实测通过（§6）。
4. 模拟器 WebView 是 101（2022 年），真机是 158；两者结论一致，说明不依赖新 API。

---

## 1. 文件清单

新增（全部由 A10 负责）：

| 路径 | 行数 | 作用 |
|---|---|---|
| `app/src/main/java/com/livetts/android/live2d/Live2DView.kt` | 429 | Compose `AndroidView` 包 WebView；设置、桥、就绪握手、超时、生命周期、加载层 |
| `app/src/main/java/com/livetts/android/live2d/Live2DController.kt` | 236 | Kotlin 门面：`say` / `setMouth` / `setMood` / `playMotion` / `reloadModel` / 探针 |
| `app/src/main/java/com/livetts/android/live2d/Live2DTestActivity.kt` | 350 | 自测页（面板按钮 + `--es scenario` 脚本 + 结果写文件） |
| `app/src/main/assets/live2d/index.html` | 37 | Android 薄入口页：脚本路径指回 `../web/`，修 canvas 合成，插探针 |
| `app/src/main/assets/live2d/probe.js` | 340 | 只读诊断探针（帧计数 / 参数回读 / 渲染快照 / DOM 状态） |
| `docs/live2d/WEBVIEW_BRIDGE.md` | 本文件 | 设计、坑、实测数据、复现命令 |
| `docs/live2d/screenshots/*.png` | 11 张 | 证据图（见各节引用） |

修改（只有一处）：

| 路径 | 改动 |
|---|---|
| `app/src/main/AndroidManifest.xml` | 只加 `.live2d.Live2DTestActivity`（`exported=true`，无 launcher filter） |

**没有改**：`MainActivity.kt`、`tts/`、`chat/`、`reminder/`、`nativellama/`、`native/`、
`app/build.gradle.kts`、Gradle/AGP/Kotlin/Compose 版本、资产目录 `E:\liveTTS`。

---

## 2. 资产只读，补丁机制是什么

### 2.1 为什么不需要打 ticker 补丁

| | 686 行版（文档里那个 bug） | 744 行版（APK 里的实际资产） |
|---|---|---|
| 口型驱动 | `if (app && app.ticker)` 在 `boot()` 前执行 → 永远为假 | `loadModelInto()` 里 `m.internalModel.on('beforeModelUpdate', ...)`（`app.js:293-300`） |
| 结果 | `applyMouth()/applyMood()` 从不执行 | 每帧在 `coreModel.update()` 之前写入（库内部顺序见 `cubism4.min.js` 的 `update()`） |

验证方式不是看代码，而是运行时读参数：探针在 `beforeModelUpdate` 里**排到 app.js 的监听器之后**
执行，读到的就是刚写进 `coreModel` 的值。真机序列：

```
ParamMouthOpenY: 782ms=0.0  875ms=0.2  1220ms=0.45  1575ms=0.7  1930ms=1.0  2275ms=0.0
```

（对应 `setMouth(0.0/0.2/0.45/0.7/1.0/0.0)`，时间戳是 `performance.now()` 毫秒。）
如果驱动没挂上，这条序列会是空的、且 `__probe.frames` 恒为 0。

### 2.2 我们实际做的「覆盖层」：两个新文件，不碰资产

```
APK 内布局（A1 的 stageExternalAssets 打的只读资产 + A10 的覆盖层）：
  assets/web/index.html          ← 没用它（见下）
  assets/web/app.js              ← 原样，744 行
  assets/web/lib/*.js            ← 原样
  assets/web/live2d/hk416/**     ← 原样
  assets/web/model_data.js       ← 原样（10.5 MB，base64 内联模型）
  assets/live2d/index.html       ← A10 新增：入口页，脚本路径指向 ../web/
  assets/live2d/probe.js         ← A10 新增：只读探针
```

入口页为什么不直接用 `web/index.html`：探针必须**抢在 app.js 之前**执行才能包住
`PIXI.live2d.Live2DModel.from` 拿到模型实例（app.js 把 `model` 关在 IIFE 闭包里，
`window.vits` 只有写接口，原生侧读不到 `ParamMouthOpenY`）。这与「验证口型是否真的在动」
的需求直接相关，所以需要一层 20 行的页面。页面本身不含渲染逻辑，只做两件事：
脚本路径 + 一条修 canvas 合成的 CSS。

### 2.3 升级资产时怎么做

资产升级 = 重新跑 `scripts\build-apk.ps1`（A1 的 `stageExternalAssets` 会把新资产打进包）。
**本工程不需要重新打任何补丁**。只有两种情况要动东西：

1. **资产改了文件名/目录结构** → 只改 `assets/live2d/index.html` 里那 6 条相对路径；
2. **资产回退到 686 行版（ticker bug 复活）** → 构建不会失败，但运行时会自检：
   就绪 2 秒后 `Live2DView.runSelfCheck()` 读 `window.__probe.info().frames`，
   为 0 就打一条错误日志：
   ```
   E/LivettsLive2D: MOUTH-DRIVER-DEAD: beforeModelUpdate 从未触发（frames=0）
   ```
   看到这行就说明拿到的是旧资产，按 `LIVE2D_BRIDGE.md` §6.7 改回 `beforeModelUpdate`
   或退回上一版资产。**这一类回归不需要改 Kotlin。**

> 结论：没有「补丁文件」需要在升级时重新应用；守卫是运行时的 `MOUTH-DRIVER-DEAD`，
> 不是构建脚本里的字符串替换。这样升级资产时不会出现「补丁静默失效」。

---

## 3. 页面结构与启动时序

```
Live2DView（Compose）
  └─ AndroidView → WebView
       ├─ settings: JS/domStorage/allowFileAccess/mediaPlaybackRequiresUserGesture=false/NO_CACHE
       ├─ addJavascriptInterface(VitsHostBridge, "vitsHost")   ← 必须在 loadUrl 之前
       ├─ loadUrl("file:///android_asset/live2d/index.html")
       └─ Compose 加载层盖住 WebView，直到 vitsHost.onReady()
```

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

---

## 4. JS 桥协议（与文档逐字一致）

### 4.1 JS → Kotlin：4 个（`@JavascriptInterface`，名字不能改）

| 方法 | 参数 | 我们的处理 |
|---|---|---|
| `onReady()` | 无 | 打开命令队列、记 `lastReadyMs/readyCount`、启动自检 |
| `onError(code)` | String | 忽略历史遗留的 `reload-ok`；其余显示错误层 |
| `onTap(zone)` | `head`/`body` | 记日志 → `onTapZone` 回调（轻点=台词库，由上层接线） |
| `onLongPress(zone)` | `head`/`body` | 记日志 → `onLongPressZone` 回调（长按=LLM） |

线程：这些方法跑在 **JavaBridge 线程**，全部 `Handler(mainLooper).post` 回主线程再动状态
（踩过：直接改 Compose state 会 `CalledFromWrongThreadException`）。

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
`09_emulator_model_panel.png`（带自测面板）。

### 5.4 验收标准（重要，写给下一个人）

- 判定「模型是否显示」**只认整屏截图里能看到角色**（或 App 内自抓 + 运行时像素统计两者同时通过）；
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

### 6.2 口型（`ParamMouthOpenY` 数值序列，修复/验证的关键证据）

`setMouth()` 阶梯（真机，`docs/live2d/screenshots/real_device_probe.log` 同批日志）：

```
TRACE[mouth-sweep] n=6 lip={min:0, max:1, samples:172}
  vals = 782ms:0.0  875ms:0.2  1220ms:0.45  1575ms:0.7  1930ms:1.0  2275ms:0.0
```

包络自驱（真机，一次 `startLipSync(100 格正弦, 20ms)`，桥只调 1 次）：

```
TRACE[envelope] n=52 lip={min:0, max:0.987}
  vals = 9530ms:0.5  9562ms:0.891  9595ms:0.987  9629ms:0.891  9645ms:0.717
         9665ms:0.5  9694ms:0.283  9712ms:0.109  9729ms:0.013  9761ms:0.109 ...
```

模拟器同一套（`docs/live2d/screenshots/emulator_all.log`）：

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

> 表情衰减是**按帧**计（`moodFrames = 180`），不是按时间 —— 低帧率设备上持续更久。
> 这是资产行为，没有改。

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
| 真机（WebView 158） | **371 / 419 / 423 / 558 ms**（4 次） | 待补（A9 占用真机期间没跑） |
| 模拟器（WebView 101） | 857 / 1342 / 1372 / 1379 / 1396 / 1461 / 1532 / 1569 / 1663 / 1746 / 1896 ms | **748 ms**（同进程先 1896 ms） |

> 真机比模拟器快一个数量级，主要是 SwiftShader 上传 4096x4096 贴图很慢；
> 模拟器首次方差大（0.86-1.90 s），与系统负载有关。

### 6.6 内存（模拟器，`dumpsys meminfo com.livetts.android`）

| 状态 | TOTAL PSS | TOTAL RSS |
|---|---|---|
| 首页 `MainActivity`（没有 WebView） | 95,461 KB | 168,228 KB |
| 再叠一个 `Live2DTestActivity`（模型已加载） | 178,719 KB | 326,860 KB |
| **增量** | **+83,258 KB（约 +81 MB）** | **+158,632 KB** |

WebView 的渲染进程是独立的 isolated 进程（`com.android.webview:sandboxed_process0`），
`dumpsys meminfo <包名>` 不包含它；实测该进程 RSS 约 316 MB（SwiftShader 软件光栅化，
真机硬件路径会低很多）。真机内存增量待 A9 结束后复核。

### 6.7 模型/渲染快照（真机 `__probe.snapshot()`）

```
gl: WebGL 2.0 (OpenGL ES 3.0 Chromium), MAX_TEXTURE_SIZE=8192
canvas: 1199x2477 (dpr 3.25), renderer 1199x2477
model: x=184.5 y=762 scale=0.087 pivot=(2000,6000)
internalModel: 4000x6000, textures=1, drawables=223
bounds: (11.07, 241.71) 346.86x520.29   ← 在 369x762 视口内
extract: opaqueSamples=239225, bbox=(0,11)-(1120,1690)
```

`bounds` 落在视口内 + `extract` 有大量不透明像素 + 屏幕全黑，就是 §5 那条结论的直接证据。

---

## 7. 已知限制

1. **模拟器性能不代表真机**：SwiftShader 下 14-15 fps，贴图上传慢；真机 67-98 fps。
   `moodFrames=180` 的衰减在模拟器上会拖到约 12 s。
2. **模拟器 WebView 版本旧**（101）：`async function` / `PointerEvent` / `ResizeObserver` 都支持，
   实测可用；更老的镜像（API 21-24 自带 WebView 37-44）会整页语法错误，需先升级 WebView。
3. **渲染进程崩溃后可能白屏一次**：排查过程中模拟器 WebView 渲染进程崩溃过一次
   （`Render process (…)'s crash wasn't handled…`），同一进程内后续 WebView 页面不渲染。
   `force-stop` 重开即恢复；正式代码里没有对此做自动恢复（如果要，监听
   `onRenderProcessGone` 后重建 WebView 即可）。
4. **切卡（`reloadModel`）已实现接口但本阶段没有角色卡资产**，只做了「回内置模型」路径与
   `reloadModel` 的返回值回调；没有多卡实测。
5. **页面是 `assets/live2d/index.html` 而不是 `assets/web/index.html`**（为了探针 + CSS 修复），
   两者引用同一套 `assets/web/` 资产。如果别的模块直接加载 `assets/web/index.html`，
   **会重新踩到 §5 的黑屏**，需要把 `#stage{position:fixed}` 那条 CSS 也带过去。
6. 只做竖屏取景验证；横屏/分屏未测（资产的 `layout()` 有 1.5 s 轮询兜底，理论上可用）。
7. 真机的「二次加载耗时」与「内存增量」在 A9 占用真机期间未测，待补。
8. 正式 App 接入时建议删掉 `AndroidManifest.xml` 里的 `Live2DTestActivity`（exported=true 的测试入口）。

---

## 8. 复现命令

```powershell
# 构建（沿用 A1 的脚本，资产自动 stage）
powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts\build-apk.ps1

# 装包（真机 53abbb42 / 模拟器 emulator-5554）
adb -s emulator-5554 install -r -d app\build\outputs\apk\debug\app-debug.apk

# 自测页（scenario: mouth / lip / mood / say / diag / reload / shot / all / dom / snap / capture / webglprobe / canvasbg）
adb -s emulator-5554 shell am start -n com.livetts.android/.live2d.Live2DTestActivity --es scenario all

# 看日志（结果也会写进应用私有目录，logcat 被清也能取回）
adb -s emulator-5554 logcat -s LivettsLive2D
adb -s emulator-5554 exec-out run-as com.livetts.android cat files/live2d-test.log

# 点击 / 长按（先跑 scenario shot 把面板藏起来）
adb -s emulator-5554 shell input tap 540 1100
adb -s emulator-5554 shell input tap 540 1950
adb -s emulator-5554 shell input swipe 540 1100 540 1100 700
```
