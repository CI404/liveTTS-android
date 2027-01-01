# 仓库内容边界（REPO CONTENTS）

> 状态：P0 交付物（A5），2026-12-11
> **同步说明（2027-01-01，DS-16）**：本文的规则（哪些路径可提交 / 禁止提交第三方资产）仍然有效；以下事实性描述已随仓库演进而过时，以实际仓库为准：① Gradle wrapper（`gradlew`、`gradlew.bat`、`gradle/wrapper/**`）**现已入库**；② `.gitignore` 已扩充为覆盖构建产物、第三方资产（Live2D Cubism Core、角色模型/卡/语音、GGUF/ONNX 等）、本地工具链、签名密钥等（见仓库根 `.gitignore`，本文 §2 为早期建议稿）；③ 仓库根 **`LICENSE` 已落盘**（Apache-2.0 官方原文，2027-01-01，DS-16），`NOTICE` 尚未落盘（可选）；④ 当前版本 3.0.0 / versionCode 9，第三方组件清单见 `docs/release/THIRD_PARTY_NOTICES.md`（已更新 MindSpore Lite / ONNX Runtime / Miuix 等）。本文 §3 起的其余内容保留作历史参考。
> 结论依据见 `OPENSOURCE_COMPLIANCE.md`。本文只回答一个问题：**哪些路径可以 `git add`，哪些绝对不行。**
> 一句话：**仓库 = 我们自己写的代码 + 文档 + 空卡模板；其余全部靠"用户自备 / 构建期获取"。**

---

## 1. 一张表决定要不要提交

### 1.1 允许提交（放行）

| 路径 | 内容 | 备注 |
|---|---|---|
| `app/src/main/java/**` | Kotlin 源码（含 `net/`、`weather/`、`reminder/`） | 我们自己的代码 |
| `app/src/main/res/**` | 应用图标、字符串、主题 | 图标必须是自制或明确可商用的（**不要**用角色图的截图当图标） |
| `app/src/main/AndroidManifest.xml` | 清单 | |
| `app/src/main/assets/weather/cities.tsv` | 内置城市表 | GeoNames 数据 CC BY 4.0，需署名 |
| `app/src/main/assets/templates/empty-card/**` | **空卡模板**（见 §3） | 不含任何第三方资产 |
| `app/src/main/assets/web/**` | **只允许**我们自己的前端代码：`index.html`、`app.js`、`style.css` | **不含** `lib/`、`model_data.js`、`live2d/` |
| `app/build.gradle.kts`、`build.gradle.kts`、`settings.gradle.kts`、`gradle.properties` | 构建配置 | |
| `gradle/wrapper/**`、`gradlew`、`gradlew.bat` | Gradle wrapper | **当前仓库里还没有**（见 §5） |
| `native/CMakeLists.txt`、`native/llama_jni.cpp`、`native/*.cmake` | 我们写的 JNI 与构建脚本 | |
| `scripts/**` | PowerShell 构建/下载脚本 | 不含二进制 |
| `probe/*.py`、`probe/*.md` | A2 的 Python 参考实现 | `probe/out/`、`probe/.pylibs/` 排除 |
| `docs/**` | 全部文档 | 本文所在目录 |
| `LICENSE`、`NOTICE`、`THIRD_PARTY_NOTICES.md`、`README.md`、`CONTRIBUTING.md`、`.editorconfig`、`.gitattributes`、`.gitignore` | 仓库元文件 | |

### 1.2 禁止提交（黑名单，逐条都有理由）

