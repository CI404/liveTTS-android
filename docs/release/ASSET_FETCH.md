# 资产自备指南（ASSET FETCH）

> 状态：P0 交付物（A5），2026-12-11
> 为什么需要这份文档：仓库里**故意**不含任何第三方资产（理由见 `OPENSOURCE_COMPLIANCE.md`）。
> 所以 clone 下来**默认是跑不起来的** —— 这不是 bug，是合规设计。
> 本文按"从零开始，一步步做到能出画面、能出声"来写。

---

## 0. 先看清楚：缺的是什么

| # | 资产 | 必需性 | 缺失后的症状 | 能否自动获取 |
|---|---|---|---|---|
| A | **Live2D Cubism Core**（`live2dcubismcore.min.js`） | **必需** | **Live2D 区域整片白屏**，日志里 `Live2DCubismCore is not defined` | 构建脚本可下载（§2） |
| B | Cubism 4 适配层（`cubism4.min.js`） | 必需 | 白屏 + `Cubism4ModelSettings` 未定义 | 构建脚本可下载（§2.3） |
| C | **角色模型**（`.moc3` + 贴图 + 动作 + `model_data.js`） | **必需** | 白屏 / 只有背景；或干脆没有角色 | **不可**，只能用户自备（§4） |
| D | **GGUF 语言模型** | **必需** | 能出画面但发消息没反应（一直在"思考"） | 可脚本下载（§3），2.4 GB |
| E | **语音模型**（`.onnx` 或卡内 `.ms`） | 必需（要出声） | 有字幕没声音 | **不可**，只能用户自备（§5） |
| F | G2P 词典（`accent_dict.json` / `kana_phoneme.json`） | 必需（日语 TTS） | 声音是乱的 / 报缺字典 | 随卡打包（§5） |

**最小可用组合 = A + B + C + D + E + F。**

---

## 1. 资产放在哪（先看这张目录图）

```
E:\liveTTS-Android\
├── app\src\main\assets\           ← 打进 APK 的东西（小文件）
│   ├── web\                       ← 前端（A/B/C 都在这里）
│   │   ├── index.html             [仓库自带]
│   │   ├── app.js                 [仓库自带]
│   │   ├── style.css              [仓库自带]
│   │   ├── model_data.js          [你要自己放]  ← C
│   │   └── lib\
│   │       ├── pixi.min.js        [仓库自带，MIT]
│   │       ├── live2dcubismcore.min.js   [你要自己放] ← A
│   │       └── cubism4.min.js     [你要自己放]  ← B
│   └── weather\cities.tsv         [仓库自带]
└── （外部，不进 APK）
    ├── <你的模型目录>\*.gguf        ← D，首次启动导入
    └── <你的卡包>\*.lcard           ← C/E/F 的另一个来源
```

> 注意：本项目**不复制** GB 级资产。A1 的实现方式是从外部目录"暂存（stage）"到 `build\stagedAssets\`
> 再进 APK；所以"放哪"取决于 `app\build.gradle.kts` 里的 `livettsSourceRoot`（默认 `E:/liveTTS`）。
> 自己使用时最简单的做法是：**把上面这些文件直接放进 `app\src\main\assets\` 对应位置**，
> 并用 `-PlivettsExternalAssets=false` 关闭外部暂存（这样就不会去读 `E:/liveTTS`）。

---

## 2. Live2D Cubism Core（A）与适配层（B）

### 2.1 为什么不能随仓库给

`live2dcubismcore.min.js` 是 **Live2D Inc. 的专有软件**，文件头写明它受
[Live2D Proprietary Software License Agreement](https://www.live2d.com/eula/live2d-proprietary-software-license-agreement_en.html) 约束。
它允许"随你的应用一起分发"，但不允许把源码放进一个公开仓库任人取用。
**你自己下载、自己放进构建目录、自己构建**，就是在做协议允许的那件事。

### 2.2 获取步骤

1. 打开 Live2D 官方 SDK 下载页：<https://www.live2d.com/en/sdk/download/web/>
   （中文页面：<https://www.live2d.com/zh-CHS/sdk/download/web/>）。
2. 下载 **Cubism SDK for Web**（需要接受其许可协议；免费可下载，官方明确"开发阶段不收费，发布时才涉及出版许可"）。
3. 解压，找到 `Core/live2dcubismcore.min.js`（与本项目当前使用的是同一份文件，约 **207 KB**）。
4. 复制到 `app\src\main\assets\web\lib\live2dcubismcore.min.js`。
5. **不要改这个文件**（协议要求原样再分发）。想确认没改错，看文件头是不是这几行：

```
/**
 * Live2D Cubism Core
 * (C) 2019 Live2D Inc. All rights reserved.
 *
 * This file is licensed pursuant to the license agreement below.
 * This file corresponds to the "Redistributable Code" in the agreement.
 * https://www.live2d.com/eula/live2d-proprietary-software-license-agreement_en.html
 */
