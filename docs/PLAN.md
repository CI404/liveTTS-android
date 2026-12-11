# liveTTS-Android 总计划

> 目标：把已在 HarmonyOS 上跑通的「端侧 AI 角色伴侣」移植到 Android，并利用 Android 更宽松的限制补上鸿蒙上做不到的能力。
> 本文是 team lead 的主计划；具体资产清单见 `ASSET_MAP.md`，架构见 `ARCH.md`。

## 0. 一句话目标

**离线可用**：本地 LLM 对话 + 本地日语语音 + Live2D 立绘口型，**全部在本机完成**；在此基础上补上**系统闹钟/通知提醒**（鸿蒙那侧卡在 AGC 云端能力鉴权，Android 上 `AlarmManager` 直接用）。

## 1. 从 HarmonyOS 版本继承的硬结论（不要重新试）

这些是在 `E:\liveTTS` 上花了大量时间验证出来的，直接继承：

| 结论 | 数值/证据 |
|---|---|
| 默认模型 | **Qwen3.5-4B UD-Q3_K_XL**，2,436,420,768 B |
| 性能（麒麟 9030 Pro / 4 线程）| prefill 2.87~3.33 s；decode 244~294 ms/tok；总生成 7.1~12.2 s |
| 内存 | VmRSS 3.10~3.25 GB（repack 关）|
| **repack（`use_extra_bufts`）** | **只对 Q4_K/Q6_K 有加速；Q3_K 零收益且多占 ~1.4 GB** → 必须关 |
| 线程数 | 4（给 TTS 留核），再多反而慢 |
| 中文溢出 | 2B 会 5~6 次/20；4B 为 0 → **不要退回 2B** |
| 切句长度 | 30 字（60 字会触发主线程长阻塞）|
| 双语格式 | 模型输出 `日本語|||中国語` 单行；解析要取首句 |
| 模型不适用 | Gemma4-e2b（慢）、Qwen3-1.7B（质量不稳）、IQ 量化（ARM 上慢 87%）、Q4_0（无收益）|

## 2. Android 相对 HarmonyOS 的增量能力

| 能力 | 鸿蒙侧状态 | Android 侧 |
|---|---|---|
| **定时提醒/闹钟** | 卡在 AGC「代理提醒」云端能力鉴权（`110002` 指纹校验失败）| **`AlarmManager` + `NotificationManager`，无需任何审批** |
| 天气 | 官方工单明确：未对第三方开放 | 无系统 API；可自由选公开数据源（需自担合规）|
| 语音模型 | MindSpore Lite `.ms` | **ONNX Runtime / sherpa-onnx**，我们已有 `.onnx` 资产 |
| 文件访问 | 需 picker 拿专属目录 | App-specific external dir + SAF/MediaStore，宽松得多 |
| 后台存活 | 受限严格 | 前台服务 + 精确闹钟（需 `SCHEDULE_EXACT_ALARM`）|

## 3. 架构总览

```
┌──────────────────────────────────────────────────────────────┐
│  Kotlin / Jetpack Compose 壳（MainActivity）                  │
│                                                              │
│  ┌────────────────────────┐   ┌───────────────────────────┐  │
│  │ WebView（Live2D）       │   │ 输入/气泡/设置（Compose）  │  │
│  │ 直接复用 web/ 资源       │   │                           │  │
│  │ pixi + cubism4 + moc3   │   │                           │  │
│  └───────────┬────────────┘   └───────────┬───────────────┘  │
│              │ JS Bridge（口型/表情/点击）  │                  │
│  ┌───────────▼────────────────┬───────────▼───────────────┐  │
│  │  LlmBridge (JNI→llama.cpp) │  TtsEngine (ONNX Runtime) │  │
│  │  同一份 GGUF，流式出 token   │  encp → dp → mel2wav → PCM │  │
│  └───────────┬────────────────┴───────────┬───────────────┘  │
│              │                            │ AudioTrack 22050  │
│  ┌───────────▼────────────────────────────▼───────────────┐  │
│  │ PersonaEngine（prompt/双语解析/意图路由）  ← 从 ArkTS 移植 │  │
│  └────────────────────────┬───────────────────────────────┘  │
│  ┌────────────────────────▼───────────────────────────────┐  │
│  │ CardManager（.lcard 解析/资源目录）+ ReminderScheduler   │  │
│  └───────────────────────────────────────────────────────┘  │
└──────────────────────────────────────────────────────────────┘
```

