# liveTTS-android

> 一个完全跑在手机上的角色伴侣：Live2D 立绘、本地语音合成、端侧语言模型。
> 对话内容、语音、立绘都在本机处理，不上传、不需要账号。

属于 [**liveTTS**](https://github.com/CI404/liveTTS) 项目的一部分（总览仓库里有完整索引）。

> **想直接装上用？** → [Releases](https://github.com/CI404/liveTTS-android/releases/latest) 下载 `full` 包（约 220 MB，装完打开就有立绘、会说话）。

这是 liveTTS 的 **Android 端**实现。仓库里只有代码与文档 ——
**角色素材、Live2D SDK、模型权重都不在仓库里**，需要你自己准备（见下）。

---

## 它现在能做什么

| 能力 | 状态 |
|---|---|
| Live2D 立绘（全屏取景、口型、表情、动作、点击分区） | ✅ |
| 端侧 LLM 对话（llama.cpp，流式出词） | ✅ |
| 本地日语语音合成（ONNX Runtime 跑 VITS） | ✅ |
| 双语输出 `日本語|||中国語`（气泡主行中文、副行日语） | ✅ |
| 轻点角色 = 台词库随机一句；长按 = 先应一声再 LLM 现场生成 | ✅ |
| 意图路由（问时间 / 设闹钟不进 LLM） | ✅ |
| 系统闹钟提醒（进程被杀也会响） | ✅ |
| 角色卡 `.lcard` 导入 / 切换（形象 + 台词 + 人格一起换） | ✅ |
| 模型选择（可在 2B / 4B 之间切，默认选最快可用的） | ✅ |
| 动画流畅度可调（60 / 45 / 30 fps） | ✅ |
| **2.0.0：对齐鸿蒙 2.0.1** | |
| 角色卡 v3：`language` / `viewHint` / `live2dHint`、双语 G2P 词典 | ✅ |
| 外置 Live2D 模型库 + 卡↔模型绑定（`bindings.json`、`forCard.txt`、系统文件选择器导入） | ✅ |
| 长程记忆 / 关系状态 / 每日日记（按卡隔离，可查看/删除） | ✅ |
| 主动关怀（时段问候、随机小事件、安静时段） | ✅ |
| 自然语言提醒（「明天早上八点叫我」「每天早上八点提醒我吃药」「取消…」） | ✅ |
| 云端对话（OpenAI 兼容端点；默认本地，需自行配置并同意） | ✅ 可选 |
| 联网智能工具（时间 / 算式 / 单位 / 天气 / 百科 / 汇率） | ✅ 可选 |
| 隐私同意闸门 + 隐私政策 v2.0 / 用户协议 / AI 生成内容说明 | ✅ |
| 首次启动引导（三屏 + 本地 / 联网二选一） | ✅ |
| 常驻 AI 生成标识（按本机 / 云端回复切换）+ 首次 AI 语音提示（可关） | ✅ |
| 中性默认人格（不内置角色）；人格编辑（按卡覆盖，可恢复默认） | ✅ |
| 能力总览 + 静音 / 触摸互动 / 启动时恢复上次页面 | ✅ |
| 气泡跟随 TTS 播放结束（不再 4.2 秒消失） | ✅ |
| **2.1.0 草稿：并入 GPT 2026-12-26 分支**（详见 [并入记录](docs/GPT_2026_12_26_INTEGRATION.md)） | |
| 卡内 MindSpore Lite 语音（角色卡内 `.ms`，arm64，两阶段 22050 Hz；加载或合成失败会自动回退内置 ONNX 语音） | ✅ 需真机验收 |
| 多引擎外观场景渲染：PMX / glTF / GLB / Spine JSON（`assets/character/`，随 APK 打包） | ✅ 新后端，需真机实测 |
| 气泡（含场景卡）仍跟随 TTS 播放结束；场景气泡带「AI 生成」标识 | ✅ |

真机实测（小米 15 / Snapdragon 8 Elite / Android 16，4B 模型）：

```
prefill 2586 ms · decode 111~170 ms/token · RSS 2.76~3.03 GB
2B 模型：prefill ~1.3 s · decode 47~51 ms/token · PSS 1.4~1.7 GB
TTS：1.17 s 音频播 1.19 s（≈实时），RTF 0.40
冷启动首轮：首次安装 34 s（建 warm 快照），之后 ~2 s（磁盘快照复用）
```

---

## 你需要自己准备的东西

**这个仓库 clone 下来不能直接跑** —— 缺了运行时需要的三类资产。这是刻意设计：
它们要么体积以 GB 计，要么许可不允许随代码分发。

### 1. Live2D 渲染层

需要一个能在浏览器里跑的 Live2D 前端（Cubism 4 + pixi）。
`app/src/main/assets/web/` 是运行时期待的位置，打包时会从 `livettsSourceRoot` 指向的目录同步进去。

> Cubism SDK 是 Live2D 公司的专有许可，**不能随本仓库分发**。
> 请自行从 Live2D 官网获取，或使用你有权使用的等价实现。

### 2. 角色卡（`.lcard`）

App 本身**不带任何角色**。素材版权归属各不相同，做成外部文件由你自己导入。
格式是 zip + `manifest.json`，详见 [docs/assets/LCARD_SPEC.md](docs/assets/LCARD_SPEC.md)。

放到手机后点「设置 → 角色卡 → 扫描并导入」即可。

> 上游配套的打包工具：[liveTTS-cardstudio](https://github.com/CI404/liveTTS-cardstudio)

### 3. 模型权重

| 类型 | 放哪 | 说明 |
|---|---|---|
| LLM（`.gguf`） | `/sdcard/Android/data/com.livetts.android/files/models/` | 2B 约 1.2 GB，4B 约 2.4 GB |
| TTS（`.onnx` + `meta.json` + G2P 词典） | `app/src/main/assets/vits/` | 两段式 VITS：`text2dur` + `mel2wav`，全 fp32 |

```bash
adb push qwen3.5-2b-q4km.gguf /sdcard/Android/data/com.livetts.android/files/models/
```

放进去后**不用重启**：设置页有「重新扫描」。

### 4. 外置 Live2D 模型（可选）

角色卡可以只带人格/语音，不带 Live2D 模型。把含 `*.model3.json` 的**整个模型目录**用
「设置 → 角色形象 → Live2D 模型库 → 导入模型文件夹…」导入（系统文件选择器，按目录复制进 App），
或放到 `Android/data/com.livetts.android/files/live2d/<模型目录>/` 后点「重新扫描」。
在库页里可以为当前卡绑定模型；卡内嵌的 Live2D 始终优先于绑定。
应用会读取 `bindings.json`、`forCard.txt` 与卡上的 `live2dHint`（别名、动作组、参数签名、贴图数、推荐模型）
给出推荐，只有高置信且唯一领先的候选才会自动绑定（标「待确认」），不会覆盖你手动选的绑定。
详见 [docs/LIVE2D_LIBRARY_AND_BINDINGS.md](docs/LIVE2D_LIBRARY_AND_BINDINGS.md)。

---

## 构建

```bash
# 1) 告诉 Gradle 你的 SDK 在哪（二选一）
export ANDROID_HOME=/path/to/Android/Sdk
# 或者：在仓库根目录建 local.properties（已在 .gitignore 里）写一行
#   sdk.dir=/path/to/Android/Sdk

# 2) 需要 JDK 21（Gradle 8.x 不支持 JDK 25）
export JAVA_HOME=/path/to/jdk-21

# 3) 构建
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
# 没有角色资产时会自动打成「瘦包」（只含代码，体积约 100 MB）

# 发布包（需要 local.properties 里配置 release 签名；未配置时回退 debug 签名）
./gradlew assembleRelease -PlivettsSourceRoot=/path/to/liveTTS
# 产物：app/build/outputs/apk/release/app-release.apk
```

需要：
- `platforms;android-36`、`build-tools;36.0.0`
- CMake 3.22.1（只有重编 JNI 时用到）
- NDK 27（可选 —— **预编译的 `libllama_jni.so` 已在仓库里**，不装 NDK 也能构建）

要重编 JNI：

```powershell
.\scripts\build-llama.ps1
```

资产目录通过 Gradle 属性定位，按以下顺序回退：

```
-PLIVETTS_SRC=...  →  环境变量 LIVETTS_SRC  →  默认 ./assets-link  →  空（打瘦包）
```

找不到外部资产时会**降级成瘦包而不是报错**，方便先跑起来看 UI。

---

## 网络行为

默认是**本地模式**：对话、语音、记忆都在本机处理，不联网。下面这些能力**默认关闭/未配置**，
只有你主动开启或填写配置后才会出网；未同意隐私政策前不会发起任何网络请求。

| 功能 | 域名 | 传什么 | 默认 | 能否关闭 |
|---|---|---|---|---|
| 云端对话 | 你自己填写的 OpenAI 兼容端点 | 对话文本 + 系统提示（人格、最近记忆/对话摘要、工具调用内容） | 关闭（本地模式） | 设置 → 云端对话：切回本地模式 / 清除配置与 Key |
| 联网智能工具 | 天气（和风天气 / Open-Meteo 等）、百科（Wikipedia）、汇率（Frankfurter） | 查询词、城市名、货币对 | 关闭 | 设置 → 联网智能：总开关 / 单工具开关；按地区禁用部分境外源 |
| 语音识别（在线） | Google 语音服务 | 你的语音 | **关闭**，需要你明确同意才启用 | 设置 → 语音输入 → 「仅离线」 |

- 云端 API Key 只存 Android Keystore（AES-256-GCM），不写入配置、日志、气泡或错误信息
- 本地模式下对话内容、语音输出、立绘、卡片内容**一律不出本机**
- 不做崩溃上报、不做统计
- `ONNX Runtime` 自带的遥测在 Manifest 里被显式移除（`tools:node="remove"`）

详见 [docs/network/NETWORK_POLICY.md](docs/network/NETWORK_POLICY.md)（1.0 基线与云端/联网工具补充见
[docs/release/RELEASE_NOTES_v2.0.0.md](docs/release/RELEASE_NOTES_v2.0.0.md)）。

---

## 已知限制

| 限制 | 说明 |
|---|---|
| **App 内麦克风按钮置灰** | 部分机型（实测小米 HyperOS）的系统语音识别服务对第三方 App 不可用。可以用**键盘自带的语音键**输入。引擎代码保留，换设备即可启用 |
| 卡内 TTS（`.ms`） | 支持 arm64（`arm64-v8a`）上的卡内 MindSpore Lite 2.6 `.ms`：仅日语假名表/重音词典、两阶段 22050 Hz / hop 256 / hidden 192 / sid 0；**x86_64 没有 MindSpore 原生库 → 自动回退内置 ONNX 语音**。中文专用音素、三段式模型、其它采样率未支持；卡内词典缺失/损坏也会回退。只有**抛异常**的加载/推理失败才触发回退；G2P 符号不匹配导致合成结果为空时走「没合成出声音」提示而不回退 |
| 卡内动作/表情映射 | 卡里没有对应动作组时按能力降级（只出气泡） |
| `BATTERY` / `OPEN_APP` 意图 | 只识别不执行，日志里明确写 `skill not implemented yet` |
| 一包两形态未拆分 | 2.0.0 仍是单个 APK（没有 local / cloud flavor）：云端相关代码都在包里，但默认本地模式，开启需手动同意并配置 |
| 云端真实端点未做端到端验收 | 云端对话 / 联网智能工具用注入 fake 的单元测试与模拟器 UI（本地模式、未配置提示）验证过；没有用真实第三方服务与真实 Key 实测 |
| 中文 / 多语言 TTS | 内置 ONNX 声线为日语（资产名 `hk416.*.onnx`，不是内置角色）；中文 G2P 词典已对齐，但没有中文声学模型；不支持的音素会整句回退为文字，不静默失败 |
| 3D / PMX / glTF / GLB / Spine 外观 | 新增多引擎场景后端（`assets/character/`）：`contents.anim`/`contents.avatar` 的 `type` 为 `pmx` 走 `pmx.html`，`gltf`/`glb`/`spine` 走 `scene.html`；**尚未在 Android 真机 / WebView 上验收渲染、贴图与性能**。Spine 仅支持 JSON 骨架（不含二进制 `.skel`）；glTF/Spine 后端暂无表情/动作映射。卡内 Live2D 仍优先；场景卡不使用外置 Live2D 绑定。只有模型/入口文件真实存在且路径安全时才启用场景渲染 |
| 外置模型自动绑定为「待确认」 | 高置信唯一候选会自动绑定并直接加载（库页标「自动匹配 · 待确认」），切卡时没有弹窗二次确认；外置模型取景固定 `full` |
| 外置模型库回落 | App 专属外部目录**实际不可读写**时（个别设备/模拟器）自动回落私有 `filesDir/live2d`，只能走「导入模型文件夹…」或 debug 的 `run-as` 放置；库页会标注「App 私有目录回落」 |

---

## 文档

| 文件 | 内容 |
|---|---|
| [docs/HANDOFF.md](docs/HANDOFF.md) | 交接说明：三十秒上手、真机纪律、冒烟清单 |
| [docs/REPORT.md](docs/REPORT.md) | 移植报告：性能对标、功能对照、bug 复盘 |
| [docs/ARCH.md](docs/ARCH.md) | 架构决策记录（ADR） |
| [docs/assets/LCARD_SPEC.md](docs/assets/LCARD_SPEC.md) | 角色卡协议 |
| [docs/network/NETWORK_POLICY.md](docs/network/NETWORK_POLICY.md) | 网络政策 |
| [docs/COMPLIANCE_AND_ONBOARDING.md](docs/COMPLIANCE_AND_ONBOARDING.md) | 2.0.0：隐私闸门 / 法律全文 / AI 标识与首次语音提示 / 首次引导 / 中性默认人格 |
| [docs/CAPABILITIES_AND_PERSONA.md](docs/CAPABILITIES_AND_PERSONA.md) | 2.0.0：人格编辑 / 能力总览 / 静音、触摸互动、启动恢复 |
| [docs/BUBBLE_TTS_ANDROID.md](docs/BUBBLE_TTS_ANDROID.md) | 2.0.0：气泡跟随 TTS 播放结束 |
| [docs/LIVE2D_LIBRARY_AND_BINDINGS.md](docs/LIVE2D_LIBRARY_AND_BINDINGS.md) | 2.0.0：外置 Live2D 模型库与卡↔模型绑定 |
| [docs/GPT_2026_12_26_INTEGRATION.md](docs/GPT_2026_12_26_INTEGRATION.md) | 2.1.0 草稿：并入 GPT 2026-12-26 分支（卡内 MindSpore Lite 语音 / 多引擎渲染后端 / 小项修复 / 未并入清单与风险） |
| [docs/release/RELEASE_NOTES_v2.1.0.md](docs/release/RELEASE_NOTES_v2.1.0.md) | 2.1.0 发布说明草稿（版本号 / APK 由 lead 决定） |
| [docs/release/RELEASE_NOTES_v2.0.0.md](docs/release/RELEASE_NOTES_v2.0.0.md) | 2.0.0 发布说明与验证记录 |
| [docs/release/](docs/release/) | 开源合规：什么能进仓库、什么不能 |

---

## 许可

代码以 [Apache-2.0](LICENSE) 授权。

**但这份许可只覆盖本仓库里的代码与文档**，不包括：

- Live2D Cubism SDK（Live2D 公司专有许可）
- 任何角色素材（模型、贴图、音色、人格文本）
- 任何模型权重（GGUF / ONNX）

这些需要你自行获取并遵守各自许可。
