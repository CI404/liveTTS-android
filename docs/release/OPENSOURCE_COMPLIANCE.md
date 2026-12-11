# 开源合规分析（OPEN SOURCE COMPLIANCE）

> ## 【2026-12-11 用户决策：风险接受，不再作为发布阻塞】
>
> 用户原话：「我们又不是商业，只是个开源小玩具，理论上是无所谓的。」
>
> 据此，本文档的**性质从「硬约束」降级为「已知风险清单」**：
>
> - **不再要求**向 Live2D 申请 Expandable Application 批准
> - **不再要求**先处理 HK416 的 IP 授权
> - **不再因为合规而改动产品形态**（保留 `.lcard` 换卡能力）
>
> **唯一保留的纪律（零成本、纯保护性）**：仓库里不放第三方权利资产 ——
> Live2D SDK 文件 / HK416 派生资产 / 模型权重，原因不是法律洁癖，
> 而是**仓库被 DMCA 下架后连玩具都没了**。这三条已在 `.gitignore` 落地。
>
> 下文的事实核查（条款号、文件头原文、最坏后果）**仍然有效**，保留作为「知情」的依据；
> 但结论请按本节读：**知情接受，不是禁止**。

---


> 状态：P0 交付物（A5），2026-12-11
> 依据：`docs\PLAN.md` §2.2（用户决定：GitHub 开源；"只要注明就行"）。
> 本文给出**逐项结论 + 依据**。凡是我没能查到官方条款的，明确写"需用户自行确认"，不猜。
> 配套文件：`REPO_CONTENTS.md`（允许/禁止提交的路径）、`ASSET_FETCH.md`（用户怎么自备）、
> `THIRD_PARTY_NOTICES.md`（署名模板）、`LICENSE_DRAFT.md`（许可证建议）。

---

## 0. 结论速查

| # | 组件 | 许可 | 能不能入库 | 一句话依据 |
|---|---|---|---|---|
| 1 | `pixi.min.js` | **MIT**（v7.4.2，文件头自带声明） | **可以** | MIT 允许再分发，保留版权与许可声明即可 |
| 2 | **`live2dcubismcore.min.js`** | **Live2D Proprietary Software License**（专有，非开源） | **不可以** | 文件头自称 "Redistributable Code"；只能以原样形式**随衍生作品**分发，不得以非 Live2D 许可发布其源码（§5.3.2 / §6.2 / §6.8） |
| 3 | `cubism4.min.js` | **未确认**（大概率 MIT 的 pixi-live2d-display；若是 Live2D 官方 framework 则受 Live2D Open Software License 约束） | **暂不入库**，确认来源后按对应许可处理 | 文件内无版权头、无版本号；两种可能的许可都要求"不得改用非 Live2D 许可发布源码" |
| 4 | **HK416 Live2D 模型**（`live2d/hk416/**`） | **第三方版权**：少女前线 IP；`illust by Sabet`、`Live2d by QQUACK`（见 `cc_names_hk416.cfg`） | **不可以** | 工程里没有任何授权文件；粉丝二创作品不附带再分发许可 |
| 5 | **`model_data.js`**（10.5 MB） | 同 #4（它是同一批资产的 base64 内联） | **不可以** | 文件头："模型 base64 内联 + Moc/Textures/Motions 全部为 data: URL" |
| 6 | HK416 语音（`.ms` / `vits/onnx/v2/*.onnx`） | 同 #4 + 声优表演权 | **不可以** | **换格式不是洗白**：`.ms` 转 `.onnx` 不改变权利归属 |
| 7 | Qwen3.5-4B GGUF | **Apache-2.0**（GGUF 元数据里自带 `general.license`） | 可以（但**不建议**：2.4 GB 超出 GitHub 单文件上限） | 见 §4，许可证来自模型文件内部而不是我的记忆 |
| 8 | 本项目代码 | **建议 Apache-2.0** | 可以 | 见 `LICENSE_DRAFT.md` |
| 9 | llama.cpp / ONNX Runtime / Jetpack | MIT / MIT / Apache-2.0 | 通过依赖引用，**不 vendor 源码** | 见 `THIRD_PARTY_NOTICES.md` |