```

### 2.3 适配层 `cubism4.min.js`（B）

- 若你想用和本项目一致的组合：**pixi.js 7 + pixi-live2d-display 的 cubism4 构建**。
  - pixi.js：<https://github.com/pixijs/pixijs>（MIT，v7.4.2）
  - pixi-live2d-display：<https://github.com/guansss/pixi-live2d-display>（MIT）
  从后者的 release / `dist` 里取 `cubism4.min.js`（约 **120 KB**），放到同目录。
- **重要**：仓库里原有的那个 `cubism4.min.js` **没有版权头、没有版本号**，来源无法从文件本身确认
  （详见 `OPENSOURCE_COMPLIANCE.md` §3）。所以请**自己从上表的上游重新取一份**，
  并在 `THIRD_PARTY_NOTICES.md` 里记下你用的版本号。这样权属清晰，也省掉一次扯皮。

### 2.4 版本匹配（错了会白屏）

| 组合 | 结果 |
|---|---|
| pixi 7.x + pixi-live2d-display（cubism4） | **正常**（本项目验证过的组合） |
| pixi 8.x + pixi-live2d-display | **大概率失败**（pixi 8 改了渲染接口） |
| Cubism Core 与 moc3 版本不匹配 | `csmHasMocConsistency` 失败 → 模型加载报错 |

---

## 3. 语言模型 GGUF（D）

### 3.1 用什么

| 项 | 值 |
|---|---|
| 模型 | **Qwen3.5-4B UD-Q3_K_XL**（Unsloth 量化） |
| 文件名 | `qwen3.5-4b-ud-q3kxl.gguf` |
| 大小 | **2,436,420,768 字节**（2,324,203.5 KiB / 约 2.27 GiB） |
| **SHA-256** | `1874727E4BB6AC23FD0CD134AC6562D2759FE44F37FA68C55197B36526DA4E37` |
| 许可 | **Apache-2.0**（模型文件元数据 `general.license` 自述，见 `OPENSOURCE_COMPLIANCE.md` §5） |
| 来源 | 基座 <https://huggingface.co/Qwen/Qwen3.5-4B>，量化方 Unsloth <https://huggingface.co/unsloth> |

> 上面这个 SHA-256 是**对本机实际使用的那份文件**算出来的（`Get-FileHash -Algorithm SHA256`，耗时 6.75 s）。
> 下载到之后务必核对：不一致就说明文件不完整或不是同一份量化，**不要用**。

### 3.2 下载与校验（PowerShell）

```powershell
$dst = "$env:USERPROFILE\Downloads\qwen3.5-4b-ud-q3kxl.gguf"
# 用浏览器或 curl 下载到 $dst（2.4 GB，建议断点续传）
curl.exe -L -C - -o $dst "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-UD-Q3_K_XL.gguf"