| 路径 / 模式 | 为什么 | 依据 |
|---|---|---|
| `app/src/main/assets/web/lib/live2dcubismcore.min.js`（任何位置的同名文件） | Live2D 专有许可，不得以仓库源码形式披露 | `OPENSOURCE_COMPLIANCE.md` §2 |
| `app/src/main/assets/web/lib/cubism4.min.js` | 来源未确认，两种可能的许可都禁止改用非 Live2D 许可发布 | §3 |
| `app/src/main/assets/web/model_data.js` | 内容是 HK416 资产的 base64 | §4.3 |
| `app/src/main/assets/web/live2d/**` | HK416 模型（moc3 / 贴图 / 动作 / 物理） | §4 |
| `**/*.moc3`、`**/*.model3.json`、`**/*.physics3.json`、`**/*.motion3.json` | 同上（模型数据） | §4 |
| `**/hk416*`、`**/xya*`（任何大小写） | 两个角色卡都是第三方 IP | §4 |
| `**/*.lcard`、`**/*.lcard.zip` | 卡包里打包了模型 + 语音 + 立绘 | §4.4 |
| `**/*.gguf` | 2.4 GB，且 GitHub 单文件上限 100 MiB | §5 |
| `**/*.onnx`、`**/*.ms` | HK416 语音模型的导出物 | §4.4 |
| `vits/**`、`models/**`、`_cards/**` | 存放上述资产的目录 | §4 |
| `assets-link/**` | 指向外部资产目录的符号链接/挂载点 | 已有 `.gitignore` 条目 |
| `jdk/**`、`tools/**` | 本地工具链压缩包（实测 `tools/` 共 **569.5 MB**） | 见 §5 |
| `native/llama.cpp/**` | 上游源码，应用 submodule 或构建期获取 | 见 §5 |
| `*.apk`、`*.aab`、`*.so`（`jniLibs/` 除外）、`build/`、`.gradle/` | 构建产物 | 已有 `.gitignore` 条目 |
| `probe/out/**`、`probe/.pylibs/**` | 中间产物与第三方 Python 包 | 已有 `.gitignore` 条目 |
| 任何 > 5 MB 的单个文件 | 体积 + 大体都是资产 | 例外需在 PR 里说明 |

---

## 2. `.gitignore` 建议（完整版，可直接替换现有文件）

现有 `.gitignore` 只有 21 行，**没有覆盖第三方 SDK / 角色资产 / 本地工具链**，必须补。
建议内容如下（保留原有条目，新增部分带注释说明为什么）：

```gitignore
# ---------- 构建产物 ----------
build/
.gradle/
local.properties
*.apk
*.aab
*.so
!app/src/main/jniLibs/**
captures/
.externalNativeBuild/
.cxx/

# ---------- IDE / 系统 ----------
.idea/
*.iml
.DS_Store
Thumbs.db

# ---------- 子项目临时区 ----------
probe/.venv/
probe/out/
probe/.pylibs/
native/llama.cpp/
assets-link/**

# ---------- 本地工具链（不进仓库，见 docs/release/REPO_CONTENTS.md §5） ----------
jdk/
tools/
scripts/logs/

# ================================================================
# 以下为第三方资产 / 专有 SDK 黑名单。
# 这些文件放错位置的代价是"整个仓库被 DMCA 下架"，不是"多了点无关文件"。
# 理由见 docs/release/OPENSOURCE_COMPLIANCE.md §2 / §4。
# ================================================================

# Live2D Cubism Core（专有，不得以仓库源码形式披露）
**/live2dcubismcore*.js
**/live2dcubismcore*.wasm
**/live2dcubismcore*.d.ts

# 来源未确认的 Cubism 运行时适配层（确认是 MIT 的 pixi-live2d-display 后可移除本行）
**/cubism4*.js
**/cubism2*.js

# 角色模型与动作（HK416 = 少女前线 IP，illust by Sabet / Live2D by QQUACK）
**/model_data.js
**/*.moc3
**/*.model3.json
**/*.physics3.json
**/*.motion3.json
**/*.4096/
**/hk416*
**/xya*

# 角色卡（内含模型 + 语音 + 立绘）
**/*.lcard
**/*.lcard.zip

# 语音模型（.ms 与 .onnx 同源）
**/*.gguf
**/*.onnx
**/*.ms
**/*.bin
!app/src/main/assets/weather/**
vits/
models/
_cards/

# 万一有人把大贴图直接放进 res/（>1 MB 的 PNG 基本都是立绘）
app/src/main/res/drawable*/**/char_*.png
```

### 2.1 三条使用注意

1. **不要用 `*.js` 这种宽泛通配**去挡第三方库 —— 会把我们自己的 `app.js` 一起挡掉。
   上面的规则都用**文件名特征**（`live2dcubismcore*`、`cubism4*`、`model_data.js`），不会误伤。
2. **`**/*.bin` 有例外**：`ONNX` 的测试向量是 `.bin`，但那些本来也不该入库，所以不需要例外；
   `!app/src/main/assets/weather/**` 是为了将来放城市表之类的小数据留的口子。
