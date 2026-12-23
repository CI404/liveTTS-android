# 合规对齐与首次引导（Android 对齐鸿蒙 2.0.1）

本文件记录 Android 端本批次的实现对照、落盘格式、时序、与鸿蒙的差异、测试与残余。
参考（只读）：鸿蒙 2.0.1 的 `docs/COMPLIANCE_RESTORE_2026-12-17.md`、`pages/Legal.ets`、
`components/PrivacyGate.ets`、`services/PrivacyConsent.ets`、`pages/Onboarding.ets`、
`pages/OnboardingMode.ets`、`services/PersonaEngine.ets`、`rawfile/legal/*`。

范围：隐私同意闸门 / 关于与法律条款（含 AI 生成内容说明全文）/ AI 生成标识与首次 AI 语音提示 /
首次启动引导（三屏 + 本地·联网二选一）/ 中性默认人格（去内置角色）。

---

## 1. 唯一落盘约定：`PrivacyConsent`

代码：`app/src/main/java/com/livetts/android/core/compliance/PrivacyConsent.kt`
（纯 Kotlin object + 纯函数，JVM 单测直接可跑；不依赖 `android.util.Log`，写失败日志经 `logger` 注入）。

文件全部在应用私有 `filesDir/` 下，文件名、内容、版本号与鸿蒙 `PrivacyConsent.ets` **逐字节一致**：

| 文件 | 内容（UTF-8，无结尾换行） | 语义 | 读盘异常 / 坏文件 |
|---|---|---|---|
| `privacy_agreed.txt` | `2` | 存在且 **trim 后与 `POLICY_VERSION` 全等** 才算已同意 | 未同意（fail-closed） |
| `ai_voice_notice.txt` | `1` | 首次 AI 语音提示**已经真的播完** | 未播（fail-closed，宁可重复提示） |
| `ai_voice_notice_enabled.txt` | `on` / `off` | 语音提示开关；**文件不存在 = 开**，只有明确 `off`（忽略大小写/首尾空白）才算关 | 开（fail-open，不能漏播） |
| `onboarding_seen.txt` | `1` | 首次引导已看过；**只判断文件是否存在**（与鸿蒙 `Index.seenOnboarding` 一致） | 未看过（重新引导） |

- `POLICY_VERSION = "2"`（对应应用内《隐私政策》v2.0；1.0 的旧同意 `1` 不沿用，升级后重新征求同意）。
- 写盘：`FileOutputStream(file, false)` 覆盖写 UTF-8 字节、**不追加换行**、不自动建目录；失败返回 `false`。
  文件名/版本/内容只在 `PrivacyConsent` 内定义一次。
- 同意写失败：`ComplianceSession.onUserAgreed()` 先立本次进程内存标记再尝试落盘；**本次会话照常放行**
  （与鸿蒙语义一致：不能让用户永久卡在同意页）；下次冷启动若磁盘仍无 `2` 会再弹。
- 首次引导写失败同上：`ComplianceSession.onUserFinishedOnboarding()` 立会话标记，本次进入主界面；
  下次冷启动若 `onboarding_seen.txt` 仍不存在会再次引导（不会死循环，也不清空/重置任何既有数据）。
- 不清理、不覆盖用户的任何卡片、模型、模式、记忆、状态、日记、提醒、设置。

### 文案常量（与鸿蒙 2.0.1 原文一致）

| 常量 | 原文 |
|---|---|
| `AI_LABEL` | `AI 生成 · 内容由本机模型输出，仅供参考` |
| `AI_LABEL_CLOUD` | `AI 生成 · 内容由人工智能模型生成，仅供参考` |
| `AI_VOICE_TEXT` | `以下内容由人工智能生成` |
| `AI_VOICE_SPOKEN` | `これからながれるないようは、エーアイがせいせいしたものです。` |

`voiceSpokenFor(cardLang)`：`zh` → `AI_VOICE_TEXT`（中文原句）；`ja` / 空串 / 其他 → `AI_VOICE_SPOKEN`（日语假名句）。
Android 当前只内置日语 ONNX VITS 语音模型，但在有中文卡语言（`manifest.language = zh`）时仍按鸿蒙规则选句；
日语模型读中文句若合成失败，**不写已播标记**，下次重试（宁可不标记也不假装播过）。
内置 TTS 资产名 `vits/onnx/hk416.*.onnx` 与 `TtsConfig` 的常量**未改**（内部资产名，不是角色内容）。

### 闸门 / 首次引导路由状态机（纯函数，单测覆盖）

`core/compliance/ComplianceGate.kt`：

