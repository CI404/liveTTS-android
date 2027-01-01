# 第三方组件与许可（THIRD PARTY NOTICES）

> 状态：已更新并定稿（2027-01-01，RC04 发布文档与许可对齐 · DS-16；原 A5 模板 2026-12-11；RC04 冻结 `dda7fe55…` / tree `2bf48d1a…`）。
> 本项目代码许可：**Apache License 2.0**，根 [`LICENSE`](../../LICENSE) 为官方原文（11,358 字节，LF，SHA-256 `CFC7749B96F63BD31C3C42B5C471BF756814053E847C10F3EB003417BC523D30`，取自 <https://www.apache.org/licenses/LICENSE-2.0.txt>，未改写正文）。
> 用法：
> 1. 本文件随仓库分发（`docs/release/THIRD_PARTY_NOTICES.md`），`README.md`「许可」节链接到这里。
> 2. 应用内"设置 -> 关于 -> 开源许可"页应能读到同一份内容（可以打包成 assets 里的纯文本）。
> 3. **每次新增依赖/资产都在这里加一行**，PR 里少这一行不算完成。
> 依据：`OPENSOURCE_COMPLIANCE.md`；版本以 `app/build.gradle.kts`、`app/libs/`、`app/src/main/assets/` 与构建脚本实际为准。

---

## 0. 边界声明（**放在最前面，最容易被误解的是这个**）