3. `gitignore` 只对**未跟踪**文件生效。**已经被 commit 过的文件即使加了 ignore 也还在历史里**（见 §6）。

---

## 3. 空卡模板（仓库里唯一允许出现的"角色"）

目的：让"卡片协议"这件事可验证、可复现，但**不含任何第三方内容**。

```
app/src/main/assets/templates/empty-card/
├── manifest.json          # 协议示例（version 1，字段齐全，指向空目录）
├── persona.txt            # 5 行占位人格，明确写着"替换成你自己的角色卡"
├── lines.json             # {"lines": []} 之类的空结构
├── live2d/
│   └── PUT_YOUR_MODEL_HERE.txt
└── vits/
    └── PUT_YOUR_VOICE_HERE.txt
```

`manifest.json` 直接复用 `docs\assets\LCARD_SPEC.md` 里的 v1 结构：

```json
{
  "format": "lcard",
  "version": 1,
  "id": "mycard",
  "name": "My Character",
  "subtitle": "replace me",
  "contents": {
    "live2d": { "entry": "live2d/model.model3.json" },
    "vits":   { "dir": "vits", "sampleRate": 22050 },
    "persona": "persona.txt",
    "lines": "lines.json"
  }
}
```

**模板里禁止出现**：任何 `.png` 立绘、任何 `moc3`、任何语音、任何真实角色名。

---

## 4. 提交前自检（复制粘贴就能跑）

```powershell
Set-Location '<local-path>'

# 1) 三个必查黑名单
git ls-files | Select-String -Pattern 'live2dcubismcore|cubism4|model_data\.js'
# 期望：无输出

# 2) 角色资产
git ls-files | Select-String -Pattern 'hk416|xya|\.lcard$|\.moc3$|\.model3\.json$|\.motion3\.json$'
# 期望：无输出

# 3) 大模型
git ls-files | Select-String -Pattern '\.(gguf|onnx|ms|bin)$'
# 期望：无输出（assets\weather 下的小 json/tsv 不算）

# 4) 单个文件体积
git ls-files | ForEach-Object {
  if (Test-Path -LiteralPath $_) {
    $len = (Get-Item -LiteralPath $_).Length
    if ($len -gt 5MB) { "{0,10:N1} MB  {1}" -f ($len/1MB), $_ }
  }
}
# 期望：无输出

# 5) 被忽略的到底是些什么（人工扫一眼，确认该忽略的都忽略了）
git status --ignored --short | Select-String '^!!'
```

任何一项出现意外输出，**先停下来查清楚**，不要"先提交再删"。

---

## 5. 已经发生的体积事故（**必须在公开之前处理**）

> 这一节在 2026-12-11 复核时发现情况有变化：这些文件**已经被提交进历史了**，不再是"未跟踪"。
> 处置方式因此从"加 .gitignore"升级为"改写历史"。

### 5.1 实测现状

| 项 | 值 | 说明 |
|---|---|---|
| 引入的 commit | `bd2040b`（"docs: A2 TTS 规格与探针 / A3 ..."） | `git log --diff-filter=A -- tools/gradle-8.11.1-bin.zip` 可复现 |
| 被提交的文件数 | **10 个** | `jdk/temurin21.zip` + `tools/gradle-8.11.1-bin.zip` + `tools/android-ndk-r27-windows.zip.parts/part00..07` |
| 这些 blob 在 HEAD 树里的合计大小 | **785.97 MB** | `git cat-file -s` 逐个求和 |
| `.git` 目录当前大小 | **780.6 MB** | 也就是说这个仓库已经有 780 MB 的历史 |
| **单个最大文件** | **`tools/gradle-8.11.1-bin.zip` = 118.06 MB** | **超过 GitHub 的 100 MiB 单文件硬上限** |

### 5.2 两个硬后果

1. **推不上去**：GitHub 对单个文件有 **100 MiB** 硬上限，`gradle-8.11.1-bin.zip`（118.06 MB）会被直接拒绝，
   `git push` 报 `remote: error: GH001: Large files detected` 之类错误。这不是"慢"，是**失败**。