- `AppRoute { GATE, ONBOARDING, MAIN }`
- `GateStage { PROMPT, DECLINED }`
- `ComplianceGate.route(已同意磁盘, 会话同意, 已看引导磁盘, 会话已看引导)`：
  - 未同意（磁盘与会话都没有）→ `GATE`（**即使以前看过引导也先闸门**）；
  - 已同意但未看过引导 → `ONBOARDING`；
  - 已同意且已看过引导 → `MAIN`。
- `onDecline(PROMPT) = DECLINED`、`onDecline(DECLINED) = DECLINED`、`onReopen(...) = PROMPT`。
- `sessionContinuesAfterAgree(writeOk)` 恒为 `true`（写失败本次也放行）。
- `ComplianceSession`：本进程内存兜底标记（`agreedInThisProcess` / `onboardingSeenInThisProcess`），只活到进程结束；
  根路由 `ComplianceSession.route(filesDir)` 读盘 + 会话标记。

---

## 2. 闸门时序与「同意前」到底做了什么

### 2.1 同意之前的启动路径（逐项核对）

`MainActivity.onCreate` 现在只做：`enableEdgeToEdge()`、注入 `PrivacyConsent.logger`、读盘判定根路由、
把初始 `intent` 放入 `pendingIntents`；随后 `setContent` 在 `phase == GATE` 时只组合全屏同意页
（`ui/PrivacyGateScreen.kt`）。**不创建** Live2D WebView / `Live2DView`、**不调用** `LlmSession.ensureLoaded` /
`ConversationController.warmVoice`、**不安装** `ReminderConfig.sayProvider`、**不初始化** `ProactiveController` /
`CloudLlm`、**不探测** native / 模型、**不处理**调试或提醒 intent、**不申请**任何权限、**不排**闹钟、**不发声**。

旧的 `onCreate` 副作用去向：

| 旧副作用 | 新位置 |
|---|---|
| `handleReminderIntent(intent)` / `handleDebugIntent(intent)` | 同意并完成引导进入 `MAIN` 时由 `enterMain()` 按到达顺序重放 `pendingIntents`（`onNewIntent` 也先缓存） |
| `installReminderSayProvider()` | `startAfterConsent()`（幂等，只跑一次） |
| `ProactiveController.init` + `idleCheck` | `startAfterConsent()`；`idleCheck` 额外要求 `phase == MAIN` 且当前屏为 `Character` |
| 动画偏好 / `CardStore.applyActive` / `probeBackend` | `startAfterConsent()`（读本地状态；不触碰权限/网络/闹钟） |
| 云端配置 / Keystore 初始化 | `startAfterConsent()` 内 `CloudLlm.init(applicationContext)`（只读配置 + 解密 Key，不联网） |
| 提醒重排 | `startAfterConsent()` 后台线程 `ReminderResync.resync()`：槽位 + 未来一次性 + 自然语言重复规则 |
| `Proactive` 冷启/回前台问候 + 前台定时器 | `onResume()` 只在 `phase == MAIN` 时 `activateProactive()`；进入 `MAIN` 且 Activity 可见时也触发；`onUtterance` 再次检查 `phase == MAIN` |
| WebView / Live2D 常驻层、`LlmSession.ensureLoaded`、`ConversationController.warmVoice` | 只在 `AppPhase.MAIN` 的 `MainShell()` 组合里创建（同意 + 首次引导之后）；`Live2DSink` 也在此绑定 |
| 角色页语音输入探测（`SpeechInput.probeLanguages`）等 | 只在 `CharacterOverlay` 组合里（`MAIN` 之后） |

应用进程入口 `LivettsApp.onCreate`：
- 仍然注入 `ReminderConfig.smallIconRes` / `mainActivityClass`、`sayProvider = { null }`（纯赋值）；
- **未同意当前隐私政策时直接 return**：不建通知渠道、不初始化 `CloudLlm`、不 `rescheduleAll`；
- 已同意时：建渠道 + `CloudLlm.init` + `ReminderResync.resync()`（与旧行为一致，另补上一次性/NL 重排）。

广播接收器：
- `BootReceiver.onReceive`：未同意 → 记日志后跳过（不重排、不碰 AlarmManager）；已同意 → `ReminderResync.resync()`。
- `ReminderReceiver.onReceive`：未同意（含仅 1.0 旧同意）→ 忽略本次广播，不响铃/不重发/不写 pending；
  已同意 → 原逻辑不变。同意之后 `MainActivity.startAfterConsent()` / `BootReceiver` 的 `ReminderResync.resync()`
  会依据已有 `reminders.json` + `nl_reminders.json` 重新排定未来提醒——**升级用户不丢提醒**。

