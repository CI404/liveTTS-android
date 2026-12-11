# 资产清单与复用映射（ASSET_MAP）

> 全部数据来自 2026-12-11 对 `E:\liveTTS` 的实测清点（`Get-ChildItem` + zip 内条目读取）。
> 原则：**GB 级资产不复制**，Android 工程用 Gradle `sourceSets` 直接指向源目录。

## 1. 人格模型（GGUF，llama.cpp 直接可用，零改动）

| 文件 | 大小 | 用途 |
|---|---|---|
| `E:\liveTTS\models\persona\qwen3.5-4b-ud-q3kxl.gguf` | 2,324 MB（2,436,420,768 B）| **默认**，已验收 |
| `E:\liveTTS\models\persona\qwen3-4b-q4km.gguf` | 2,382 MB | 保底（语气套路化但格式最稳）|
| `E:\liveTTS\models\persona\qwen3.5-2b-q4km.gguf` | 1,222 MB | 仅作对照/低配 |

**已淘汰，不复用**：`gemma4-e2b-q3km`、`qwen3-1.7b-q4km`、`qwen3.5-2b-q4_0`、`gemma4-e2b-mtp`。

> GGUF 是跨平台的，`llama.cpp` 在 Android 上读同一个文件。**参数沿用**：`n_threads=4`、repack 关、`n_batch=128`、`n_ubatch=256`。

## 2. 语音模型（两套并存，Android 用 ONNX）

### 2.1 ONNX（**Android 首选**，ONNX Runtime 直接跑）

| 文件 | 大小 | 角色 |
|---|---|---|
| `E:\liveTTS\vits\onnx\hk416\hk416.mel2wav.onnx` | 88.4 MB | 必需：mel → 波形 |
| `E:\liveTTS\vits\onnx\hk416\hk416.text2dur.onnx` | 26.9 MB | 必需：ids → 时长 |
| `E:\liveTTS\vits\onnx\hk416\hk416.encp.onnx` | 24.5 MB | 可选：文本编码（缺省则走另一路径）|
| `E:\liveTTS\vits\onnx\hk416\hk416.dp.onnx` | 2.6 MB | 可选：时长预测（缺省用启发式）|

`vits\onnx\v2\`、`vits\onnx\hk416_mobile\` 是同管线变体，**以 A2 实测 IO 规格为准选定一套**。

### 2.2 MindSpore `.ms`（**Android 不用**）

`vits\ms\*`、`vits\ms_v2\*`、`vits\ms_mobile\*`、以及各卡内的 `vits/*.ms` —— 保留不动，仅作对照。

### 2.3 前端数据（G2P，必需）

来自角色卡内 `vits/tts/`：
- `accent_dict.json`
- `kana_phoneme.json`

`meta.json` 里的 `g2p.type` 决定前端实现（当前为 `ja-kana-dict` 系）。

## 3. Live2D（WebView 复用，几乎零改动）

`E:\liveTTS\web\`（16.6 MB）是完整的浏览器端渲染层：

| 文件 | 大小 | 说明 |
|---|---|---|
| `web\model_data.js` | 10.08 MB | 模型数据（base64 内嵌？需 A3 确认）|
| `web\lib\pixi.min.js` | 0.44 MB | 渲染引擎 |
| `web\lib\live2dcubismcore.min.js` | 0.20 MB | Cubism Core |
| `web\lib\cubism4.min.js` | 0.11 MB | Cubism 4 适配 |
| `web\live2d\hk416\...` | ~5.7 MB | moc3 + 4096 贴图 + motion3/physics3 |

**复用方式**：原样放进 Android `assets/web/`，`WebView.loadUrl("file:///android_asset/web/index.html")`。
JS 桥需要与 HarmonyOS 版对齐（口型/表情/点击）——以 `entry/src/main/resources/rawfile/web/app.js` 为准。

## 4. 角色卡（`.lcard`，协议复用）

`E:\liveTTS\_cards\`：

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

**知识来源**：`E:\liveTTS\KNOWLEDGE.md`（尤其 §1「已经做过的事」）与 `HANDOFF.md`。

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
E:\liveTTS-Android\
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
  "E:/liveTTS/web",                      // Live2D
  "E:/liveTTS/vits/onnx/hk416",          // ONNX 语音
]
// GGUF 走外部路径，不入 assets（2.4 GB 会撑爆 APK），
// 由 App 首次启动时从「下载目录 / 用户选择」导入到 app filesDir
```