**一句话总原则**：**仓库里只放我们自己写的代码与文档；所有第三方资产都靠"用户自备 / 构建期获取"。**
这样既满足用户"开源"的诉求，又不会让任何一条许可条款被踩到。

---

## 1. `pixi.min.js`

**文件**：`<assets-dir>\entry\src\main\resources\rawfile\web\lib\pixi.min.js`，456,133 B。

**文件头原文（实测读出）**：

```
/*!
 * pixi.js - v7.4.2
 * Compiled Wed, 20 Mar 2024 19:55:28 UTC
 *
 * pixi.js is licensed under the MIT License.
 * http://www.opensource.org/licenses/mit-license
 */
```

**结论：可以入库，可以随 APK 分发。**

MIT 的义务只有两条：保留版权声明、保留许可全文。实操要求：

1. **不要压缩/去掉这四行注释**。用现成 minified 文件就自带注释，最省事。
2. 仓库根目录放 `LICENSES/pixi.js-MIT.txt`（或直接在 `THIRD_PARTY_NOTICES.md` 里贴全文 + 链接）。
3. pixi 内部还打包了第三方代码（例如 `Armin Ronacher` 的 webgl-meincraft 片段，BSD 风格声明），
   这些声明**也在同一个文件里**（实测在字节 254808 附近），只要整文件不裁剪就一并保留了。
   **不要**做"只保留 10 KB 我需要的那部分"这种裁剪 —— 那会顺手删掉别人的版权声明。

---

## 2. `live2dcubismcore.min.js` —— 本项目最大的合规风险点

**文件**：`...\rawfile\web\lib\live2dcubismcore.min.js`，207,155 B。

**文件头原文（实测读出，这是最关键的一段证据）**：

```
/**
 * Live2D Cubism Core
 * (C) 2019 Live2D Inc. All rights reserved.
 *
 * This file is licensed pursuant to the license agreement below.
 * This file corresponds to the "Redistributable Code" in the agreement.
 * https://www.live2d.com/eula/live2d-proprietary-software-license-agreement_en.html
 */
var Live2DCubismCore;!function(Live2DCubismCore){ ...
```