`ConversationController.Voice` 纵深防御：`speak()` / `playFiller()` 的 worker 任务开头再次检查
`ComplianceSession.isAgreed(filesDir)`，未同意直接不发声（正常路径下闸门不会让它们被调用）。

### 2.2 同意页交互

`ui/PrivacyGateScreen.kt`（Compose 全屏，不是 Dialog）：
- 态 `PROMPT`：标题「隐私保护提示」+ 四节说明（数据只在本机 / 本机系统能力与权限 / AI 生成内容 / 角色与 2D 外观）；
  真实可点的《隐私政策》《用户协议》《AI 生成内容说明》全文入口（`ui/LegalScreen.kt`，返回后仍停在本态，`gateStage` 由 `MainActivity` 保留）；
  「同意并继续」主按钮、「暂不同意」次按钮。
- 态 `DECLINED`：「无法继续使用」+「未同意隐私政策无法使用本应用。」+ 说明 +「退出应用」（`finish()`）+「重新阅读隐私提示」（回 `PROMPT`）。
- 返回键：同意页/拒绝态都 `finish()`（不能绕过闸门进主界面）；从闸门打开的全文页返回先回闸门。
- 同意前不会请求权限、联网、排闹钟、朗读或主动问候；`onAgree` 后才 `startAfterConsent()`。

### 2.3 与主界面相关的说明

- `MainActivity` 根路由：`phase ∈ { GATE, ONBOARDING, MAIN }`，`setContent` 用 `when` 切换三个分支；
  没有在后台偷偷组合主界面（WebView、模型预载、TTS 预热均在 `MAIN` 分支内）。
- `onResume`：只有 `phase == MAIN` 才启动主动关怀；`onPause` 仍停止前台定时器。
- `AppPhase` / `gateStage` / `legalOverlay` 是 Activity 字段的 Compose state；配置变化走 `configChanges` 不重建；
  即使重建，根路由按磁盘标记 + 进程内 `ComplianceSession` 重新判定，不会因为写盘失败反复弹闸门/引导。
- 首次引导选择「联网模式」后未配置端点/模型/API Key/隐私同意时：
  - 角色页输入条上方常驻提示卡「联网模式未就绪」+「去设置」；
  - 自由对话在 `ConversationController.runTurn` 中明确气泡 + 状态行提示先去「设置 → 云端对话」配置或切回本地，
    **不静默改用本地、不假装云端可用**；本地直答意图（时间/日期/提醒等）仍照常工作；
  - 配置完成后返回角色页重新计算提示并消失；云端就绪时 `noModel` 提示不再显示（联网模式不需要本地模型）。
- 调试通道（仅 debuggable）：`livetts.debug.chat / debug.screen / debug.cardimport / debug.reminderline` 等
  在同意并通过首次引导（`phase == MAIN`）之后照常工作；同意前到达的调试 intent 会被缓存，进入 `MAIN` 时重放。

---

## 3. 常驻 AI 标识与首次 AI 语音提示

### 3.1 角色页常驻 AI 标识

- 位置：`MainActivity.kt` 的 `CharacterOverlay` 底部输入条**正上方**一行 10sp 小字（不遮气泡、顶部按钮、输入条）；
  WebView 气泡内 `app.js` 的「AI 生成」小字**保持不动**（未改任何 JS/资源）。
- 文案来自 `PrivacyConsent.AI_LABEL` / `AI_LABEL_CLOUD`（不在 UI 写死），选择逻辑
  `ComplianceGate.aiLabelFor(isCloudMode, lastReplyEngine)`：

| 当前推理方式 | 最近一次实际产出回复的引擎 | 显示 |
|---|---|---|
| 本地模式 | 任意 / 尚无回复 | `AI_LABEL`（内容由本机模型输出） |
| 联网模式 | 尚无回复 | `AI_LABEL_CLOUD`（内容由人工智能模型生成） |
| 联网模式 | 云端模型成功回复（`runCloudTurn` 的 `raw.ok && sawDone`） | `AI_LABEL_CLOUD` |
| 联网模式 | 本机产出（本地直答 / 无模型提示 / 云端失败回落本地后本地成功 / 本地规则等） | `AI_LABEL` |

- 回复引擎状态：`ConversationController.lastReplyEngine`（`ReplyEngine?`，null = 尚无回复），
  由 `noteReplyEngine()` 更新并通知 `addReplyEngineObserver`（`CharacterOverlay` 订阅并切主线程刷新）。
  覆盖的本地产出：意图直答、自然语言提醒确认/出错、本地 LLM `onDone`、格式兜底台词、无模型/LLM 拒绝提示、
  主动问候（`sayProactive`）、轻点台词（`tapSpeak`）、长按语气词（`longPressReaction`）、
  对话页 `ChatScreen` 本地回复（`noteLocalReplyFromChat()`）。
  云端产出：`runCloudTurn` 成功（流式句子播完且 `sawDone`）→ `CLOUD`。
  云端失败但未回落（错误提示气泡）不改变最近引擎（错误不是模型回复）。
