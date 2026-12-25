# 第三方组件与许可（THIRD PARTY NOTICES）

> 状态：模板 + 已填条目（A5），2026-12-11
> 用法：
> 1. 发布时把本文件**原样**放在仓库根目录（或 `THIRD_PARTY_NOTICES.md`），并从 `README.md` 链接过来。
> 2. 应用内"设置 -> 关于 -> 开源许可"页也要能读到同一份内容（可以打包成 assets 里的纯文本）。
> 3. **每次新增依赖/资产都在这里加一行**，PR 里少这一行不算完成。
> 依据：`OPENSOURCE_COMPLIANCE.md`。

---

## 0. 边界声明（**放在最前面，最容易被误解的是这个**）

- 本文件列出的是**本项目使用/引用**的第三方组件与数据。
- **本项目的 `LICENSE`（Apache-2.0）只覆盖本仓库内我们自己的代码与文档**，
  **不覆盖**下列任何第三方组件、模型或角色资产；它们的权利归各自权利人，受各自条款约束。
- **本仓库不包含**任何角色模型、角色语音、角色卡或 Live2D Cubism 运行时文件。
  这些资产需使用者自行准备（见 `ASSET_FETCH.md`），其许可与合法性由使用者自行负责。

---

## 1. 依赖清单

### 1.1 随 APK 分发的组件

