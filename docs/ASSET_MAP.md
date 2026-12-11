# 资产清单与复用映射（ASSET_MAP）

> 全部数据来自 2026-12-11 对 `<assets-dir>` 的实测清点（`Get-ChildItem` + zip 内条目读取）。
> 原则：**GB 级资产不复制**，Android 工程用 Gradle `sourceSets` 直接指向源目录。

---

## 0. 勘误（A3 子项目实测后修正，**以此为准**）

初版本文档有 3 处会导致做错，已被 A3 实测推翻：

| 项 | 初版写的 | **实际** |
|---|---|---|
| **Live2D 前端权威源码** | 「`<assets-dir>\web` 原样放进 assets」| ❌ **`web\app.js` 是 324 行旧版**（没有 `reloadModel/modelGen/setMouth/setMood/sayBi`）。权威是 **`<assets-dir>\entry\src\main\resources\rawfile\web\`**（`app.js` **686 行**）。两个目录里的 `model_data.js` / `lib/**` / `live2d/hk416/**` / `index.html` 逐字节相同，**只有 `app.js`（和 `style.css`）不同** → Android 应**整目录取 `rawfile\web`** |
| **卡内语音管线** | 「`encp`/`dp` 可选，缺省走另一路径」| ❌ 卡内是 **`text2dur.ms` + `mel2wav.ms` 两段式**；`vits\onnx\hk416\`（encp+dp+mel2wav）是**另一套三段管线**，张量名/输入个数都不同。**与卡内模型对应的 ONNX 在 `vits\onnx\v2\`** |
| **卡片协议版本** | 暗示 v2 语义 | ❌ 本次选定的 `hk416_full.lcard` 是 **v1**（`contents.live2d` + `contents.vits`，27 个条目）|

**另有一条沿用鸿蒙版的已知缺陷，Android 必须修掉**：
`app.js:677-683` 的 `if (app && app.ticker) { app.ticker.add(...) }` 写在 `boot()`（L685）**之前**，
此时 `app` 尚未创建 → 整块被跳过 → `applyMouth()` / `applyMood()` **从未执行** →
**口型与表情驱动实际从未生效**（鸿蒙版同样如此，用户看到的嘴型是模型自带待机动画）。
Android 移植时必须在 `boot()` 内、`app` 创建之后注册 ticker。

**A2 实测后的两条数据修正**（比初版更硬）：

| 项 | 初版写的 | **实测** |
|---|---|---|
| 精度 | 「m2w 用 fp16 / t2d 用 fp32」| ❌ **全部是 fp32**。`M2W_PRECISION='preferred_fp16'` 是 MindSpore Lite 的**运行时**开关，不是文件属性。8 个 ONNX 资产的 initializer 里 float16 个数**全为 0**。按 fp16 准备输入会直接 `Unexpected input data type` 报错 |
| `text2dur` 位置 | 列了 `vits\onnx\hk416\hk416.text2dur.onnx` | ❌ **该文件不存在**；两段式的 `text2dur` 只在 **`vits\onnx\v2\`** |

**A2 的管线选型结论（已用导出方参考张量逐位验证，`max_abs_err = 0.0`）**：
选 **A 组（两段式 `v2\text2dur` + `v2\mel2wav`）**。B 组（`encp+dp+mel2wav`）输出与 A 组**逐位相同**，
没有质量优势，且 B 组含 `NonZero/ScatterND/GatherND/CumSum`（MSLite 上会死循环的那批算子）;
另 B 组在卡协议里**没有声明位置**（`meta.json` 只有 `model_text2dur` / `model_mel2wav`）。


---


## 1. 人格模型（GGUF，llama.cpp 直接可用，零改动）

| 文件 | 大小 | 用途 |
|---|---|---|
| `<assets-dir>\models\persona\qwen3.5-4b-ud-q3kxl.gguf` | 2,324 MB（2,436,420,768 B）| **默认**，已验收 |
| `<assets-dir>\models\persona\qwen3-4b-q4km.gguf` | 2,382 MB | 保底（语气套路化但格式最稳）|
| `<assets-dir>\models\persona\qwen3.5-2b-q4km.gguf` | 1,222 MB | 仅作对照/低配 |

**已淘汰，不复用**：`gemma4-e2b-q3km`、`qwen3-1.7b-q4km`、`qwen3.5-2b-q4_0`、`gemma4-e2b-mtp`。

> GGUF 是跨平台的，`llama.cpp` 在 Android 上读同一个文件。**参数沿用**：`n_threads=4`、repack 关、`n_batch=128`、`n_ubatch=256`。

## 2. 语音模型（两套并存，Android 用 ONNX）

### 2.1 ONNX（**Android 首选**，ONNX Runtime 直接跑）

⚠️ **两套 ONNX 是不同管线，不要混用**（A3 实测）：

**① 两段式 `text2dur + mel2wav`** ← **与卡内 `.ms` 对应，本项用它**
（`vits\onnx\v2\hk416.text2dur.onnx` 26.9 MB、`hk416.mel2wav.onnx` 88.4 MB）

**② 三段式 `encp + dp + mel2wav`** ← 另一套管线，张量名与输入个数都不同
（`vits\onnx\hk416\hk416.encp.onnx` 24.5 MB、`hk416.dp.onnx` 2.6 MB、`hk416.mel2wav.onnx` 88.4 MB）

选哪套**由卡内 `meta.json` 的 `model_text2dur` / `model_mel2wav`（或 `encp`/`dp`）字段决定**，
不能只看「有没有 mel2wav.onnx」。具体以 A2 实测 IO 规格为准（`docs\tts\ONNX_IO.md`）。

### 2.2 MindSpore `.ms`（**Android 不用**）

`vits\ms\*`、`vits\ms_v2\*`、`vits\ms_mobile\*`、以及各卡内的 `vits/*.ms` —— 保留不动，仅作对照。

### 2.3 前端数据（G2P，必需）

来自角色卡内 `vits/tts/`：
- `accent_dict.json`
- `kana_phoneme.json`

`meta.json` 里的 `g2p.type` 决定前端实现（当前为 `ja-kana-dict` 系）。

## 3. Live2D（WebView 复用，几乎零改动）

**权威源码目录是 `<assets-dir>\entry\src\main\resources\rawfile\web\`（686 行 app.js）**，
不是项目根的 `web\`（那里面 app.js 是 324 行旧版）。两组资源里除 `app.js` / `style.css` 外逐字节相同。

`rawfile\web\`（约 16.6 MB）是完整的浏览器端渲染层：

| 文件 | 大小 | 说明 |
|---|---|---|
| `model_data.js` | 10.08 MB | 模型数据（base64 内嵌，A3 已确认）|
| `lib\pixi.min.js` | 0.44 MB | 渲染引擎 |
| `lib\live2dcubismcore.min.js` | 0.20 MB | Cubism Core |
| `lib\cubism4.min.js` | 0.11 MB | Cubism 4 适配 |
| `live2d\hk416\...` | ~5.7 MB | moc3 + 4096 贴图 + motion3/physics3 |
| `app.js` | 27,150 B | **686 行，JS 桥与渲染权威实现** |

**复用方式**：整目录放进 Android `assets/web/`，`WebView.loadUrl("file:///android_asset/web/index.html")`。
**但必须先修 ticker 注册顺序的 bug**（见 §0 勘误），否则口型/表情永远不动。

## 4. 角色卡（`.lcard`，协议复用）

`<assets-dir>\_cards\`：

| 文件 | 大小 | 说明 |
|---|---|---|
| `xya_v2.lcard` | 113 MB | 星野爱（v2 协议）|
| `hk416_full.lcard` | 113 MB | HK416 完整卡 |
| `hk416.lcard.zip` | 107 MB | 旧包 |
| `xya.lcard` | 6 MB | 早期小卡 |

**格式（实测 `hk416_full.lcard` 内 `manifest.json`）**：
```json
{
  "format": "lcard", "version": 1,
  "id": "hk416", "name": "HK416", "subtitle": "少女前线 · ツンデレ",
  "contents": {
    "live2d": { "entry": "live2d/hk416.model3.json" },
    "vits":   { "dir": "vits", "sampleRate": 22050 },
    "persona": "persona.txt",
    "lines": "lines.json"
  }
}
```
卡内语音是 `.ms`（`vits/mel2wav.ms` 88.5 MB、`vits/text2dur.ms` 26.8 MB）+ `vits/tts/*.json` 词典。

**移植要点**：卡内 `.ms` 在 Android 不可直接用 → **A3 需定义「ONNX 替换规则」**：卡里若是 `.ms`，则用全局 `vits/onnx/` 下的同名 ONNX 替代；或给卡加 `vitsOnnx` 字段。

## 5. 代码资产（逻辑移植，不是编译复用）

| HarmonyOS 源文件 | 行数级 | 移植价值 |
|---|---|---|
| `entry\src\main\ets\services\PersonaEngine.ets` | ~650 | **高**：prompt 结构、fewshot、双语解析、首句截断、早停 |
| `entry\src\main\ets\services\IntentRouter.ets` | ~400 | **高**：正则意图路由（天气/时间/电量/打开应用/提醒）|
| `entry\src\main\ets\services\CardManager.ets` | ~2100 | **中**：`.lcard` 解包、stamp、资源目录、卡切换 |
| `entry\src\main\ets\services\VitsEngine.ets` | ~700 | **中**：两段式调用顺序、fp16、串行播放 |
| `entry\src\main\ets\services\G2P.ets` | ~? | **高**：假名→音素，含词典读取 |
| `entry\src\main\ets\pages\ReminderEdit.ets` | ~1380 | **中**：槽位模型/错误码语义（原生实现要换 AlarmManager）|
| `entry\src\main\cpp\napi_init.cpp` | ~1150 | **高**：llama.cpp 参数、warm 快照、流式回调、RSS 探针 |
| `entry\src\main\resources\rawfile\web\app.js` | ~660 | **高**：JS 桥协议、modelGen 防叠加、口型驱动 |

**知识来源**：`<assets-dir>\KNOWLEDGE.md`（尤其 §1「已经做过的事」）与 `HANDOFF.md`。

## 6. 不可复用 / 需重建

| 项 | 原因 |
|---|---|
| HCSP/ArkTS 源码编译产物 | 语言与运行时不同 |
| `libllama.a`（OHOS arm64）| ABI 不同，必须用 NDK 为 Android 重编 |
| MindSpore Lite `.ms` 推理 | Android 侧改 ONNX |
| 签名/证书/Profile | 平台无关，Android 用自签名 keystore |
| 鸿蒙权限模型（picker/ACL）| Android 用 SAF/MediaStore/直接路径 |

## 7. 目录布局（Android 工程内）

```
<repo>\
├── app\                      Android 模块（Kotlin）
│   └── src\main\
│       ├── java\com\livetts\android\
│       └── assets\           ← 小文件（web 层、词典、meta）
├── native\llama.cpp          llama.cpp 源码（可符号链接或复制必要子集）
├── docs\                     计划/规格
├── probe\                    A2 的 Python 参考实现
└── scripts\                  构建脚本
```

**大资产挂载**（不复制）：
```groovy
android.sourceSets.main.assets.srcDirs += [
  "<assets-dir>/web",                      // Live2D
  "<assets-dir>/vits/onnx/hk416",          // ONNX 语音
]
// GGUF 走外部路径，不入 assets（2.4 GB 会撑爆 APK），
// 由 App 首次启动时从「下载目录 / 用户选择」导入到 app filesDir
```
