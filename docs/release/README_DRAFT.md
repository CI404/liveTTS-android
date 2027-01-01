# README 草稿（面向 GitHub）

> 状态：P0 交付物（A5），2026-12-11
> **已被取代（2027-01-01，DS-16）**：仓库根 `README.md` 已按 V3 / RC04 重写（当前版本 3.0.0 / versionCode 9，含 RC04 对齐进展与已知差异）。本文是 2026-12-11 的早期草稿，仅保留作历史参考；其中 v2.x 口径（如"不提供预编译 APK"、旧版本号、旧资产路径/命令）以根 `README.md`、`docs/release/RELEASE_NOTES_v3.0.0.md` 与实际 `scripts/` 为准。
> 说明：本文是**草稿**，定稿前请补齐标记为 `<...>` 的部分（作者名、仓库地址、许可年份）。
> 复制到仓库根目录时改名 `README.md`，并把 `<你的名字或组织>` 等占位符替换掉。
> 内容依据：`docs\PLAN.md`、`docs\network\NETWORK_POLICY.md`、`docs\release\OPENSOURCE_COMPLIANCE.md`。

---

# liveTTS-Android

把「端侧 AI 角色伴侣」搬到 Android：**对话、语音、立绘全部在本机完成**，
不联网也能用。天气是唯一需要联网的功能，默认由你在首次启动时决定开不开。