| # | 组件 | 版本（实测/声明） | 许可 | 用途 | 归属与声明义务 |
|---|---|---|---|---|---|
| 1 | **pixi.js** | **v7.4.2**（文件头实测） | **MIT** | WebView 内的 2D 渲染 | 保留文件头注释与 MIT 全文 |
| 2 | **pixi-live2d-display**（cubism4 构建） | **待确认**（原文件无版权头） | **MIT**（待确认来源后确认） | Cubism 4 模型在 pixi 上渲染 | 附 MIT 全文 + 版权声明 + 使用版本 |
| 3 | **Live2D Cubism Core** | 文件头 `(C) 2019 Live2D Inc.` | **[Live2D Proprietary Software License](https://www.live2d.com/eula/live2d-proprietary-software-license-agreement_en.html)**（专有，**非开源**） | moc3 模型解析与绘制 | **必须以原样形式随应用分发**，不得修改；应用内展示该协议与版权；**不随仓库源码分发** |
| 4 | **llama.cpp** | 见 `scripts\build-llama.ps1` 里 pin 的 tag/commit | **MIT** | 端侧 LLM 推理（NDK 编译为 `libllama.so`） | 保留版权与 MIT 全文；注明是否修改（本项目有 JNI 层与裁剪） |
| 5 | **ONNX Runtime**（Android） | 见 `app\build.gradle.kts` 实际版本 | **MIT** | TTS 两段式 ONNX 推理 | 保留版权与 MIT 全文 |
| 6 | **AndroidX / Jetpack Compose / Material 3** | 见 Gradle 依赖（`androidx.*`） | **Apache-2.0** | UI 与生命周期 | 保留 NOTICE（AndroidX 自带） |
| 7 | **Kotlin / kotlinx.coroutines** | 见 Gradle | **Apache-2.0** | 语言与协程 | 同上 |
| 8 | **Android Gradle Plugin / Gradle wrapper** | Gradle 8.11.1（见 `tools\gradle-8.11.1-bin.zip`） | **Apache-2.0** | 构建 | 仅在构建期使用，不进 APK |

**2.1.0 新增（2026-12-26，并入 GPT 分支）**

| 组件 | 版本 | 许可 | 用途 | 声明义务 |
|---|---|---|---|---|
| **MindSpore Lite**（`app/libs/mindspore-lite-2.6.0.aar`，arm64-v8a / armeabi-v7a 原生库） | 2.6.0 | Apache-2.0（MindSpore 项目；**发布前请复核 AAR 的许可/再分发条款**） | 角色卡内 `.ms` 语音（text2dur / mel2wav） | 保留版权与 Apache-2.0 全文；来源 <https://www.mindspore.cn/lite/docs/en/r2.6.0/use/downloads.html>；AAR SHA-256 `466B66DD54D36C4CA025C695D69263AE6AF0191654CFE95C668CEEF7CD6CC21F` |
| **liveTTS 鸿蒙渲染引擎**（`app/src/main/assets/character/engine.bundle.js`、`pmx.html`） | 与鸿蒙 2.0.1 工程同步 | 本项目自研代码（Apache-2.0，同本仓库） | PMX / glTF / GLB / Spine 场景渲染 | 仅引擎代码，不含角色素材；随仓库代码许可 |

### 1.2 运行时调用的服务（不是分发，但必须署名）

| # | 服务 | 许可 | 用途 | 声明义务 |
|---|---|---|---|---|
| 9 | **Open-Meteo**（`api.open-meteo.com`） | 数据 **CC BY 4.0**；其服务器代码为 AGPLv3（**本项目不分发其代码**） | 实况天气 | **必须在展示天气数据处放链接**（官方要求原文："You must include a link next to any location Open-Meteo data are displayed"）：`Weather data by Open-Meteo.com` -> <https://open-meteo.com/> |
| 10 | **GeoNames**（经 Open-Meteo 的 geocoding 提供） | **CC BY 4.0** | 城市名 -> 坐标；内置城市表数据 | 署名 GeoNames（<https://www.geonames.org/>）+ CC BY 链接 |

> AGPL 的说明：AGPLv3 是"网络使用即分发"的许可，但它约束的是**运行该服务器代码的人**。
> 我们只是**调用它的公开 HTTP API**，不复制、不修改、不分发其代码，因此不构成对其代码的衍生。
> 如果将来有人**自建** Open-Meteo 服务，那么那个自建部署要遵守 AGPLv3。

### 1.3 用户自备、**不在本项目许可范围**的资产

| # | 资产 | 许可 | 说明 |
|---|---|---|---|
| 11 | 角色 Live2D 模型（`.moc3` / 贴图 / 动作） | **各自权利人** | 本项目不提供、不指向任何具体角色。请使用你有权使用的模型 |
| 12 | 角色语音模型（VITS `.onnx` / `.ms`） | **各自权利人**（含表演者权利） | 同上 |
| 13 | 角色卡 `.lcard`（含人格文本、台词库、立绘） | **各自权利人** | 同上 |
| 14 | Qwen3.5-4B GGUF（Unsloth UD-Q3_K_XL 量化） | **Apache-2.0**（模型元数据 `general.license` 自述） | 不随仓库分发。使用者需自行下载并遵守 Apache-2.0 与模型卡附加条款；量化属修改，需注明 |
| 15 | G2P 词典（`accent_dict.json` / `kana_phoneme.json`） | **需用户自行确认** | 若来自 OpenJTalk / pyopenjtalk 系，通常为修改版 BSD，需按其条款署名 |
| 16 | 城市表 `cities.tsv` 的坐标数据 | 由数据来源决定（GeoNames 为 CC BY 4.0） | 收集时记录来源 |

---

## 2. 需要贴全文的三份许可（模板）

> MIT 与 Apache-2.0 的**完整原文**请从官方站点复制，不要手打：
> - MIT：<https://opensource.org/license/mit>
> - Apache-2.0：<https://www.apache.org/licenses/LICENSE-2.0>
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

### 2.2 Apache-2.0（AndroidX / Kotlin / Qwen 模型）

```
                                 Apache License
                           Version 2.0, January 2004
                        http://www.apache.org/licenses/

   [完整原文，从 https://www.apache.org/licenses/LICENSE-2.0 复制]
```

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
  - AndroidX / Jetpack Compose (Apache-2.0), Copyright The Android Open Source Project
  - Open-Meteo weather data (CC BY 4.0), https://open-meteo.com/
  - GeoNames data (CC BY 4.0), https://www.geonames.org/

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
Set-Location '<repo>'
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
| `cubism4.min.js` 的真实来源与版本 | **未确认**（文件无版权头/版本号） | 见 `OPENSOURCE_COMPLIANCE.md` §3 |
| llama.cpp pin 的 commit/tag | 待 A1 补 | `scripts\build-llama.ps1` |
| ONNX Runtime 实际 AAR 版本 | 待 A1 补 | `app\build.gradle.kts` |
| G2P 词典许可 | **未确认** | 卡包内是否有 README/LICENSE，或问卡作者 |
| Qwen 模型卡是否带附加条款 | 需用户自行确认 | <https://huggingface.co/Qwen/Qwen3.5-4B> |
| 本应用是否属于 Live2D 定义的 "Expandable Application"（可换模型的应用不享受个人豁免） | **未确认、未申请**，影响**能否发布 APK**（不影响能否公开源码） | 见 `OPENSOURCE_COMPLIANCE.md` §2.3；官方入口 <https://www.live2d.com/en/sdk/license/expandable/> |
| 项目版权人署名 | 待用户定 | `<你的名字或组织>` |
