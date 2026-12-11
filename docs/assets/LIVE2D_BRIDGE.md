# LIVE2D_BRIDGE —— Live2D 层复用规格（Android 版）

> 权威来源：渲染层 `<assets-dir>\entry\src\main\resources\rawfile\web\app.js`（686 行）
> + 宿主侧 `<assets-dir>\entry\src\main\ets\pages\Index.ets`（2383 行）+ `services\Live2DLoader.ets`（204 行）
> + 资产 `<assets-dir>\web\`（16.6 MB）。
>
> **先看 §1：`<assets-dir>\web\app.js` 是旧版，不能直接拿来用。**

---

## 1. 资产清点与「哪份 app.js 才是权威」

### 1.1 实测两组 web 目录的差异

| 文件 | `<assets-dir>\web\` | `rawfile\web\` | 内容是否相同 |
|---|---|---|---|
| `app.js` | **10,785 B / 324 行** | **27,150 B / 686 行** | **不同（web 是旧版）** |
| `style.css` | 1,091 B | 1,238 B | **不同（web 缺双语气泡样式）** |
| `index.html` | 670 B | 670 B | 相同（sha256 一致） |
| `model_data.js` | 10,565,841 B | 10,565,841 B | 相同 |
| `lib/pixi.min.js` | 456,133 B | 456,133 B | 相同 |
| `lib/cubism4.min.js` | 119,922 B | 119,922 B | 相同 |
| `lib/live2dcubismcore.min.js` | 207,155 B | 207,155 B | 相同 |
| `live2d/hk416/**`（moc3 / model3 / physics3 / xklive / cc_*.cfg / texture_00.png / motions×11） | 18 个文件 | 同 18 个 | **逐个 sha256 相同** |

`<assets-dir>\web\app.js`（324 行）**缺少**这些能力（对照 `rawfile` 版）：

- `window.vits.reloadModel(dataUrl, hint)`（切卡换模型）
- `window.vits.sayBi / sayAccum`（双语气泡 / 流式累积气泡）
- `window.vits.setMouth / setMood / playMotion`（口型 / 表情 / 动作组）
- `modelGen` 代次保护、`loadModelInto` 统一入口
- 长按（`LONG_PRESS_MS = 450`）与 `onLongPress` 上报
- `viewHint` 取景（`bust` / `full`）与 `BUST_CROP_*` 参数
- `hitTest` 失败时的包围盒兜底

### 1.2 结论（Android 侧取文件规则）

```
assets/web/index.html         ← 任一份（相同）
assets/web/lib/*.js           ← <assets-dir>\web\lib\（相同）
assets/web/live2d/hk416/**    ← <assets-dir>\web\live2d\hk416\（相同）
assets/web/model_data.js      ← 任一份（相同，10.5 MB，可裁见 §5.3）
assets/web/app.js             ← 必须用 rawfile\web\app.js（686 行）
assets/web/style.css          ← 必须用 rawfile\web\style.css（含 .bubble-main/.bubble-sub）
```

**这是整份文档最容易踩的一颗雷**：`ASSET_MAP.md` 说「原样放进 Android `assets/web/`」
并「以 `rawfile/web/app.js` 为准」——两句话自相矛盾。照第一句做，WebView 里会跑 324 行旧版，
表现为「切卡不生效、口型/表情接口不存在、长按无反应」。

---

## 2. 页面结构与初始化顺序（照抄这个顺序）

`index.html`（原文）的脚本加载顺序是**硬顺序**：

```html
<script src="./lib/live2dcubismcore.min.js"></script>   <!-- 1. Cubism Core（先） -->
<script src="./lib/pixi.min.js"></script>               <!-- 2. PIXI（依赖 Core） -->
<script src="./lib/cubism4.min.js"></script>            <!-- 3. PIXI 的 Live2D 集成 -->
...
<canvas id="stage"></canvas>
<div id="bubble" class="bubble hidden"><span id="bubble-text"></span></div>
<div id="loading" class="loading">加载模型中…</div>
<script src="./model_data.js"></script>                 <!-- 4. 内置模型 data URL -->
<script src="./app.js"></script>                        <!-- 5. 渲染 + 桥 -->
```

`app.js` 内部的启动顺序（`boot()`，`app.js:510-586`）：

```
① 检查 window.PIXI / PIXI.live2d  → 失败 host('onError','pixi-missing')
② 检查 WebGL（hasWebGL）          → 失败 host('onError','no-webgl')
③ new PIXI.Application({ view:#stage, backgroundAlpha:0, antialias:true,
                          autoDensity:true, resolution:devicePixelRatio||2, autoStart:true })
④ app.view.style.touchAction = 'none'
⑤ installGestures(app.view)        ← ★ 必须在这里（见 §6.2）
⑥ patchUrlResolve()                ← 让 PIXI 能解析 data: URL
⑦ uri = modelUri()                 ← LIVE2D_MODEL_URL_OVERRIDE || LIVE2D_MODEL_URL
   uri 为空 → loading 清空、直接返回（不报错，等宿主注入）
⑧ loadModelInto(uri, onLoaded)     ← 唯一的加载入口
   onLoaded: layout() → motion('Idle') → 挂 resize/orientationchange/visualViewport/
             ResizeObserver/setInterval(layout,1500) → loading 隐藏 → host('onReady')
```

第 ⑧ 步里那句 `setInterval(layout, 1500)` 的注释原文是
「ArkWeb 里 resize 事件偶发不触发，兜底轮询」——**Android WebView 同样有这个问题**
（软键盘、分屏、`visualViewport` 在某些 ROM 上不触发），建议保留。

---

## 3. JS → 原生：`vitsHost` 接口（**只有 4 个方法**）

注入点（`Index.ets:2035-2040`）：

```
javaScriptProxy({
  object: this.host,                       // VitsHost 实例（Index.ets:70）
  name: 'vitsHost',
  methodList: ['onReady', 'onTap', 'onLongPress', 'onError'],
})
```

| 方法 | 参数 | 返回值 | 触发时机（JS 侧） | 宿主侧语义（`Index.ets`） |
|---|---|---|---|---|
| `onReady()` | 无 | 无 | 模型加载成功、loading 已隐藏（`app.js:582`） | 标记 Web 就绪 → `onWebReady` 回调 → 补做 pending 的外观切换（`:138-143`） |
| `onError(code)` | `string` | 无 | `pixi-missing` / `no-webgl` / `model-missing` / `reload-fail: <msg>`（`app.js:513,518,549,328`） | 显示「渲染出错: code」并落 `diag.log`；**`reload-ok` 这一码要忽略**（`:145-160`） |
| `onTap(zone)` | `'head' \| 'body'` | 无 | 轻点命中角色后（`app.js:486`），已先播 `TapHead`/`TapBody` 动作 | 播一句台词库（不走 LLM）（`:163-165`） |
| `onLongPress(zone)` | `'head' \| 'body'` | 无 | 长按 450 ms 且未拖动（`app.js:507`），已先播动作 + 显示「嗯…？」 | 走 LLM 临场反应（`:168-170`） |

### 3.1 三个必须知道的桥接细节

1. **`onModelEvent` 不存在**。`app.js` 文件头注释（`:5`）写着
   `网页 → ArkTS：vitsHost.onReady() / onTap(zone) / onModelEvent(name)`，
   但 **`onModelEvent` 全文件从未被调用**，`methodList` 里也没有它。
   以 `methodList` + 实际调用点为准：**4 个方法**。
2. **`vitsHost` 缺席时静默忽略**：所有上报都过一层 `host(name, ...)`
   （`app.js:65-72`），内部 `if (window.vitsHost && typeof … === 'function')` 再 `try/catch`。
   所以 Android 侧没注入成功时**不会报错，只会「点了没反应」**——
   这正是最需要日志的地方（原实现把 `diag.log` 写成强依赖，`:110-123`）。
3. **参数只有字符串**：`zone` 是 `'head'`/`'body'`，别传对象。Android 的
   `@JavascriptInterface` 方法签名要用 `String`，返回 `void`。

---

## 4. 原生 → JS：`window.vits` 接口（10 个入口 + 3 个全局量）

### 4.1 `window.vits.*`（`app.js:634-675`）

| 方法 | 参数 | 宿主调用点 | 行为 |
|---|---|---|---|
| `motion(name)` | 组名 | 无实际调用（宿主用 `playMotion`） | `model.motion(name)`，只播第一段 |
| `say(text)` | 文本 | 旧路径 | 气泡只显示一行，4.2 s 后隐藏 |
| `sayBi(zh, ja)` | 两个字符串 | `Index.ets:813-822` `bubbleBi()` | 主行 `zh`、副行 `ja`。`zh` 空 → 主行显示 `ja`；`ja` 空 → 不显示副行 |
| `sayAccum(ja)` | 日语 | `Index.ets:802-810` `bubbleAccum()` | 流式逐句**累积**（用全角空格 `　` 连接）；若当前已是双语气泡则直接 return 不覆盖 |
| `reloadModel(dataUrl, hint)` | 模型 URL + `'bust'\|'full'` | `Index.ets:1881-1882`（切卡）、`:1854-1858`（回内置） | 换模型，见 §6.3 |
| `setMouth(v)` | `0..1` | `Index.ets:636`（40 ms 一次）、`:649`（收尾归 0） | 只写变量，**是否生效见 §6.7** |
| `setMood(name)` | `angry\|shy\|happy\|sad\|neutral` | `Index.ets:622` | 设置参数组，180 帧后自动清空（约 3 s） |
| `playMotion(group, index)` | 组名 + 序号 | 无实际调用 | `model.motion(group, index)` |
| `setScale(n)` | `0.4..4.0`（会被 clamp） | 无实际调用 | 直接改 `view.scale` 并 `applyTransform()` |
| `reset()` | 无 | 无实际调用 | `view.scale=1, offX=0, offY=0` 并重绘 |

所有方法都做了 `if (!model) return;` 与 `try/catch`，**模型未加载时调用不会抛错**。

### 4.2 三个 JS 全局量

| 全局量 | 类型 | 谁写 | 语义 |
|---|---|---|---|
| `window.LIVE2D_MODEL_URL` | `data:application/json;base64,…` | `model_data.js`（打包内置值）；`Live2DLoader.inject()` 也可写（`:195-203`） | 内置/当前模型入口 |
| `window.LIVE2D_MODEL_URL_OVERRIDE` | 同上 | `reloadModel()` 写（`:289`）；切回内置时宿主置 `null`（`Index.ets:1855`） | 运行时覆盖，优先级高于上面那个 |
| `window.LIVE2D_VIEW_HINT` | `'bust'\|'full'` | `setViewHint()`（`app.js:53-56`）；启动时归一（`:63`） | 取景提示，`normalizeHint()` 只认 `full`，其余一律 `bust`（`:49-51`） |

**`modelUri()` 的降级顺序**（`app.js:228-239`）：
`OVERRIDE || MODEL_URL`，两者都空 → 返回**空串**（不是抛错），`boot()` 会清空 loading 后静默返回。
早期版本这里 `throw`，导致「没有内置模型 = 启动崩溃」，注释明确记着这个坑（`:235`）。

---

## 5. 模型如何进 WebView（两种模式）

### 5.1 模式 A：照抄 HarmonyOS 的 data URL 内联（1:1 移植）

`Live2DLoader.buildModelUrl()`（`Live2DLoader.ets:63-144`）做的事：

1. 读 `<modelDir>/<entry>`（`hk416.model3.json`）；
2. 解析 `FileReferences`，对下列字段做**就地替换成 data URL**：
   - 单文件：`Moc` / `Physics` / `Pose` / `UserData` / `DisplayInfo`（`:84-91`）
   - `Textures`（数组，`:94-102`）
   - `Expressions[].File`（`:105-114`）
   - `Motions.<group>[].File` 与 `Motions.<group>[].Sound`（`:117-138`）
   - 引用解析的基目录 = **入口 json 所在目录**（`:75-76`），不是卡根目录
3. `JSON.stringify` 整份 → base64 → `data:application/json;base64,…`（`:141-143`）
4. 宿主用 `runJavaScript` 注入：`window.vits.reloadModel("<dataUrl>", "<hint>")`

实测数据：切卡时该字符串长度 **12,733,141 字符**（≈12.1 MB，见 `KNOWLEDGE.md:612`）。
HK416 那套（单 4096 贴图 5.38 MB）也是同量级。

**取舍**：

- 优点：零网络、零 file 权限、`file://` 页面也能跑；与现有实现逐字节一致。
- 缺点：每次切卡要把 12 MB 字符串**跨桥传一次**（ArkWeb 上实测可注入，但代价是
  一次 CPU 峰值 + 字符串驻留内存）；Android 的 `evaluateJavascript` 对超大脚本
  没有硬上限，但会明显卡住 renderer；且拼接时**必须转义**（原实现只转义 `\` 和 `"`，
  `Index.ets:1875`、`:806`、`:817`）。
- 另一颗雷：`PIXI.utils.url.resolve` 必须被 patch（`app.js:213-226`），否则 PIXI 会把
  「内层 data URL」当相对路径重新解析，贴图 404。这个 patch 已在 `boot()` 里（`:541`）。

### 5.2 模式 B（**Android 推荐**）：同源静态资源 + 相对路径

把 `assets/web/` 用 `WebViewAssetLoader` 挂在固定域名下（例：
`https://appassets.androidplatform.net/assets/web/index.html`），
再用 `WebViewClient.shouldInterceptRequest` 把 `/cards/<id>/…` 映射到
`filesDir/cards/<id>/…`。这样：

- 页面与模型**同源**（都是 `https://appassets.androidplatform.net`），
  贴图/moc3 的相对路径请求不会被 file 权限拦截，也不需要 12 MB 字符串；
- 切卡只传**路径**，`reloadModel(url, hint)` **不需要改 JS**——
  `PIXI.live2d.Live2DModel.from(url)` 接受任意 URL 字符串（`app.js:267`）；
- 仍需 `patchUrlResolve()`：它把 `data:|blob:|https?:|file:|content:` 视为绝对、
  其余走 `new URL(p, b)`（`:215-223`），https 相对路径正好落在这条分支。

代价：要写一个 `shouldInterceptRequest`（约 30 行）并做**路径穿越校验**
（只允许 `filesDir/cards/` 前缀、拒绝 `..`）。

### 5.3 关于 10.5 MB 的 `model_data.js`

实测它整份就是一行：`window.LIVE2D_MODEL_URL = "data:application/json;base64,…"`。
它把 HK416 整套模型（moc3 + 贴图 + motion3）内联成「data URL 套 data URL」。

- 若走模式 B 且不内置角色模型（`KNOWLEDGE.md` 记录「上架版不再内置任何角色模型」），
  **可以直接不放 `model_data.js`**：`modelUri()` 返回空串 → `boot()` 静默返回等宿主注入。
  需要同步去掉 `index.html` 里那行 `<script src="./model_data.js">`，否则首屏白等一次 10 MB 解析。
- 若要保留（首屏即出角色），注意它和 `live2d/hk416/` 目录是**重复的两份资产**。

---

## 6. 六个已修过的坑（每条都给代码位置与「为什么」）

### 6.1 `modelGen` 生成计数 —— 防两次 `addChild` 叠加

**现象**：切卡后 HK416 与星野爱**同时出现在屏幕上**（`KNOWLEDGE.md:616`）。

**根因**：模型加载是异步的，入口有两个（首次开机 / 切卡）。先发起的可能**后完成**，
先 `addChild` 一次，新模型再 `addChild` 一次。

**实现**（`app.js:248-285`）：

```js
var modelGen = 0;                               // :258
function loadModelInto(url, onLoaded) {
  var myGen = ++modelGen;                       // :266 领代次
  return PIXI.live2d.Live2DModel.from(url, { autoInteract: false }).then(function (m) {
    if (myGen !== modelGen) {                   // :268 过期 → 丢弃，不碰舞台
      try { m.destroy({ children: true }); } catch (e) {}
      return null;                              // :271
    }
    if (model && model !== m) { removeChild(model); destroy(model); }   // :274-277
    model = m; app.stage.addChild(model);       // :278-279
    if (onLoaded) onLoaded(m);
    return m;
  });
}
```

**两条硬约束**：
1. **唯一的加载入口**：首次开机与切卡都必须走 `loadModelInto`，别处不许再调
   `Live2DModel.from`（`KNOWLEDGE.md:631`）。
2. `reloadModel` 里 `loadModelInto(..., null).then(m => { if (m === null) return true; … })`
   —— 过期加载**不能**再动舞台与取景（`app.js:308-311`）。

### 6.2 `installGestures` 必须放在 PIXI 初始化里（**不能**放模型加载回调）

**现象**：首次加载若被切卡抢占（`myGen !== modelGen`），`onLoaded` 不执行 →
**手势从未装上 → 轻点/长按全部失效**，看起来像「App 卡死」（`KNOWLEDGE.md:635`）。

**实现**：`app.js:535-539`，在 `new PIXI.Application(...)` 之后、`patchUrlResolve()` 之前：

```js
// ★ 手势必须在这里装，不能放模型加载回调里：
// 模型加载有代次保护，首次加载可能因为切卡抢占而被丢弃
// （myGen !== modelGen），那时 onLoaded 不执行 → 手势从未装上 → 点击/长按全部失效。
// 手势只依赖 canvas（app.view），和模型无关，放这里本就更合理。
installGestures(app.view);
```

旧版位置在 `web/app.js:287`（模型 `.then` 里）——这就是新版被改掉的那一行。

### 6.3 切模必须重置 `view.scale / offX / offY`

**现象**：从全身立绘卡（`hint=full`）切到半身像卡（`hint=bust`）后**脑袋爆表**（`KNOWLEDGE.md:640`）。

**根因**：`computeBase()` 只算模型自身基准（`app.js:124-155`），
`applyTransform()` 会再乘用户手势累积的 `view.scale`（`:157-163`）。
`full` 的 `base.scale` 小、用户可能捏合放大过；切到 `bust` 时 `base.scale` 本就大，
再乘那个放大倍数 → 爆炸。

**实现**：`reloadModel` 里、`loadModelInto` **之前**（`app.js:298-300`）：

```js
view.scale = 1; view.offX = 0; view.offY = 0;
```

**配套的第 4 个坑**：切模成功后**不能调 `layout()`**——它有「视口没变就 `return`」的早退
（`:173-187`），换模型时视口通常没变 → 直接跳过 `computeBase/applyTransform`
→ 新模型没有位置 → **黑屏**。必须**无条件**调 `computeBase(); applyTransform();`（`:312-316`）。

### 6.4 切模成功时**不能**上报 `host('onError')`

`app.js:319-321` 的注释：成功时只 `console.log('[vits] reload-ok')`；
只有失败才 `host('onError', 'reload-fail: ' + msg)`（`:328`）。
宿主侧还留了一个兼容分支：`onError('reload-ok')` 直接忽略（`Index.ets:145-150`）。

### 6.5 取景的三个常量与两个分支（`viewHint` 的真实语义）

`app.js:39-60` + `:124-155`：

| 常量 | 值 | 含义 |
|---|---|---|
| `FULL_PAD` | `0.92` | `full`：模型占视口比例（四周留边） |
| `FULLBODY_ASPECT` | `1.65` | `canvas 高/宽 >= 此值` → 判定为全身立绘 |
| `BUST_CROP_H` | `0.55` | 全身立绘按半身取景时可见画布高度占比（0.45 头肩特写 / 0.70 偏松） |
| `BUST_CROP_TOP` | `0.02` | 画布顶部距屏幕顶部的间距（占视口高度） |

- `hint = 'full'`：`base.scale = min(vp.h*0.92/ch, vp.w*0.92/cw)`；`base.x = vp.w/2`；
  `base.y = vp.h/2 + ch*base.scale/2`（anchor 在底部，锚点下移半画布做纵向居中）。
- `hint = 'bust'` 且 `ch/cw >= 1.65`（全身立绘）：
  `base.scale = vp.h*(1-0.02)/(0.55*ch)`；`base.y = vp.h*0.02 + ch*base.scale`（下半身裁掉）。
- 否则（半身像，HK416 走这条）：`base.scale = min(vp.h*0.94/ch, vp.w*0.94/cw)`；
  `base.x = vp.w/2`；`base.y = vp.h`。**这三行是改动前的原逻辑，一字未改**（`:151-154`）。

`auto` 的处理：`normalizeHint()` 只认 `'full'`，其余一律 `'bust'`（`:49-51`）
→ **`auto` ≡ `bust`**，「按比例猜」只发生在 `bust` 分支内部。

HK416 卡的实际情况：`hk416.model3.json` 的 canvas 是 **4096×4096 贴图、moc3 410 KB**，
未见其 canvas 尺寸声明（`Meta` 字段缺省）；即 `ch/cw` 由 moc3 内部决定，
移植后**必须真机/模拟器截图确认**它落在「半身像」还是「全身立绘」分支，不要凭猜。

### 6.6 命中判定与分区

- 轻点：`model.hitTest(x, y)`（`app.js:475`）。**该模型的 model3.json 没有 `HitAreas`**
  （实测 `hk416.model3.json` 里只有 `Motions` 与 `Groups`，无 `HitAreas`），
  所以 `hitTest` 可能恒 `null` → 用 `model.getBounds().contains()` 兜底（`:478-482`），
  不在包围盒内就**不触发**。
- 分区：`zoneOf(localY)`，`localY < ch*0.40` → `'head'`，否则 `'body'`（`:196-206`）。
  阈值 **0.40** 是硬编码，别改（改了台词库 pick 的 key 会不匹配观感）。
- 动作组名由分区拼出：`'Tap' + (head ? 'Head' : 'Body')` → `TapHead` / `TapBody`（`:485`、`:505`）。
  **这两个组名必须与卡内 `model3.json` 的 `Motions` 键一致**（HK416 实测：`Idle` / `TapHead` / `TapBody`）。
- **注意 `model3.json` 的 `Groups` 是空的**：HK416 实测
  `{"Target":"Parameter","Name":"LipSync","Ids":[]}` 与 `{"...","EyeBlink","Ids":[]}`。
  含义：Cubism 的「自动口型组」「自动眨眼组」都没有绑定参数 ——
  所以**口型必须由宿主手动驱动 `ParamMouthOpenY`**（正是 §6.7 的做法），
  自动眨眼也不会发生（除非 moc3 里 motion 自带）。移植时不要以为「配了 Groups 就会自己动」。
- 长按阈值 `LONG_PRESS_MS = 450`（`:362`）；拖动判定阈值 **10 px**（`:421`，注释说「从 6px 提到 10px」）。
- 捏合范围 `MIN_SCALE=0.4 ~ MAX_SCALE=4.0`（`:27-28`）。

### 6.7 口型/表情的驱动参数名（Cubism 参数 ID）—— 以及一个**尚未修的 bug**

**参数名**（`app.js:592`、`:607-613`）：

| 用途 | 参数 ID | 值域 |
|---|---|---|
| 口型 | `ParamMouthOpenY` | `0..1`（宿主端 `env[i] * 0.85`，见 `Index.ets:633`） |
| 怒 `angry` | `ParamBrowRAngle -0.6`、`ParamBrowLAngle -0.6`、`ParamBrowRForm -0.5`、`ParamBrowLForm -0.5`、`ParamMouthForm -0.4` | |
| 羞 `shy` | `ParamBrowRAngle 0.5`、`ParamBrowLAngle 0.5`、`ParamBrowRY 0.4`、`ParamBrowLY 0.4`、`ParamMouthForm 0.3`、`ParamEyeLOpen 0.6`、`ParamEyeROpen 0.6` | |
| 喜 `happy` | `ParamBrowRAngle 0.3`、`ParamBrowLAngle 0.3`、`ParamMouthForm 0.8`、`ParamEyeLOpen 0.7`、`ParamEyeROpen 0.7` | |
| 悲 `sad` | `ParamBrowRAngle 0.7`、`ParamBrowLAngle 0.7`、`ParamMouthForm -0.6`、`ParamEyeLOpen 0.5`、`ParamEyeROpen 0.5` | |
| 平静 `neutral` | `{}`（空） | |

写入方式：`model.internalModel.coreModel.setParameterValueById(id, value)`，逐个 `try/catch`
（模型没这个参数就静默跳过）。情绪在 **180 帧后清空**（`:629-631`，≈3 s）。
注释说明：该模型**没有 expressions 文件**，所以只能直接驱动参数。

**口型数据的产生侧**（`Index.ets:656-678` `computeEnvelope`）：

```
hop = max(1, floor(sr * 0.02))                // 每 20 ms 一帧
env[i] = sqrt(mean(pcm[i*hop .. (i+1)*hop]^2)) // RMS
env[*] /= max(env)                             // 峰值归一
播放时：setMouth(env[floor(elapsedMs / 20)] * 0.85)，每 40 ms 推一次（Index.ets:629-638）
播放结束：setMouth(0)（Index.ets:649）
```

**bug（重要，Android 侧必须修）**：`app.js:677-683` 的 ticker 注册**永远不会执行**：

```js
  // 每帧应用口型与表情（挂在 PIXI ticker 上）
  if (app && app.ticker) {          // :678  ← 此刻 app 还没有值
    app.ticker.add(function () { applyMouth(); applyMood(); });
  }

  boot();                           // :685  ← app 在这里面才被创建
```

`app` 是 IIFE 内的 `var`（`:18`），初始 `undefined`；`boot()` 在 `:685` 才被调用，
而 `:678` 在它之前执行 → 条件为假 → `applyMouth` / `applyMood` **从未被调用**。
宿主虽然每 40 ms 调 `setMouth()`，但只是改了 `mouthLevel` 变量（`:654-656`），
**没有写进模型的 `ParamMouthOpenY`**。同理 `setMood` 只改 `moodParams`，不生效。

**修法**（Android 侧，二选一）：

- 最小改动：把 `:677-683` 整块**搬进 `boot()`**，放在 `app = new PIXI.Application(...)`
  之后（例如紧挨 `installGestures(app.view)`）。
- 更稳：改成 `app.ticker.add(...)` 在 `boot()` 内注册，并加 `if (model)` 守卫。

**注意**：这条不是「Android 特有」的问题，HarmonyOS 版同样存在——只是音频正常播放，
口型不动不容易被发现。移植时按「必须修」对待，并在联调清单里加一条
「说一句话时 `ParamMouthOpenY` 有变化」。

---

## 7. Android `WebView` 集成建议

### 7.1 加载方式

```kotlin
webView.loadUrl("file:///android_asset/web/index.html")        // 模式 A
// 或（模式 B）
webView.loadUrl("https://appassets.androidplatform.net/assets/web/index.html")
```

**关键：`addJavascriptInterface` 必须在 `loadUrl` 之前调用**。Android 只在
「文档开始加载」时把已注册的 Java 对象注入到新文档；页面已加载完再 `addJavascriptInterface`
**不会**让当前文档出现该对象（必须 `reload()`）。HarmonyOS 的 `javaScriptProxy` 是声明式的、
随 Web 组件一起生效，所以原实现没有这个时序要求——这是移植时**最容易漏的一处差异**。

### 7.2 桥对象

```kotlin
class VitsHostBridge(
    private val onReadyCb: () -> Unit,
    private val onErrorCb: (String) -> Unit,
    private val onTapCb: (String) -> Unit,
    private val onLongPressCb: (String) -> Unit,
) {
    @JavascriptInterface fun onReady() { main.post { onReadyCb() } }          // 无参数
    @JavascriptInterface fun onError(code: String?) { main.post { onErrorCb(code ?: "") } }
    @JavascriptInterface fun onTap(zone: String?) { main.post { onTapCb(zone ?: "body") } }
    @JavascriptInterface fun onLongPress(zone: String?) { main.post { onLongPressCb(zone ?: "body") } }
}
webView.addJavascriptInterface(VitsHostBridge(...), "vitsHost")   // ← 名字必须是 vitsHost
```

**线程约束**（与原实现不同，必须显式处理）：

- `@JavascriptInterface` 方法在 **WebView 的 JavaBridge 线程**执行，**不是主线程**。
  HarmonyOS 的 `javaScriptProxy` 回调在 UI 线程附近，原实现里 `onTap` 直接
  `this.speak(zone)`、`onReady` 直接改 `@State probeText`——这些在 Android 上
  **必须 `Handler(Looper.getMainLooper())` 转主线程**，否则改 UI 会崩（`CalledFromWrongThreadException`）。
- `@JavascriptInterface` 只能返回 `void` / String / int 等基本类型；别在这里阻塞（不能等 TTS）。

### 7.3 `evaluateJavascript` 调用约定

```kotlin
// 必须主线程；callback 也在主线程
webView.post {
    webView.evaluateJavascript(
        "window.vits && window.vits.setMouth(0.42)", null
    )
}
```

约定（与 HarmonyOS 的 `runJavaScript` 对齐）：

| 项 | 规格 |
|---|---|
| 表达式前缀 | **一律** `window.vits && window.vits.xxx(...)` —— 页面未就绪时静默跳过（原实现全用这个写法，`Index.ets:622,636,649,808,819`） |
| 字符串参数 | 必须转义 `\` → `\\`、`"` → `\"`（原实现 `esc()`，`Index.ets:806,817`）。Android 侧建议直接用 `JSONObject.quote(s)`，比手写 esc 可靠 |
| 回内置模型 | 一次性两条语句：`window.LIVE2D_MODEL_URL_OVERRIDE = null; if (window.vits && window.vits.reloadModel && window.LIVE2D_MODEL_URL) { window.vits.reloadModel(window.LIVE2D_MODEL_URL); }`（`Index.ets:1854-1858`） |
| 换卡 | `window.vits && window.vits.reloadModel("<url>", "<hint>")`，且**必须 await 结果**——原实现注释：「注入失败时 `runJavaScript` 只会 reject，不等就完全不知道」（`Index.ets:1880`） |
| 返回类型 | 只有 `reloadModel` 有返回值（`true/false`），其余都 `undefined`。若需要成功信号，用 `evaluateJavascript(..., callback)` 拿 `"true"`/`"false"` 字符串 |

**背压问题**（原实现的已知隐患，`KNOWLEDGE.md:654`）：口型是 `setInterval(40ms)` 无背压地
`evaluateJavascript`。Android 上 `evaluateJavascript` 走跨进程到 renderer，
塞满会拖慢主线程与帧率。建议改成 **Web 侧自驱**：一次性把包络数组推给 JS
（`window.vits.setEnvelope([...], 20)`），由 `requestAnimationFrame` 自己按时序写参数，
彻底去掉 25 次/秒的桥调用。

### 7.4 需要打开的 WebView 设置

```kotlin
webView.settings.apply {
    javaScriptEnabled = true                 // 必须
    domStorageEnabled = true                 // 对齐 HarmonyOS 的 domStorageAccess(true)
    allowFileAccess = true                   // API 30+ 默认 false！file:// 页面必须显式打开
    allowContentAccess = true
    // 模式 A + file://：贴图/moc3 走 XHR 时需要下面两条（同源放宽）
    allowFileAccessFromFileURLs = true
    allowUniversalAccessFromFileURLs = true
    mediaPlaybackRequiresUserGesture = false // motion 的 Sound 才不会被拦
    useWideViewPort = false
    loadWithOverviewMode = false
    setSupportZoom(false)
    builtInZoomControls = false
    displayZoomControls = false
    cacheMode = WebSettings.LOAD_NO_CACHE
}
webView.isHorizontalScrollBarEnabled = false
webView.isVerticalScrollBarEnabled = false
if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)  // chrome://inspect
```

Manifest 侧：`android:hardwareAccelerated="true"`（Application 级，默认 true，别关）。
WebGL 不可用时 `app.js` 会自己上报 `onError('no-webgl')`（`:516-520`）——
这条上报是**唯一**能区分「黑屏」与「渲染失败」的信号，务必打日志。

### 7.5 `loadUrl` 完成回调与「Web 就绪」判定

**不要用 `onPageFinished` 当作「渲染就绪」**。原实现的结论直接可搬
（`Index.ets:133-135` 的注释）：

> WebviewController 只有在 Web 组件实例化并注入后可用，而 boot 时它还没好 ——
> 实测 `onPageEnd` 也靠不住，但 **Web 侧主动回调 `onReady()` 是确定会到的**。

Android 对应做法：**以 `vitsHost.onReady()` 为准**，`onPageFinished` 只用来补做
「pending 的外观切换」重试（原实现把两者互为兜底，`Index.ets:2043-2050`）。
另外建议加一个**超时兜底**：`loadUrl` 后 N 秒（例如 20 s）仍没收到 `onReady`
就记日志 + 显示「Web 未就绪」，别让界面无限停在 loading。

### 7.6 模拟器（x86_64）上的额外注意点

A1 以**模拟器 x86_64** 作为主验证路径，下列差异必须在实现时写进注释：

| 风险 | 具体表现 | 对策 |
|---|---|---|
| **WebView 版本旧** | `app.js` 用了 `async function`（`:510`，ES2017 / Chromium **55+**）、`PointerEvent`（`:370`，同样 55+）、`Map`（`:346`）、`Object.defineProperty`（`:217`）。系统镜像过旧（API 21-24 的 WebView 37-44）会**整份脚本语法错误 → 白屏**，而且 `window.vits` 不存在，宿主所有注入静默失效 | 用 **API 30+（最好 33+）的 x86_64 镜像**并在 SDK Manager 里更新 "Android System WebView"；或把 `async function boot()` 改成 `function boot(){ return Promise.resolve().then(...) }` 消除唯一的高版本语法 |
| **软件 GL / WebGL 可能不可用** | 模拟器默认 `-gpu auto`，部分宿主回落到 SwiftShader；若启动参数带 `-gpu off` 则完全无 WebGL | 启动参数用 `-gpu host` 或 `-gpu swiftshader_indirect`；先用 `webView.evaluateJavascript("(!!document.createElement('canvas').getContext('webgl'))")` 自检 |
| **`addJavascriptInterface` 时序更严格** | 模拟器上 WebView 初始化慢，`onPageFinished` 早于 renderer 就绪的情况更常见；若在 `onPageFinished` 里才 `addJavascriptInterface`，`onReady` 永远不来 | 严格在 `loadUrl` 之前注入；如需重注入，先 `webView.reload()` |
| **`evaluateJavascript` 丢调用** | 页面还没 `DOMContentLoaded` 时调用会被丢弃（不报错） | 所有注入都以 `vitsHost.onReady()` 为门（原实现也是这么做的）；在此之前把动作挂 pending |
| **性能不代表真机** | x86_64 + 软件 GL 下 4096×4096 贴图 + pixi 可能只有 10-20 fps，容易被误判为「移植失败」 | 先在模拟器验「能显示 / 能换卡 / 桥通」，帧率基线留到真机测；必要时降 `resolution`（`app.js:530` 的 `devicePixelRatio\|\|2`） |
| **`pointer` 事件与触摸** | 模拟器鼠标是 `pointerType === 'mouse'`，`pointerdown/up` 正常；但多点捏合在模拟器上难操作 | 捏合路径用桌面 `wheel` 兜底（`app.js:457-461`）或直接在 devtools 里调 `vits.setScale()` |
| **路径大小写敏感** | Windows 侧资产名 `hk416.4096/texture_00.png`，APK 内是区分大小写的 zip 条目 | 打包前用脚本核对 `model3.json` 里每个 `File` 都在 `assets/web/` 下真实存在（大小写一致） |

---

## 8. 移植检查清单（可以逐条打勾）

1. `assets/web/app.js` 是 **686 行版**（不是 324 行版）；`style.css` 含 `.bubble-main/.bubble-sub`。
2. `index.html` 的 5 个 `<script>` 顺序未变（core → pixi → cubism4 → model_data → app）。
3. `addJavascriptInterface(bridge, "vitsHost")` 在 `loadUrl` **之前**；桥方法名与 4 个完全一致。
4. 桥回调**转主线程**后再改 UI。
5. `allowFileAccess = true`（API 30+ 必须显式开）；调试期开 `setWebContentsDebuggingEnabled`。
6. 以 `onReady()` 作为「Web 就绪」唯一信号，`onPageFinished` 只作补切兜底 + 超时告警。
7. `installGestures` 在 PIXI 初始化之后（`app.js:539`）。
8. `loadModelInto` 是唯一加载入口；`modelGen` 逻辑未改。
9. `reloadModel` 里三件事的顺序：`setViewHint` → **重置 view** → `loadModelInto` → 无条件
   `computeBase(); applyTransform();`（**不许**调 `layout()`）。
10. 切回内置外观时清 `LIVE2D_MODEL_URL_OVERRIDE = null` 再 `reloadModel(LIVE2D_MODEL_URL)`。
11. **修掉 ticker 那个 bug**（`app.js:677-683` 搬进 `boot()`），并在联调时确认
    `ParamMouthOpenY` 真的在动。
12. 口型推送改成 Web 侧自驱（可选但强烈建议），去掉 25 次/秒的桥调用。
13. 模拟器先用 API 30+ x86_64 镜像，验证 `WebGL` 自检通过再排查其他问题。

---

## 9. 文档与代码不一致（本节范围内的）

| # | 文档/注释说 | 代码是 | 影响 |
|---|---|---|---|
| 1 | `app.js` 文件头注释：`网页 → ArkTS：vitsHost.onReady() / onTap(zone) / onModelEvent(name)` | `onModelEvent` **不存在**；实际 4 个方法 `onReady/onTap/onLongPress/onError`（`Index.ets:2038`） | 照注释在 Android 桥里加 `onModelEvent` 是白写；漏 `onLongPress` 则长按失效 |
| 2 | `ASSET_MAP.md` §3：「原样放进 Android `assets/web/`」 | `<assets-dir>\web\app.js` 是 **324 行旧版**；权威是 `rawfile\web\app.js`（686 行） | 直接拷贝 → 切卡/口型/双语气泡全失效（§1） |
| 3 | `app.js:590` 注释「用 beforeModelUpdate 钩子，保证在物理/动作计算之后覆盖」 | 实际用的是 `app.ticker.add(...)`，**且这段永远不执行**（§6.7） | 口型不动；注释描述的机制也不存在 |
| 4 | `KNOWLEDGE.md:612`「ArkWeb 加载沙箱文件：`file://` 和 `resource://rawfile` 都不行，必须 data URL」 | 这是 **ArkWeb 的限制**，Android WebView **不成立**：`file:///android_asset/` 是标准用法 | 无脑照搬会多扛一次 12 MB 字符串（模式 A 可跑，但不是唯一解） |
| 5 | `LCARD_FORMAT.md:364`「`app.js` 的 `reloadModel(dataUrl, hint)` 已支持第二参数，ArkTS 侧还没有调用方传它」 | ArkTS **已经传了**（`Index.ets:1881-1882`，hint 来自 `card.viewHint`） | 以为没接的人会重复接一遍 |
| 6 | `ARCH.md` ADR-001 说「JS 桥必须与 HarmonyOS 版协议一致（`rawfile/web/app.js` 为权威）」 | 正确 | 无（本文与它一致，只是把「哪份文件」写细了） |