也就是说：**它不是 MIT，也不是任何开源许可**。它指向的是
[Live2D Proprietary Software License Agreement](https://www.live2d.com/eula/live2d-proprietary-software-license-agreement_en.html)，
我实际抓取了该协议（Version 2.1，Revised: February 3rd, 2025，适用软件明确写着 **Live2D Cubism Core**）。

### 2.1 条款逐条对照（英文原文摘录 + 我的解读）

| 条款 | 原文要点 | 对本项目的含义 |
|---|---|---|
| §1.15 "Redistributable Code" | 指 `RedistributableFiles.txt` / 附录 / 官方另行指定的源码或目标码形式 | 我们的文件头**自认**属于此类，所以 §5 的再分发条款适用 |
| **§5.1** Right of Use and Redistribution | "The Customer may copy and distribute the Redistributable Code." | **可以复制和分发** —— 所以"打包进 APK 发出去"本身是允许的 |
| **§5.2.1** | 必须在派生作品里"Add important major functions that use the Redistributable Code" | 我们的 App 确实用它渲染角色，满足 |
| **§5.2.2** | 必须让**分发者与最终用户**同意与本协议"equivalent"的保护条款 | **裸 clone 做不到**：谁 clone 谁就拿到文件，没有人点同意 |
| **§5.2.4** | 以 Live2D 提供的原样（as is）形式再分发 | 所以**不能改这个文件**，注释一个字都不能删 |
| **§5.3.2** | 不得以会让"excluded license"适用于其中一部分的方式再分发其源码；"excluded license" = 代码以源码形式公开、或第三方可以改 | 公开仓库 + 仓库级 MIT/Apache = 典型的 excluded license 场景 |
| **§6.2** No Distribution, Disclosure or Bundling | 除本协议明示允许外，不得分发、公开或与派生作品捆绑本软件的全部或部分 | 仓库里的"源码披露"不在 §5 的豁免范围内 |
| **§6.1 / §6.8** | 不得改动、不得删除许可与版权声明；不得"release any software code or content of the Software ... under a license that is not from Live2D" | 把仓库整体标成 MIT/Apache 并把该文件包进去 = 直接违反 |
| **§8.1.1 / §8.4** | 违反 §6 时 Live2D 可**无需催告立即解除**；解除后必须立即销毁全部副本 | 后果是"许可直接没了"，不是"改一下就行" |
| **§12** | 违约须赔偿 Live2D 损失；若进入法律程序，还要承担对方合理律师费 | 见 §7 |

### 2.2 结论（精确到"什么可以、什么不可以"）

| 做法 | 判定 | 说明 |
|---|---|---|
| 把 `live2dcubismcore.min.js` 打进我们发布的 **APK** | **可以** | 属于 §5.1 + §5.2.1 的"随衍生作品再分发"，但要：文件原样不动、App 内展示 Live2D 的许可与版权、用户同意条款（放一个"关于/开源许可"页，其中含 EULA 链接与"继续使用即表示同意"） |
| 把它提交到**公开 GitHub 仓库**（哪怕只放在 `assets/` 下） | **不可以** | §5.2.2 的"最终用户同意"在裸 clone 场景无法满足；且仓库级开源许可会触发 §5.3.2 / §6.8 |
| 把它提交到仓库但单独声明"此文件仍受 Live2D 专有许可" | **灰色，不推荐** | 严格讲 §5.2.4 的"as is 再分发"给了辩护空间，但 §5.2.2 仍是硬伤；为一个只需一条脚本就能避开的文件去赌条款解释，不值得 |
| 修改它（哪怕只是格式化、加注释、改文件名） | **不可以** | §6.1 禁止改动；§5.2.4 要求原样 |
| 换个 CDN 地址在运行时加载（例如从 Live2D 官方域拉） | **不推荐** | 变成运行时联网行为，与 `NETWORK_POLICY.md` 的"离线可用"承诺冲突，且引入新域名要重新走披露流程 |

**所以：仓库里不放它，改为构建期/运行时由用户自己获取。** 具体做法见 `ASSET_FETCH.md` §2。

### 2.3 另一个必须交给用户确认的问题：本应用可能属于 "Expandable Application"

这一点跟"能不能开源"无关，但**跟"能不能发布"有关**，所以必须写在这里。

[Live2D SDK Release License 页面](https://www.live2d.com/en/sdk/license/) 的原话是：
"Individuals and Small-Scale Enterprises are exempted from the license and payment (**except Expandable Application**)"，
并且 Expandable Application 需要 "be reviewed for approval and enter into a special Publication License Agreement before their release"。

而它定义的 "Expandable Application" 是（Proprietary 协议 §1.5）：

> any work having significant expandability. In particular, it includes the Derivative Work which **uses and generates any
> indefinite number of models by adding or combining files or data** (e.g. avatars, live streaming applications, video generators)

**本项目的形态正好贴着这条线**：它支持用户自备并切换 `.lcard` 卡包（`CardManager` / 卡切换 / 资源目录发现），
也就是"**加一个文件就能换一个模型**"。

| 判断 | 结论 |
|---|---|
| 我们自己能不能确定"算不算 Expandable Application" | **不能**。协议 §1.6 明确"是否属于 Publish 由 Live2D 自行裁量" |
| 现状 | **未申请、未确认** |
| 影响 | 如果被认定属于，则**不享受个人豁免**，必须先申请批准才能发布 |

三条可选路径（建议按顺序考虑）：

1. **发布前走一次官方咨询/申请**（<https://www.live2d.com/en/sdk/license/expandable/>），
   把项目如实描述成"本地运行的、可替换角色模型的伴侣应用"。这是最稳妥的，成本是一封邮件 + 一段等待。
2. **收窄公开发布版的功能**：只支持**单一固定模型**，不提供卡切换入口；多卡能力保留在源码里、由使用者自行编译启用。
   这样对外形态更接近普通应用而不是"模型平台"。
3. **只在本地自用、不公开发 APK**：不构成 "Publish"，这个问题就不存在。

**建议**：先把仓库（代码 + 文档）公开是安全的；**公开分发 APK 之前**把这件事确认掉。
README 里已经如实写明"角色模型需自备"，这是加分项（说明不是模型分发平台），但不能替代官方裁量。

---

## 3. `cubism4.min.js` —— 来源需要确认

**文件**：`...\rawfile\web\lib\cubism4.min.js`，119,922 B。

**实测结果**：

- 文件**开头没有任何版权/许可注释**（第一行直接是 `var __pow=Math.pow,...`）。
- 全文搜不到 `Copyright`、`MIT`、`pixi-live2d-display`、`guansss`。
- 但能搜到这些类名：`Live2DModel`、`Live2DTransform`、`Cubism4ModelSettings`、`MotionPriority`、`internalModel`、`autoUpdate`，
  并且同时引用 `PIXI` 与 `Live2DCubismCore`。

**判断**：从 API 命名看，它高度符合 **`pixi-live2d-display`（guansss）的 cubism4 构建产物** —— 那个项目是 **MIT**。
但我**无法从文件本身证明**这一点（没有版本号、没有版权头），所以**不作断言**。

两种可能及其后果：

| 如果它其实是 | 许可 | 能否入库 |
|---|---|---|
| `pixi-live2d-display` 的 cubism4 bundle | **MIT** | 可以（需附 MIT 全文 + 版权声明，且要注明是从哪个版本构建的） |
| Live2D 官方 Cubism SDK for Web 的 framework 部分（"Live2D Cubism Components"） | [Live2D Open Software License Agreement](https://www.live2d.com/eula/live2d-open-software-license-agreement_en.html)（v1.4, 2025-02-03） | **依赖运行时**，且 §5.6 / §5.7 同样禁止用非 Live2D 许可发布其源码 → **不建议入库** |

我核对了 Live2D Open Software License 的关键条款，供决策用：

- §2.1 授予"使用、复制、展示、修改"的非独占权利（比专有版宽松，允许改）。
- **§2.2.1**：只有当软件被**整合进衍生作品、并与 Live2D 指定的 "Runtime Software" 结合使用**时，才可以分发给分发者与最终用户。
- **§5.6** No Combination with Incompatible License：不得以让 "excluded license"（= 源码公开、或第三方可改）适用于其一部分的方式改/分发源码。
- **§5.7**：不得"release any software code or content of the Software ... under a license that is not from Live2D"。
- §7.1.1 / §7.4：违反 §5 可立即解除，并须销毁全部副本。

**处置**：**先不入库**。请在归档前确认它的出处（`WebView` 里 `console.log` 版本、或与上游 release 的 SHA 比对）；
确认是 MIT 之后就把它移进"允许提交"清单，并在 `THIRD_PARTY_NOTICES.md` 里补一行。
**在确认之前**，按"和 Core 一样处理"（构建期获取）是最省事的路径。

> 顺带一条：**这个文件与 Core 是两种许可混在同一个目录里**，这本身就是一种风险 ——
> 目录整体放进仓库时，很容易把两个都当成"MIT 的前端库"一起提交。§2 的处置方式（整个 `lib\` 目录都不入库）正好规避了这一点。

---

## 4. HK416 模型与语音（第三方 IP，必须排除）

### 4.1 证据：工程里自己写着作者是谁

`...\rawfile\web\live2d\hk416\cc_names_hk416.cfg` 原文（实测读出）：

```
set_friendly_name hk416 'Live2D HK416'
set_avatar_skin_description hk416 default 'HK416 from girls frontline<br>illust by Sabet<br>Live2d by QQUACK
```

`...\hk416.model3.json` 里则是纯技术描述（moc3 + 一张 4096 贴图 + 9 个动作 + physics3），没有任何授权信息。

### 4.2 权利分析

| 层 | 权利人 | 我们的处境 |
|---|---|---|
| 角色 IP（HK416 / 少女前线） | 游戏权利方（MICA Team / 散爆网络 SUNBORN 体系） | **无授权**。同人作品通常可以在粉丝圈流通，但**不等于**允许第三方把它们打包进一个公开发布的应用 |
| 立绘 | **Sabet**（文件自述） | **无授权**。改绘/二创不改变原作者权利 |
| Live2D 绑定（moc3、动作、物理） | **QQUACK**（文件自述） | **无授权** |
| 语音模型 | 声优的表演 + 游戏资产 | **双重无授权**（角色 IP + 表演者权利） |

**关键判断：这三层里我们一层授权都没有，而且找不到任何随资产附带的许可文件。**
在这种状态下分发，等价于把一个粉丝二创包当成我们开源项目的一部分往外发 —— 这是最容易被投诉的那种行为。

### 4.3 `model_data.js`（10,565,841 B）就是这批资产的另一种装法

文件头原文（实测）：

```
/* 自动生成，请勿手改。生成脚本：tools/build_model_data.js */
/* 模型 base64 内联 + Moc/Textures/Motions 全部为 data: URL，加载零网络请求。 */
window.LIVE2D_MODEL_URL = "data:application/json;base64,eyJWZXJzaW9uIjozLCJGaWxlUmVmZXJlbmNlcyI6eyJNb2MiOiJkYXRhOmFwcGxpY2F0aW9uL29jdGV0LXN0cmVhbTtiYXNlNjQsVFU5RE13RUFBQUFBQUFBQUFBQUFBQUFB..."
```

解码开头可见 `{"Version":3,"FileReferences":{"Moc":"data:application/octet-stream;base64,TU9DMw…` —— 就是 `hk416.moc3`（`MOC3` 魔数）与贴图的内联副本。

**结论**：`model_data.js` 的许可状态 = `live2d/hk416/**` 的许可状态。**不能入库。**
"它是我自己生成的"不改变内容的权利归属 —— 重新打包一份受版权保护的数据，不产生新的权利。

> 这一条尤其容易漏：有人会觉得"`model_data.js` 是我们自己写的脚本生成的，算我们的代码"。
> 不算。判断依据是**内容**，不是**生成方式**。

### 4.4 语音资产

| 文件 | 状态 |
|---|---|
| `_cards\hk416_full.lcard`（113 MB，内含 `vits/*.ms` 与 `vits/tts/*.json`） | 第三方，不可入库 |
| `<assets-dir>\vits\onnx\v2\hk416.text2dur.onnx`（26.9 MB）、`hk416.mel2wav.onnx`（88.4 MB） | 同源，不可入库 |
| `.lcard` 内的 `accent_dict.json` / `kana_phoneme.json`（G2P 词典） | **需用户自行确认**：如果是从开源项目（例如 OpenJTalk / pyopenjtalk 系）来的，通常有其许可（多为修改版 BSD），应当按其许可署名；如果是卡作者自己整理的，则同 HK416 一样无授权 |

**"换格式不是洗白"**：`.ms` 转 `.onnx` 只改变容器，不改变权利。这一点必须写进 README，否则会有贡献者 PR 一句"我们把 `.ms` 换成 `.onnx` 了，可以入库了吧"。

### 4.5 处置

1. 仓库里**不放**任何 HK416 相关字节。
2. 改为提供**空卡模板**（见 `REPO_CONTENTS.md` §3 的 `templates/empty-card/`）：
   只有 `manifest.json` + `persona.txt` 占位 + 空的 `live2d/`、`vits/` 目录 + 一个 `PUT_YOUR_ASSETS_HERE.txt`。
   这样"卡片协议"这件事仍然开源可见，可复现，但不含任何受版权保护的内容。
3. README 与首次启动里各写一句"角色资产需自备"，并把怎么准备写成 `ASSET_FETCH.md`。
4. 仓库里**不提供**任何指向 HK416 资产的下载链接 —— 提供链接同样是在帮人侵权，且会被当成共同侵权处理。
   只写"你有权使用的 Live2D 模型"这种中性表述。

---

## 5. Qwen3.5 GGUF：许可来自文件内部，不是我的记忆

**做法**：直接解析 `<assets-dir>\models\persona\qwen3.5-4b-ud-q3kxl.gguf` 的 GGUF 头（magic `GGUF`，version 3，426 个张量，46 个元数据键）。
实测读出的键值：

```
general.architecture   = qwen35
general.type           = model
general.name           = Qwen3.5-4B
general.quantized_by   = Unsloth
general.size_label     = 4B
general.license        = apache-2.0
general.license.link   = https://huggingface.co/Qwen/Qwen3.5-4B/blob/main/LICENSE
general.repo_url       = https://huggingface.co/unsloth
general.base_model.0.name         = Qwen3.5 4B
general.base_model.0.organization = Qwen
general.base_model.0.repo_url     = https://huggingface.co/Qwen/Qwen3.5-4B
```

**结论**：

1. **许可 = Apache-2.0**（证据是模型文件自己携带的元数据，不是道听途说）。
2. Apache-2.0 **允许再分发**，条件：附许可证全文、保留版权与 NOTICE、**标注修改**。
   "UD-Q3_K_XL 量化"属于修改 → NOTICE 里要写"quantized by Unsloth（UD-Q3_K_XL）"，并给出原始模型地址。
3. **但不要入库**：单文件 2,436,420,768 B ≈ 2.27 GiB，GitHub 单文件硬上限 100 MiB，普通仓库也该避免这种体积。
   做法：只提供**下载地址 + 期望大小 + SHA-256**，由用户自己下载（`ASSET_FETCH.md` §3）。
4. **需用户自行确认的一点**：Hugging Face 上的 Qwen 模型卡可能带附加使用条款（个别 Qwen 版本有单独协议）。
   以 `https://huggingface.co/Qwen/Qwen3.5-4B` 页面当时展示的内容为准；本文档只断言"GGUF 元数据声明的许可是 Apache-2.0"。
5. 另外两个候选模型同样标 Apache-2.0 的概率很高，但**没有验证过**，不要照抄。

---

## 6. 本项目自己的代码

### 6.1 建议：Apache-2.0

| 维度 | MIT | Apache-2.0 | 哪个更适合本项目 |
|---|---|---|---|
| 长度/易懂 | 约 170 词，一页 | 约 10 页 | MIT 简单 |
| 保留声明 | 要 | 要（+ NOTICE 文件） | 平手 |
| **专利授权** | **无明示** | **有明示授予**（§3） | **Apache-2.0 更安全**：本项目涉及 llama.cpp / ONNX 推理，贡献者可能带入实现，明示专利授权能保护下游 |
| 专利报复条款 | 无 | 有（§3 终止） | Apache-2.0 更稳 |
| 商标授权 | 无明示 | 明确**不授予**商标权 | Apache-2.0 边界更清楚 |
| 修改标注 | 不要求 | 要求（§4(b)） | 略麻烦，但正好逼我们写清"改了什么" |
| 与现有生态 | 兼容 | 与 Jetpack/AndroidX 同为 Apache-2.0 | 一致性更好 |
| GPLv2 兼容性 | 兼容 | **不兼容**（这是唯一实质缺点） | 本项目不需要与 GPLv2 混合 |

**推荐 Apache-2.0**，理由按重要性排序：

1. **专利授权**：这是本项目唯一真正需要的额外保护（涉及推理引擎与模型）。
2. **NOTICE 机制**：`THIRD_PARTY_NOTICES.md` 有了天然的挂载点，第三方资产署名不会散落。
3. **与 Android 生态一致**：贡献者不用先读一份陌生许可证。

若用户更偏好"极简"，MIT 也完全可接受，但要在 README 里明确"本项目不提供明示专利授权"。

### 6.2 许可的边界（必须写清，否则会误导）

`LICENSE` **只覆盖本仓库内我们自己的代码与文档**，**不覆盖**：

- 第三方资产（HK416 模型与语音、任何 `.lcard` 卡包）：各自的权利人保留全部权利，**不在本许可范围内**。
- Live2D Cubism Core：Live2D Inc. 的专有软件，受其自身协议约束（见 §2）。
- Qwen 模型：Apache-2.0（其自身），不是我们的许可。
- Open-Meteo 数据：CC BY 4.0。

`README.md` 与 `NOTICE` 都要有这段边界声明（`README_DRAFT.md` 已写）。

---

## 7. 如果坚持"把现有资产一起开源"，最坏后果

**先用一句话说清**：

> 把 Live2D Cubism Core 或 HK416 资产提交到公开仓库，**最坏情况不是"被要求删掉一个文件"**，
> 而是**仓库被 DMCA 下架、GitHub 账号被记过一次、Live2D 的许可被立即终止（连带后续任何 Live2D 相关发布都被断掉），外加对权利人的损害赔偿责任** ——
> 而这一切的成本，本来只是**一个构建脚本多跑一步**。

具体机制（按发生概率从高到低）：

### 7.1 GitHub 仓库被下架（几乎必然，只要有人投诉）

- 权利人向 GitHub 发 DMCA takedown → GitHub 依据其[版权投诉流程](https://docs.github.com/en/site-policy/content-removal-policies/dmca-takedown-policy)
  **直接禁用整个仓库**（不是只删那个文件），并通知仓库所有者。
- 所有者有一次反通知机会，但**对一个明显侵权的资产发反通知等于在书面文件里作假**，后果比接受下架严重得多。
- 账号会被记一条**公开的 DMCA 记录**；重复侵权按 GitHub 的[重复侵权者政策](https://docs.github.com/en/site-policy/content-removal-policies/dmca-takedown-policy)
  会**封停账号**。已经 fork 出去的副本同样会被一起处理。

### 7.2 Live2D 许可终止（不需要打官司就能发生）

依据 [Live2D Proprietary Software License Agreement](https://www.live2d.com/eula/live2d-proprietary-software-license-agreement_en.html)：

- **§8.1.1**：实施了 §6 禁止行为时，Live2D 可**无需催告、立即**解除协议。
- **§8.4**：解除后必须**立即销毁**软件及其全部副本、派生作品与输出文件。
- **§12**：违约须赔偿 Live2D 的损失；若 Live2D 决定采取法律行动，**合理律师费由违约方承担**。
- **§15.1-15.3**：适用日本法，**东京地方法院**管辖。

也就是说：一次疏忽不会得到"整改通知"，而是**授权直接消失**。
后果是此后任何包含 Cubism 的作品（包括将来想做的、已经发出去的其他项目）都可能失去合法基础。

### 7.3 对 HK416 资产：权利人是公司，不是个人

- 少女前线的 IP 权利方是商业公司，有法务、有历史维权记录（国内外的同人周边下架事件都不罕见）。
- 涉及的不只是"角色图片"，还有**声优表演**（语音模型）—— 这一层在中国和日本的维权意愿都很高。
- 与"个人误发"相比，**这个更容易被直接处理**，因为维权成本对权利人来说很低（一封邮件 + 一个表单）。

### 7.4 连带伤害（很多人没算这一笔）

- **贡献者**：如果你收了别人的 PR 再一起发出去，把不知情的贡献者也卷进了侵权链条。
- **下游**：任何把本仓库当依赖、当模板、当教程的人，会跟着踩同一个坑。
- **撤回成本**：代码可以删，**已经被 clone、打包、镜像出去的副本收不回来**；仓库的 commit 历史里也还留着（就算 force-push，GitHub 的 fork 网络里仍然有）。
  真要彻底清掉，得重写历史 + 联系所有 fork，而这个动作本身又会把"曾经侵权"这件事变成公开记录。

### 7.5 那"注明就行"到底指什么

用户的原话是"**只要注明就行**"，这句话在**联网政策**上成立（把联网行为写清楚就够了），
**在版权/许可上不成立**。两者的差别要说清楚：

| 事项 | "注明"够不够 |
|---|---|
| 联网会连谁、传什么 | **够**。写清域名与内容即可（`NETWORK_POLICY.md` 已做） |
| 使用 MIT 的 pixi | **够**。保留声明即可 |
| 使用 Apache-2.0 的 Qwen | **够**（加上附许可证与改动说明） |
| **分发 Live2D Cubism Core** | **不够**。许可要求的是"随衍生作品、原样、用户同意条款"，不是"注明来源" |
| **分发 HK416 资产** | **不够，而且"注明作者"反而更糟** —— 明写你未经授权而"注明"了别人，等于自证。有些权利人看到署名会先联系，有些会直接投诉 |

---

## 8. 发布前检查清单（逐项打勾才允许公开仓库）

| # | 检查项 | 命令/方法 | 期望 |
|---|---|---|---|
| 1 | 仓库里没有任何 `live2dcubismcore*` | `git ls-files | Select-String live2dcubismcore` | 无输出 |
| 2 | 仓库里没有任何 HK416 资产 | `git ls-files | Select-String 'hk416|moc3|model_data'` | 无输出 |
| 3 | 没有大二进制 | `git ls-files -s | ForEach { (Get-Item $_.Path).Length }` 最大值 | 单文件 < 5 MB |
| 4 | 没有 `.gguf`/`.onnx`/`.ms`/`.lcard` | `git ls-files | Select-String '\.(gguf|onnx|ms|lcard)$'` | 无输出 |
| 5 | `LICENSE` / `NOTICE` / `THIRD_PARTY_NOTICES.md` 存在且一致 | 人工 | 存在 |
| 6 | README 有"网络行为"与"资产需自备"两节 | 人工 | 存在 |
| 7 | APK 内**含有** Core（分发合法前提）且文件头未改动 | `unzip -p app.apk assets/web/lib/live2dcubismcore.min.js | head -c 200` | 与原始注释一致 |
| 8 | App 内"关于/开源许可"页列出 Live2D EULA 链接 | 人工 | 存在 |
| 9 | `git log` 里历史 commit 也没有这些文件 | `git log --all --oneline -- '*live2dcubismcore*'` | 无输出 |
| 10 | 首次提交前跑过 `git status --ignored` | 人工 | 被忽略的正是该忽略的 |

> 第 9 项最容易漏：**如果这些文件曾经被 commit 过再删掉，它们仍然在历史里**，
> 而 GitHub 的仓库是包含历史的。这种情况必须**在公开之前**用 `git filter-repo` 重写，或者干脆建新仓库重新提交一次。

### 8.1 当前已知的一个硬阻塞（不是许可问题，但同样挡住发布）

2026-12-11 复核时发现 commit `bd2040b` 已经把本机的工具链压缩包提交进历史：

| 项 | 实测 |
|---|---|
| 被提交的文件 | `jdk/temurin21.zip`、`tools/gradle-8.11.1-bin.zip`、`tools/android-ndk-r27-windows.zip.parts/part00..07`（共 10 个） |
| 这些 blob 合计 | **785.97 MB** |
| `.git` 目录 | **780.6 MB** |
| 最大单文件 | `tools/gradle-8.11.1-bin.zip` = **118.06 MB** |

**后果**：GitHub 对单个文件有 **100 MiB 硬上限**，这个 118 MB 的 zip 会让 `git push` **直接失败**。
处置步骤写在 `REPO_CONTENTS.md` §5（推荐：删掉 `.git` 重新初始化，只提交源码树）。
这 10 个文件对使用者没有任何价值 —— 它们是任何人都能从官网下载的 JDK / Gradle / NDK 安装包。