- 用户切模式：模式存在 `filesDir/inference_mode.txt`；从「设置 → 云端对话」/ 首次引导切换后返回角色页，
  `CharacterOverlay` 重新进入组合时重读模式并重算文案（`cloudMode` 用 `remember` 按进入组合读取）。

### 3.2 首次 AI 语音提示（唯一发声队列）

Android 的发声入口（核对全仓）：

- `ConversationController.Voice.speak(context, jp)`：所有经 `ConversationController` 的发声都走它——
  本地对话回复（流式首句 + onDone 收尾）、格式兜底台词、云端流式 `onSentence` / `onDone`、
  主动问候 `sayProactive`、轻点台词 `tapSpeak`、自然语言提醒确认/异常、意图直答、
  无模型/云端错误提示、长按实时合成的语气词（缓存未就绪时）。**统一在 `Voice.speak` 的 worker 队列开头调用 `maybePlayVoiceNotice(context)`。**
- `ConversationController.Voice.playFiller(context)`：长按「立刻反应」的预合成缓存语气词（不起 `speak`）。
  它是真正发声，所以在同一 worker 队列里先 `maybePlayVoiceNotice(context)` 再播缓存 PCM。
- **未覆盖（有意排除）**：设置页「跑 TTS 设备自检（出声）」的 `tts/TtsDeviceSelfTest.kt`
  （直接 `TtsEngine.create/synthesize` + `AudioOut`，是诊断工具而非角色 AI 内容，也不经 `ConversationController`）；
  其辅助 `tts/TtsSelfTest.kt` 同样只在自检内使用。
- `Live2DController.say(jp, zh)` 只是 WebView 气泡显示，不发声；`app.js` 不改。

`Voice.maybePlayVoiceNotice()`（只在 `worker` 线程调用，天然与语音串行、不叠音）：

1. 判定 `PrivacyConsent.shouldPlayVoiceNotice(已同意[磁盘或会话], voiceNoticeDone, isVoiceNoticeEnabled)`：
   已同意 + 尚未真的播过 + 开关开（文件不存在 = 开）。不满足直接返回 `false`（关闭时**不播也不写标记**）。
2. 主线程 `Toast` 显示 `AI_VOICE_TEXT`（`LENGTH_LONG`）+ `sink.status(AI_VOICE_TEXT)` 兜底；Toast 先于合成/播放发出。
3. 当前卡语言：`CardStore.active(context)?.language ?: "ja"`；送入 TTS 的句子是 `PrivacyConsent.voiceSpokenFor(cardLang)`。
4. 用 `Voice.ensureLocked` 的同一个 `TtsEngine` 直接 `synthesize(spoken)`（**不经过 `speakSegment`**：不写气泡、
   不计入 turn 统计、不驱动口型、不写记忆/历史/最近对话）；用独立 `AudioOut.playBlocking(pcm)` 播放。
5. **只有真正播完才写标记**：`pcm` 非空 + `AudioOut.lastPlaybackCompleted == true`（`playbackHeadPosition` 到达总帧数）
   + 耗时 > 0 → `PrivacyConsent.markVoiceNoticeDone(files)`（写失败只影响下次会再播）。合成失败、AudioTrack 异常、
   音频焦点丢失/看门狗打断（`lastPlaybackCompleted == false`）→ 不写，下次朗读前重试。
6. 提示播完（无论成功失败）后继续原任务的正常朗读；提示与原句在同一 worker 串行，`pending` 计数包含提示时长，
   `awaitIdle` / `busy` 语义保持一致。气泡（`bubble()`）在原任务里只显示原句，不含提示文本。
7. 开关关闭时：不播、不写标记；之后重新打开且 `ai_voice_notice.txt` 仍不存在 → 下次朗读前补播一次。
   已经真的播过（标记存在）后再关再开不会重复播（与鸿蒙 `setVoiceNoticeEnabled` 只写开关文件、不清标记一致）。

`AudioOut` 新增只读属性 `lastPlaybackCompleted`（`playBlockingPcm16` 每次开始先置 `false`，正常到达总帧数才置 `true`；
异常/焦点丢失/看门狗超时保持 `false`），供提示判定「真的播出成功」，不改变原播放流程与返回值。

### 3.3 开关 UI

