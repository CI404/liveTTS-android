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
| 天气 | 官方工单明确：未对第三方开放 | ✅ **本项目要做**（联网允许，见下节）|
| 语音模型 | MindSpore Lite `.ms` | **ONNX Runtime / sherpa-onnx**，我们已有 `.onnx` 资产 |
| 文件访问 | 需 picker 拿专属目录 | App-specific external dir + SAF/MediaStore，宽松得多 |
| 后台存活 | 受限严格 | 前台服务 + 精确闹钟（需 `USE_EXACT_ALARM`）|

## 2.1 联网政策（2026-12-11 用户决定）

**本项目通过 GitHub 开源分发，不进入国内应用商店**，因此：

- ✅ **允许联网**，不受「纯单机免备案」约束
- ✅ **天气功能要做**（鸿蒙侧做不到的那一项，这里补上）
- ✅ 可选：模型下载引导、版本检查
- ⚠️ **必须注明**（这是用户唯一硬性要求）：
  1. `README.md` 里有一节「网络行为」，逐条列出：**做什么 / 访问哪个域名 / 传什么数据 / 能否关闭**
  2. **首次启动**给一次不可跳过的说明（或设置页常驻一节），用户知情后才发起首次网络请求
  3. 所有网络调用**集中在一个 `NetPolicy` 模块**，便于审计；不允许散落在业务代码里
  4. 默认**不上报任何用户数据**（对话、语音、卡片内容一律不出本机）；若做崩溃上报，必须显式选择加入

**推荐实现顺序**：天气（价值最高）→ 版本检查（低成本）→ 模型下载引导（价值高但工作量大）。

## 2.2 开源合规（用户决定：**非商业玩具，风险接受**）

**2026-12-11 用户决策**：「我们又不是商业，只是个开源小玩具，理论上是无所谓的。」

因此：

- ❌ **不再把 Live2D 的 "Expandable Application" 条款当作发布阻塞**。不再去申请授权，也不为此改产品形态（保留 `.lcard` 换卡能力）。
- ❌ **不再要求先处理 HK416 的 IP 授权**。角色资产维持现状，IP 问题不做前置条件。
- ✅ **唯一保留的纪律（零成本、纯保护性）**：**仓库里不放第三方权利资产**。
  不是因为法律洁癖，而是因为**仓库被 DMCA 下架之后连玩具都没了**。
  具体就三条：
  1. **Live2D SDK 文件**（`live2dcubismcore.min.js` / `cubism4.min.js`）不进仓库
  2. **HK416 派生资产**（`model_data.js` / `*.moc3` / `*.lcard` / 卡内 `vits/*.ms`）不进仓库
  3. **模型权重**（`*.gguf` / `*.onnx`）不进仓库（另外它们是 GB 级，本来也不该进）

  这三条已经在 `.gitignore` 里落地，**不需要任何人额外做工作**；用户 clone 后用脚本/手动把资产放进去即可。

- 许可建议仍是 **Apache-2.0**（理由：明示专利授权，比 MIT 更适合含推理引擎的项目）。这一步只需放一个 `LICENSE` 文件。

**一句话**：代码开源、资产自备。这样既能「开源小玩具」，又不会哪天仓库没了。


开源会暴露第三方资产的许可问题，以下三项**必须在首次公开前处理**：

| 资产 | 许可状态 | 处理方式 |
|---|---|---|
| `pixi.min.js` | MIT | ✅ 可直接分发，保留版权声明 |
| **`live2dcubismcore.min.js` / `cubism4.min.js`** | **Live2D 专有许可，禁止再分发** | ❌ **不得入库**。改为「运行时由用户/构建脚本自行获取」，仓库只留 `.gitignore` 与获取说明 |
| **HK416 Live2D + 语音模型（少女前线 IP）** | 第三方版权 | ❌ **不得入库**。仓库只提供卡片格式与示例占位卡；用户自备卡包 |
| Qwen GGUF 模型 | 需确认（Qwen 系列多为 Apache-2.0）| ⚠️ 不随仓库分发（2.4 GB），只给下载方式与校验值 |
| 本项目代码 | 建议 MIT 或 Apache-2.0 | 需加 `LICENSE` + `NOTICE`（列出所有第三方组件）|

