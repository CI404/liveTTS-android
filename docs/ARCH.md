# 架构决策记录（ARCH / ADR）

> 每条 = 决策 / 原因 / 备选与为何否决 / 后果。后续如要改动，先在这里加一条新 ADR，不要悄悄改。

## ADR-001 · Live2D 用 WebView 复用现有 `web/`

- **决策**：Android 端不重写 Live2D 渲染，直接把 `<assets-dir>\web\` 作为 `assets/web/` 加载到 `WebView`。
- **原因**：`web/` 已是完整的 pixi + Cubism4 渲染层（含 moc3、4096 贴图、motion3、physics3），HarmonyOS 版已验证可跑；重写等于白扔。
- **备选**：① 原生 OpenGL/Cubism SDK for Native —— 成本高、需 lic 授权、丢现有数据；② Live2D 官方 Android SDK —— 一样要重写绑定层。
- **后果**：JS 桥必须与 HarmonyOS 版协议一致（`entry/src/main/resources/rawfile/web/app.js` 为权威）；WebView 内存与帧率是瓶颈点，需实测。

## ADR-002 · LLM 用 llama.cpp + JNI，沿用同一份 GGUF

- **决策**：NDK 交叉编译 `tools/llama.cpp` 为 `arm64-v8a`，Kotlin 侧经 JNI 调用；模型用同一个 `qwen3.5-4b-ud-q3kxl.gguf`。
- **原因**：GGUF 跨平台；鸿蒙侧的调参结论（4 线程、repack 关、`n_batch=128`、`n_ubatch=256`、warm 快照）可**原样继承**，省掉一整轮调优。
- **备选**：① ONNX/MediaPipe LLM —— 4B 量化支持不如 llama.cpp 成熟；② 云 API —— 违背离线目标。
- **后果**：必须装 NDK；APK 需按 ABI 打包；`libllama.so` 体积较大。

## ADR-003 · TTS 用 ONNX Runtime，不用 MindSpore Lite

- **决策**：Android 端加载 `vits/onnx/hk416/*.onnx`，用 ONNX Runtime（或 sherpa-onnx）推理。
- **原因**：资产双份（`.ms` 与 `.onnx` 内容等价，88.4 vs 88.5 MB）；ONNX Runtime 在 Android 上生态最成熟，无需引入 MindSpore 运行时。
- **备选**：① MindSpore Lite Android AAR —— 也能跑 `.ms`，但依赖重、社区小；② Android 系统 TTS —— 丢掉角色音色，违背产品核心。
- **后果**：需先探清 ONNX 实际 IO 规格（张量名、形状、是否 fp16、是否需 `add_blank`），**这一步没做完不许写 Kotlin**。

## ADR-004 · 大资产不复制，用 Gradle `sourceSets` 挂载

- **决策**：Live2D 与 ONNX 资产通过 `android.sourceSets.main.assets.srcDirs += [...]` 指向 `<assets-dir>\...`；GGUF 不走 assets。
- **原因**：模型 2.4 GB + 卡 113 MB，复制既慢又占磁盘；assets 打进 APK 会撑爆。
- **后果**：GGUF 需「首次启动导入」流程（从 `Download/` 或 SAF 选择 → 拷到 `filesDir/persona/`）；与鸿蒙版的「资源目录自动发现」思路一致但实现更简单。

## ADR-005 · 提醒用 AlarmManager，不用第三方 SDK

- **决策**：`AlarmManager.setExactAndAllowWhileIdle` + `NotificationManager` + `BroadcastReceiver`，配合 `SCHEDULE_EXACT_ALARM` 权限申请。
- **原因**：这是**Android 相对鸿蒙的核心增量**——鸿蒙侧「代理提醒」卡在 AGC 云端能力鉴权（`110002` 指纹校验），Android 无此门槛。
- **备选**：① WorkManager —— 最小间隔 15 分钟，做不到准点早安；② 前台服务常驻 —— 耗电且用户反感。
- **后果**：国产 ROM（HyperOS/ColorOS/EMUI）会杀后台，需引导用户「允许自启动 + 精确闹钟 + 忽略电池优化」；提醒内容在设定时定稿（与鸿蒙版一致）。

## ADR-006 · 语音输出用 AudioTrack，串行播放

- **决策**：PCM 22050 Hz 单声道，`AudioTrack` 流式写入；多句按队列串行。
- **原因**：鸿蒙版实测「串行」才不会爆音/抢设备；采样率由卡内 `meta.json` 的 `sampleRate: 22050` 固定。
- **后果**：需要「TTS 与 LLM 流水线重叠」时，只重叠推理不重叠播放。

## ADR-007 · 移植以「逻辑对照重写」而非「逐行翻译」

- **决策**：ArkTS → Kotlin 时，先读原实现与注释里的**原因**（尤其 `KNOWLEDGE.md` §1），按 Android 惯用法重写。
- **原因**：ArkTS 的 ArkUI/状态管理/权限模型与 Android 差异大，逐行翻译会引入大量别扭代码；但**参数与流程顺序**必须严格对齐（如切句 30 字、首句截断、`|||` 分隔）。
- **后果**：需要一份「行为规格」而不是「代码翻译」——由 A3 产出的移植清单承担。

## ADR-008 · UI 层用 Miuix 0.8.8（MIUI/HyperOS 风格）

- **决策**：UI 用 `top.yukonga.miuix.kmp:miuix:0.8.8`（Apache-2.0），配套把 Kotlin 升到 **2.3.20**、Compose BOM 升到 **2026.03.00**。AGP 8.9.1 与 Gradle 8.11.1 **不动**。
- **原因**：用户要求「安卓版 UI 构建可以吸收 Miuix」。实测唯一可行的组合是 0.8.8：
  Miuix 0.8.8 → CMP 1.10.3 → `androidx.compose.foundation:foundation:1.10.5`，
  而 BOM **2026.03.00** 恰好把 ui/foundation/runtime 定为 1.10.5、material3 定为 1.4.0，
  整条链对齐，**不需要** `org.jetbrains.compose` 插件、不需要依赖替换、不需要跳过元数据检查。
- **备选与否决**：
  - Miuix `miuix-ui` 0.9.x（拆分模块）要求 Kotlin 2.5 / CMP 1.13 —— 需要更激进的升级，且聚合包 `miuix` 只有 0.8.8 发布于 Maven Central。
  - Plan B：自绘 MIUI 风格组件（不新增依赖）—— 仅作为 0.8.8 不可用时的退路，**本轮未启用**。
- **代价（已知技术债）**：
  1. **Kotlin 元数据锁在 2.3.20+**，以后不能降回 2.1.x
  2. Compose 1.7.6 → 1.10.5 是大跳，行为差异需实测（本轮 TTS/提醒均复测通过）
  3. APK +3.4 MB（Miuix AAR 1.62 MB + Compose 增量）
  4. Miuix 自述 **experimental**，版本必须写死 `0.8.8`，禁止 `+`/`latest.release`
- **后果**：`themes.xml` 需改为平台 dark 主题（`#0E1016`），否则状态栏浅灰压在暗色界面上；已随补丁落地。
- **验证**（2026-12-11）：合并后 APK 224.06 MB；TTS 自检 PASS（WAV peak 0.863251 / RMS 0.182818 与 PC 基线一致）；提醒 `am kill` 后仍被闹钟拉起、通知 `importance=4`。