设置页（`MainActivity.SettingsScreen`）新增始终可见的 `SmallTitle("AI 生成与语音提示")` 卡片：
- `BasicComponent(title="首次播放 AI 语音提示", summary=…, endActions = Switch)`；
- 初始值 `PrivacyConsent.isVoiceNoticeEnabled(context.filesDir)` 读盘为准（默认开）；
- 切换时调用 `PrivacyConsent.setVoiceNoticeEnabled(filesDir, next)`：
  - 写成功 → 更新开关状态并提示「开关已保存…」；
  - **写失败 → 不改变开关状态（不回显成功），显示红色「保存失败：无法写入语音提示开关，请检查存储空间后重试」**。
- 说明文案：首次真正朗读前播一次「以下内容由人工智能生成」，默认开启；关闭期间不播放也不记为已播；
  之后重新打开时若尚未播过，下次朗读前会补播一次。
- 未做「重置首次语音提示」按钮（鸿蒙无此入口，按约定不加）。

---

## 4. 关于与法律条款（全文移植 + Android 事实改写）

### 4.1 文件与入口

- 文本唯一来源：`core/compliance/LegalDocuments.kt`（纯 Kotlin 常量，单测可断言版本与关键句）。
  - `LegalDocuments.privacy`：《LiveTTS 隐私政策》v2.0；
  - `LegalDocuments.agreement`：《LiveTTS 用户协议》v2.0；
  - `LegalDocuments.aiNotice`：《AI 生成内容说明》；
  - `aiNoticeSummary()`：关于页的 AI 说明摘要。
- 页面：`ui/LegalScreen.kt`（`LegalDoc { ABOUT, PRIVACY, AGREEMENT, AI_NOTICE }`）。
  - 设置页底部 **`SmallTitle("关于与法律条款")` + 常驻入口卡片**（不折叠、不隐藏、不需解锁）→ `Screen.Legal` → 关于页：
    应用名、版本（读已安装 APK 的 `packageManager.getPackageInfo().versionName`，当前构建 1.0.1；未改 `build.gradle` 版本号）、
    AI 生成内容说明摘要、三篇全文入口、数据与联网边界说明、包名/开发者/联系方式。
  - 隐私闸门 → 直接打开对应全文（`LegalScreen(initialDoc = …)`，返回回到闸门，闸门状态不丢）。
  - 从关于页点进全文 → 返回先回关于页；`BackHandler` 与顶栏返回一致。
- 版本：隐私政策 `v2.0`（`LegalDocuments.VERSION_NAME = "2.0"`）对应 `POLICY_VERSION = "2"`；生效/更新日期 `2026-12-24`。

### 4.2 与鸿蒙文本的差异（按 Android 事实改写，不照抄离线表述）

| 项 | 鸿蒙 2.0.1 | Android 本批次 |
|---|---|---|
| 包名 / 联系方式 | `com.livetts.app` / liveTTS-harmony Issues | `com.livetts.android` / `https://github.com/CI404/liveTTS-android/issues` |
| 网络 | 商店版无 INTERNET；联网版补充说明 | 清单声明 `INTERNET` / `ACCESS_NETWORK_STATE`：只用于用户主动配置并同意后的云端对话、联网工具与在线语音识别；本地模式不发起请求；不运营中转服务器 |
| 权限清单 | MICROPHONE / FILE_ACCESS_PERSIST / PUBLISH_AGENT_REMINDER / GET_BUNDLE_INFO | `RECORD_AUDIO` / `POST_NOTIFICATIONS` / `USE_EXACT_ALARM` / `RECEIVE_BOOT_COMPLETED` / `INTERNET` / `ACCESS_NETWORK_STATE`；可选 `USE_FULL_SCREEN_INTENT` / `VIBRATE` / `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`；逐条写用途与不授权后果 |
| 语音输入 | 离线引擎 | 优先系统端侧识别、音频不落盘；端侧不可用且用户明确同意才用系统在线识别（Google），可在设置选「仅离线」 |
| 本地运行时 | MindSpore Lite / llama.cpp / 自研渲染 | llama.cpp（GGUF）、ONNX Runtime（两段式 VITS，内置日语语音模型）、WebView 内 Live2D 前端脚本（PixiJS / Cubism Core 等，随构建资产打包） |
| 角色素材 | 不内置、用户导入 | 不内置任何角色卡/人格模型/角色外观素材；内置的只有本地语音模型与 2D 渲染前端脚本；AI 标识与语音提示说明按已实现能力写 |
| 数据落盘 | `files/cards/<id>/…` 等 | `filesDir/cards/<卡 id>/history.json|memory.json|state.json|diary.json`、`proactive.json`、`nl_reminders.json`、`reminders.json`、`llm_cloud.json`、`inference_mode.txt`、`privacy_agreed.txt`、`ai_voice_notice.txt`、`ai_voice_notice_enabled.txt`、`onboarding_seen.txt`、`tts-selftest.wav`/`tts-say.wav`（仅自检）、模型候选目录、`lcard-import/`；**不写** Android 没有的 `diag.log` / `last.wav` |
| API Key | HUKS / 安全存储 | Android Keystore AES-256-GCM（别名 `livetts_cloud_llm_key_v1`），SharedPreferences 仅存密文与随机 IV，Keystore 不可用不降级明文；数据源 Key 同样加密 |
| 备份 | — | 清单 `allowBackup=false`，隐私政策/协议如实写明 |
| 联网补充说明 | cloud flavor 末尾追加 | Android 单包：主文档直接写可选联网（云端对话 / 联网工具 / 在线语音），不再需要 flavor 分支 |
| 语音提示位置文案 | 「角色卡 → 高级设置」 | 「设置 → AI 生成与语音提示 → 首次播放 AI 语音提示」（与实现 UI 一致） |
| 举报/联系方式 | liveTTS-harmony Issues | liveTTS-android Issues |