关键决策（详见 `ARCH.md`）：
1. **Live2D 走 WebView 复用现有 `web/`**，不重写渲染
2. **LLM 走 llama.cpp JNI**（同一份 GGUF，NDK 交叉编译 arm64-v8a）
3. **TTS 走 ONNX Runtime**（复用 `vits/onnx/`），不引入 MindSpore Lite
4. **大资产不复制**：Gradle `sourceSets` 直接指向 `E:\liveTTS` 下的目录

## 4. 阶段与门禁

| 阶段 | 内容 | 门禁（必须通过才算完成）|
|---|---|---|
| **P0 侦察** | 资产清点、TTS 管线在 PC 上跑通、提醒方案设计 | 有可执行的 Python 参考实现 + 规格文档 |
| **P1 骨架** | Gradle + NDK + CMake + llama.cpp 编译 + 空壳 APK | **`assembleDebug` 成功**，APK 可装可启动 |
| **P2 三大件** | LLM 层、TTS 层、Live2D 层分别跑通 | 各自有独立验证手段（日志/音频文件/截图）|
| **P3 集成** | 对话→语音→口型 端到端 | 一句话能听到日语 + 看到口型 |
| **P4 增量** | 提醒/闹钟、资源目录、卡片切换 | 提醒能真的在锁屏弹出 |
| **P5 验证** | 模拟器/真机跑通，性能基线 | 记录 prefill/decode/RSS 基线 |

## 5. 工作流分工（sub-projects）

| ID | 名称 | 写作用域 | 交付 |
|---|---|---|---|
| **A1** | 工程骨架与构建链 | `E:\liveTTS-Android\app\`、`native\`、`scripts\` | NDK/CMake 装好；llama.cpp 编出 `libllama.so`；空壳 APK 构建通过 |
| **A2** | TTS 管线规格与参考实现 | `E:\liveTTS-Android\docs\tts\`、`E:\liveTTS-Android\probe\` | PC 上 Python 跑通 encp→dp→mel2wav 出 WAV；给出 Kotlin 实现规格（张量名/形状/参数）|
| **A3** | 资产与协议规格 | `E:\liveTTS-Android\docs\assets\` | `.lcard` 解析规格、`web/` 复用方式、G2P 词典格式、prompt/意图路由移植清单 |
| **A4** | 提醒/闹钟方案与骨架 | `E:\liveTTS-Android\docs\reminder\`、`E:\liveTTS-Android\app\`（仅 `reminder/` 包） | Android 精确闹钟方案（含国产 ROM 存活对策）+ 可编译的 Kotlin 骨架 |

**后续（P2+）**：`llm-layer`、`tts-layer`、`live2d-layer`、`integration` 四个子项目，依赖 P1 的构建产物。

## 6. 风险与对策

| 风险 | 影响 | 对策 |
|---|---|---|
| NDK 下载失败/网络受限 | P1 卡死 | A1 先试 `sdkmanager` 装 `ndk;27.x` + `cmake;3.22.1`；失败则改用 Android Studio GUI 或预编译 llama.cpp 预编译包 |
| 4B 模型在模拟器上不可用 | 无法端到端验证 | 模拟器只验 UI/TTS/提醒；LLM 用 0.6B/1.7B 小模型或真机 |
| ONNX VITS 的 IO 与 `.ms` 不一致 | TTS 出不了声 | A2 在 PC 上用 `onnxruntime` 直接探 IO 规格，**先拿到真实形状再写 Kotlin** |
| Live2D 在 Android WebView 上性能差 | 卡顿 | 复用现有 pixi 渲染；必要时降分辨率/限帧 |
| 精确闹钟被国产 ROM 杀 | 提醒不响 | 引导用户加白名单 + `setExactAndAllowWhileIdle` + 前台服务保活 |

## 7. 与 HarmonyOS 项目的关系

- **只读引用**：`E:\liveTTS` 作为资产与知识来源，**不修改**
- 复用方式：`sourceSets` 指向外部目录（模型/Live2D/卡片），**不复制 GB 级文件**
- 结论继承：`E:\liveTTS\KNOWLEDGE.md` §1「已经做过的事」= 本项目的「不要重试清单」