# 校验
$h = (Get-FileHash -LiteralPath $dst -Algorithm SHA256).Hash
if ($h -ne '1874727E4BB6AC23FD0CD134AC6562D2759FE44F37FA68C55197B36526DA4E37') {
  Write-Host "校验失败：$h" -ForegroundColor Red
} else {
  Write-Host "校验通过" -ForegroundColor Green
}
```

> 上面的 HF 仓库路径是**推测的命名**（Unsloth 的仓库命名会变）。以 `https://huggingface.co/unsloth`
> 页面上的实际文件名为准；**判断标准只有一个：下载后 SHA-256 与上表一致**。
> 如果 Unsloth 那边换了量化版本（文件名带不同后缀），SHA 必然不同 —— 那就以你拿到的新文件为准，
> 重新算一次 SHA 并记到本地，效果可能略有差异，需要重新验收对话质量。

### 3.3 放到哪

- **不要**放进 `assets/`（会撑爆 APK，ADR-004 已定）。
- 放到手机可访问的位置，由 App **首次启动时导入**到应用私有目录：
  `Download/` 或 `Documents/`，然后 App 内"设置 -> 导入模型"选择它。
- 模拟器上建议先用小模型（0.6B / 1.7B）验证链路（见 `docs\PLAN.md` §6 风险表），真机再上 4B。

### 3.4 校验失败/文件不对的典型症状

| 症状 | 原因 |
|---|---|
| 导入时提示"不是有效的 GGUF" | 文件头前 4 字节不是 `GGUF`（下载到了 HTML 错误页） |
| 导入成功但推理崩 | 量化格式不被 llama.cpp 支持（IQ 系列在 ARM 上尤其慢/易崩，见 PLAN §1） |
| 能跑但中文溢出 | 用了 2B（见 PLAN §1：4B 为 0 次溢出，2B 是 5~6 次/20） |

---

## 4. 角色模型（C）——只能自己准备

**本项目不提供、也不指向任何具体角色资产。** 原因见 `OPENSOURCE_COMPLIANCE.md` §4
（HK416 是《少女前线》IP，立绘作者 Sabet、Live2D 绑定 QQUACK，工程里没有任何授权文件）。

### 4.1 你可以用什么

只要是**你有权使用**的 Live2D 模型即可，例如：