- 隐私政策不出现「没有网络权限 / 无法联网 / 技术上无法联网 / ohos.permission / module.json5」等对 Android 不成立的句子（单测断言）。
- 不声称未实现的能力：第三方组件只列实际打包的（llama.cpp / ONNX Runtime / PixiJS / Live2D 前端 / G2P 词典）；不写未提供的联网数据源清单承诺，写明「以设置页显示为准」。

---

## 5. 首次启动引导（`ui/OnboardingScreen.kt`）

触发：已同意当前隐私政策 **且** `filesDir/onboarding_seen.txt` 不存在（磁盘与会话都没看过）。
全屏 Compose 页，自己管理页内状态；不请求权限、不联网、不下载、不朗读；由 `MainActivity.OnboardingRoot()` 承载。

1. 三屏说明（顶部「首次设置 · n/3」+ 每屏右上角「跳过」）：
   - **屏 1 完全在本机运行**：默认本机对话/语音合成；不内置人格模型与角色卡、模型需自行准备（**不承诺下载**）；
     不导入角色卡用中性默认人格与内置通用短句；联网模式可选；AI 标识与语音提示已生效。
   - **屏 2 需要准备两样东西**：
     - ① 人格模型 `.gguf`（本地对话必需）：展示真实候选目录——`LlmSession.candidates(context)` 的首个（应用外部私有 `Android/data/com.livetts.android/files/models/`）与含 `Download` 的候选（`/sdcard/Download/livetts-models`）；放好后到「设置 → 本地模型」点「重新扫描」；
     - ② 角色卡 `.lcard`（可选）：展示真实 `CardStore.importDir(context)` 路径（`Android/data/com.livetts.android/files/lcard-import/`），到「设置 → 角色卡」点「扫描并导入」或用文件选择器导入；
     - 「去「设置」导入角色卡 / 本地模型」按钮 = 复用现有设置页（不新造第二套导入），点击即写 `onboarding_seen.txt` 并进入设置页。
   - **屏 3 准备就绪**：「选择运行方式」/「进入应用（使用本地模式）」。
2. **运行方式（屏 4）**：默认选「本地模式」（推荐）；可选「联网模式」。
   - 选本地 →「继续」→ 写 `inference_mode.txt = local`（复用 `InferenceMode.write`）。
   - 选联网 →「继续」→ 先弹 Compose `Dialog`「开启联网模式？」隐私确认（说明对话会发送到用户自行填写的第三方端点；
     需先在「设置 → 云端对话」填写 Base URL / 模型 / API Key 并同意云端隐私说明；配置完成前不会当作云端可用；
     可随时切回本地、失败可按设置回落本地）；「同意并开启」才写 `inference_mode.txt = cloud`；「取消」不保存并留在本页提示「已取消，未开启联网模式」。
   - 模式写盘失败：Toast 如实提示「模式保存失败（下次启动会再询问）；本次仍按已选方式进入」，并继续；
     若写失败导致文件仍为空/旧值，读取端保持原默认（本地）或旧模式（不破坏现有模式设置）。
   - 「跳过」（每屏右上角，或运行方式页「跳过（保持默认本地模式）」）：不写模式文件（默认本地），写 `onboarding_seen.txt` 并进入角色页。