- 本文件列出的是**本项目使用/引用**的第三方组件与数据。
- **本项目的 `LICENSE`（Apache-2.0）只覆盖本仓库内我们自己的代码与文档**，
  **不覆盖**下列任何第三方组件、模型或角色资产；它们的权利归各自权利人，受各自条款约束：
  - **Live2D Cubism SDK / Cubism Core**：专有软件（**非开源**），受
    [Live2D Proprietary Software License Agreement](https://www.live2d.com/eula/live2d-proprietary-software-license-agreement_en.html) 约束；
    以 Redistributable Code 形式原样随应用分发，**不随仓库源码分发**。
  - **MINDSPORE Lite 2.6.0**（`app/libs/mindspore-lite-2.6.0.aar`，卡内 `.ms` 语音推理；Apache-2.0，华为 / OpenHarmony 社区）：
    **第三方组件**，其 Apache-2.0 许可不因随本项目分发而变为本项目的许可。
  - **ONNX Runtime 1.32.0**（MIT，Microsoft）、**llama.cpp**（MIT，The ggml authors）、**pixi.js**（MIT）、
    **pixi-live2d-display**（MIT）、**AndroidX / Jetpack Compose / Material 3**（Apache-2.0）、
    **Kotlin / kotlinx.coroutines**（Apache-2.0）、**Miuix 0.8.8**（Apache-2.0）等第三方库。
  - **角色素材**（Live2D / PMX 模型、贴图、动作、语音、角色卡、立绘）、**模型权重**（GGUF / ONNX / `.ms`）、**G2P 词典**等用户自备资产。
- **本仓库不包含**任何角色模型、角色语音、角色卡、模型权重或 Live2D Cubism 运行时文件。
  这些资产需使用者自行准备（见 `ASSET_FETCH.md`），其许可与合法性由使用者自行负责。
- **例外说明**：`app/src/test/resources/zh_dict.json`（1,406,199 B）为鸿蒙 `rawfile/g2p/zh_dict.json` 的逐字节副本，**随仓库入档**（仅单测 hermetic 使用，许可待确认，见 §1.3 #17）；APK 内 `assets/vits/tts/zh_dict.json` 由构建期从 `-PlivettsSourceRoot` 同步。**构建产物**（APK）另含构建期从源树同步的内置示例角色 HK416（Live2D）与内置本地语音合成模型（ONNX），它们不入仓库、不在本项目 Apache-2.0 许可内，其权利与发布合规由使用者确认（见 §6）。
- 第三方组件的许可文本以各自上游仓库 / 发行物附带的 LICENSE / NOTICE 为准；本文件不替代其许可原文。

---

## 1. 依赖清单

### 1.1 随 APK 分发的组件

| # | 组件 | 版本（实测/声明） | 许可 | 用途 | 归属与声明义务 |
|---|---|---|---|---|---|
| 1 | **pixi.js** | **v7.4.2**（文件头实测；以 `web/lib/` 实际版本为准） | **MIT** | WebView 内的 2D 渲染 | 保留文件头注释与 MIT 全文 |
| 2 | **pixi-live2d-display**（cubism4 构建） | **待确认**（`web/lib/cubism4.min.js`，原文件无版权头） | **MIT**（待确认来源后确认） | Cubism 4 模型在 pixi 上渲染 | 附 MIT 全文 + 版权声明 + 使用版本 |
| 3 | **Live2D Cubism Core** | 文件头 `(C) 2019 Live2D Inc.` | **[Live2D Proprietary Software License](https://www.live2d.com/eula/live2d-proprietary-software-license-agreement_en.html)**（专有，**非开源**） | moc3 模型解析与绘制 | **必须以原样形式随应用分发**，不得修改；应用内展示该协议与版权；**不随仓库源码分发** |
| 4 | **llama.cpp** | 构建机只读树 HEAD `28148b5f06666bf44e0975f2980960672c1f94d9`（`LLAMA_VERSION` 1.1.0）；以 `scripts/build-llama.ps1` 实际 pin 为准 | **MIT** | 端侧 LLM 推理（NDK 编译为 `libllama_jni.so`，arm64-v8a + x86_64） | 保留版权与 MIT 全文；注明是否修改（本项目有 JNI 层与裁剪） |
| 5 | **ONNX Runtime**（Android） | `com.microsoft.onnxruntime:onnxruntime-android:1.32.0`（`app/build.gradle.kts`） | **MIT** | TTS 两段式 ONNX 推理 | 保留版权与 MIT 全文 |
| 6 | **MindSpore Lite** | `app/libs/mindspore-lite-2.6.0.aar`（**2.6.0**） | **Apache-2.0**（华为 / OpenHarmony 社区；以 AAR 附带 LICENSE 为准） | 卡内 `.ms` 语音推理（仅 arm64-v8a；x86_64 无原生库，回退内置 ONNX） | 保留 NOTICE / LICENSE；**第三方组件，不在本项目 Apache-2.0 许可内** |
| 7 | **AndroidX / Jetpack Compose / Material 3** | core-ktx 1.15.0、lifecycle-runtime-ktx 2.8.7、activity-compose 1.9.3、Compose BOM、material3（见 Gradle） | **Apache-2.0** | UI 与生命周期 | 保留 NOTICE（AndroidX 自带） |
| 8 | **Kotlin / kotlinx.coroutines** | 见 Gradle | **Apache-2.0** | 语言与协程 | 同上 |
| 9 | **Miuix**（`top.yukonga.miuix.kmp:miuix`） | **0.8.8**（版本锁死） | **Apache-2.0**（[compose-miuix-ui/miuix](https://github.com/compose-miuix-ui/miuix)，以 POM / 仓库 LICENSE 为准） | Compose 组件库 | 保留 LICENSE / NOTICE |
| 10 | **Android Gradle Plugin / Gradle wrapper** | Gradle 8.11.1 | **Apache-2.0** | 构建 | 仅在构建期使用，不进 APK |

> 说明：上表以源码仓库可见的依赖为准；`web/lib/` 下的第三方前端库（pixi.js / pixi-live2d-display / Live2D Cubism Core）由 `-PlivettsSourceRoot` 在构建期同步、不入仓库，发布前请以 APK 内实际文件复核版本。

### 1.2 运行时调用的服务（不是分发，但必须署名）

> **RC04 现状（2027-01-01，DS-12 云端联网工具已实现）**：联网工具**默认关闭**；仅当用户全局同意隐私政策 + 专项同意 + 开启总开关 + 开启对应工具时，才会向下列**白名单 HTTPS 数据源**发送必要查询（城市名 / 查询词 / 货币代码；不含对话内容、定位或设备标识；「仅国内」模式绝不发境外请求；时间/算式/单位换算在本机完成）。结果内已标明来源。数据源以 `core/CloudTools.kt` 白名单为准；若后续增删数据源，发布前必须同步更新本表、`docs/network/NETWORK_POLICY.md` 与应用内隐私说明，并保留署名义务。**真实外部 API 网络未验**（JVM 全部注入假 transport）。

| # | 服务 | 许可 | 用途 | 声明义务 |
|---|---|---|---|---|
| 11 | **Open-Meteo**（`api.open-meteo.com`、`geocoding-api.open-meteo.com`） | 数据 **CC BY 4.0**；其服务器代码为 AGPLv3（**本项目不分发其代码**） | 天气（forecast）与城市名→坐标（geocoding），海外源/自动兜底 | 结果内标注 `Open-Meteo.com（CC BY 4.0）`；**必须在展示天气数据处放链接**（官方要求原文："You must include a link next to any location Open-Meteo data are displayed"）：`Weather data by Open-Meteo.com` -> <https://open-meteo.com/> |
| 12 | **OpenStreetMap Nominatim**（`nominatim.openstreetmap.org`） | 数据 **ODbL 1.0**（© OpenStreetMap contributors） | 城市名→坐标（CJK 小地名回退） | 结果内标注 `© OpenStreetMap contributors（ODbL）`；署名 OpenStreetMap 并遵守 ODbL 使用政策（<https://www.openstreetmap.org/copyright>、Nominatim usage policy） |
| 12a | **Wikipedia REST API**（`*.wikipedia.org`） | 文本 **CC BY-SA 4.0** | 百科摘要（zh/ja/en，220 字截断） | 结果内标注来源（`zh/ja/en.wikipedia.org，CC BY-SA 4.0`）；「仅国内」模式不发送 |
| 12b | **Frankfurter**（`api.frankfurter.dev`） | 开源服务（MIT 风格，以项目仓库为准）；汇率数据为**欧洲央行参考汇率** | 汇率换算（只发货币代码，不发金额） | 结果内标注 `Frankfurter / 欧洲央行参考汇率（非交易价）`；「仅国内」模式不发送 |
| 12c | **和风天气 QWeather**（`*.qweatherapi.com`，用户自备 Host+Key） | 第三方商业 API（以和风天气开发者条款为准） | 国内天气源（可选，自备 Key） | 遵循和风天气服务条款与配额/商用限制；Key 仅放 `X-QW-Api-Key` 头，不写日志；用户可清除 |
| 12d | **高德地图开放平台**（`restapi.amap.com`，用户自备 Web 服务 Key） | 第三方商业 API（以高德开放平台条款为准） | 国内 geocode + 天气（可选，自备 Key） | 遵循高德开放平台服务条款与配额/商用限制；Key 仅放 query，不写日志；用户可清除 |

> AGPL 的说明：AGPLv3 是"网络使用即分发"的许可，但它约束的是**运行该服务器代码的人**。
> 我们只是**调用它的公开 HTTP API**，不复制、不修改、不分发其代码，因此不构成对其代码的衍生。
> 如果将来有人**自建** Open-Meteo 服务，那么那个自建部署要遵守 AGPLv3。
> **GeoNames**（CC BY 4.0）当前 Android 未直接调用（城市解析用 Open-Meteo geocoding / OSM Nominatim）；若后续引入需补署名。

### 1.3 用户自备、**不在本项目许可范围**的资产

| # | 资产 | 许可 | 说明 |
|---|---|---|---|
| 13 | 角色 Live2D / PMX 模型（`.moc3` / `.pmx` / 贴图 / 动作） | **各自权利人** | 本项目不提供、不指向任何具体角色。请使用你有权使用的模型 |
| 14 | 角色语音模型（VITS `.onnx` / `.ms`） | **各自权利人**（含表演者权利） | 同上 |
| 15 | 角色卡 `.lcard`（含人格文本、台词库、立绘） | **各自权利人** | 同上 |
| 16 | 本地 LLM 权重 GGUF（如 Qwen3.5-4B Unsloth UD-Q3_K_XL 量化） | **Apache-2.0**（模型元数据 `general.license` 自述；以模型卡为准） | 不随仓库分发。使用者需自行下载并遵守 Apache-2.0 与模型卡附加条款；量化属修改，需注明 |
| 17 | G2P 词典（`accent_dict.json` / `kana_phoneme.json` / `zh_dict.json`） | **需用户自行确认** | 日语词典若来自 OpenJTalk / pyopenjtalk 系，通常为修改版 BSD，需按其条款署名。`zh_dict.json`（1,406,199 B，SHA-256 `978F762B…DBA05`）与鸿蒙 `rawfile/g2p/zh_dict.json` 逐字节一致，RC04 已随 APK 打进 `assets/vits/tts/zh_dict.json`（构建期从源树同步）；**仓库内跟踪单测副本 `app/src/test/resources/zh_dict.json`**；其许可同样需自行确认 |
| 18 | 城市表 `cities.tsv` 的坐标数据 | 由数据来源决定（GeoNames 为 CC BY 4.0） | 当前 Android 未随包；RC04 云工具使用 Open-Meteo geocoding / OSM Nominatim，不使用 `cities.tsv` |

---

## 2. 需要贴全文的三份许可（模板）

> MIT 与 Apache-2.0 的**完整原文**请从官方站点复制，不要手打：
> - MIT：<https://opensource.org/license/mit>
> - Apache-2.0：<https://www.apache.org/licenses/LICENSE-2.0>（本项目根 `LICENSE` 已按官方原文落盘，见文件头 SHA-256）
>
> 下面只给"该放什么"，避免全文被手抄出错。

### 2.1 MIT（pixi.js / pixi-live2d-display / llama.cpp / ONNX Runtime）

```
The MIT License

Copyright (c) <年份> <权利人>
[从各项目仓库的 LICENSE 文件原样复制]

Permission is hereby granted, free of charge, to any person obtaining a copy
... （全文）
```

每条需要单独列出**权利人 + 年份**（不可合并成一句"若干第三方"）：

| 组件 | 版权行（照抄各仓库 LICENSE） |
|---|---|
| pixi.js | `Copyright (c) 2013-2024 Mat Groves` 及其 `LICENSE` 内的第三方声明（在 `pixi.min.js` 文件内亦有保留） |
| pixi-live2d-display | `Copyright (c) 2019-2024 guansss`（以你使用的版本仓库 LICENSE 为准） |
| llama.cpp | `Copyright (c) 2023-2024 The ggml authors`（以 pin 的 commit 里的 LICENSE 为准） |
| ONNX Runtime | `Copyright (c) Microsoft Corporation`（以实际 AAR 附带的 LICENSE 为准） |

> 拿不准就去各仓库根目录看 `LICENSE`，**以仓库内容为准**，不要把本表的年份当权威。

### 2.2 Apache-2.0（本项目 / AndroidX / Kotlin / Miuix / MindSpore Lite / Qwen 模型）

```
                                 Apache License
                           Version 2.0, January 2004
                        http://www.apache.org/licenses/

   [完整原文，从 https://www.apache.org/licenses/LICENSE-2.0 复制]
```

本项目根 `LICENSE` 即该全文；AndroidX / Kotlin / Miuix / MindSpore Lite 等第三方 Apache-2.0 组件随其发行物附带 LICENSE / NOTICE，按其原文保留。

### 2.3 Live2D Cubism Core（专有，**不要粘贴成开源许可**）

这里**不放全文**，只放指向与声明（协议本身是条款，全文可链接）：

```
This application includes Live2D Cubism Core.
Live2D Cubism Core is (C) 2019 Live2D Inc. All rights reserved.

Live2D Cubism Core is licensed under the Live2D Proprietary Software License Agreement:
https://www.live2d.com/eula/live2d-proprietary-software-license-agreement_en.html

The files are redistributed unmodified, as "Redistributable Code" under Section 5 of
that agreement, solely as part of this application.
Live2D and Cubism are trademarks of Live2D Inc.
```

**应用内要求**（`OPENSOURCE_COMPLIANCE.md` §2.2）：

- "关于 -> 开源许可"页要能点开上面这个链接；
- 页面上要有一句"使用本应用的 Live2D 功能即表示你已阅读并同意上述协议"；
- **不要把 Core 的声明合并进 MIT 段落**（那等于宣称它是 MIT）。

---

## 3. `NOTICE` 文件（Apache-2.0 项目根目录，模板）

> 状态：**未落盘**（可选；Apache-2.0 §4(d) 仅在 Work 已含 `NOTICE` 时触发对下游的附带义务）。是否落盘与项目版权人署名由 Lead / 用户最终确定；模板如下。

```
liveTTS-Android
Copyright 2026 <你的名字或组织>

This product includes software developed by third parties.
See THIRD_PARTY_NOTICES.md for the complete list.

Notable components:
  - pixi.js (MIT), Copyright (c) Mat Groves
  - pixi-live2d-display (MIT), Copyright (c) guansss
  - llama.cpp (MIT), Copyright (c) The ggml authors
  - ONNX Runtime (MIT), Copyright (c) Microsoft Corporation
  - MindSpore Lite (Apache-2.0), Copyright Huawei / OpenHarmony community
  - AndroidX / Jetpack Compose (Apache-2.0), Copyright The Android Open Source Project
  - Miuix (Apache-2.0), Copyright compose-miuix-ui contributors
  - Open-Meteo weather data (CC BY 4.0), https://open-meteo.com/   [RC04 云工具使用]
  - OpenStreetMap Nominatim data (ODbL), https://www.openstreetmap.org/copyright  [RC04 云工具使用]
  - Wikipedia content (CC BY-SA 4.0), https://www.wikipedia.org/   [RC04 云工具使用]
  - Frankfurter / ECB reference rates, https://api.frankfurter.dev/ [RC04 云工具使用]
  - GeoNames data (CC BY 4.0), https://www.geonames.org/            [当前未直接调用]

Live2D Cubism Core is NOT covered by this project's license.
It is proprietary software of Live2D Inc. and is governed by the
Live2D Proprietary Software License Agreement.

Character models, voice models and character cards are NOT included
in this repository and are NOT covered by this project's license.
```

---

## 4. 维护规则（写进 `CONTRIBUTING.md`）

1. **新增一个库/资产 = 本文件加一行 + 对方 `LICENSE` 的关键信息**，否则 PR 不合并。
2. 只从**官方或上游**取许可文本，不从二手博客抄。
3. **版本号要写**（`v7.4.2` 而不是"pixi"）。License 会变，没版本号的声明等于没声明。
4. 引用了服务（API）也要登记（`§1.2`），并同步 `NETWORK_POLICY.md` 的域名表。
5. 每季度人工过一遍：上游有没有换许可、我们 pin 的版本是哪一版。

---

## 5. 机器辅助（可选，用于兜住遗漏）

```powershell
# 1) Gradle 依赖清单（用于核对本文件 §1.1 是否漏项）
Set-Location '<local-path>'
.\gradlew :app:dependencies --configuration releaseRuntimeClasspath > deps.txt
Get-Content deps.txt | Select-String -Pattern '^\+---|^\\---' | Select-Object -First 80

# 2) 前端库清单（本项目是手工放进 assets 的，必须人工核对）
Get-ChildItem 'app\src\main\assets\web\lib' -File | ForEach-Object {
  "{0,-32} {1,10:N0} B" -f $_.Name, $_.Length
}

# 3) APK 内实际的库（最终以这个为准）
#    unzip -l app-debug.apk | Select-String 'lib/|assets/web/lib'
```

**最终标准**：`§1.1` 表里列的每一项，都必须能在 APK 或 `dependencies` 输出里找到对应实体；
反过来，APK 里能找到的每个第三方文件，也都必须在 `§1.1` 里有一行。

---

## 6. 待确认清单（发布前必须清零）

| 项 | 状态 | 找谁/看哪 |
|---|---|---|
| 根 `LICENSE` | **已落盘**（2027-01-01，DS-16）：Apache-2.0 官方原文 11,358 B，LF，无 BOM，SHA-256 `CFC7749B96F63BD31C3C42B5C471BF756814053E847C10F3EB003417BC523D30`，取自 <https://www.apache.org/licenses/LICENSE-2.0.txt> | 根 `LICENSE`；`LICENSE_DRAFT.md` |
| 根 `NOTICE` | **未落盘**（可选；待项目版权人署名确定后由 Lead 决定） | 本文件 §3 |
| `cubism4.min.js` 的真实来源与版本 | **未确认**（文件无版权头/版本号） | 见 `OPENSOURCE_COMPLIANCE.md` §3 |
| llama.cpp pin 的 commit/tag | 已填本机树 HEAD `28148b5f06666bf44e0975f2980960672c1f94d9`（`LLAMA_VERSION` 1.1.0）；以构建时实际 pin 为准 | `scripts\build-llama.ps1` |
| ONNX Runtime 实际 AAR 版本 | **已填**：`onnxruntime-android:1.32.0` | `app\build.gradle.kts` |
| MindSpore Lite AAR 版本 | **已填**：`mindspore-lite-2.6.0.aar` | `app\libs\` |
| G2P 词典许可 | **未确认**（ja：`accent_dict.json` / `kana_phoneme.json`；zh：`zh_dict.json` 已进 APK，仓库内 `app/src/test/resources/zh_dict.json` 为单测副本） | 卡包内是否有 README/LICENSE，或问卡作者/词典来源方 |
| Qwen 模型卡是否带附加条款 | 需用户自行确认 | <https://huggingface.co/Qwen/Qwen3.5-4B> |
| 本应用是否属于 Live2D 定义的 "Expandable Application"（可换模型的应用不享受个人豁免） | **未确认、未申请**，影响**能否发布 APK**（不影响能否公开源码） | 见 `OPENSOURCE_COMPLIANCE.md` §2.3；官方入口 <https://www.live2d.com/en/sdk/license/expandable/> |
| 项目版权人署名 | 待用户定（根 `LICENSE` 附录模板保留官方占位 `Copyright [yyyy] [name of copyright owner]`，未改写） | `<你的名字或组织>` |
| RC04 云工具数据源 | **已登记**（§1.2：Open-Meteo、OSM Nominatim、Wikipedia、Frankfurter、和风天气、高德）；发布前请复核各服务条款与署名展示；`NETWORK_POLICY.md` 需按实际白名单同步 | DS-12 报告；`core/CloudTools.kt` 白名单 |
| 内置示例角色 HK416（Live2D）与内置本地语音模型 | **随构建产物（APK）打包**（构建期从 `-PlivettsSourceRoot` 同步，不入仓库）；其权利不在本项目 Apache-2.0 内，**发布前需用户确认有权分发**（与 Live2D Expandable 许可一并确认） | `assets/web/model_data.js`、`assets/web/live2d/hk416/*`、`vits/`（构建期） |