- 你自己用 Cubism Editor 做的模型；
- 明确标注了可再分发/可商用许可的模型（很多创作者在 Booth / nizima 上会写许可）；
- Live2D 官方提供的**免费样例模型**（注意：官方样例有自己的
  [使用条款](https://www.live2d.com/en/learn/sample/model-terms/)，一般只允许用于评估与学习，
  **不要把样例模型打进公开分发的 APK**）。

### 4.2 模型需要哪些文件

一个 Cubism 4 模型的标准结构（`hk416` 那份实测结构，可作为格式参考）：

```
web\live2d\<你的模型>\
├── <name>.model3.json          ← 入口，指向下面所有文件
├── <name>.moc3                 ← 模型本体（前 4 字节应为 "MOC3"）
├── <name>.physics3.json        ← 物理（头发/衣服摆动）
├── <name>.4096\texture_00.png  ← 贴图（4096 尺寸的约 5 MB）
└── motions\*.motion3.json      ← 动作（Idle / TapHead / TapBody ...）
```

### 4.3 生成 `model_data.js`

本项目的前端把模型**全部内联成 `data:` URL**，所以不能只放文件，还要生成索引。
生成脚本在上游项目里叫 `tools/build_model_data.js`，产物形如：

```js
/* 自动生成，请勿手改。生成脚本：tools/build_model_data.js */
/* 模型 base64 内联 + Moc/Textures/Motions 全部为 data: URL，加载零网络请求。 */
window.LIVE2D_MODEL_URL = "data:application/json;base64,eyJWZXJzaW9uIjozLC..."
```

**如果你不想内联**（更推荐，省内存、也更容易换模型），可以改前端直接从
`file:///android_asset/web/live2d/<name>/<name>.model3.json` 加载 —— 这属于 `app.js` 的改动，
不归本文档范围，但要保证仍然是**零网络请求**（`NETWORK_POLICY.md` §5.2 第 5 条）。

### 4.4 自检：文件对不对

```powershell
# moc3 魔数
$bytes = [System.IO.File]::ReadAllBytes('...\hk416.moc3')[0..3]
[System.Text.Encoding]::ASCII.GetString($bytes)   # 期望：MOC3

# model3.json 是否合法 JSON
Get-Content '...\hk416.model3.json' -Raw | ConvertFrom-Json | Select-Object Version
# 期望：3
```

---

## 5. 语音模型（E）与 G2P 词典（F）

### 5.1 来源

- 如果你用 `.lcard` 卡包：卡片里已经带了 `vits\*.ms` + `vits\tts\*.json`（`.ms` 是 MindSpore 格式，**Android 不能直接用**）。
  需要 `.onnx` 版本：上游项目里对应 `vits\onnx\v2\hk416.text2dur.onnx`（26.9 MB）与
  `hk416.mel2wav.onnx`（88.4 MB）—— **同样属于第三方资产，不随仓库分发**（`OPENSOURCE_COMPLIANCE.md` §4.4）。
- 如果你有自己的 VITS 模型：需要导出成 ONNX，且 IO 形状/张量名要符合
  `docs\tts\ONNX_IO.md` 的实测规格（两段式 `text2dur` -> `mel2wav`，**全部 fp32**）。

### 5.2 G2P 词典

- 必需文件：`accent_dict.json`、`kana_phoneme.json`（放在卡的 `vits\tts\` 下）。
- **许可需自行确认**：如果这些词典来自开源项目（例如 OpenJTalk / pyopenjtalk 系），
  请按上游许可署名；如果是卡作者自己整理的，则与卡同源，不能入库。

### 5.3 最容易被忽略的一条

`.ms` 与 `.onnx` **是两套不同的管线**，张量名和输入个数都不一样（见 `docs\ASSET_MAP.md` §0）。
选哪套由卡内 `meta.json` 的 `model_text2dur` / `model_mel2wav` 字段决定，
**不能只看"有没有 mel2wav.onnx"**。混用会静默出杂音或没有声音。

---

## 6. 构建脚本怎么检测缺失（含可直接用的人话错误）

### 6.1 契约

- 脚本名：**`scripts\check-assets.ps1`**（若 A1 起的是别的名字，以 `scripts\` 下的实际文件为准）。
- 退出码：`0` = 全部就绪；`1` = 有缺失（**构建必须在这里停下**，不允许"警告一下就继续"）。
- 检查顺序：**按用户看到的第一个症状排序**（白屏最先，其次无声，最次要模型）。
- 每条错误必须包含四件事：**缺什么 / 放哪 / 为什么需要 / 去哪看怎么获取**。

### 6.2 检查项与错误文案（照抄实现）

```
[1/6] Live2D Cubism Core
  路径: app\src\main\assets\web\lib\live2dcubismcore.min.js
  判据: 存在 且 长度 > 100 KB 且 前 2000 字节含 "Live2D Cubism Core"
  失败文案:
    缺少 Live2D Cubism Core：assets/web/lib/live2dcubismcore.min.js
    -> 没有它，Live2D 区域会整片白屏（Core 加载失败时整个页面的模型初始化不会执行）
    -> 请自行从 Live2D 官方 SDK for Web 获取，放到上面这个路径：
       https://www.live2d.com/en/sdk/download/web/
    -> 详细步骤: docs\release\ASSET_FETCH.md 第 2 节
    -> 这个文件不能由本仓库提供（Live2D 专有许可），原因见 docs\release\OPENSOURCE_COMPLIANCE.md

[2/6] Cubism 4 适配层
  路径: app\src\main\assets\web\lib\cubism4.min.js
  判据: 存在 且 长度 > 50 KB
  失败文案:
    缺少 Cubism4 适配层：assets/web/lib/cubism4.min.js
    -> 症状同样是白屏，日志里会看到 "Cubism4ModelSettings is not defined"
    -> 取自 https://github.com/guansss/pixi-live2d-display （MIT）的 cubism4 构建
    -> 注意必须配 pixi 7.x，配 pixi 8 会失败

[3/6] pixi
  路径: app\src\main\assets\web\lib\pixi.min.js
  判据: 存在 且 前 200 字节含 "pixi.js - v7"
  失败文案:
    pixi 版本不对或缺失：assets/web/lib/pixi.min.js
    -> 本项目验证过的组合是 pixi.js v7.4.2；若是 v8 请换回 v7
    -> 仓库自带该文件（MIT），正常不应缺失 —— 若缺失说明资产暂存被覆盖了

[4/6] 角色模型
  路径: app\src\main\assets\web\model_data.js（或 web\live2d\<name>\<name>.model3.json）
  判据: model_data.js 存在 且 > 1 MB；或 model3.json 存在 且 同目录 .moc3 前 4 字节 = "MOC3"
  失败文案:
    没有角色模型：assets/web/model_data.js 与 assets/web/live2d/ 都不存在
    -> 应用能启动，但看不到角色（只有空白画布）
    -> 角色模型需要你自己准备（本项目不随仓库分发任何角色资产）
    -> 怎么准备: docs\release\ASSET_FETCH.md 第 4 节

[5/6] 语言模型（GGUF）
  路径: 由设置里的模型路径决定；脚本只检查是否存在“已导入”的标记文件
  判据: filesDir/persona/*.gguf 存在 且 前 4 字节 = "GGUF"
  失败文案:
    还没有导入语言模型（GGUF）
    -> 症状：能看到角色，但发消息后一直转圈，不回复
    -> 需要 Qwen3.5-4B UD-Q3_K_XL（2,436,420,768 字节）
    -> 下载与 SHA-256 校验: docs\release\ASSET_FETCH.md 第 3 节
    -> 校验值: 1874727E4BB6AC23FD0CD134AC6562D2759FE44F37FA68C55197B36526DA4E37

[6/6] 语音模型 + G2P 词典
  路径: assets\vits\onnx\*.onnx（两段式）或卡内 vits\；assets\vits\tts\{accent_dict,kana_phoneme}.json
  判据: 两个 onnx 都存在（每段 > 20 MB）且 两个 json 都能 ConvertFrom-Json
  失败文案:
    语音不可用：缺少 text2dur / mel2wav 或 G2P 词典
    -> 症状：有文字没声音（或声音是噪声）
    -> 需要两段式 ONNX（text2dur + mel2wav，全部 fp32）+ accent_dict.json + kana_phoneme.json
    -> 详见 docs\release\ASSET_FETCH.md 第 5 节 与 docs\tts\ONNX_IO.md
```

### 6.3 已有的一个检测（不要重写，保留）

`app\build.gradle.kts` 的 `stageExternalAssets` 里已有一条守卫：**`web/app.js` 小于 20 KB 就报错**。
原因是上游有两个 `app.js`（权威的 26.5 KB / 611 行 vs 报废的 10.5 KB / 316 行），
取错目录不会崩，只会让 JS 桥静默失效（口型/表情永远不动）。错误文案已经写在 Gradle 里了，保留即可。

### 6.4 建议的调用点

```powershell
# scripts\build-apk.ps1 开头（A1 实现时加）
& (Join-Path $PSScriptRoot 'check-assets.ps1')
if ($LASTEXITCODE -ne 0) {
    Write-Host "资产不齐，已停止构建。按上面提示补齐后重试。" -ForegroundColor Yellow
    exit 1
}
```

**不要**做成"弹个警告继续构建" —— 那样用户会拿到一个能装、能开、但白屏的 APK，
然后来提 issue 说"你的项目是坏的"。这与 `docs\reminder\SPEC.md` 的"铁律 1：开关 = 系统真实状态"是同一条纪律：
**不假成功**。

---

## 7. 一键自检（手动版）

```powershell
Set-Location 'E:\liveTTS-Android'
$assets = 'app\src\main\assets'

function Check($path, $minBytes, $desc) {
  if (!(Test-Path -LiteralPath $path)) { "缺失  $desc  ($path)"; return }
  $len = (Get-Item -LiteralPath $path).Length
  if ($len -lt $minBytes) { "过小  $desc  ($len B < $minBytes B)  ($path)"; return }
  "OK    $desc  ({0:N0} B)" -f $len
}

Check "$assets\web\lib\live2dcubismcore.min.js" 100000 'Live2D Cubism Core'
Check "$assets\web\lib\cubism4.min.js"           50000 'Cubism4 适配层'
Check "$assets\web\lib\pixi.min.js"             300000 'pixi.js'
Check "$assets\web\app.js"                       20000 'JS 桥（26.5KB 为权威版）'
Check "$assets\web\model_data.js"              1000000 '角色模型数据'
Check "$assets\web\index.html"                       0 'index.html'
Get-ChildItem "$assets\vits\onnx" -Filter *.onnx -ErrorAction SilentlyContinue |
  ForEach-Object { Check $_.FullName 20000000 $_.Name }
```

---

## 8. 症状速查（白屏/无声 80% 是这里）

| 症状 | 最可能的原因 | 去哪查 |
|---|---|---|
| 启动后**整片白**，日志 `Live2DCubismCore is not defined` | 缺 A | §2 |
| 白屏，日志 `Cubism4ModelSettings is not defined` | 缺 B | §2.3 |
| 白屏，日志里是 `PIXI is not defined` 或渲染全黑 | pixi 版本是 8.x | §2.4 |
| 有画布但**没有角色**，控制台报 `LIVE2D_MODEL_URL` 未定义 | 缺 C（`model_data.js`） | §4.3 |
| 角色出现但**永远不动** | 不是资产问题：是 `app.js` 的 ticker 注册顺序 bug（`boot()` 之前注册） | `docs\ASSET_MAP.md` §0、`scripts\NOTES-A1.md` §3.4 |
| 角色在但**嘴不动** | 同上（`setMouth` 从未被 ticker 调用） | 同上 |
| 发消息一直转圈 | 缺 D，或模型路径不对 | §3 |
| 有文字**没声音** | 缺 E（onnx）或 G2P 词典 | §5 |
| 声音是**噪声/断句** | `.ms` 与 `.onnx` 两套管线混用，或送了 fp16 输入（实际全部 fp32） | `docs\ASSET_MAP.md` §0、`docs\tts\ONNX_IO.md` |
| 说话只念半句、数字消失 | 台词里混进了阿拉伯数字（G2P 会丢掉） | `docs\weather\WEATHER_SPEC.md` §4.1 |

---

## 9. 许可提醒（每次取资产都过一遍）

| 你取的资产 | 你的义务 |
|---|---|
| Live2D Cubism Core | 原样使用，不改文件；App 内展示其许可与版权；发布前确认是否需要 Live2D 出版许可（个人/小规模通常豁免，见其官网） |
| pixi.js / pixi-live2d-display | MIT：保留版权与许可声明 |
| 你自己的角色模型 | 确认你有权使用；若是他人作品，确认其许可允许分发 |
| Qwen GGUF | Apache-2.0：附许可证、保留 NOTICE、标注"已量化" |
| 城市表 / Open-Meteo 数据 | CC BY 4.0：署名 + 链接 |
| Live2D 官方样例模型 | 只能评估/学习，**不要打进公开 APK** |

取完资产后，把用到的版本与来源补进 `THIRD_PARTY_NOTICES.md`。