**结论**：仓库 = 代码 + 文档 + 空卡模板；**资产全部靠「用户自备 / 构建脚本下载」**。
这样既能开源，又不碰到 IP 与 SDK 许可的红线 —— 详见 `docs\release\` 下的合规分析。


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

## 6.1 并行协作规则（血泪教训，2026-12-11）

**多个子智能体共享同一个文件系统**，所以「分支隔离」在物理上不存在 —— `git switch` 会当场换掉所有人的工作区。

已实际发生过一次事故：
- A6 在 `E:\liveTTS-Android` 里 `git switch -c feat/miuix-ui`
- lead 在同一目录执行 `git add -A && git commit` → 提交**落到了 A6 的临时分支上**
- A6 随后切回 master 并删分支 → 那次提交变成 dangling，A2 的产出差点从 master 上消失
- 最后靠 `git restore --source=<dangling> --worktree -- docs/tts/kotlin` 才捞回来

**规则（对后续所有 agent 生效）**：

1. **禁止在主工程 `E:\liveTTS-Android` 执行 `git switch` / `git checkout <branch>` / `git reset --hard` / 删除分支**
2. **需要并行实验时，复制目录**：`robocopy E:\liveTTS-Android E:\liveTTS-Android-<topic> /E /XD .git build .gradle`
   在副本里 `git init` 自成一体，主线不受影响
3. **主线提交前先 `git status` 确认只含自己作用域的文件**；发现别人的改动混进来，用 `git add <自己的路径>` 而不是 `git add -A`
4. **lead 提交时同样遵守第 3 条**（本次事故就是 lead 用 `-A` 造成的）
5. 副本实验完成后，交付**精确到行的 diff**，由 lead 在主工程手工合并

### 6.1.1 共享设备规则（2026-12-12 实战补充）

多个 agent 共用**同一台真机/模拟器**时，除了工作区，设备也是竞争资源：

1. **禁止在共用设备上执行 `adb logcat -c`** —— 会清掉别人正在取证的缓冲。
   正确姿势：每轮跑完立刻 `adb logcat -d` 落到主机侧独立文件（`scripts/artifacts/...`）。
2. **设备要分时独占**：跑连续实验（性能对照、时序验证）的 agent 需要 5~10 分钟不被打断。
   由 lead 明确划时段，其他 agent 转模拟器或只跑不需要设备的测试（JVM 单测、`app_process` 自检）。
3. **禁止"试探性装包"** —— 一次 `adb install -r` 就能把别人的实验打断并换掉 APK。
   装包前先 `adb shell dumpsys package <pkg> | Select-String lastUpdateTime`，确认是自己的构建。
4. **界面坐标会变**：发一条消息后输入框上移，硬编码坐标必然点空。
   每次用 `uiautomator dump` 现查（按文字/tag 找，再算 bounds 中心）。
5. **输入文字前必须先禁用输入法**：
   `adb shell ime disable com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME`
   否则 `adb shell input text` 被输入法（含中文拼音模式）吞掉，输入框始终为空 —— 今晚因此浪费了多轮。
6. **拉二进制文件不能用 PowerShell 的 `>`**（会写成 UTF-16 破坏 WAV/PNG），
   必须 `cmd /c "adb ... exec-out ... > file"`。

---

---

## 7. 与 HarmonyOS 项目的关系

- **只读引用**：`E:\liveTTS` 作为资产与知识来源，**不修改**
- 复用方式：`sourceSets` 指向外部目录（模型/Live2D/卡片），**不复制 GB 级文件**
- 结论继承：`E:\liveTTS\KNOWLEDGE.md` §1「已经做过的事」= 本项目的「不要重试清单」