> **重要：本仓库不含角色资产，也不含 Live2D 运行时。**
> clone 下来**默认跑不起来** —— 你需要自己准备模型文件。见下方[「准备工作：你必须自备的资产」](#准备工作你必须自备的资产)。

---

## 它能做什么

| 能力 | 说明 |
|---|---|
| **离线对话** | llama.cpp（JNI）在本机跑量化 LLM，默认 Qwen3.5-4B UD-Q3_K_XL。对话内容不经过任何网络 |
| **本地日语语音** | VITS（ONNX Runtime）两段式推理 `text2dur` -> `mel2wav`，`AudioTrack` 串行播放，22.05 kHz |
| **Live2D 立绘** | WebView 里跑 pixi.js + Cubism 4，模型与贴图全部内联为 `data:` URL，**零网络请求** |
| **系统闹钟/提醒** | `AlarmManager` 精确闹钟 + 通知渠道；锁屏可弹（这是 Android 相对 HarmonyOS 的实质增量） |
| **天气（可选）** | 联网查实况天气，经角色口吻说出"今天几度、要不要带伞"；拿不到就说看不见，**绝不编造** |

**设计原则**：能力靠代码，人格靠模板。确定性的事（时间、天气、电量、提醒）不交给模型，
因为它们会编。

---

## 网络行为（请先看这一节）

1. **默认什么都不连**：对话、语音、立绘、闹钟全部在本机完成，不联网一样能用。
2. 联网只为四件事，且**只有前两件需要你同意**：
   - **查天气** -> `api.open-meteo.com`。发送一个**已四舍五入到 0.1 度（约 11 公里）的坐标**，换回温度与天气现象。默认 30 分钟内最多一次。
   - **城市名转坐标** -> `geocoding-api.open-meteo.com`。只在你输入城市名并点"查找"时发送**你输入的城市名**。
   - **版本检查** -> `api.github.com`。**默认关闭**，打开后最多 24 小时一次。
   - **模型下载** -> `huggingface.co`。**只在你手动点"下载"时**，这是唯一会传大量数据的行为。
3. **永远不会离开这台手机的**：对话内容、语音、角色卡内容、精确位置（比城市更细的坐标）、设备标识、通讯录/照片/剪贴板/应用列表。
4. **不做的**：崩溃上报、统计、遥测、广告、推送。**一个都没有。**
5. **必须说清的**：任何联网请求对方都能看到你的公网 IP —— 这是网络的基本事实，我们不假装它不存在。除此之外不发送任何能指向个人的信息。
6. 设置里有独立的开关，全部关掉就是纯离线应用（能力不会因此变少，只有天气没了）。

完整清单（域名、传输内容、触发时机、失败降级、关闭方式）见
[`docs/network/NETWORK_POLICY.md`](docs/network/NETWORK_POLICY.md)。

---

## 准备工作：你必须自备的资产

> 这不是"可选优化"。**缺了这些，clone 下来会白屏或没声音。**
> 为什么不在仓库里：角色资产是第三方版权、Live2D Cubism Core 是专有许可，两者都不能随开源仓库分发。
> 依据写在 [`docs/release/OPENSOURCE_COMPLIANCE.md`](docs/release/OPENSOURCE_COMPLIANCE.md)。

| 资产 | 必需 | 从哪来 | 放哪 |
|---|---|---|---|
| **Live2D Cubism Core**（`live2dcubismcore.min.js`，约 207 KB） | 必需 | 官方 <https://www.live2d.com/en/sdk/download/web/> 的 Cubism SDK for Web，取 `Core/` 下的文件 | `app/src/main/assets/web/lib/` |
| **Cubism 4 适配层**（`cubism4.min.js`，约 120 KB） | 必需 | <https://github.com/guansss/pixi-live2d-display>（MIT）的 cubism4 构建，需配 **pixi 7.x** | `app/src/main/assets/web/lib/` |
| **角色模型**（`.moc3` + 贴图 + 动作） | 必需 | **你自己有权使用的模型**。本项目不提供、不指向任何具体角色 | `app/src/main/assets/web/live2d/<name>/` |
| **语言模型 GGUF** | 必需 | Qwen3.5-4B UD-Q3_K_XL，2,436,420,768 B<br>SHA-256 `1874727E4BB6AC23FD0CD134AC6562D2759FE44F37FA68C55197B36526DA4E37` | 手机目录，首次启动时导入（**不要**放进 assets） |
| **语音模型**（两段式 ONNX：`text2dur` + `mel2wav`） | 必需（要出声） | 你自备卡包内的语音模型，或自行导出为符合 IO 规格的 ONNX | `app/src/main/assets/vits/onnx/` |
| **G2P 词典**（`accent_dict.json` / `kana_phoneme.json`） | 必需（日语 TTS） | 随你的卡包 | `app/src/main/assets/vits/tts/` |

分步说明（含每一步的校验方法与常见错配症状）见
[`docs/release/ASSET_FETCH.md`](docs/release/ASSET_FETCH.md)。

**请注意：不要**把《少女前线》或其他商业作品的角色模型、语音、卡包提交到本仓库的 PR 里。
这类 PR 会被直接关闭 —— 不是不礼貌，是必须。

---

## 构建

### 环境

| 项 | 版本 |
|---|---|
| JDK | 21（Gradle 8.x 不支持 JDK 25） |
| Android SDK | `compileSdk = 36`，`minSdk = 26`，`targetSdk = 36` |
| NDK | 27.x（仅编译 llama.cpp 需要） |
| Gradle | 8.11.1（见 `tools/`） |
| 目标 ABI | `arm64-v8a`（真机）/ `x86_64`（模拟器验 UI） |

### 命令

```powershell
# 1) 编 llama.cpp（只需一次）
pwsh -File scripts\build-llama.ps1

# 2) 构建 APK
pwsh -File scripts\build-apk.ps1

# 3) 装到设备
pwsh -File scripts\build-apk.ps1 -Task installDebug
```

- 脚本在 `scripts/`。**若脚本名有变，请直接参考 `scripts/` 目录下的实际文件与其头部注释**，
  不要照抄上面的命令猜。
- 大资产（模型/贴图）默认**不复制**进仓库，而是构建期从外部目录暂存：
  用 `-PlivettsSourceRoot=<你的资产根目录>` 指定；或把文件直接放进 `app/src/main/assets/` 并用
  `-PlivettsExternalAssets=false` 关闭外部暂存。
- 构建脚本会先做一次资产检查，缺失时**直接失败**并给出"缺什么 / 放哪 / 怎么获取"的人话提示。
  如果你看到的是"资产不齐，已停止构建"，按提示补齐即可，**不要尝试跳过检查** —— 跳过只会得到一个白屏的 APK。

> 注意：本项目的构建链仍在完善中（见 `scripts/NOTES-A1.md` 里记录的踩坑）。
> 如果 `gradlew.bat` 或 `gradle/wrapper/` 缺失，先执行一次 `gradle wrapper --gradle-version 8.11.1`。
> 首次跑 `sdkmanager` 装 NDK 可能静默挂住（已有记录），失败时改用 Android Studio GUI 安装。

---

## 已知限制

| 限制 | 说明 | 现状 |
|---|---|---|
| **模拟器跑不动 4B** | 4B 模型需要 3 GB+ 常驻内存 | 模拟器只验 UI / TTS / 提醒；LLM 用真机或 0.6B~1.7B 小模型 |
| **只验证过 arm64-v8a 真机** | 麒麟 9030 Pro / 4 线程：prefill 2.87~3.33 s，decode 244~294 ms/tok，VmRSS 3.10~3.25 GB | 其他芯片可能更慢或 OOM |
| **不要退回 2B** | 2B 中文溢出 5~6 次/20 句；4B 为 0 | 质量换速度不划算 |
| **国产 ROM 杀后台** | HyperOS / ColorOS / EMUI 等 | 需手动允许自启动、精确闹钟、忽略电池优化 |
| **Live2D 口型/表情** | 上游 `app.js` 存在 ticker 注册顺序缺陷（在 `boot()` 之前注册，导致口型从未生效） | Android 侧需在 `app` 创建之后注册；未修则看到的只是模型自带待机动画 |
| **模型导入不能自动发现** | GGUF 2.4 GB 不进 assets | 首次启动手动导入（`Download/` 或 SAF 选择） |
| **天气需要联网** | 关闭天气后角色会说"看不见外面" | 设计如此：拿不到就返回空，不编造 |
| **不提供预编译 APK** | 因为角色资产与 Live2D 运行时的许可限制 | 请自行构建 |

---

## 许可

- **本项目代码**采用 [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0)（见 `LICENSE`）。
- 第三方组件、模型与数据的许可见 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) 与 `NOTICE`。
- **本项目的许可不覆盖**：角色模型与角色语音、角色卡、Live2D Cubism Core、LLM 模型文件。它们各自归其权利人。
- **Live2D Cubism Core** 是 Live2D Inc. 的**专有软件**（不是开源），受
  [Live2D Proprietary Software License Agreement](https://www.live2d.com/eula/live2d-proprietary-software-license-agreement_en.html) 约束。
  本应用以"Redistributable Code"形式原样随应用分发；仓库源码中刻意不包含它。

---

## 致谢

- [llama.cpp](https://github.com/ggml-org/llama.cpp) —— 端侧 LLM 推理
- [ONNX Runtime](https://github.com/microsoft/onnxruntime) —— TTS 推理
- [pixi.js](https://github.com/pixijs/pixijs) / [pixi-live2d-display](https://github.com/guansss/pixi-live2d-display) —— Live2D 渲染
- [Live2D Inc.](https://www.live2d.com/) —— Cubism SDK
- [Qwen](https://huggingface.co/Qwen) / [Unsloth](https://huggingface.co/unsloth) —— 语言模型与量化
- [Open-Meteo](https://open-meteo.com/) —— 天气数据（CC BY 4.0）
- [GeoNames](https://www.geonames.org/) —— 地名数据（CC BY 4.0）
- 本项目移植自作者自用的 HarmonyOS 版；那一版的踩坑记录（哪些参数不能动、哪些方向已被证伪）是本项目最有价值的部分。

---

## 免责声明

- 本项目是**个人自用工具**，不提供任何可用性或准确性保证，尤其**不保证天气数据准确** ——
  数据来自第三方公开服务，仅供娱乐参考。
- 天气数据版权归 Open-Meteo 及其上游气象机构所有，按其 CC BY 4.0 使用；本项目不主张任何权利。
- 请只使用**你有权使用**的角色模型与语音模型。因使用者自行准备并分发第三方资产产生的纠纷，与本项目无关。
- 本项目与 Live2D Inc.、Qwen / 阿里巴巴、miHoYo 或散爆网络（含《少女前线》）**均无关联**，
  未获其背书或认证。相关名称与商标归各自权利人所有。
