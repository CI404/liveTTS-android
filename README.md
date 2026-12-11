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

这个 App 的核心功能全部离线。唯一会出网的是**可选的在线语音识别**：

| 功能 | 域名 | 传什么 | 默认 | 能否关闭 |
|---|---|---|---|---|
| 语音识别（在线） | Google 语音服务 | 你的语音 | **关闭**，需要你明确同意才启用 | 设置 → 语音输入 → 「仅离线」 |

- 不启用语音输入时，**不发起任何网络请求**
- 对话内容、语音输出、立绘、卡片内容**一律不出本机**
- 不做崩溃上报、不做统计
- `ONNX Runtime` 自带的遥测在 Manifest 里被显式移除（`tools:node="remove"`）

详见 [docs/network/NETWORK_POLICY.md](docs/network/NETWORK_POLICY.md)。

---

## 已知限制

| 限制 | 说明 |
|---|---|
| **App 内麦克风按钮置灰** | 部分机型（实测小米 HyperOS）的系统语音识别服务对第三方 App 不可用。可以用**键盘自带的语音键**输入。引擎代码保留，换设备即可启用 |
| 卡内 TTS（`.ms`） | 角色卡里的语音是 MindSpore Lite 格式，本端走 ONNX，暂不支持 |
| 卡内动作/表情映射 | 卡里没有对应动作组时按能力降级（只出气泡） |
| `BATTERY` / `OPEN_APP` 意图 | 只识别不执行，日志里明确写 `skill not implemented yet` |

---

## 文档

| 文件 | 内容 |
|---|---|
| [docs/HANDOFF.md](docs/HANDOFF.md) | 交接说明：三十秒上手、真机纪律、冒烟清单 |
| [docs/REPORT.md](docs/REPORT.md) | 移植报告：性能对标、功能对照、bug 复盘 |
| [docs/ARCH.md](docs/ARCH.md) | 架构决策记录（ADR） |
| [docs/assets/LCARD_SPEC.md](docs/assets/LCARD_SPEC.md) | 角色卡协议 |
| [docs/network/NETWORK_POLICY.md](docs/network/NETWORK_POLICY.md) | 网络政策 |
| [docs/release/](docs/release/) | 开源合规：什么能进仓库、什么不能 |

---

## 许可

代码以 [Apache-2.0](LICENSE) 授权。

**但这份许可只覆盖本仓库里的代码与文档**，不包括：

- Live2D Cubism SDK（Live2D 公司专有许可）
- 任何角色素材（模型、贴图、音色、人格文本）
- 任何模型权重（GGUF / ONNX）

这些需要你自行获取并遵守各自许可。