3. 选择「云端但未配置」：见 §2.3 的「联网模式未就绪」提示（角色页常驻卡 + 对话气泡/状态行）。
4. 标记写入：`ComplianceSession.onUserFinishedOnboarding(filesDir)` → 会话标记 + 尝试写 `onboarding_seen.txt`；
   写失败时本次仍进入 `MAIN`（`ComplianceSession` 兜底，Activity 重建也不重复弹），下次冷启动若文件仍不存在再引导一次。
5. 未做「重新查看首次引导」入口（鸿蒙无，按约定不加）。

---

## 6. 中性默认人格（去内置角色）

- `persona/PersonaPrompts.kt`：
  - `DEFAULT_PROMPT` 改为鸿蒙 2.0.1 中性版（逐字）：
    ```
    あなたは親切で簡潔な会話相手。
    「日本語|||簡体字中国語」の1行のみ。右は漢字、動作描写禁止。
    /no_think
    ```
  - 删除旧的内置角色示例常量与按 `system == DEFAULT_PROMPT` 的选择分支；`buildFewshot(system)` **恒返回**
    `FEWSHOT_NEUTRAL = "おはよう。|||早上好。"`（参数保留仅为调用点兼容，结果与 system 无关）。
  - 用户卡片 `persona.txt` 仍原样进入 system / 云端人格，不受影响。
- `core/ConversationController.kt`：
  - `PERSONA_BODY` → `"あなたは親切で簡潔な会話相手。"`（与默认人格同句）；
  - `FORMAT_RULES` 示例、`EXTRA_FEWSHOT_ACTION`（摸头回应）、`EXTRA_FEWSHOT_ZH_INPUT`（中文输入仍日语回答）中的傲娇台词改成中性示例；
  - 默认人格分支仍为 `FORMAT_RULES + WEATHER_LEAD + PERSONA_BODY + noThink + fewshotTurns(base) + 两组补充 few-shot`，
    格式行 / `/no_think` 锚点 / ChatML 拼接未变；few-shot 内容变为中性。
  - **warm KV 快照**：native（`native/llama_jni.cpp`）在内存用 `warmSystem == system` 判断复用，在磁盘快照头
    `WarmFileHeader` 里用 `sysHash1`（FNV）+ `sysHash2`（独立 hash）校验 system；system 变了会 `DropWarmBlock()` 并拒绝旧
    `<model>.warm.bin` 重建（日志 `system=0 ... rebuilding`）。所以人格/few-shot 改动后首次生成会自动重建快照，不会误用旧人格 KV；
    `setCardPersona()` 仍清空 Kotlin 层 `systemCache`。**未改 native 代码**。
- `persona/LineBank.kt` 的 `DEFAULT_LINES`：保留 9 条通用短句；逐条检查并中性化两条带口癖的：
  - `ready`：`準備できてるわよ。/ 准备好了哦。` → `準備できてるよ。/ 准备好了。`
  - `hmm`：`ふん、別に。/ 哼，没什么。` → `うん、そうだね。/ 嗯，是啊。`
  - 其余 7 条（こんにちは / な、なに？ / くすぐったい… / 少し待ってて / お疲れさま / またね / ありがとう）为通用日常短句，保留。
  - 无角色卡时：LLM 正常走中性默认人格；LLM 失败/格式兜底/无模型/轻点长按走内置通用短句与本地规则，与鸿蒙 builtinFallback 精神一致。
- `chat/ChatScreen.kt`：聊天记录名 `HK416` → `AI 角色`，`HK416（生成中）` → `AI 角色（生成中）`（注释说明中性记录名）。
- 未改：`TtsConfig` 的 `hk416.*` 资产路径、`SYMBOL_COUNT_HK416`、`meta.json`、`OnnxTts.kt` 的模型加载、G2P 词典；
  采样参数（noThinkMode / contextMode / maxTokens 等）未调。
- 残余（允许保留的 `HK416/hk416` 字样）：TTS 资产名与 `TtsConfig` / `OnnxTts` / `meta.json`；Live2D/LineBank 历史注释里的资产示例；
  `MainActivity` 调试通道注释里的示例卡名；测试夹具的 `hk416` 卡片目录/ID 与旧解析样本（非默认人格/UI 文案）。
  默认人格常量、few-shot、`LineBank.DEFAULT_LINES`、ChatScreen 记录名中已无角色名（单测断言）。

---

## 7. 单测与构建

新增测试文件（`app/src/test/java/com/livetts/android/core/compliance/`）：

- `PrivacyConsentTest`（13 项）：常量逐字节、`voiceSpokenFor`、版本全等/空/坏字节/旧版本/目录/trim、写盘精确字节与失败、
  开关默认开/仅 off 关/非法内容开/读盘异常开/写盘失败、提示判定矩阵、关闭不写标记再开启补播、首次引导存在性与写失败。
