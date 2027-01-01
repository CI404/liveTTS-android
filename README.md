# liveTTS-Android

> 一个跑在手机上的角色伴侣：Live2D / PMX / glTF / Spine 立绘、端侧语言模型（GGUF）、ONNX 与角色卡内语音、可选云端多模型对话与联网工具（v3）。
> 属于 [liveTTS](https://github.com/CI404/liveTTS) 项目的一部分，是**与鸿蒙端 V3.0.0（3000000）对齐的 Android 端**。

**当前版本：`3.0.0`（versionCode `9`）** · 包名 `com.livetts.android` · Android 8.0+（minSdk 26）· `arm64-v8a` + `x86_64` · 签名证书与旧版相同（可覆盖升级）。

> **文档状态（2027-01-01，RC04 定稿）**：本 README 已更新为 **RC04 最终状态**（冻结 `dda7fe55b0434c19fb920b5bbbd441ecfe8fbcbe` / tree `2bf48d1a3636ea694f988addae9c94bcdc90921b`）。RC04 已补齐 DS-09 对齐审计的 P1 功能缺口（中文语音合成、云端联网工具、首次引导/隐私同意/法律页）与多项 P2（B1 记忆提取、最近对话、人设编辑、今日简报、主动关怀、提醒重复、PMX 生命感、连续语音续听、AI 标识/首次朗读提示），修复了用户反馈的 3D 模型不加载问题，并修复“生成回复期间仍强制降到 20fps”的问题（现在生成期间跟随「动画流畅度」设置，含无上限；仅用户显式选择「暂停动画」才暂停）；独立复审（DS-09-rc04）对齐度 **A−（15 行 13 对齐 / 2 部分 / 0 缺失 = 14/15 ≈ 93%；按主仓 Joint-03 功能面约 90%）**。**真机冒烟已完成（2027-01-01 晚，小米 24129PN74G / Android 17 / HyperOS 4.0.1）**：同签名覆盖安装保数据、隐私 v3 重同意/本地模式、Live2D 与 PMX 真实渲染、主动关怀问候与真实 TTS 合成播放日志、本地 GGUF 生成、最近对话持久化、假云端配置 Keystore 强杀恢复/清除；测后已恢复原设置与用户角色。**听感、真实麦克风/连续语音续听、zh 卡真实 `.ms` 中文出声、真实云端 function calling/外部 API、通知/重复提醒触发、120FPS 真实帧率等仍未验**。模拟器与真机证据、残余差异见 [真机验证记录](docs/REAL_DEVICE_RC04.md) 与下文。本文不宣称「与鸿蒙完全对齐」。
> **本仓库不含任何角色资产、模型权重、语音模型与 Live2D Cubism Core**（详见[你需要自己准备](#你需要自己准备)与[许可](#许可)），clone 后需要自备资产才能构建出可用的 APK；构建产物含内置示例角色 HK416（Live2D）与内置语音合成模型（构建期从 `-PlivettsSourceRoot` 同步，非仓库内容）。

---

## 简介

liveTTS-Android 把「端侧 AI 角色伴侣」搬到 Android：**对话、语音、立绘全部在本机完成**，不联网也能用。默认本地模式；只有你在应用里**显式配置并同意**后才会使用云端能力（云端多模型对话、联网工具），随时可以切回本地。

- **本地优先**：默认本地 GGUF 推理 + 本机语音合成 + WebView 渲染立绘；无遥测、无统计、无广告 SDK。
- **对齐口径**：以鸿蒙主仓 **Joint-03**（2027-01-01，219 文件）为对齐基线；鸿蒙 Joint-04/05/06 为**未合并候选**（Joint-06 被 P1-01 阻断），不计入「鸿蒙已交付能力」，仅在差异中提及。
- **如实表述**：RC03 独立核实（DS-09）15 行 **8 对齐 / 7 部分 / 0 缺失**（≈77%，功能面约 70%）→ RC04 复审（DS-09-rc04）**13 对齐 / 2 部分 / 0 缺失**（14/15 ≈ 93%，功能面约 90%）；剩余差异主要是**部分真机深项未验**与 P2/P3 残余，而非功能缺失。请勿把本 README 理解为「与鸿蒙完全对齐」的承诺。

## 当前版本与主线

| 项 | 值 |
|---|---|
| 应用版本 | `versionName 3.0.0` / `versionCode 9`（与已发布 3.0.0 相同，未改版本号） |
| 包名 / 形态 | `com.livetts.android`（Android V3，与鸿蒙 V3.0.0 / 3000000 对齐的 Android 端） |
| SDK / ABI | minSdk 26（Android 8.0+）/ targetSdk 36 / compileSdk 36；`arm64-v8a` + `x86_64` |
| 正式签名证书 SHA-256 | `93472e06a46509b6762ff995ecdd008d3a81585859e26f54b1ee9b39fe436635`（与 v1.0.1 / v2.0.0 / v2.1.0 / v2.2.0 / v2.3.0 / 3.0.0 相同） |
| RC04 冻结提交 / 源码树 | `dda7fe55b0434c19fb920b5bbbd441ecfe8fbcbe` / `2bf48d1a3636ea694f988addae9c94bcdc90921b`（工作区 clean，无 remote；基线 RC03 `7ce0584…`，共同基线 `13f53a3`） |
| 自动化测试（RC04） | **35 个测试类 / 527 项 / 0 失败 / 0 错误 / 0 跳过**（RC03 22 类 298 项全部保留 + RC04 新增 13 类 229 项）；六时区（UTC / Asia/Shanghai / America/Los_Angeles / Asia/Tokyo / Europe/London / Pacific/Auckland）每区 **35 类 527/527** |
| 独立复核（RC04） | DS-09-rc04 只读复审 **A−**（14/15 ≈ 93%；功能面约 90%）；独立核对 HEAD/tree/clean、产物 SHA-256、dex 来源、35 套 527 项、source.zip 650 条目、changes.patch 102 文件、APK 资产；未复跑 Gradle/六时区/模拟器/真机。DS-07 式独立审计（`audit-rc04-0101`）日志已全绿、最终报告待 DS-07/Lead 发布：已见 verify-apk 21/21 PASS、APK 对比稳定条目 0 差异、RC04 探针全 PASS、独立 JUnitCore 矩阵全绿（顺序/反序/shuffle/隔离/六区各 527/0 + 逐类独立 JVM 0 失败）；官方 `-PlivettsTestTz` Gradle 六区矩阵 六区全部 527/0；结论以 Lead 最终发布为准 |
| 设备验证（RC04） | **真机冒烟（小米 24129PN74G，Android 17 / HyperOS 4.0.1，2027-01-01）**：同签名覆盖安装 Success 且 firstInstallTime 保持 2026-12-12；隐私 v3 重新同意→本地模式；Live2D READY 396/454ms；PMX 测试卡 READY 92ms 且 3D 完整渲染；主动关怀问候真实 TTS `synth=1109ms`、`samples=55808`、`audio=2.53s` 与 AudioTrack 播放日志；本地 GGUF `first token 2894ms / n=20 / total 5212ms`；最近对话重启持久化；假云端配置 `RealTestA` 保存启用、强杀重启恢复，随后切回本地并清除；测试 PMX 卡/导入文件已删，HK416/星野爱与设置恢复。**未验**：听感、真实麦克风/连续语音续听、zh 卡真实 `.ms` 中文出声、真实云端/function calling/外部 API、通知/重复提醒触发、120FPS 实际帧率/耗电、折叠/大字号/横屏/浅色、glTF/Spine 真机渲染等（见[真机验证记录](docs/REAL_DEVICE_RC04.md)）。模拟器 release/ debug 实测见交付文档 |
| 发布状态 | RC04 已冻结（2027-01-01）并完成真机冒烟；发布资产见 GitHub Release（tag `v3.0.0-rc04`）与下载页；发布说明见 `docs/release/RELEASE_NOTES_v3.0.0.md` |

### RC04 对齐完成内容（2027-01-01 定稿；以 DS-10..DS-18 报告与交付文档为准）

| 线 | 内容 | 状态 |
|---|---|---|
| DS-10 | **3D 模型不加载修复**（用户反馈）：新增 `assets/character/style.css`（鸿蒙同源 2,029 B）；`pmx.html` `#stage-wrap` fixed/`#loading`/`#bubble` 兜底/`__probe` 空实现；`scene.html` canvas fixed+100%；`scene.js` `__probe` 补方法；`CharacterAssetTest` 6 项。根因：APK 从未打包 `pmx.html` 引用的 `./style.css`；Android WebView `html/body height:100%` 与 `100vh` 均=0 → canvas CSS 高度 0（WebGL 在画但不可见，glTF/Spine 同受影响）；3D 页缺 `__probe.drain/info/snapshot` 每 2s JS 报错。**非 RC03 回归**（RC02 同样失败） | **已修复**；模拟器实测 PMX（`pmx_clukay_v3` READY 172ms）/glTF（152ms）/Spine（51ms）/内置 Live2D（1143ms）正常、无 JS ERROR；**真机 PMX READY 92ms 完整渲染（2027-01-01）**；glTF/Spine 真机未验 |
| DS-11 | **中文语音合成**：`G2P.kt` 移植鸿蒙 zh 前端（`zh-pinyin-dict`、`zhToTokens`/`emitZhSyllable`、combined/separate 声调模式）；`zh_dict.json`（1,406,199 B，words 45,966 / chars 20,901 / syllables 414）打进 `assets/vits/tts/`；`VoiceCapability` `routeFor`/`zhVoiceUsable`（真实 `.ms` >1MB + `MSL2` + zh G2P + 拼音符号 + arm64）；`TtsEngine` zh 路由；`ZhTtsTest` 10/10（14 样本与独立 Python 移植的鸿蒙 G2P 逐字一致） | **已实现（代码/JVM/打包）**；**真机 arm64 + 真实 `.ms` 中文实际出声未验**；x86_64 模拟器/占位卡回退日语台词 + 内置日语 ONNX |
| DS-12 | **云端联网工具**：`core/CloudTools.kt`（weather/time/wiki/fx/calc/unit 6 工具、分类优先级、和风/高德国内源 + Open-Meteo/OSM Nominatim/Wikipedia/Frankfurter 海外源、来源偏好 auto/domestic/overseas、白名单 transport、版本化专项同意、错误分类/脱敏日志、OpenAI tools 定义）；`CloudChat` 工具循环（auto 2 轮×6 / prompt / off、首轮失败降级、请求隔离）；`CloudToolsPanel` + 设置页接入；`IntentRouter` 天气分流；`CloudToolsTest` 47/47 | **已实现（代码/JVM/模拟器面板）**；**真实 function calling / 外部 API 真实网络未验**；默认关闭，需专项同意 + 全局隐私同意 + 总开关 |
| DS-13 | **首次引导 + 隐私同意 + 法律页 + 模式设置**：`PrivacyConsent`（`POLICY_VERSION="3"`，agree/decline/needsReconsent/withdraw，fail-closed；撤回 = 清同意 + 切回本地 + ASR 仅离线）；`Onboarding` 三步（欢迎 → 隐私提示含《隐私政策》《用户协议》→ 运行方式）；`LegalScreen`（隐私与协议中心 + 两份全文，`assets/legal/*.md` Android 适配版 v2.1）；`ModeSettings`（本地/云端/仅本次 + 模式设置页）；`MainActivity` 首启门/未同意降级/重看；`SettingsScreen` 隐私与模式分组；`PrivacyConsentTest` 17 + `LegalTextTest` 9 | **已实现（代码/JVM/模拟器）**；Lead 模拟器首启三步→同意并进入→首页、隐私与协议中心、模式设置页、设置页隐私与模式分组实测；真机 UI/大字号未验 |
| DS-14 | **B1 记忆提取 / 最近对话 / 人设编辑 / 今日简报**：`MemoryExtraction` + `MemoryExtractor`（规则六类抽取默认 + 可注入 LLM 生成器，敏感输入不调用生成器，12 条上限/敏感过滤/去重/损坏不覆盖/上限 40 只新增）；最近对话只读/清空（20 轮×120 字，`chat_quarantine`，当前 1 次/全部 2 次确认，只删 `chat` 保留事实/日记/状态/提醒）；`PersonaEditPanel`（`companion_<card>.persona_override`，不写卡目录，恢复默认，校验控制标记/敏感）；`DailyBriefing.occasions`（生日/纪念日/考试面试体检等）；`MemoryExtractionTest` 18 + `RecentChatTest` 10 + `PersonaEditTest` 10 + `BriefingOccasionsTest` 8 | **已实现（代码/JVM/模拟器面板）**；默认规则抽取与鸿蒙默认一致；**真实 LLM 提取质量 / 隐藏语料三套未验**；设备点击流未验 |
| DS-15 | **主动关怀 / 提醒重复**：`core/Proactive.kt`（时段问候、11 随机事件、9 个公历节日 + 生日、久未互动、安静时段、冷却/每日上限/去重/共享冷却 30min）+ `ProactiveSettingsPanel` + `ProactiveRuntime` + Lead 接线（SettingsScreen / MainActivity 60s 循环 / CompanionPanel 单一真源）；`reminder/Repeat.kt`（none/daily/weekly/weekdays/weekends/monthly，NL 解析，`nextAt` 纯函数，续排/开机/时区重排/改重复；修 `scheduleOneShot` 缺 `EXTRA_SEQ` 的一次性 pending 不移除缺陷）；`ProactiveTest` 37 + `ReminderRepeatTest` 31 | **已实现（代码/JVM；主动关怀模拟器面板/问候气泡实测）**；**AlarmManager 实际触发/通知/开机/时区广播未验**；天气感知/云端 LLM 润色未接（只用本地模板） |
| DS-17 | **PMX 生命感**：`pmx-life.js` 18,535 B 与鸿蒙逐字节一致（SHA-256 `531A2D1F…C68B`）；`pmx.html` 按 `engine-host.html` 同序接入（restore→configure→step→adapter.update、tap、fallback、detach、`liveConversation` 钩子、`pmxLifeState`）；Node `test_pmx_life` 119/119 + DS-06 pmx loop ALL PASS + `PmxLifeAssetTest` 5/5；模拟器 60fps、0 JS ERROR、`pmxLife` present+enabled、骨骼帧间变化、poke/口型/情绪/气泡/暂停恢复/重载重建 | **已实现（代码/Node/JVM/模拟器）**；`liveConversation` 宿主未调用（listening/thinking 恒 false）；VMD 三态仅 Node；真机视觉自然度/性能未验；手部/动作库/VMD 属 Joint-06 未合并（不计） |
| DS-18 | **连续语音续听 + AI 标识 + 首次朗读提示**：`VoiceRearm`（连续对话开 + 角色页前台 + 非听写：`voiceBusy` 释放后静置 900ms 自动续听；等待上限 300s、单轮录音 60s；听写中打断/手动停止/切页/后台/切卡/错误/权限拒绝 → 不续听）；`AiDisclosure`（角色页输入坞 + 对话页输入框上方常驻「AI 生成 · 内容由人工智能模型生成，仅供参考」；角色页气泡 `.bubble-ai` 幂等注入；对话页气泡内「AI 生成」）；`Voice.playVoiceNoticeOnce`（仅成功播出才写 `ai_voice_notice.txt=1`，可关，默认开；日语声线读假名同义句、中文声线可用读中文原句）；`VoiceUxTest` 21；Lead 补法律文本声明与设置开关 | **已实现（代码/JVM；Lead 模拟器首页/对话页可见 AI 标识、首次朗读提示「以下内容由人工智能生成」）**；真机打断续听/残响/首次提示出声/标识视觉未验；预取/后台释放（CX-01/02/03）未移植 |
| DS-16 | **发布文档与许可**：根 `LICENSE`（Apache-2.0 官方原文 11,358 B，SHA-256 `CFC7749B…3D30`）；本 README、`docs/release/RELEASE_NOTES_v3.0.0.md`、`docs/release/THIRD_PARTY_NOTICES.md`、`docs/HANDOFF.md`；RC04 交付文档 9 份（随 Release 交付：`HANDOFF_TO_GPT`、`TEST_REPORT`、`TIMEZONE_REPORT`、`SECURITY_REVIEW`、`PERFORMANCE_REPORT`、`PARITY_MATRIX`、`KNOWN_ISSUES`、`DEVICE_TEST_REPORT`、`BUILD_LOG`） | **已完成**；交付文档位于 RC04 `delivery/`（由 Lead 从 `docs-rc04/delivery-docs/` 复制） |

> 上表是 RC04 定稿状态。**残余差异与未验项**见[已知限制与未验项](#已知限制与未验项)；**仍不阻塞但未对齐的项**：PMX 手部/约束/动作库/VMD（鸿蒙 Joint-06 未合并）、多模型首页/角色页入口（CLOUD-01，鸿蒙 Joint-04/05 未合并）、本地 GGUF 性能优化 CX-04、B3 触发 UX 差异（Android 授权即投递 vs 鸿蒙 20s 二次确认）、B1 真实 LLM 抽取注入点、主动关怀天气/LLM 润色、PMX `liveConversation` 宿主、连续语音预取/后台释放、`showBubble` 固定 4200ms 等（详见 `PARITY_MATRIX.md` / `KNOWN_ISSUES.md`）。

## 功能

### 外观渲染（多引擎）

- **Live2D**：内置 WebView 引擎（`app/src/main/assets/live2d/index.html` + `probe.js`，pixi.js + Cubism 4 适配层）；Cubism Core 为专有软件，**不随仓库源码分发**，构建期从 `-PlivettsSourceRoot` 同步。
- **PMX**：`app/src/main/assets/character/pmx.html`（同一份 `engine.bundle.js`）+ **PMX 生命感**（`pmx-life.js`，与鸿蒙逐字节一致：呼吸/视线/眨眼/姿态/触碰反应/说话包络/情绪姿态/让位与还原）。
- **glTF / GLB / Spine JSON**：`scene.html` + `scene.js` + `engine.bundle.js`（与鸿蒙自研引擎同源）。
- **3D 加载修复（RC04）**：`style.css` 随包、`pmx.html` `#stage-wrap`/`#loading`/`#bubble` 与 `scene.html` canvas 的 `position:fixed` 适配 Android WebView（`height:100%`/`100vh` 为 0 的问题）、`__probe` 兜底；模拟器实测 PMX / glTF / Spine / Live2D 正常。
- 角色卡 v1 / v2 / v3：卡内 Live2D、人格、台词库、语音；外观也可在角色库中另选 ZIP 或卡内模型；切卡会停止旧语音/表情/在途生成（RC03）。
- 引擎页面为仓库自有代码；角色模型、贴图、Cubism Core 等第三方资产需自备（见[你需要自己准备](#你需要自己准备)）。

### 语音

- **卡内语音 `.ms`**：MindSpore Lite 2.6.0（仅 `arm64-v8a`；加载或推理失败自动回退内置 ONNX 语音；`x86_64` 无 MindSpore 原生库，直接回退内置 ONNX）。
- **内置 ONNX 语音**：VITS 两段式（`text2dur` → `mel2wav`，ONNX Runtime 1.32.0，22.05 kHz），由 `assets/vits/` 资产提供（构建期同步）。
- **中文语音（RC04 / DS-11）**：zh G2P（`zh-pinyin-dict`，`zh_dict.json` 随 APK）+ `VoiceCapability.routeFor`/`zhVoiceUsable`（真实 `.ms` + zh G2P + 拼音符号 + arm64）→ zh 卡（如 `furina_zh_v3`）读中文；否则回退日语台词/内置日语声线。**真机 arm64 + 真实 `.ms` 中文实际出声未验**（模拟器 x86_64 无 MindSpore）。
- **按语种与声线能力选路（RC03）**：`VoiceCapability` / `speechTextForVoice`；读不出的中文不送合成链（气泡照常显示）；切卡 `onCardChanged` / `AudioOut.cancel()` / `Voice.stopAll()` 代际丢弃；`stop()` 真打断。
- **连续语音续听（RC04 / DS-18）**：连续对话开 + 角色页前台 + 非听写时，点「■ 停止朗读」后音频释放 + 静置 900ms 自动续听；听写中打断/手动停止/切页/后台/切卡/关闭连续对话/错误/权限拒绝 → 不续听、不死循环（等待上限 300s、单轮录音 60s）。**真机听感/残响未验**；预取下一段/后台释放（CX-01/02/03）未移植。
- **AI 生成内容标识与首次朗读提示（RC04 / DS-18）**：角色页输入坞 + 对话页输入框上方常驻「AI 生成 · 内容由人工智能模型生成，仅供参考」（不可关闭）；角色页气泡 `.bubble-ai` 标注 + 对话页气泡内「AI 生成」；首次朗读前播一次「以下内容由人工智能生成」（`ai_voice_notice.txt` 仅成功播出后写 `1`；默认开启；可在设置关闭，只影响首次提示）。
- 语音输入：使用系统语音识别服务（由系统 / 所选识别引擎处理；端侧语言不可用时会弹在线识别同意框，同意后才可能使用在线识别；撤回隐私同意后强制仅离线）；应用自身不保存麦克风音频。

### 本地语言模型（GGUF）

- llama.cpp JNI（预编译 `libllama_jni.so` 位于 `app/src/main/jniLibs/{arm64-v8a,x86_64}`；重编见 `scripts/build-llama.ps1`）。
- 用户自备 `.gguf`：设置 → 本地模型导入 / 扫描，或放到 `Android/data/com.livetts.android/files/models/` 等目录；模型文件不进 assets、不进仓库。
- RC03：`LlmSession` 每轮局部结果槽、`VmHWM` 峰值与 `mem load/gen/free/switch` 遥测日志。
- 本地 GGUF 性能优化（鸿蒙 CX-04：分块预填 / 缓存 / 后台降频）**未移植**（P3，不阻塞）；见差异表。

### 云端对话（多模型配置 v3）与联网工具

- OpenAI 兼容 `/chat/completions`（HTTPS，SSE / JSON）；**默认关闭**，需用户显式配置并同意后才启用，可随时切回本地。
- **多模型 Profile v3**（RC03）：新增 / 编辑 / 删除 / 命名 / 切换 / 连接测试（错误分类矩阵）/ 仅本次 / 清除；`name` + 稳定 `id` + `activeId`；兼容 v2 / v1 无损迁移。
- **密钥安全**：LLM API Key 经 Android Keystore AES-GCM（别名 `livetts.cloud.v1`）加密后存 `noBackupFilesDir`，不进系统备份 / 应用导出 / 日志；界面不回显；**跨接口不复用旧密钥**；`allowBackup="false"`。
- **请求隔离**：每次 `generate` 捕获会话 + 递增 generation；切换/停止/删除当前配置会中断旧请求，旧回调不串入新会话。
- **云端联网工具（RC04 / DS-12）**：6 工具 —— 天气（weather）、时间（time，本机时钟）、百科（wiki）、汇率（fx）、算式（calc，本机）、单位换算（unit，本机）；国内源 和风天气 / 高德（自备 Key，默认折叠）、海外源 Open-Meteo（+ OSM Nominatim）、Wikipedia、Frankfurter；来源偏好 自动（按地区）/仅国内/仅海外（仅国内模式绝不发境外请求）；**默认关闭**，需全局隐私同意 + 专项版本化同意 + 总开关；工具循环 auto（最多 2 轮 × 单轮 6 调用）/ prompt / off，首轮失败自动降级 prompt；IntentRouter 天气仅在云端已启用 + 工具在线时分流，否则保留诚实占位。**真实 function calling / 外部 API 真实网络未验**。
- **入口**：对话页「当前模型」+ 快速切换面板、陪伴面板、设置 → 联网智能面板；**首页 / 角色页入口未做**（CLOUD-01，属鸿蒙 Joint-04/05 未合并候选，不计入 Joint-03 基线）。

### 陪伴能力（B2 / B3）

- **B2 情绪跟随**：从台词文本做关键词映射（与鸿蒙同口径，不是模型情绪分类）；**默认关闭**；RC03 起整轮 `finishTurn` 统一 `onAudioEnd` 同步，多段不提前回 neutral，final 晚于全部音频不闪表情。
- **B3 任务跟进**：
  - 显式授权（「请角色跟进」/「撤销跟进」）；授权存应用私有 `followup_authorizations.json`（v2，`grantId` 每次授权唯一，v1 确定性迁移）。
  - 旧回调不能消耗新授权；进程级预占 `in_flight`；`sayProactive` **真正上屏/朗读后才消耗**（`onAborted` / `proactiveVisible()` 复核）；导入/回退（`onBookReplaced`）不继承授权；内置角色使用稳定 `.builtin` card key；敏感待办禁止授权。
  - 前台 60s `FollowUpCoordinator.check()`；静默时段 22:00–07:00、冷却 30min、每日上限 2 次；与主动关怀共享冷却 30min（RC04）。
  - RC04：zh 声线判定就绪（真机 arm64 + 真实 `.ms` + zh G2P 时中文朗读文本），否则回退日语台词；**真机中文出声未验**；内置 HK416 仍用日语声线读 `jaLine`；触发 UX 与鸿蒙有差异（授权后 60s 直接投递，鸿蒙投递前 `offerFollowUp` 20s 二次确认）。
- **主动关怀（RC04 / DS-15）**：时段问候（4 时段模板）、11 条随机事件（含 3 条天气限定）、特殊日（9 个公历节日 + 生日，生日 2/29 仅闰年）、久未互动（默认 72h）、安静时段（默认 23:30–07:30）、冷却/每日上限/去重/共享冷却；设置 → 主动关怀面板（主动问候/随机小事件/频率/久未互动/安静时段/今日已问候/重置）；60s 前台循环 `ProactiveRuntime.check`；**天气感知 / 云端 LLM 润色未接（只用本地模板）**；农历节日未内置。
- **长期记忆 / 日记**：按角色本地长期记忆（敏感信息全过程过滤、锁定/编辑/删除）；日记（清空当前/全部二次确认）；**B1 记忆提取（RC04 / DS-14）**：对话后规则抽取六类（称呼/生日/不喜欢/喜欢/重要日子/习惯）写入事实，去重、上限 40、只新增不淘汰、损坏不覆盖、敏感输入不送外部；可注入 LLM 生成器（默认 null = 纯本地规则，与鸿蒙默认一致；真实 LLM 抽取未默认接入）。
- **最近对话（RC04 / DS-14）**：陪伴空间 → 记忆 → 最近对话，只读列表（最多 20 轮 × 每侧 120 字，落盘 `chat` 键）；清空当前角色 1 次确认 / 清空全部角色 2 次独立确认；只清对话，保留事实/记忆/日记/角色状态/计划/提醒。
- **人设编辑（RC04 / DS-14）**：设置 → 人格编辑，按角色覆盖（`companion_<card>.persona_override`，≤4000 字，不写角色卡目录），可恢复默认/模板生成；校验拒绝模型控制标记、控制字符与敏感信息。
- **今日简报（RC04 / DS-14）**：空间 → 计划页「今日简报」在提醒与昨日日记之外显示「今天是你的…」（生日/结婚纪念日/纪念日每年；考试/面试/体检/答辩/出差/旅行/搬家/毕业/报到/入职/开学当年；支持中文数字；无效日期/未来年份跳过）；数据源限当前角色事实记忆。

### 高帧率档位（Android 独有）

- 设置 → 角色形象 → 动画流畅度：**30 / 45 / 60 / 90 / 120 / 无上限**（无上限 = 屏幕刷新率）。
- 生成回复期间不额外限制帧率：保持动画时始终跟随「动画流畅度」设置（30/45/60/90/120/无上限）；仅用户显式选择「暂停动画」时生成期间暂停；后台/切页暂停；WebView 暂停双保险。
- RC03：Live2D（PIXI `Ticker.maxFPS`）、PMX（`pmx.html` rAF）、glTF/Spine（`scene.js` rAF）三条链路通过可复跑 Node 测试（假时钟）；`fpsNow` 遥测；`pmx.html` 未传 fps 默认 30、相位累加、fps 钳 1..240；`LlmSession` 每轮局部结果槽。RC04：`pmx.html` 经 DS-10/DS-17 修改后 DS-06 Node 三套仍 ALL PASS；模拟器 PMX 60fps（`frameCostMs≈1.5`、dropped=0）。
- **真机真实帧率 / 耗电 / 温升未验**（模拟器 SwiftShader 不代表真机性能）。

### 空间 / 计划 / 专注 / 相册 / 记忆 / 日记 / 迁移

- **空间**六页签：计划 / 专注 / 记忆 / 相册 / 角色 / 迁移（`space/SpaceScreen.kt`）。
- **计划**：今日 / 全部待办 / 已完成 / 笔记四筛选 + 搜索 + 日期选择 + 新增/编辑 + 预览确认；任务长度规则统一（超长历史任务转笔记/缩短整理）；完整标题识别（含成对『』《》「」“”）。
- **专注**：5 / 25 / 45 分钟，只结算一次；跨重启/到点结算设备未验。
- **相册 / 角色**：图片文件；双人小剧场（本地台词）。
- **记忆 / 日记**：按角色长期记忆与日记；敏感键/敏感正文过滤；日记写回保留未来/损坏行（RC03）。
- **迁移**：导出 / 导入 / 回退（含角色记忆）；导入/回退不继承 B3 授权。
- **桌面小组件**：`SpaceWidget`（计划 / 专注）。
- **损坏数据隔离与恢复（RC03）**：`SpaceStore` 读取不抛异常、损坏原文隔离保留（`items_quarantine*` + `prev` + `filesDir/space-quarantine/` 归档）、回退视图、`recover()` / `discardQuarantine()`（显式二次确认）；`DataRecoveryBanner` 提示；设备上损坏态流程未测。

### 提醒与通知

- AlarmManager 精确提醒（`USE_EXACT_ALARM`）+ 通知渠道（`POST_NOTIFICATIONS`）；自然语言时间解析（溢出保护、拒绝越界时间戳与非法日历日期）。
- **提醒重复类型（RC04 / DS-15）**：仅一次 / 每天 / 每周（可多选星期，自然语言「每周一三五」）/ 工作日 / 周末 / 每月（N 号）；`nextAt` 纯函数按本地时区与 DST 计算（不存在时刻顺延、冬令时取较早偏移、无该日的月份跳过、跨年正确）；重复提醒先续排下一次再通知；开机/时区变化/改时间后 `healPending` 按当前时区重排（重复按本地钟点、一次性保持绝对时间）；提醒页可切换重复类型（不能多选星期/改日期，需自然语言指定）；一次性仍受 7 天上限，重复不受。**AlarmManager 实际触发 / 通知 / 开机 / 时区广播设备行为未验**。
- 系统通知 E1 在真机未验（RC04 仅模拟器页面可达）。

### 其他

- 角色卡 v1 / v2 / v3 导入、本地模型导入（`LocalImports`，1 MiB 缓冲复制、检查档头）、角色库 / 库面板（`LibraryPanels.kt`）。
- **首次引导与隐私（RC04 / DS-13）**：首启三步引导（欢迎 → 隐私提示含《隐私政策》《用户协议》全文 → 选择运行方式）；未同意仅本地模式可用（云端/联网工具/在线 ASR 停用）；政策版本升级重新确认；设置 → 隐私与协议（同意状态 v3 / 两份全文 / 撤回同意 / 关于 LiveTTS）；设置 → 模式设置（本地/云端/仅本次 + 能力清单）；设置 → 首次引导（重看）。
- 设置：角色形象（动画流畅度、外观）、陪伴（记忆、情绪跟随、主动问候、任务跟进授权）、人格编辑、联网智能、主动关怀、隐私与模式（隐私与协议 / 模式设置 / 首次引导 / 首次播放 AI 语音提示）、对话服务（云端多配置）等。

## 下载与安装

- GitHub Release（latest）：<https://github.com/CI404/liveTTS-android/releases/latest>
- 预编译 APK 随 GitHub Release 资产发布（源码仓库不含 APK）；下载后请核对 Release 的 `SHA256SUMS.txt`。

| 文件 | 大小 | SHA-256 |
|---|---:|---|
| `app-release.apk`（RC04 正式签名发布包；Release 资产文件名以发布页为准） | **241,531,460 B** | `5a7dfe1b6a49782d27b3e05bac33bae7104a269752ca4f1b805abb47258859dc` |
| `app-debug.apk`（RC04 debug 包，debug 签名，**不可**覆盖正式包） | 247,417,354 B | `17a328e61f04c8823978d4d6d97a538e8bfd56881ae0fc14dfb0399b33e57603` |

| 项 | 值 |
|---|---|
| 包名 | `com.livetts.android` |
| 版本 | versionName `3.0.0` · versionCode `9`（与已发布 3.0.0 相同） |
| 签名证书 SHA-256 | `93472e06a46509b6762ff995ecdd008d3a81585859e26f54b1ee9b39fe436635`（apksigner verify Verifies，v2 单签名） |
| 系统 / 架构 | Android 8.0+（minSdk 26）；`arm64-v8a` + `x86_64`（32 位-only 设备无法安装） |
| RC04 冻结 | HEAD `dda7fe55b0434c19fb920b5bbbd441ecfe8fbcbe` / tree `2bf48d1a3636ea694f988addae9c94bcdc90921b` |
| 校验文件 | Release 附 `SHA256SUMS.txt`（两 APK）；源码包 `source.zip`（121,615,785 B，650 条目，SHA-256 `e27ea44b…fc08`）、`source.sha256`、`changes.patch`（3,068,426 B，102 文件，SHA-256 `7E5521A4…5F32`，13f53a3..HEAD） |

- **同签名可覆盖升级**：与已发布 3.0.0 / RC03 同签名、同 versionCode 9、同包名/ABI/minSdk → 可直接覆盖安装并保留应用数据（RC04 模拟器 release 全新安装与 `install -r` 覆盖安装成功、覆盖后主动问候开关一致、无崩溃；**真机未验**）。
- **不同签名必须卸载**：例如装过 debug 测试包（debug 证书 `17a803fd…fd0e`，与正式证书不同）或其它签名的包，系统会报「签名不一致 / 应用未安装」→ 需先卸载旧包再装正式包；**卸载会清应用私有数据**，请先备份角色卡/模型/记忆。
- **源码包重建注意（EOL）**：`source.zip` 在 Windows 默认 `core.autocrlf=true` 下生成时，`app/src/main/assets/character/pmx-life.js` 等文本资产可能为 CRLF（`pmx-life.js` 在 `source.zip` 中为 18,898 B，工作树/git blob 为 18,535 B LF）；解包后直接重建可能触发 `PmxLifeAssetTest` 等按字节/锚点断言的失败（交付 release APK 在工作树 LF 上构建，APK 内 `pmx-life.js` 为 18,535 B，不受影响）。建议用 `git -c core.autocrlf=false archive` 重新归档，或在解包后将文本资产转回 LF 再构建。

## 你需要自己准备

> 这不是可选优化：**缺了这些，clone 下来会白屏或没声音**。原因见[许可](#许可)与 `docs/release/OPENSOURCE_COMPLIANCE.md`。

- **角色卡 `.lcard`**（v1/v2 可带卡内 Live2D；v3 是人格/台词/语音；外观可在角色库中另选 ZIP 或卡内模型）。
- **本地模型 `.gguf`**（设置 → 本地模型导入，或放到 `Android/data/com.livetts.android/files/models/` 等目录）。
- **Live2D / 语音 / 引擎资产**：本仓库**不含**模型权重、角色素材与 Cubism Core；构建时从 `-PlivettsSourceRoot` 指向的鸿蒙工程（只读）或 `assets-link/` 的快照同步：
  - `web/`（含 `model_data.js` 与 `lib/` 下的 Cubism Core 等第三方前端库）
  - `vits/`（`onnx/v2/` 两个 ONNX + meta + `tts/` 词典）
  - `g2p/zh_dict.json`（RC04：构建期打进 `assets/vits/tts/zh_dict.json`；源树存在而缺失时构建失败，源树不可用时警告并回退 shell APK；仓库内另跟踪一份单测副本 `app/src/test/resources/zh_dict.json`）
  - 没有这些资产会打成空壳；`app/build.gradle.kts` 的 `stageAssets` 在缺资产时会直接失败并提示。
- **第三方依赖**：详见 `docs/release/THIRD_PARTY_NOTICES.md`（含 MindSpore Lite 2.6.0 AAR、ONNX Runtime 1.32.0 等；各自许可，**不在**本项目 Apache-2.0 许可内）。

## 构建

```powershell
$env:JAVA_HOME = '<JDK 21>'
# 资产：把 web / vits 快照放到 assets-link/（见 docs/release/ASSET_FETCH.md），或设置 -PlivettsSourceRoot 指向鸿蒙工程（只读）
./gradlew assembleDebug testDebugUnitTest
./gradlew assembleRelease -PlivettsSourceRoot=<path-to-liveTTS>   # 需要 local.properties 的 release.* 签名配置；未配置会回退 debug 签名
```

- 环境：JDK 21（Gradle 8.x 不支持 JDK 25）；Android SDK `platforms;android-36`、`build-tools;36.0.0`；Gradle wrapper 8.11.1；Kotlin JVM target 17。
- NDK 仅重编 JNI 时需要（`scripts/build-llama.ps1`）；预编译 `libllama_jni.so`（arm64-v8a + x86_64）已在仓库 `app/src/main/jniLibs/`。
- 资产说明：`app/build.gradle.kts` 的 `stageAssets` 从 `-PlivettsSourceRoot`（或 `LIVETTS_SRC` / `assets-link/` 快照）把 `web/`、`vits/onnx/v2/*.onnx`、`vits/tts/*`（含 `zh_dict.json`）等暂存到 `build/stagedAssets` 再打进 APK；仓库跟踪的只有自有引擎/页面/资源（`assets/character/{engine.bundle.js,pmx.html,scene.html,scene.js,style.css,pmx-life.js}`、`assets/live2d/{index.html,probe.js}`、`assets/legal/{privacy.md,user-agreement.md}`）。缺资产时任务失败并给出 `livetts: external character assets not found ...` 提示，**不要跳过检查**。
- 测试：`./gradlew testDebugUnitTest`（RC04：**35 类 527 项**）；六时区用 `-PlivettsTestTz=<Zone>`（`UTC` / `Asia/Shanghai` / `America/Los_Angeles` / `Asia/Tokyo` / `Europe/London` / `Pacific/Auckland`；Windows 下只设 `TZ` 环境变量对 JVM 无效）；`Rc03RuntimeTzTest` 输出 `RC03_TEST_JVM_TZ=<Zone>` 自证。
- 构建来源追溯：`BuildConfig.SOURCE_COMMIT` / `SOURCE_TREE_HASH`；RC04 冻结值 `dda7fe55…` / `2bf48d1a…`（`classes2.dex` 内含）。
- 从 `source.zip` 重建时注意上节「源码包重建注意（EOL）」。

## 已知限制与未验项

> **口径**：未验项不得写成通过。RC04 设备证据仅模拟器 AVD livetts_test（Android 13 / x86_64 / SwiftShader，release/debug APK）；**真机未验：设备被取走用于其他项目**。

### 真机未验（RC04 全部未操作；0 项）

- 同签名覆盖安装 RC03→RC04、真机冷启动/release 冒烟；首次引导 Onboarding 真机视觉/大字号/小屏/横屏/折叠、隐私门与撤回实际 UI、法律全文滚动；
- 真实 TTS 出声/听感、**zh 卡 arm64 + 真实 `.ms` 中文出声**、B3 中文跟进、连续语音打断续听/回声/蓝牙耳机/弱网/来电焦点；
- 120FPS / 六档真实 GPU 帧率、生成期间不降帧与朗读恢复的真机 `render mode`/`LIPTRACE.fpsNow` 时间线；
- 真实云端 HTTPS 请求、真实 function calling、云工具外部 API 真实网络（和风/高德/Open-Meteo/OSM/Wikipedia/Frankfurter）、真实超时/DNS/TLS 文案；
- 真实 Keystore 真机强杀/重启恢复（LLM Key）、工具 Key 读写；
- AlarmManager 实际触发/通知渠道/开机广播/时区广播/重复提醒续排、通知 E1；
- 内存峰值（PSS/VmHWM）、线程竞争、耗电/温升；
- 系统浅色模式/大字号/横屏/折叠真机布局；PMX/Live2D 真实 GPU 渲染、PMX 生命感自然度/性能、真实卡片切卡、大卡（149MB 等）加载；
- B2 表情视觉、真实对话下的最近对话列表/清空、有数据今日简报、人设编辑保存/恢复默认点击流、小组件、相册增删、记忆编辑/锁定/删除、专注跨重启/到点结算；
- 首次朗读提示真机出声、AI 标识真机视觉（320–412dp/大字号/横屏/键盘）、Toast 在 Android 13+ 通知权限下可见性。

### 模拟器已验（RC04，AVD livetts_test）

- **Lead release APK**：全新安装与 `install -r` 覆盖安装成功；冷启 `am start -W` TotalTime **418ms**（覆盖安装后 **392ms**）；logcat 无 `FATAL EXCEPTION` / `VerifyError` / `UnsatisfiedLinkError`；首启 Onboarding 三步（欢迎 → 隐私提示含《隐私政策》《用户协议》→ 运行方式选择）→ 同意并继续 → 完成并进入 → 首页；首页常驻「AI 生成 · 内容由人工智能模型生成，仅供参考」、主动关怀问候气泡（含「AI 生成」标注）、首次朗读提示「以下内容由人工智能生成」、■ 停止朗读；设置页：联网智能面板（开关 + 展开设置，默认关闭）、主动关怀面板（主动问候·已开启 / 随机小事件·已开启 / 频率 / 久未互动 / 安静时段）、隐私与模式（隐私与协议·已同意版本 v3 / 模式设置 / 首次引导 / 首次播放 AI 语音提示·当前开启）、人格编辑、最近对话（陪伴空间→记忆→最近对话 0 轮 / 清空全部角色对话记录）；隐私与协议中心（隐私同意 / 协议全文 / 撤回同意 / 关于 LiveTTS）；模式设置页（当前本地模式 / 云端配置 / 选择模式）；对话页（当前模型·本地（未加载）+ AI 生成标识）；覆盖安装后设置页「主动问候·已开启」与主动关怀面板一致，无崩溃；截图 16 张（`rc03-reports/screenshots/rc04_*.png`）。
- **DS-10 debug APK**：PMX（`pmx_clukay_v3`）正常渲染、READY 172ms、无 JS ERROR、点按正常；PMX 气泡（含 AI 生成）完整；glTF（自建最小三角形）READY 152ms；Spine（占位色块）READY 51ms；内置 Live2D READY 1143ms；页面状态 `canvas [0,0,412,837]`、`loading hidden`、`probe.drain→null`、`backend=pmx`、`error=null`、verts 11422 / tris 13416 / textures 2 loaded 0 missing / fps 60。
- **DS-17 debug APK**：`pmx_clukay_v3` PMX 60fps、`frameCostMs≈1.5`、dropped=0、drawCalls=9、triangles=13416；`pmxLife` present+enabled、time 递增、parts=10/tails=20/slots=30；骨骼帧间变化（頭 4.34–8.92°、両目 1.45–4.47°）；poke ok；口型/情绪/气泡/暂停恢复/重载重建；0 JS ERROR。

### 模拟器未验 / 不适用（RC04）

- 真实 GPU 帧率、耗电/温升、真实音频路由/听感；真实云端服务/function calling/外部 API 真实网络（模拟器仅假配置/面板可见）；真实 Keystore 行为（`install -r` 覆盖不等同真机 Keystore）；本地 GGUF 生成 / B2 表情视觉（模拟器无本地 GGUF）；x86_64 无 MindSpore（卡内 `.ms` 中文实际出声未测，回退内置日语 ONNX）；AlarmManager 实际触发/通知/开机/时区广播；连续语音打断续听；PMX 生命感自然度/真机 GPU 性能；大卡加载；3D 页气泡其它分辨率；新面板对比度/大字号/小屏/横屏/浅色/折叠审计；有数据简报；真实对话下的最近对话列表/清空；专注跨重启/到点结算、相册增删、记忆编辑/锁定/删除、小组件。

### 残余差异 / 未对齐项（RC04 定稿；详见交付文档 `PARITY_MATRIX.md` 与 `KNOWN_ISSUES.md`）

- **未对齐（不阻塞）**：
  - PMX 手部 / 约束 / 动作库 / VMD（鸿蒙 Joint-06 未合并候选，不计入 Joint-03 基线）；PMX `liveConversation` 钩子已定义但 Android 宿主未调用（listening/thinking 恒 false）；VMD 三态仅 Node 真实 tick 集成测试；
  - 多模型首页 / 角色页入口（CLOUD-01，鸿蒙 Joint-04/05 未合并候选；Android 仅对话页 + 陪伴面板 + 设置）；
  - 本地 GGUF 性能优化（CX-04：分块预填 / 缓存 / 后台降频）未移植；
  - 连续语音预取下一段 / 后台释放（CX-01/02/03）未移植（仅 filler prefetch；打断后续听已补）。
- **实现细节差异**：B3 触发 UX（授权后 60s 直接投递 vs 鸿蒙 20s 二次确认）；内置 HK416 仍日语声线读 `jaLine`；zh 长按语气词池 `Voice.FILLERS` 仍日语；B1 默认规则抽取（LLM 注入点未接真实模型；隐藏语料三套未复跑；规则为六类核心子集）；主动关怀天气/LLM 润色未接、农历节日未内置；提醒页只能切换重复类型（不能多选星期/改日期）；今日简报数据源限当前角色事实记忆；最近对话仅展示落盘 20 轮（每侧 120 字）；人设覆盖按角色隔离（鸿蒙全局）。
- **RC03 遗留 P2/P3**：`showBubble` 固定 4200ms（长句气泡先于声音消失，N23）；`Plans.kt` 夹取历史时间戳显示 1970-01-01（N3）；日记损坏行不提示（N4）；剪贴板大原文（N5）；`awaitIdle` 墙钟语义（N7）；`in_flight` 进程级单槽（N8/N33）；T1 语音线程 AUDIO 优先级 A/B 未定（N16）；W1 `removeJavascriptInterface("vitsHost")` / `web.onPause()` 未改（N17）；Compose composition 同步读盘（N19）；模型加载 repack 双份峰值 / 四引擎切换 PSS 回收时序未测（N20）；`probe.js attach()` 热换模型后不重挂（诊断盲区）；`DataRecoveryBanner` 损坏态设备流程未测；首次 TTS 冷启动提示句可能多 ~5s；新面板未做对比度/大字号设备审计（`UiContrastTest` 仍 8 项未覆盖新页）。
- **安全/合规提示**：工具 API Key（和风/高德）存 `noBackupFilesDir/cloud_tools.json`（应用私有、不进备份、不回显、不进日志，但**非 Keystore 加密**，与鸿蒙同口径）；`zh_dict.json` 许可待确认；`assets/legal/*.md` 为 Android 适配版需法务复核；根 `NOTICE` 未落盘、版权人署名待定；Live2D "Expandable Application" 未确认/未申请；内置 HK416 与本地语音模型随构建产物打包（非仓库内容），不在 Apache-2.0 内。
- **验收口径**：RC04 无 DS-07 阶段 B 式独立验收报告；DS-09-rc04 为只读复审（A−）；DS-07 式独立审计（`audit-rc04-0101`）日志已全绿、最终报告待 DS-07/Lead 发布：已见 verify-apk 21/21 PASS、APK 对比稳定条目 0 差异、RC04 探针全 PASS、独立 JUnitCore 矩阵全绿（六区各 527/0 + 逐类独立 JVM 0 失败）；官方 `-PlivettsTestTz` Gradle 六区矩阵 六区全部 527/0；从 archive 重建的 EOL 问题见「下载与安装」；结论以 Lead 最终发布为准。

## 隐私说明

> RC04 已实现首次引导、隐私同意与法律页（隐私政策 / 用户协议）；应用内「设置 → 隐私与协议」可查看全文、同意状态（版本 v3）与撤回同意。以下为摘要，完整文本以 `app/src/main/assets/legal/{privacy.md,user-agreement.md}` 为准。

- **本地优先**：对话、语音合成、立绘、提醒、空间/记忆/日记等核心功能在本机完成；默认本地模式，不发起网络请求。
- **云端仅用户显式配置/同意**：
  - 云端对话默认关闭；只有你在设置里填写 OpenAI 兼容的 **HTTPS** 端点 / 模型 / API Key 并同意隐私政策（`POLICY_VERSION="3"`）后才把对话内容/提示词发送到**你配置的第三方端点**（由该第三方按其隐私政策处理）；可随时切回本地、清除配置或撤回同意（撤回 = 清同意 + 切回本地 + 在线 ASR 仅离线；云端配置保留可重新同意后恢复）。
  - 云端联网工具（RC04）默认关闭，需全局隐私同意 + 专项版本化同意（`CONSENT_VERSION=1`）+ 总开关；仅白名单 HTTPS 数据源（和风天气 / 高德 / Open-Meteo / OpenStreetMap Nominatim / Wikipedia / Frankfurter）；仅国内模式绝不发境外请求；时间/算式/单位换算在本机完成；结果标明来源；撤回全局同意后立即不可用。
  - 语音输入：优先端侧识别；端侧不可用且你在「语音输入」选「自动」并**逐次确认**在线识别后，语音发送给系统语音服务（Google）；选「仅离线」永不联网；应用自身不保存麦克风音频。
  - 测试连接/工具测试只在你主动点击时访问你填写的端点。
- **密钥加密**：LLM API Key 仅存于 `noBackupFilesDir`（`cloud-profile-v1`），经 Android Keystore AES-GCM 加密（别名 `livetts.cloud.v1`）；不进系统备份（`allowBackup="false"`）、不进普通导出、不进日志；界面不回显；更换接口地址必须重填 Key，不复用旧接口密钥。工具 API Key（和风/高德，自备）存 `noBackupFilesDir/cloud_tools.json`（应用私有、不进备份、密码框不回显、不进日志；非 Keystore 加密）。
- **本地数据**：对话历史/最近对话（`companion_<card>.chat`，20 轮×120 字）、长期记忆、日记、角色状态、人设覆盖（`persona_override`）、提醒（`reminders.json` 含重复字段）、主动关怀（`proactive_v1`）、空间数据（`space_v1`）、隐私同意（`privacy_agreed.txt`/`onboarding_seen.txt`/`inference_mode.txt`）、首次提示状态（`ai_voice_notice*.txt`）、云配置密文均在应用私有目录；卸载即删除；可在应用内清空/删除（日记清空当前/全部二次确认；最近对话清空当前 1 次/全部 2 次确认，只清对话保留记忆/日记/状态/计划/提醒；撤回同意不清云端配置）。
- **不收集遥测**：不集成统计/广告/推送 SDK；不收集设备标识、通讯录、短信、位置；不做崩溃上报；诊断日志走系统 logcat（不上传；不含 token/工具查询词/城市/Key）。
- **AI 生成内容**：角色页/对话页常驻「AI 生成 · 内容由人工智能模型生成，仅供参考」，气泡内标注「AI 生成」，首次朗读前播放一次语音提示（默认开启，可在设置关闭，只影响首次提示）；AI 生成内容仅供参考，不构成专业建议。
- **权限**（以 `AndroidManifest.xml` 为准，共 9 项）：`INTERNET` / `ACCESS_NETWORK_STATE`（仅可选云端/联网工具）、`RECORD_AUDIO`（语音输入）、`POST_NOTIFICATIONS`（提醒，Android 13+）、`USE_EXACT_ALARM`（精确提醒）、`RECEIVE_BOOT_COMPLETED`（重启恢复提醒）、`USE_FULL_SCREEN_INTENT` / `VIBRATE` / `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`（提醒与后台可靠投递）。
- **第三方**：应用使用的第三方组件/服务（pixi.js、pixi-live2d-display、Live2D Cubism Core、llama.cpp、ONNX Runtime、MindSpore Lite、AndroidX/Compose/Material3、Kotlin、Miuix 等）与联网工具数据源（和风天气、高德、Open-Meteo、OpenStreetMap、Wikipedia、Frankfurter）各自按其许可与条款；详见 `docs/release/THIRD_PARTY_NOTICES.md`。

## 许可

- **本项目代码与文档**采用 **Apache License 2.0**：仓库根 [`LICENSE`](LICENSE) 为官方原文（取自 <https://www.apache.org/licenses/LICENSE-2.0.txt>，11,358 字节，202 行，LF，SHA-256 `CFC7749B96F63BD31C3C42B5C471BF756814053E847C10F3EB003417BC523D30`，未改写正文，保留官方附录占位）。
- **第三方组件不在本项目的 Apache-2.0 许可内**：它们归各自权利人，受各自条款约束，详见 [`docs/release/THIRD_PARTY_NOTICES.md`](docs/release/THIRD_PARTY_NOTICES.md)。包括但不限于：
  - **Live2D Cubism SDK / Cubism Core**：专有软件（**非开源**），受 [Live2D Proprietary Software License Agreement](https://www.live2d.com/eula/live2d-proprietary-software-license-agreement_en.html) 约束；以 Redistributable Code 形式原样随应用分发；**不随本仓库源码分发**。
  - **MindSpore Lite 2.6.0**（卡内 `.ms` 语音，Apache-2.0，华为/OpenHarmony 社区）、**ONNX Runtime 1.32.0**（MIT，Microsoft）、**llama.cpp**（MIT，The ggml authors）、**pixi.js**（MIT）、**pixi-live2d-display**（MIT）、**AndroidX / Jetpack Compose / Material 3**（Apache-2.0）、**Kotlin / kotlinx.coroutines**（Apache-2.0）、**Miuix 0.8.8**（Apache-2.0）等——均为第三方组件，其许可不因随本项目分发而变为 Apache-2.0。
  - **联网工具数据源**（RC04）：Open-Meteo（数据 CC BY 4.0，结果标注 `Open-Meteo.com（CC BY 4.0）`）、OpenStreetMap Nominatim（ODbL，`© OpenStreetMap contributors（ODbL）`）、Wikipedia（CC BY-SA 4.0）、Frankfurter / 欧洲央行参考汇率；和风天气 QWeather、高德地图为第三方商业 API（用户自备 Key，受各自服务条款约束）。详见 `THIRD_PARTY_NOTICES.md` §1.2。
  - **角色素材**（角色模型/贴图/语音/角色卡/立绘）与 **模型权重**（GGUF / ONNX / `.ms`）以及 **G2P 词典**（`accent_dict.json` / `kana_phoneme.json` / `zh_dict.json`，后者许可待确认；仓库内 `app/src/test/resources/zh_dict.json` 为单测副本）：各自权利人所有，**本仓库不包含**（`zh_dict.json` 单测副本除外），本项目许可不覆盖。构建产物内的内置示例角色 HK416（Live2D）与本地语音模型来自构建源、不入仓库，其权利不在本项目 Apache-2.0 内。
- **不提供任何担保**：见 `LICENSE` 第 7、8 条（按「AS IS」提供，不附带明示或默示担保）。
- 商标与角色名称归各自权利人所有；本项目与 Live2D Inc.、Qwen / 阿里巴巴、miHoYo、散爆网络、和风天气、高德、Open-Meteo、OpenStreetMap、Wikipedia、Frankfurter 等均无关联，未获其背书或认证。

## 文档 / 交接

- RC04 交接与复审：[docs/HANDOFF.md](docs/HANDOFF.md)（含「RC04 对齐定稿」一节）；[docs/ANDROID_HANDOFF_2026-12-26.md](docs/ANDROID_HANDOFF_2026-12-26.md)、[docs/ANDROID_HANDOFF_2026-12-25.md](docs/ANDROID_HANDOFF_2026-12-25.md)（历史交接）
- 发布说明：[docs/release/RELEASE_NOTES_v3.0.0.md](docs/release/RELEASE_NOTES_v3.0.0.md)；历史版本：[v2.3.0](docs/release/RELEASE_NOTES_v2.3.0.md)、[v2.2.1](docs/release/RELEASE_NOTES_v2.2.1.md)、[v2.2.0](docs/release/RELEASE_NOTES_v2.2.0.md)
- 许可与合规：[LICENSE](LICENSE)、[docs/release/THIRD_PARTY_NOTICES.md](docs/release/THIRD_PARTY_NOTICES.md)、[docs/release/LICENSE_DRAFT.md](docs/release/LICENSE_DRAFT.md)、[docs/release/OPENSOURCE_COMPLIANCE.md](docs/release/OPENSOURCE_COMPLIANCE.md)、[docs/release/REPO_CONTENTS.md](docs/release/REPO_CONTENTS.md)
- 资产获取：[docs/release/ASSET_FETCH.md](docs/release/ASSET_FETCH.md)、[docs/ASSET_MAP.md](docs/ASSET_MAP.md)
- 网络行为：[docs/network/NETWORK_POLICY.md](docs/network/NETWORK_POLICY.md)
- 其它：`docs/` 下 ARCH、REPORT、HANDOFF、assets、live2d、tts、reminder、release 等；`docs/release/README_DRAFT.md` 为 2026-12-11 的早期草稿（已被本 README 取代，保留作历史参考）。
- **RC04 交付文档（随 Release 发布，位于 RC04 `delivery/`，由 Lead 从 `docs-rc04/delivery-docs/` 复制，不随源码仓库分发）**：`HANDOFF_TO_GPT.md`、`TEST_REPORT.md`、`TIMEZONE_REPORT.md`、`SECURITY_REVIEW.md`、`PERFORMANCE_REPORT.md`、`PARITY_MATRIX.md`、`KNOWN_ISSUES.md`、`DEVICE_TEST_REPORT.md`、`BUILD_LOG.txt`；另有模拟器截图 16 张（`rc04_*.png`）与 DS-10/DS-17 证据。
- 旧版对齐 tag：`v2.0.0`（对齐鸿蒙 2.0.1 资产/合规/记忆/云等）、`v2.1.0`（对齐版 + GPT 非 UI 能力）。

## 安装常见问题

- **之前装过调试版 / 测试包（签名不同）→ 无法覆盖安装**：GitHub 正式包使用的签名证书 SHA-256 为
  `93472e06a46509b6762ff995ecdd008d3a81585859e26f54b1ee9b39fe436635`（v1.0.1 / v2.0.0 / v2.1.0 / v2.2.0 / v2.3.0 / 3.0.0 相同）。
  若手机上装过 debug 测试包（debug 证书 `17a803fd…fd0e`）或其它签名的包，系统会报「签名不一致 / 应用未安装」：
  需先卸载旧包再装正式包（卸载会清应用私有数据，请先备份角色卡/模型/记忆）。
- **从已发布 3.0.0 / RC03 升级**：同签名、同 versionCode 9、同包名/ABI/minSdk → 可直接覆盖安装并保留数据（RC04 模拟器 release 全新安装与 `install -r` 覆盖安装成功；**真机未验**）。
- **设备架构**：APK 只含 `arm64-v8a` 与 `x86_64` 原生库，32 位-only 设备无法安装。
- **下载完整性**：RC04 release APK 241,531,460 B（约 230 MB）；下载后核对 Release 里的 `SHA256SUMS.txt`（RC04：release `5a7dfe1b…59dc`、debug `17a328e6…7603`）。下载中断会「解析软件包时出现问题」。
- **允许安装未知来源**：用系统浏览器下载后，在「安装未知应用」里允许浏览器/文件管理器安装。
- **「解析软件包时出现问题。(33) packageInfo is null」**（安装包扫描后报错）：这是系统安装器**解析 APK 失败**，不是应用崩溃。
  - 先核对下载文件大小与 SHA-256：以 Release 附带的 `SHA256SUMS.txt` 为准；若大小不对 → 下载不完整，换稳定网络 / 用电脑下载后传到手机，再核对 `SHA256SUMS.txt`；
  - 系统版本需 **Android 8.0+（minSdk 26）**；Android 7 及以下会出现同样解析错误（无法安装）；
  - 若文件完整且 Android 8.0+：把手机型号 / Android 版本 / 之前装的版本（含是否装过 debug/测试包）/ 具体报错文字反馈到 GitHub Issues，可另出 arm64 单架构小包再试。