2. **即使推上去也不能要**：800 MB 的仓库会让 clone 变成一场灾难，而这 10 个文件
   **对使用者毫无价值**（它们只是本机下载的 JDK / Gradle / NDK 压缩包，任何人都能从官网拿到）。

另外，这些工作区文件当前还显示为 ` M`（已跟踪且被改动），说明本地还在继续写入/续传；
**不要**在这种情况下 `git add` 它们的最新版本，否则历史里会多出更大的 blob。

### 5.3 处置（按推荐顺序，三选一）

**方案 A（最推荐，成本最低）：删掉 `.git`，重新初始化**

```powershell
Set-Location '<local-path>'
# 1) 先把 .gitignore 改好（见 §2），关键是把 jdk/ 与 tools/ 挡掉
# 2) 确认工作区里没有该入库的东西被误删后，重建仓库
Remove-Item -Recurse -Force .git
git init -b main
git add .
git commit -m "chore: initial commit (source only, no third-party assets)"
```

优点：一步到位，历史干净，仓库预计只有几 MB。
代价：丢掉那 2 个 commit 的历史（`5a53a54` 初始化 + `bd2040b` 文档）。**这两个 commit 的历史价值远小于 780 MB 的代价。**

**方案 B：用 `git filter-repo` 精确剔除（保留历史）**

```powershell
pip install git-filter-repo
git filter-repo --path jdk --path tools --invert-paths
# 之后重新 add remote 并 force-push（只能对还没公开的仓库这么做）
```

代价：需要装工具、要 force-push；如果仓库已经公开过，**别人的 fork 与镜像里仍然有这些 blob**。

**方案 C：建一个全新的空仓库，只推干净的工作树**

不改本地 `.git`，另建一个干净目录、复制工作树（排除 `jdk/`、`tools/`、`.git/`），在那里 `git init` 再推。
好处是本地这份带历史的仓库还能留作备份。

### 5.4 无论选哪个方案，先做这三件事

1. 按 §2 的 `.gitignore` 把 `jdk/`、`tools/`、`scripts/logs/` 挡掉。
2. 跑一遍 §4 的五条自检，确认没有别的意外文件。
3. 确认 `git ls-files | Select-String '^(jdk|tools)/'` **无输出**。

---

### 5.5 另一个**当前存在**的构建缺口（不要假设它已经修好）

- 仓库里**没有** `gradlew.bat`、`gradlew`、`gradle/wrapper/`、`gradle.properties`（2026-12-11 复核仍不存在），
  而 `scripts\build-apk.ps1` 需要 `$RepoRoot\gradlew.bat`。
- 也就是说**现在 clone 下来是构建不了的**。A1 需要补 wrapper（`gradle wrapper --gradle-version 8.11.1`），
  并把 `gradle.properties` 里的 JDK/SDK 路径改成"从环境变量或本地文件读"，**不能写死本机的 `<local-path>`**。
- README 里不能假设这些已经存在（见 `README_DRAFT.md` §4 的"若脚本名有变请参考 scripts/"措辞）。


---

## 6. 如果这些文件已经进过历史

`git rm --cached` + 加 `.gitignore` **不能**把文件从历史里去掉。公开之前必须确认：

```powershell
# 历史上有没有出现过禁用文件
git log --all --oneline -- '*live2dcubismcore*' '*model_data.js*' '*hk416*' '*.gguf'
# 期望：无输出
```

有输出的话三选一：

1. **推荐：建一个全新仓库，只提交当前干净的工作树。** 最省事、最干净，代价是丢掉旧 commit 历史。
2. `git filter-repo --path-glob '*live2dcubismcore*' --invert-paths` 重写历史，然后 force-push。
3. 如果已经公开过：删仓库重建**也收不回别人的 fork 与镜像**，此时应当主动在 README 里说明并联系权利人，而不是假装没发生。

---

## 7. 一句话给贡献者

放到 `CONTRIBUTING.md` 里就够：

> 本仓库不包含任何第三方角色资产，也不包含 Live2D Cubism SDK 的运行时文件。
> 提 PR 时请勿附带：`*.moc3`、`model_data.js`、`live2dcubismcore*.js`、`*.lcard`、`*.gguf`、`*.onnx`。
> 需要在本机跑起来，请按 `docs/release/ASSET_FETCH.md` 自备资产。这类 PR 会被直接关闭，不是不礼貌，是必须。