- `ComplianceGateTest`（8 项）：路由真值表（未同意含旧版/已同意未见引导/会话兜底/老用户直接 MAIN）、
  两态转换与文案、同意写失败仍放行、常驻 AI 标识按模式 + 实际引擎切换（含回落本地切回）、
  `ComplianceSession` 写盘失败兜底与磁盘标记路径。
- `LegalDocumentsTest`（4 项）：三篇文档完整性/版本 v2.0 ↔ POLICY_VERSION "2"、Android 权限与落盘事实、
  不出现鸿蒙离线不实表述、协议的可选联网/备案口径、AI 说明覆盖两条标识 + 语音提示 + 局限。

更新测试：`PersonaPromptsTest`（默认 prompt 中性逐字、fewshot 恒中性、无内置角色常量/字段、卡片人格 fixture 去角色名）、
`CloudProtocolTest`（空人格回落中性 + 无 HK416）、`CloudLlmEngineTest`（默认 fixture 人格中性）。

构建与测试（2026-12-24，Windows，JDK 21，`-PlivettsSourceRoot=E:/liveTTS`）：

- `gradlew.bat assembleDebug -PlivettsSourceRoot=E:/liveTTS --console=plain` → **BUILD SUCCESSFUL**；
  `app/build/outputs/apk/debug/app-debug.apk` ≈ 235,351,947 B（224.45 MB），版本号保持 `1.0.1 (3)` 未改。
- `gradlew.bat test --console=plain` → **BUILD SUCCESSFUL**；
  `testDebugUnitTest` 25 suites / **370** tests / 0 failures / 0 errors / 1 skipped；
  `testReleaseUnitTest` 25 suites / **370** tests / 0 failures / 0 errors / 1 skipped；
  合计 **740 项 / 0 失败 / 2 跳过**（基线 690 项 / 0 失败 / 2 跳过 → 新增 50 项：25 项 × debug/release 两变体）。

未做真机/模拟器验证（按约束未碰设备）。

---

## 8. 残余 / 需要 lead 真机确认 / 未做项

需要真机确认：
1. 首次安装：同意页全屏展示、滚动、三链接进全文返回后状态不丢、「暂不同意」→ 退出应用；同意前无权限弹窗/通知/朗读/网络/闹钟。
2. 同意后首次引导：三屏 + 运行方式二选一 + 联网确认框的排版（长路径文本换行、小屏滚动、按钮可达）；选联网但未配置时角色页「联网模式未就绪」与对话提示；
   「去设置导入」落到设置页。
3. 首次 AI 语音提示：Toast + 语音真实播出（假名句对内置日语模型可读；中文卡语言走 `voiceSpokenFor("zh")`）；播放完成后 `ai_voice_notice.txt` 才出现；
   开关关闭不播不写，重新打开补播一次；长按缓存语气词也先播提示；音频焦点被抢/打断时不写标记、下次重试。
4. 角色页常驻 AI 标识位置（输入条上方一行小字）是否遮挡/拥挤；本地/云端回复/回落本地/切模式后文案切换。
5. 升级路径：已有卡片/模型/模式/记忆/提醒数据保留；同意后提醒（槽位 + 未来一次性 + NL 重复）恢复排定、到点响铃；
   `livetts.debug.chat / debug.screen / debug.cardimport` 在同意并过完引导后工作。
6. 深色主题/大字体/横竖屏切换（Activity 配了 configChanges）下新页面排版；`Android/data/...` 路径在当前 Android 版本的展示与可达性（与既有设置页一致）。

已知取舍 / 未做（本批次外或有意排除）：
- 设置页「跑 TTS 设备自检（出声）」不触发首次 AI 语音提示（诊断工具、非角色 AI 内容，直接走 `TtsEngine`/`AudioOut`）。
- 未做「重置首次语音提示」入口；未做「重新查看首次引导」入口。
- 未做：人格编辑页、能力总览页、静音/互动/启动恢复开关、外置 Live2D 模型库/bindings、气泡时长 TTS 同步（按约定留给下一批）。
- 法律文本为 Android 单包口径；没有为 Android 引入 flavor 拆分。发布版本号仍为 1.0.1，最终由 lead 改 2.0.0；关于页版本号读已安装包信息，无需再改代码。
- 未新增第三方依赖；未改 `build.gradle.kts`、manifest、TTS 资产、G2P、`app.js`/WebView 资产。
- `Live2DTestActivity`（仅 debug 诊断用、需显式启动，不参与首启入口）未接入闸门；`MainActivity` 是唯一 launcher。
- 法律文本/附件链接指向 GitHub Issues（Android 仓库）；公网隐私政策页面不在本仓库范围。
