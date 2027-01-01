# liveTTS Android 3.0 更新（RC03/RC04）

> 发布说明（定稿，2027-01-01）。**RC04 冻结**：HEAD `dda7fe55b0434c19fb920b5bbbd441ecfe8fbcbe` / tree `2bf48d1a3636ea694f988addae9c94bcdc90921b`（工作区 clean，无 remote；基线 RC03 `7ce05847247149b21d86d0f623afc20e3f69b6ab`；共同基线 `13f53a3`）。
>
> 包名 `com.livetts.android` · versionName `3.0.0` · versionCode `9`（未改版本号）· 签名证书与旧版相同（可覆盖升级）· Android 8.0+（minSdk 26）· `arm64-v8a` + `x86_64` · 与鸿蒙端 V3.0.0（3000000）对齐的 Android 端（对齐进展与已知差异见下）。
>
> **RC04 对齐进展**：补齐 DS-09 对齐审计的 P1 功能缺口（中文语音合成、云端联网工具、首次引导/隐私同意/法律页）与多项 P2（B1 记忆提取、最近对话、人设编辑、今日简报、主动关怀、提醒重复、PMX 生命感、连续语音续听、AI 标识/首次朗读提示），修复用户反馈的 **3D 模型不加载**问题，并修复“生成回复期间仍强制降到 20fps”的问题（现在生成期间跟随「动画流畅度」设置，含无上限；仅用户显式选择「暂停动画」才暂停）。独立复审（DS-09-rc04）对齐度 **A−：15 行 13 对齐 / 2 部分 / 0 缺失 = 14/15 ≈ 93%；按主仓 Joint-03 功能面约 90%**（RC03：B 级 11.5/15 ≈ 77% / 约 70%）。**真机冒烟已完成（2027-01-01 晚，小米 24129PN74G / Android 17 / HyperOS 4.0.1）**：同签名覆盖安装保数据、隐私 v3 重同意/本地模式、Live2D/PMX 真实渲染、真实 TTS 合成播放日志、本地 GGUF 生成、最近对话持久化、假云端配置 Keystore 强杀恢复/清除；测后恢复原设置。**听感、真实麦克风/连续语音续听、zh 卡真实 `.ms` 中文出声、真实云端 function calling/外部 API、通知/重复提醒触发、120FPS 真实帧率等仍未验**。模拟器 release 实测见下；真机详细记录见 [REAL_DEVICE_RC04.md](../REAL_DEVICE_RC04.md)。**不宣称「与鸿蒙完全对齐」**；剩余差异见「已知限制与未验项」。

## 下载

| 文件 | 大小 | SHA-256 |
|---|---:|---|
| `app-release.apk`（RC04 正式签名发布包；Release 资产文件名以发布页为准） | **241,531,460 B** | `5a7dfe1b6a49782d27b3e05bac33bae7104a269752ca4f1b805abb47258859dc` |
| `app-debug.apk`（RC04 debug 包，debug 签名，**不可**覆盖正式包） | 247,417,354 B | `17a328e61f04c8823978d4d6d97a538e8bfd56881ae0fc14dfb0399b33e57603` |

- GitHub Release: <https://github.com/CI404/liveTTS-android/releases/tag/v3.0.0-rc04>
- 正式签名证书 SHA-256：`93472e06a46509b6762ff995ecdd008d3a81585859e26f54b1ee9b39fe436635`（与 v1.0.1 / v2.0.0 / v2.1.0 / v2.2.0 / v2.3.0 / 3.0.0 相同；apksigner verify Verifies，v2 单签名）；debug 证书 `17a803fd…fd0e`（≠ 正式）
- 下载后请核对 Release 里的 `SHA256SUMS.txt`（162 B，两 APK）；源码包 `source.zip`（650 条目 = 541 文件 + 109 目录，`git -c core.autocrlf=false archive HEAD`；含 RC04 文档与真机记录）、`source.sha256`、`changes.patch`（13f53a3..HEAD，UTF-8 无 BOM，首 3 字节 `dif`）同列 Release 资产，其 SHA-256/大小以 Release 资产与 `source.sha256` 为准（源码包内含自身哈希会循环，故不在仓库文档内写死）。
- **源码包换行符（已修复）**：`source.zip` 使用 `git -c core.autocrlf=false archive HEAD` 生成，`app/src/main/assets/character/pmx-life.js` 为 LF 18,535 B；Windows 默认环境解包重建可复现 35 类 527 项全绿（旧默认 archive 的 CRLF 问题已关闭）。建议自行重建时同样用 `git -c core.autocrlf=false archive` 或直接解包。

## 摘要

- **RC04**（2027-01-01 冻结 `dda7fe55`）：3D 模型不加载修复（用户反馈）；中文语音合成（zh G2P + zh VITS / 卡内 zh 语音）；云端联网工具（weather/time/wiki/fx/calc/unit + 隐私同意 + 设置页）；首次引导 + 隐私同意 + 法律页 + 模式设置；B1 记忆提取、最近对话只读/清空、人设编辑、今日简报完整内容；主动关怀事件系统 + 设置页、提醒重复类型；PMX 生命感；连续语音打断后续听、AI 生成标识、首次朗读语音提示；发布文档与许可对齐。**35 类 527 项测试 / 六时区各 527/527 / 模拟器 release 实测 / 真机未验**。
- **RC03**（冻结 `7ce0584`，独立验收 PASS（仅 JVM/静态/脚本部分），模拟器 release 实测，真机未验）：B2 情绪跟随同步、B3 任务跟进授权生命周期、云端多模型 Profile v3、跨时区与历史数据修复、空间数据损坏隔离/恢复、UI 对比度与布局、语音切卡/打断、帧率链路修复；22 类 298 项 / 六时区各 298/298（全部保留在 RC04 的 527 项中）。

## RC04 对齐完成内容

### 1. 3D 模型不加载修复（用户反馈；DS-10）

- **根因（三条叠加）**：① APK `assets/character/` 从未打包 `pmx.html` 引用的 `./style.css` → `.loading.hidden` 不生效、舞台失去尺寸来源、3D 气泡无样式；② Android WebView 下 `html/body height:100%` 与 `100vh` 均解析为 0（`useWideViewPort=false`）→ `#stage-wrap`/canvas CSS 高度 0 → **WebGL 在画但屏幕上不可见**（`scene.html` 的 glTF/Spine 同受影响）；③ 3D 页没有 `probe.js` → `window.__probe.drain/info/snapshot` 缺失，宿主每 2s 调 `drain()` 报 `Uncaught TypeError`。
- **是否 RC03 回归**：**否**。RC02 debug 包同卡同流程同样失败；`style.css` 自 `6992bd2` 多引擎上线以来从未入库；RC03 对 `pmx.html`/`scene.js` 的改动只有 DS-06 的 fps 默认值/钳制/相位累加与 `probe.js` 的 `fpsNow`，加载链路未动。
- **修复**：新增 `assets/character/style.css`（2,029 B，鸿蒙 `rawfile/web/style.css` 同源）；`pmx.html` `#stage-wrap` 改 `position:fixed`、`#loading` fixed、`#bubble max-height:300px`、`__probe` 兜底 `drain/info/snapshot` 空实现；`scene.html` canvas `position:fixed; width:100%; height:100%`、`#message` top 64px；`scene.js` `__probe` 补 `drain/info/snapshot`；新增 `CharacterAssetTest` 6 项。
- **验证**：模拟器（AVD livetts_test，debug）PMX（`pmx_clukay_v3`）正常渲染、无残留加载文案、READY **172ms**、无 JS ERROR、点按正常；PMX 气泡（主/副文本 + AI 生成标签）完整；glTF（自建 `gltf_tri.lcard` 最小三角形）READY **152ms**；Spine（自建 `spine_test.lcard` 占位色块）READY **51ms**；内置 Live2D READY **1143ms**；页面状态 `canvas [0,0,412,837]`、`loading hidden`、`probe.drain→null`、`backend=pmx`、`error=null`、verts 11422 / tris 13416 / textures 2 loaded 0 missing / fps 60；DS-06 Node 三套 ALL PASS。**真机 WebView 158（Adreno）未复测**；大卡（149MB 等）未在模拟器加载。

### 2. 中文语音合成（DS-11）

- `G2P.kt` 移植鸿蒙 zh 前端（`zh-pinyin-dict`；`zhToTokens`/`emitZhSyllable`；combined/separate 声调模式；词优先最长匹配/单字/数字逐字读/标点/跳过统计；`loadCard(dir, meta, assets)`）；`zh_dict.json`（1,406,199 B，SHA-256 `978F762B…DBA05`，与鸿蒙 `rawfile/g2p/zh_dict.json` 逐字节一致；words 45,966 / chars 20,901 / syllables 414）由 `stageExternalAssets` 打进 `assets/vits/tts/`；`VoiceCapability` 重写：`IMPLEMENTED_G2P={ja-kana-dict, zh-pinyin-dict, zh-pinyin}`、`routeFor`、`zhVoiceUsable`（真实 `.ms` >1MB + 偏移 4 `MSL2` + zh G2P + 拼音符号 + arm64）；`TtsEngine` zh 路由；`ZhTtsTest` 10/10（14 条样本与独立 Python 移植的鸿蒙 G2P 逐字一致；`furina_zh_v3` 真实卡只读校验）。
- **行为**：zh 卡（arm64 真机 + 真实 `.ms`，如 `furina_zh_v3`）读中文；否则（x86_64 模拟器/占位 1024B 卡/无 `.ms`）回退日语台词 + 内置日语 ONNX 声线。B3/`sayProactive` 现有 `VoiceCapability.supportsLanguage(zh)` 调用直接生效。
- **未验**：真机 arm64 + 真实 `.ms` 中文实际出声、听感、首音延迟、口型包络；`zh_voice_test` 占位卡回退日语；长按语气词池 `Voice.FILLERS` 仍日语（DS-11 残余）。

### 3. 云端联网工具（DS-12）

- `core/CloudTools.kt`（约 1500 行）：6 工具 **weather / time / wiki / fx / calc / unit**（分类优先级 天气→时间→汇率→单位→算式→百科）；国内源 和风天气（`*.qweatherapi.com`，自备 Host+Key，Key 只放 `X-QW-Api-Key` 头）/ 高德（自备 Web 服务 Key，Key 只在 query）；海外源 Open-Meteo（geocoding + forecast，含 7 天进程内城市缓存）、OSM Nominatim（CJK 小地名回退）、Wikipedia（zh/ja/en，220 字截断）、Frankfurter（只发货币代码不发金额，30 种货币别名表）；来源偏好 auto / domestic / overseas（仅国内绝不发境外请求）；结果标注来源（`Open-Meteo.com（CC BY 4.0）`、`© OpenStreetMap contributors（ODbL）`、维基百科 CC BY-SA 4.0、Frankfurter / 欧洲央行参考汇率、和风/高德）；白名单 transport（https、不跟随重定向、不关闭 TLS 校验、GET、body 上限 256KB、connect 6s/read 9s）；`noBackupFilesDir/cloud_tools.json` v2（原子写；损坏/非法字段回退默认或清空）；版本化专项同意 `CONSENT_VERSION=1` + 全局 `PrivacyConsent` 联动（fail-closed）；错误分类（OK/INVALID_INPUT/BUSY/HTTP/AUTH/TIMEOUT/DNS/TLS/NETWORK/FORMAT/CANCELLED/UNKNOWN 等）；脱敏日志（不含城市/查询词/算式/货币/Key）；OpenAI tools 定义与提示词块。
- `CloudChat.kt` 工具循环（`generate(system,user,listener)` 签名不变）：未开启 / mode=off / 无启用工具 → 旧路径逐字节不变；mode=prompt → 注入工具事实、不发 tools；mode=auto → 最多 **2 轮**带 `tools` 请求、每轮最多 **6** 个 `tool_call` 依次执行并回传 `role:"tool"`，2 轮后发不带 tools 的最终回答请求；首轮 tools 请求失败（400/404/422/500/501/FORMAT/空回复且尚未吐字）自动降级 prompt 重试一次；401/403/429/超时/DNS/TLS/网络错误不降级；请求隔离（generation/Abort/isCurrent；stop/切换配置后不再发下一轮/不再执行工具/迟到 partial 丢弃/只回调一次 `onDone(error="已停止")`）；`busy` 直到 worker 退出。
- `CloudToolsPanel.kt`（设置 → 联网智能，默认折叠）：总开关、隐私说明全文 + 专项同意/撤回、数据源偏好、地区判定来源、我的城市、6 工具单开关、工具调用模式（自动/仅提示词注入/关闭）、预览/测试、国内数据源 Key（密码框、不回显、保存/清除）。
- `IntentRouter` 天气分流：仅当云端已启用 + 工具已同意+开启 + 全局同意 → 交给云端工具循环；否则保留诚实占位（本地模式不编造天气）。
- `CloudToolsTest` 47/47；`CloudProfilesTest` 16、`CloudProfilePersistenceTest` 8、`IntentRouterTest` 26、`V3AuditFixTest` 26 全绿。
- **未验**：真实云端 function calling / 真实端点 `tools`/流式 `tool_calls`/`role:"tool"` 兼容性；和风/高德/Open-Meteo/OSM/Wikipedia/Frankfurter 真实响应与真实 TLS/DNS/重定向/限流/配额；设备 UI 对比度/大字号/折叠交互。**和风/高德 Key 存 `noBackupFilesDir/cloud_tools.json`（应用私有、不进备份、不回显、不进日志，但非 Keystore 加密）**。

### 4. 首次引导 + 隐私同意 + 法律页 + 模式设置（DS-13）

- `PrivacyConsent`：`POLICY_VERSION="3"`（与鸿蒙一致）、`filesDir/privacy_agreed.txt`、`filesDir/onboarding_seen.txt`、`filesDir/inference_mode.txt`；`agree/decline/needsReconsent/withdraw`，fail-closed（读失败/空/旧版本 → 未同意）；撤回 = 清同意 + `CloudChat.stop()`/`useLocal`（保留配置）+ `inference_mode.txt=local` + `SpeechInput.setOfflineOnly(true)`/`setAllowOnline(false)`。
- `Onboarding` 三步：欢迎（三张说明卡 + 跳过介绍）→ 隐私保护提示（四条 Android 化文案 + 可点《隐私政策》《用户协议》全文 + 「同意并继续」/「暂不同意，仅使用本地模式」）→ 选择运行方式（本地默认推荐；云端未同意拦截；未配置提示去配置；「完成并进入」）。
- `LegalScreen`：隐私与协议中心（同意状态 v3 / 未同意仅本地；同意当前版本 / 撤回同意 + 确认弹窗；两份全文入口；版本与生效日期；关于 LiveTTS）+ 两份全文页（正文来自 `assets/legal/{privacy.md,user-agreement.md}` Android 适配版 v2.1，可滚动分块渲染）。
- `ModeSettings`：本地 / 云端 / 仅本次状态机 + 「模式设置」页（当前模式、云端配置、当前模型、接口主机、隐私同意、已选云端未启用提示、本地/云端选项卡 + 确认弹窗、能力清单、去配置/去隐私与协议跳转）。
- `MainActivity`：首启门（未完成引导 / 政策版本变更需重新同意 / 设置页重看；命中时不创建 Live2DView、不挂主界面、不触发问候/跟进）；启动时未同意即降级云端与在线 ASR；`Screen.Legal`/`Screen.ModeSettings`；debug intent 扩展（`onboarding/legal/privacy/agreement/mode`、`gate reset|bypass|show|off`，仅 debuggable）。
- `SettingsScreen`：「隐私与模式」分组（隐私与协议 / 模式设置 / 首次引导 / 首次播放 AI 语音提示）；接入 `CloudToolsPanel()`、`PersonaEditPanel()`、`ProactiveSettingsPanel()`。
- 法律文本：Android 适配版（包名、9 项 Android 权限、Android 存储/Keystore、设置入口、内置 HK416 示例角色、ASR 在线逐次确认、撤回同意、政策版本重问）；DS-18 补齐后 Lead 更新为**声明已实现的 AI 标识 + 首次朗读提示**（`LegalTextTest.privacyClaimsImplementedAiLabels`）。
- `PrivacyConsentTest` 17 + `LegalTextTest` 9；Lead 模拟器实测首启三步 → 同意并进入 → 首页、隐私与协议中心、模式设置页、设置页隐私与模式分组。
- **未验**：真机首启视觉/大字号/小屏/横屏/折叠；撤回同意真机 Keystore 降级路径；法律全文滚动渲染专项。

### 5. B1 记忆提取 / 最近对话 / 人设编辑 / 今日简报（DS-14）

- **B1 记忆提取**：`MemoryExtraction`（`llmPrompt` 400 字上限；`parseLlmCandidates` JSON 数组/围栏/行 `kind:value` 兜底/最多 12；`factFromLlm`/`normalizeKind`/`cleanPayload`/`cleanName`；规则六类 称呼/生日/不喜欢/喜欢/重要日子/习惯；`extract` 规则 + 可选 LLM 合并、规则优先、失败/空/垃圾静默只用规则；**敏感输入 `Facts.privateText` 命中时绝不调用生成器**）；`MemoryExtractor`（`generator` 注入点默认 null = 纯本地规则；`processTurn`/`processTurnAsync` 后台线程）；`Dialogue.record → Companion.onTurnRecorded` 钩子（回复完成后自动触发；`记住：` 开头跳过；失败静默不打断对话）；`Companion.applyExtracted`（走 `Facts.encode/decode` 校验；只新增不淘汰、上限 40、不改 locked、损坏不覆盖、不重置对话上下文）。
- **最近对话**：`companion_<card>.chat`（`{"schema":"livetts.chat/1","turns":[{user,jp,zh,at}]}`，最多 **20** 轮、每侧 **120** 字；损坏隔离 `chat_quarantine`）；`space/RecentChatPanel.kt` 只读列表 + 清空当前（1 次确认）/ 清空全部角色（2 次独立确认）；只删 `chat` 键 + 内存会话，**保留事实与记忆、每日日记、角色状态、计划与提醒**（测试逐键对比）；`RecentChatTest` 10/10。
- **人设编辑**：`PersonaEditPanel.kt`（`PersonaEdit`：按角色覆盖、校验 ≤4000 字 / 拒绝模型控制标记 `<|im_start|>` 等 / C0 控制字符 / 敏感信息、模板生成、`runtimePersona`、`applyOnTurn/save/reset`；override 存 `companion_<card>.persona_override`，**不写卡目录**，恢复默认；经 `ConversationController.setCardPersona` 生效）；`PersonaEditTest` 10/10；设置页已接入。
- **今日简报**：`space/Facts.kt` `DailyBriefing.occasions/line/calendarNumber`（生日/结婚纪念日/纪念日每年；考试/面试/体检/答辩/出差/旅行/搬家/毕业/报到/入职/开学当年；中文数字；无效日期/未来年份跳过；标签去重）；`SpaceScreen` digest 在提醒与昨日日记之外加「今天是你的…」；`BriefingOccasionsTest` 8/8。
- `MemoryExtractionTest` 18 + `RecentChatTest` 10 + `PersonaEditTest` 10 + `BriefingOccasionsTest` 8（共 46）。
- **未验**：真实 LLM 提取质量（默认规则抽取，LLM 注入点未接真实模型）；隐藏语料三套未在 Android 复跑；设备编辑/清空/保存点击流；有数据简报；`ConversationController.systemPrompt` 运行期生效未在 JVM 直接断言（`runtimePersona` + 源码守护；模拟器/真机复核待做）。

### 6. 主动关怀 / 提醒重复（DS-15 + Lead 接线）

- **主动关怀**：`core/Proactive.kt`（时段问候 4 时段模板逐字一致；11 随机事件含 3 条天气限定；特殊日 9 个公历节日 + 生日（2/29 仅闰年）；久未互动默认 72h；安静时段 23:30–07:30 跨午夜、`start==end` 无效；冷却/每日上限/去重/共享冷却 30min 读 FollowUp `last_proactive_at`；频率档位 低/中/高；先占坑再返回；注入式时钟/随机/时区/Store）；`ProactiveSettingsPanel.kt`（`ProactiveCodec` + `ProactivePrefsStore`（`proactive_v1`）+ `ProactiveRuntime` + 面板：主动问候开关、事件开关、频率、久未互动阈值 1 天/3 天/7 天/关闭、安静时段、今日已问候时段数、重置今日问候记录）；`ProactiveTest` 37/37。
- **Lead 接线**：`SettingsScreen` 加 `ProactiveSettingsPanel()`；`MainActivity` 60s 循环加 `ProactiveRuntime.check` + 旧 greet 仅在 Proactive 问候关闭时保留；`ConversationController.executeReminderSkill` 走重复路径；`CompanionPanel` 主动问候开关统一到 `ProactiveRuntime`（`dda7fe5` 单一真源）。
- **提醒重复**：`reminder/Repeat.kt`（none/daily/weekly/weekdays/weekends/monthly；NL 解析与鸿蒙 `NLReminder.ets` 同顺序同写法；`nextAt` 纯函数；`retarget`；中/日文标签）；`Store.kt` 新可选字段 `repeat/daysOfWeek/monthDay/hour/minute/asAlarmClock`（老 JSON 兼容=none；坏值退回 none 不丢提醒）；`Scheduler.kt` `nextTriggerAt`/`scheduleRepeatingRecorded`/`updatePendingRepeat`/`healPending`，**修 `scheduleOneShot` 缺 `EXTRA_SEQ` 导致一次性 pending 触发后不移除的既有缺陷**；`Receiver.kt` 重复先续排下一次再通知；`BootReceiver.kt` 走 `healPending`（重复按当前时区重算并回写 `at`）；`ReminderScreen.kt` 重复类型编辑行 + 打开时对账；`ReminderRepeatTest` 31/31（普通日/月末/2 月/闰年/DST 春冬令时/工作日周末/跨年/六时区/时区变化/极端时间戳/retarget/JSON 兼容）。
- **未验**：AlarmManager 实际触发时刻/通知渠道/开机广播/时区广播/重复续排/一次性 pending 触发后移除 设备行为；面板设备渲染/大字号；**天气感知 / 云端 LLM 润色未接（只用本地模板，面板不展示假开关）**；农历节日/纪念日未内置；久未互动自动探测依赖日记输出格式；提醒页只能切换类型（不能多选星期/改日期，自然语言可指定）；一次性仍受 7 天上限，重复不受。

### 7. PMX 生命感（DS-17）

- `assets/character/pmx-life.js`：鸿蒙 `web/pmx-life.js` **逐字节复制**（18,535 B，SHA-256 `531A2D1F44DE39BE05D69426BEEB432B42CBB69D71BD31986AFF0A7AE48EC68B`）；Android `engine.bundle.js` 与鸿蒙同一份（无需引擎桥接，`PmxLife` 依赖的 `PmxAdapter` API 全部存在）。
- `pmx.html` 按鸿蒙 `engine-host.html` 同序接入：`<script src="./pmx-life.js">`；加载后 `new window.PmxLife(adapter, Math.random, pmxAnim.loop)`；每帧 `restore → pmxAnimFrame → configure → step → setMouthOpen → adapter.update`；`tap(zone)`；异常 `restore` + `pmxLife=null` + `fallback`；`pmxAnimDetach` 置空；`longFrame = dt > 100`；`window.liveConversation(listening, thinking)` 钩子；`pmxLifeState()` 诊断；`pmxPoke`/`pmxAnimState` 字段对齐。
- 验证：Node `test_pmx_life.mjs` **119 PASS / 0 FAIL**（资产静态 33 + 行为 55 + 真实 tick 集成 31）；DS-06 `test_pmx_loop.mjs` 对 RC04 `pmx.html` **ALL PASS**；`PmxLifeAssetTest` 5/5；模拟器 `pmx_clukay_v3`：60fps、`frameCostMs≈1.5`、dropped=0、drawCalls=9、triangles=13416、textures 2/2 loaded 0 missing；`pmxLife` present+enabled、time 递增、parts=10/tails=20/slots=30；骨骼帧间变化（頭 4.34–8.92°、両目 1.45–4.47° 等）；poke（API + UI 点击）ok；口型/情绪/气泡/暂停恢复/重载重建；0 JS ERROR。
- **未验**：真机视觉自然度/性能/长时稳定；**`liveConversation` 宿主未调用（listening/thinking 恒 false）**；VMD main/loop/fade 三态仅 Node 真实 tick 集成测试（`pmx_clukay_v3` 无 VMD）；模拟器 30fps 运行时切档被宿主重新下发 60fps 覆盖；`hostDiag` 在 Android 不可回读（用 `pmxLifeState`）。**Joint-06 手部/约束/动作库/VMD 未合并，不计入对齐缺口**。

### 8. 连续语音续听 / AI 生成标识 / 首次朗读提示（DS-18 + Lead 补法律文本/设置开关）

- **连续语音续听**：`core/VoiceRearm.kt`（`afterReply/afterUserInterrupt/shouldKeepWaiting/canStartListening/shouldStopOnLeave`；SETTLE 900ms / WAIT 300000ms / LISTEN 60000ms / POLL 600ms）；`CharacterOverlay.stopReading()` 替代原 stop：连续对话开 + 角色页前台 + 非听写时，`ConversationController.stop()` 后 `voiceBusy` 释放 + 静置 900ms 自动续听（等待上限 300s，期间又开始新朗读则回到等待）；听写中打断/手动停止（连续模式点麦克风）/切页/后台/切卡（`voiceSessionId()` 轮询发现）/关闭连续对话/错误/权限拒绝 → 结束连续对话、不续听、不死循环；单轮录音 60s 超时结束。`VoiceUxTest` 21/21。
- **AI 生成标识**：`core/AiDisclosure.kt`；`AI_LABEL = "AI 生成 · 内容由人工智能模型生成，仅供参考"`（对齐鸿蒙 cloud 版）；角色页输入坞顶部 + 对话页输入框上方常驻（不可关闭）；角色页气泡 `.bubble-ai` 幂等注入（已有则只统一样式；无 `#bubble-text` 返回 `no-bubble`；异常 `err:`）；对话页 AI 回复气泡内（含 pending/streaming）追加「AI 生成」；与 B3「来自任务跟进 · ...」前缀共存。
- **首次朗读语音提示**：`ConversationController.Voice.playVoiceNoticeOnce` 在 voice worker 串行链最前面播一次（覆盖本地/云端回复、`sayProactive`、`greet`、点按台词、长按语气词、意图/提醒/无模型提示等全部真实朗读入口）；`ai_voice_notice.txt` **仅在 `speakSegment` 返回 true 且代次未被顶掉时写 `1`**（失败/空 PCM/被打断/被切卡或新一轮顶掉 → 不写，下次重试）；语种按 `VoiceCapability.zhVoiceUsable` 选中文原句「以下内容由人工智能生成」或全假名同义句；状态行 + Toast 显示中文原句；默认开启；`ai_voice_notice_enabled.txt` 只有明确 `off` 才关（关掉不写已播，重新打开仍会播一次）；读失败朝合规方向失败（done=false / enabled=true）。
- **Lead 补**：`assets/legal/privacy.md`/`user-agreement.md` 声明已实现标识 + 首次提示；`LegalTextTest` 改 `privacyClaimsImplementedAiLabels`；`SettingsScreen` 加「首次播放 AI 语音提示」开关（当前开启）。
- **验证**：`VoiceUxTest` 21/21；Lead 模拟器首页常驻 AI 标识、主动关怀问候气泡（含 AI 生成标注）、首次朗读提示「以下内容由人工智能生成」、对话页 AI 生成标识可见。
- **未验**：真机打断续听/残响/是否收进 TTS 尾音；首次提示真机出声/听感/首次 TTS 冷启动可能多 ~5s；标识视觉（320–412dp/大字号/横屏/键盘）；Toast 在 Android 13+ 通知权限下可见性；**预取下一段/后台释放（CX-01/02/03）未移植**。

### 9. 发布文档与许可（DS-16）

- 根 `LICENSE`：Apache License 2.0 官方原文（<https://www.apache.org/licenses/LICENSE-2.0.txt>，11,358 B，202 行，LF，无 BOM，SHA-256 `CFC7749B96F63BD31C3C42B5C471BF756814053E847C10F3EB003417BC523D30`，未改写正文，保留官方附录占位）。
- `README.md`、`docs/release/THIRD_PARTY_NOTICES.md`、`docs/HANDOFF.md`、`LICENSE_DRAFT`/`README_DRAFT`/`REPO_CONTENTS` 同步；RC04 交付文档 9 份（`HANDOFF_TO_GPT`、`TEST_REPORT`、`TIMEZONE_REPORT`、`SECURITY_REVIEW`、`PERFORMANCE_REPORT`、`PARITY_MATRIX`、`KNOWN_ISSUES`、`DEVICE_TEST_REPORT`、`BUILD_LOG`，位于 RC04 `delivery/`，由 Lead 从 `docs-rc04/delivery-docs/` 复制）。
- `THIRD_PARTY_NOTICES.md`：§0 第三方（Live2D Cubism SDK/Core 专有、MINDSPORE Lite 2.6.0、ONNX Runtime 1.32.0、llama.cpp、pixi.js、pixi-live2d-display、AndroidX/Compose/Material3、Kotlin、Miuix、角色素材、模型权重、G2P 词典）不在 Apache-2.0 内；§1.2 登记 RC04 云工具实际数据源与署名义务；§1.3 `zh_dict.json` 许可待确认（仓库内 `app/src/test/resources/zh_dict.json` 为单测副本）；§6 待确认清单（根 LICENSE 已落盘、根 NOTICE 未落盘、版权人署名待定、Live2D Expandable 未确认、`cubism4.min.js` 来源未确认等）。

## RC04 对齐新增一览（DS-10..DS-18）

| 线 | 内容 | 状态 |
|---|---|---|
| DS-10 | 3D 模型不加载修复（style.css + WebView height + `__probe`） | **已修复**；模拟器 PMX/glTF/Spine/Live2D 正常；**真机 PMX READY 92ms 完整渲染（2027-01-01）**；glTF/Spine 真机未验 |
| DS-11 | 中文语音合成（zh G2P + zh VITS / 卡内 zh 语音） | **已实现（代码/JVM/打包）**；真机 arm64 实际出声未验 |
| DS-12 | 云端联网工具（6 工具 + 隐私同意 + 设置页 + 工具循环） | **已实现（代码/JVM/模拟器面板）**；真实 function calling / 外部 API 未验 |
| DS-13 | 首次引导 + 隐私同意 + 法律页 + 模式设置 | **已实现（代码/JVM/模拟器）**；真机首启隐私 v3 重新同意/本地模式已实测（2027-01-01）；大字号未验 |
| DS-14 | B1 记忆提取、最近对话、人设编辑、今日简报 | **已实现（代码/JVM/模拟器面板）**；真实 LLM 质量/隐藏语料/设备点击流未验 |
| DS-15 | 主动关怀事件系统 + 设置页、提醒重复类型 | **已实现（代码/JVM；主动关怀模拟器面板/问候气泡实测）**；AlarmManager/通知/广播未验；天气/LLM 润色未接 |
| DS-17 | PMX 生命感（pmx-life.js 逐字节） | **已实现（代码/Node/JVM/模拟器）**；`liveConversation` 宿主未接；真机视觉/性能未验 |
| DS-18 | 连续语音续听、AI 生成标识、首次朗读提示 | **已实现（代码/JVM；模拟器可见 AI 标识/首次提示）**；真机 AI 标识常驻与首次朗读提示入口已见（2027-01-01）；听感/真实麦克风续听未验；预取/后台释放未移植 |
| DS-16 | 发布文档与许可 | **已完成**（LICENSE/README/RELEASE_NOTES/THIRD_PARTY_NOTICES/交付文档 9 份） |

## RC03 已验收内容（冻结 `7ce0584` / tree `f1daff40`；全部保留在 RC04 中）

### 语音与陪伴（B2 / B3）

- **B2 对话情绪跟随**：整轮 `finishTurn` 统一 `onAudioEnd`，`onDone` 仅在不再有新朗读且音频播完时收尾；多段不提前回 neutral；final 晚于全部音频不闪表情。规则仍为文本关键词映射（与鸿蒙同口径，非模型分类）；默认关闭。
- **B3 角色主动跟进**：每次授权唯一 `grantId`、进程级预占 `in_flight`、`markShown(grantId, taskId, cardId, now)`、`releasePending`、旧 `markShown(taskId, now)` 恒 false；旧授权回调不再消耗新授权；导入/回退（`onBookReplaced`）不继承授权；`FollowUpCodec` v2 兼容 v1 确定性迁移；`sayProactive` **真正上屏/朗读后才消耗**（`onAborted`/`proactiveVisible()`）；内置 HK416 以稳定 `.builtin` card key 可授权（提交 `7ce0584`）；修复 B3 无声/噪音（`FollowUp.jaLine` + `VoiceCapability` + `speechTextForVoice` + `G2P.isSpeakable` 标点守卫）。
- **语音链路与打断**：`AudioOut.cancel()` 协作取消、`Voice.stopAll()` 代际丢弃、`onCardChanged()` 切卡停止旧语音/表情/在途生成、`stop()` 真打断、`turnEpoch`/`stale` 隔离旧回调；`SpeechInput.destroy()` 通知、端侧语言失败弹在线同意框、弱网/限流文案补齐；角色页「■ 停止朗读」入口。

### 云端多模型配置（Profile v3）

- 多配置 CRUD / 命名 / 切换 / 连接测试（错误分类矩阵 16 类）/ 仅本次 / 清除；`{"version":3,"activeId":…,"profiles":[{id,name,url,model,token}]}`，稳定 `id`（`p_`+UUID 前 12 位）、`activeId=""` 表示本地模式；v1 / v2 无损迁移；损坏条目健壮。
- 密钥仍为 Android Keystore AES-GCM + `noBackupFilesDir`；任何路径不把 token 明文写盘或写日志；跨接口不复用旧密钥；请求 generation + Abort 隔离；`externalBusy` 保护。
- 入口：对话页「当前模型」+ 快速切换面板、陪伴面板；**首页 / 角色页入口未做**（CLOUD-01，属 Joint-04/05 未合并候选）。

### 跨时区与历史数据

- `Book.kt`：`readableTimestamp()` / `dayClamped()`、decode/encode 时区无关判据、`keepLegacyDue`、`sameDay()` 冲突判定；历史/导入/新建三类语义分离。
- 修复 LA 时区下 `Book` 解码失败（RC02 修复前 LA 226/229）；日记向西跨时区不再静默丢行；`TimeParser` 溢出保护；拒绝越界时间戳与 1970 前日期、严格校验日历日期（如 2026-02-30）。
- 六时区真实 JVM 注入：RC03 22 类 298 项每区 298/298 → RC04 35 类 527 项每区 527/527。

### 空间数据损坏隔离与恢复

- `SpaceStore.kt`：`items()` 不抛异常 + 损坏隔离（`items_quarantine*` + `prev` + `filesDir/space-quarantine/` 归档）+ 回退视图 + `recover()` / `discardQuarantine()` / `archivedQuarantine()`；读取路径绝不改写/清空 `items`。
- `DataRecovery.kt` `DataRecoveryBanner`（健康时零占位；损坏态恢复/清除设备流程未测）。
- 日记写回保留未来/损坏行；专注只结算一次；迁移导出/导入/回退 + 角色记忆。

### UI 对比度与布局

- 修复 Material3 / Miuix 混用黑字根因（`LocalContentColor` 默认黑 1.20:1 → `MaterialTheme(livettsMaterialColors)` + 显式 `MaterialLocalContentColor`）；全部文字令牌 ≥4.5:1（最低 4.65）；`disabledOnSurface` → `textDisabled` 5.19/4.84；新增 `outlineStrong` ≥3.85；`UiContrastTest` 8 项（**未覆盖 RC04 新面板**）。
- FlowRow 页签/按钮组、320dp/大字号/横屏 760dp 版心、步进器 48dp、长模型名 3 行、IME 不遮挡、键盘+长气泡不重叠顶栏；RC03 AVD 实拍 46 张 + Lead release 实拍 27 张。
- RC04 修复 `CompanionPanel` 两处遗留（N27：FlowRow + 不再套 `darkColorScheme()`）；新增引导/隐私/法律/模式/联网智能/主动关怀/人格编辑/最近对话面板并接入设置页（Lead 模拟器截图 16 张）。

### 高帧率与稳定性

- 六档 30 / 45 / 60 / 90 / 120 / 无上限：修复 `pmx.html` 未传 fps 误入无上限（默认 30）、`scene.js`/`pmx.html` 45/90 档相位累加（90fps@120Hz 60→90、45 档 40→45）、fps 钳 1..240、`probe.js setTargetFps()` NaN 保持档位、`fpsNow` 遥测。
- F5：`resumeRenderingForSpeech()` 改为只 `applyRenderMode()`、`speakSegment` 先 `setSpeaking(true)`；`renderModeFor(...)` 纯函数；`VoiceFlowTest` 第 11 项回归。
- `LlmSession.generate()` 结果槽改每轮局部；`VmHWM` 峰值与 `mem load/gen/free/switch` 遥测。
- RC04：`pmx.html` 经 DS-10/DS-17 修改后 DS-06 Node 三套 ALL PASS；模拟器 PMX 60fps、`frameCostMs≈1.5`、dropped=0。
- 未改：T1（`livetts-voice` 整线程 AUDIO 优先级，需 A/B）、W1（`removeJavascriptInterface("vitsHost")` / `web.onPause()`）。

## 测试与验证（RC04）

- **PC 单测**：**35 个测试类 / 527 项 / 0 失败 / 0 错误 / 0 跳过**（RC03 基线 22 类 298 项全部保留，未删测试/未降断言；新增 13 类 229 项：CharacterAssetTest 6、ZhTtsTest 10、CloudToolsTest 47、PrivacyConsentTest 17、LegalTextTest 9、MemoryExtractionTest 18、RecentChatTest 10、PersonaEditTest 10、BriefingOccasionsTest 8、ProactiveTest 37、ReminderRepeatTest 31、PmxLifeAssetTest 5、VoiceUxTest 21）。
- **六时区**：UTC / Asia/Shanghai / America/Los_Angeles / Asia/Tokyo / Europe/London / Pacific/Auckland 每区 **35 类 527/527**（`-PlivettsTestTz=<Zone>` → `user.timezone` + `livetts.expectedTz`；`Rc03RuntimeTzTest` 自证）。
- **Node/JS**：DS-06 三套（`test_scene_js` / `test_pmx_loop` / `test_probe_js`）对 RC04 资产 ALL PASS；DS-17 `test_pmx_life.mjs` 119/119；`check-avatars.cjs` GltfAdapter/SpineAdapter OK；`node --check` 通过。
- **构建**：`gradlew.bat assembleRelease assembleDebug testDebugUnitTest -PlivettsSourceRoot=E:/liveTTS --console=plain` → **BUILD SUCCESSFUL in 22s**；`apksigner verify` Verifies（release v2 单签名，证书 `93472e06…6635`）；`zipalign -c -P 16 -v 4` Verification successful；aapt2 badging：versionCode 9 / 3.0.0 / minSdk 26 / targetSdk 36 / arm64-v8a+x86_64 / label LiveTTS；dex `classes2.dex` 含 `SOURCE_COMMIT=dda7fe55…`、`SOURCE_TREE_HASH=2bf48d1a…`。
- **产物**：release `app-release.apk` 241,531,460 B `5a7dfe1b…59dc`；debug `app-debug.apk` 247,417,354 B `17a328e6…7603`；`source.zip` 121,615,785 B / 650 条目（541 文件 + 109 目录）`e27ea44b…fc08`；`changes.patch` 3,068,426 B / 102 文件 `7E5521A4…5F32`；`SHA256SUMS.txt` 162 B；`source.sha256` 77 B。相对 RC03 `7ce0584`：66 文件 +16977/-261；相对共同基线 `13f53a3`：102 文件 +26638/-734。
- **APK 资产核对**：`assets/vits/tts/zh_dict.json` 1,406,199 B；`assets/character/pmx-life.js` 18,535 B；`style.css` 2,029 B；`pmx.html` 155,363 B；`scene.html` 1,039 B；`scene.js` 6,427 B；`engine.bundle.js` 1,755,273 B；`assets/legal/privacy.md` 17,816 B、`user-agreement.md` 6,226 B；`assets/web/app.js` 30,084 B；`web/lib/{live2dcubismcore.min.js 207,155, cubism4.min.js 119,922, pixi.min.js 456,133}`；`web/model_data.js` 10,565,841 B 与 `web/live2d/hk416/*`（构建期从 `-PlivettsSourceRoot` 同步的内置示例角色资产，不入仓库）。
- **独立复核（DS-09-rc04，只读复审）**：对齐度 **A−**（15 行 13 对齐 / 2 部分 / 0 缺失 = 14/15 ≈ 93%；按主仓 Joint-03 功能面约 90%；B-1..B-16：闭环/基本闭环 11 项、部分 3 项、不属主仓已交付/未做 2 项）；独立核对 HEAD/tree/clean、delivery 三文件 SHA-256、dex 来源、35 套 527 项、source.zip 650 条目、changes.patch 102 文件、APK 资产清单；**未复跑 Gradle/六时区/模拟器/真机**。
- **DS-07 式独立审计（`audit-rc04-0101`）**：日志已全绿、最终报告待 DS-07/Lead 发布。已见：独立 archive 构建 BUILD SUCCESSFUL；`verify-apk` **21/21 PASS**（APK/source/patch SHA、证书、zipalign 16KB、badging、dex SOURCE_COMMIT、source.zip 541 文件与冻结树 0 差异、changes.patch apply 后 0 差异）；APK 对比 release 187 条目一致（稳定 182 相同、3 个元数据差异）/debug 194（稳定 184 相同、1 个元数据差异）；RC04 探针全 PASS（AuthProbe 14/14、ZoneProbe 六区各 9/9、ImportProbe 7/7、Probe 5/5、SpaceStoreProbe 9/9、MigrationProbe 6/6、CloudProfileMigrationProbe 5/5、原版 Check/ZoneCheck/ImportCheck/Probe）；独立 JUnitCore 矩阵全绿（顺序/反序/shuffle 1/42/2027 各 527/0；cloud→v3 34/0、v3→cloud 34/0；v3-alone 26/0、cloud-alone 8/0；35 类逐类独立 JVM 0 失败；六区全量各 527/0 + 每区 35 类逐类独立 JVM 0 失败；`logs/matrix-rc04/summary.txt` 260 行 0 失败）；官方 `-PlivettsTestTz` Gradle 六区矩阵 六区全部 35 类 527/0（`RC03_TEST_JVM_TZ` 逐区自证）。**已发现**：`source.zip` 内 `pmx-life.js` 为 CRLF（18,898 B）→ Windows 默认 `core.autocrlf=true` 下从 archive 重建 `PmxLifeAssetTest` 2/5 失败（其余 33 类 525 项通过；用 `-c core.autocrlf=false` 归档或转回 LF 即与工作树一致；APK 内为 18,535 B 不受影响）。
- **模拟器 release 实测（Lead，AVD livetts_test）**：全新安装与 `install -r` 覆盖安装成功；冷启 TotalTime **418ms**（覆盖安装后 **392ms**）；logcat 无 `FATAL EXCEPTION` / `VerifyError` / `UnsatisfiedLinkError`；首启 Onboarding 三步 → 同意并继续 → 完成并进入 → 首页；首页常驻「AI 生成 · 内容由人工智能模型生成，仅供参考」、主动关怀问候气泡（含「AI 生成」标注）、首次朗读提示「以下内容由人工智能生成」、■ 停止朗读；设置页：联网智能面板（开关 + 展开设置，默认关闭）、主动关怀面板（主动问候·已开启 / 随机小事件·已开启 / 频率 / 久未互动 / 安静时段）、隐私与模式（隐私与协议·已同意版本 v3 / 模式设置 / 首次引导 / 首次播放 AI 语音提示·当前开启）、人格编辑、最近对话（陪伴空间→记忆→最近对话 0 轮 / 清空全部角色对话记录）；隐私与协议中心（隐私同意 / 协议全文 / 撤回同意 / 关于 LiveTTS）；模式设置页（当前本地模式 / 云端配置 / 选择模式）；对话页（当前模型·本地（未加载）+ AI 生成标识）；覆盖安装后设置页「主动问候·已开启」与主动关怀面板一致，无崩溃；截图 16 张（`rc03-reports/screenshots/rc04_*.png`：rc04_01..rc04_15 + rc04_02b）。
- **模拟器 debug 实测（DS-10 / DS-17）**：见上文第 1、7 节与 `DEVICE_TEST_REPORT.md` §2.2/§2.3。
- **真机冒烟已完成（2027-01-01 晚，小米 24129PN74G / Android 17 / HyperOS 4.0.1）**：同签名覆盖安装保数据、隐私 v3 重新同意/本地模式、Live2D/PMX 真实渲染、真实 TTS 合成与 AudioTrack 播放日志、本地 GGUF 生成、最近对话持久化、假云端配置 Keystore 强杀恢复后清除；测后恢复原设置与用户角色。详见 `docs/REAL_DEVICE_RC04.md`。**仍未验**：听感与爆音、真实麦克风/连续语音打断续听、zh 卡真实 `.ms` 中文出声、真实云端 HTTPS/function calling/外部 API、AlarmManager/通知/开机/时区广播、120FPS 真实帧率/耗电/温升、折叠/大字号/横屏/浅色、glTF/Spine 真机渲染、PMX 生命感自然度/长时性能、首次朗读提示实际出声、AI 标识大字号/横屏、有数据简报、最近对话清空点击流、小组件等。

## 升级与安装

- **同签名可覆盖升级**：与已发布 3.0.0 / RC03 同签名（证书 `93472e06…6635`）、同 versionCode 9、同包名/ABI/minSdk → 允许 `install -r` 覆盖并保留数据（RC04 模拟器 release 全新安装与 `install -r` 覆盖安装成功；**真机同签名覆盖安装 Success 且 firstInstallTime 保持 2026-12-12**）。
- **不同签名必须卸载**：debug 包（证书 `17a803fd…fd0e`）或其它签名包不能覆盖正式包，需先卸载（会清应用私有数据，请先备份角色卡/模型/记忆）。
- **系统 / 架构**：Android 8.0+（minSdk 26）；`arm64-v8a` + `x86_64`；32 位-only 设备无法安装。
- **存储兼容**：RC03 存储键/schema 未改；RC04 新增键/字段对旧版读取无影响（`reminders.json` 新可选字段旧版忽略；`chat`/`chat_quarantine`/`persona_override`/`proactive_v1`/`cloud_tools.json`/`privacy_agreed.txt`/`onboarding_seen.txt`/`inference_mode.txt`/`ai_voice_notice*.txt` 为新增；`cloud-profile-v1` v3、`followup_authorizations.json` v2、`Book`/`Facts` 未改）；RC03 的 FollowUp v1→v2、CloudProfile v1/v2→v3、Book/Facts 历史 due=0/MAX、241 字历史任务、损坏隔离恢复逻辑保持（RC03 JVM/探针验证；RC04 回归通过）。

## 已知限制与未验项

- **真机冒烟已验**（2027-01-01 晚，见 `docs/REAL_DEVICE_RC04.md`）：覆盖安装保数据、隐私 v3/本地模式、Live2D/PMX 渲染、真实 TTS 合成播放日志、本地 GGUF、最近对话持久化、假云端配置 Keystore 强杀恢复/清除、测后恢复原设置。以下深项仍未验：
- **仍未验**：zh 语音真机 arm64 `.ms` 中文出声；云工具真实 function calling / 外部 API 真实网络；AlarmManager/通知/开机/时区广播；连续语音打断续听/回声/蓝牙耳机/弱网/来电；真实音频听感与爆音；首次朗读提示实际出声；120FPS 实际帧率/耗电/温升；glTF/Spine 真机渲染；PMX 生命感自然度/长时性能；新面板大字号/横屏/浅色/折叠审计；有数据简报；最近对话清空/人设保存/记忆编辑等真实点击流。
- **未对齐（不阻塞）**：PMX 手部/约束/动作库/VMD（鸿蒙 Joint-06 未合并，不计入 Joint-03）；多模型首页/角色页入口（CLOUD-01，鸿蒙 Joint-04/05 未合并）；本地 GGUF 性能优化 CX-04；连续语音预取下一段/后台释放（CX-01/02/03）；PMX `liveConversation` 宿主未调用（listening/thinking 恒 false）；VMD 三态仅 Node。
- **实现细节差异**：B3 触发 UX（授权后 60s 直接投递 vs 鸿蒙 20s 二次确认）；内置 HK416 仍日语声线读 `jaLine`；zh 长按语气词池仍日语；B1 默认规则抽取（LLM 注入点未接真实模型；隐藏语料三套未复跑；规则为六类核心子集）；主动关怀天气/LLM 润色未接、农历节日未内置；提醒页只能切换重复类型；今日简报数据源限当前角色事实记忆；最近对话仅展示落盘 20 轮（每侧 120 字）；人设覆盖按角色隔离（鸿蒙全局）。
- **P2/P3 残留**：`showBubble` 固定 4200ms（长句气泡先于声音消失，N23）；`Plans.kt` 夹取历史时间戳显示 1970-01-01（N3）；日记损坏行不提示（N4）；剪贴板大原文（N5）；`awaitIdle` 墙钟语义（N7）；`in_flight` 进程级单槽（N8/N33）；T1 语音线程 AUDIO 优先级 A/B 未定（N16）；W1 `removeJavascriptInterface` / `web.onPause()` 未改（N17）；Compose composition 同步读盘（N19）；模型加载 repack 双份峰值 / 四引擎切换 PSS 回收时序未测（N20）；`probe.js attach()` 热换模型后不重挂（诊断盲区）；`DataRecoveryBanner` 损坏态设备流程未测；首次 TTS 冷启动提示句可能多 ~5s；新面板未做对比度/大字号设备审计（`UiContrastTest` 仍 8 项未覆盖新页）。
- **安全/合规**：工具 API Key（和风/高德）存 `noBackupFilesDir/cloud_tools.json`（应用私有、不进备份、不回显、不进日志，但非 Keystore 加密，与鸿蒙同口径）；`zh_dict.json` 许可待确认（随仓库 `app/src/test/resources/zh_dict.json` 入 source.zip）；`assets/legal/*.md` 为 Android 适配版需法务复核；根 `NOTICE` 未落盘、版权人署名待定；Live2D "Expandable Application" 未确认/未申请；`cubism4.min.js` 来源/版本未确认；内置 HK416（Live2D）与本地语音模型随构建产物打包（非仓库内容），不在 Apache-2.0 内。
- **验收口径**：RC04 无 DS-07 阶段 B 式独立验收报告；DS-09-rc04 为只读复审（A−）；DS-07 式独立审计（`audit-rc04-0101`）日志已全绿、最终报告待 DS-07/Lead 发布：已见 verify-apk 21/21 PASS、APK 对比稳定条目 0 差异、RC04 探针全 PASS、独立 JUnitCore 矩阵全绿（六区各 527/0 + 逐类独立 JVM 0 失败）；官方 `-PlivettsTestTz` Gradle 六区矩阵 六区全部 527/0；从 archive 重建的 EOL 问题见上；结论以 Lead 最终发布为准。

## 与鸿蒙端的差异（诚实说明）

- 对齐基线为鸿蒙主仓 **Joint-03**（2027-01-01，219 文件）；鸿蒙 **Joint-04 / 05 / 06 为未合并候选**（CLOUD-01 多模型首页、PMX 手部/动作库/VMD 等；Joint-06 被 P1-01 阻断），**不计入「鸿蒙已交付能力」**，Android 本轮不对齐。
- 鸿蒙 V3.0.0 的 ArkTS 专项（HomeTopBar 原生布局、ArkWeb 后台/PMX/TTS 时间轴、`libllama_ohos.so`、系统通知 E1、B2/B3 宿主事件源与通知权限集成等）与 Android 实现不同，未逐文件搬移；Android 侧以等价能力与语义对齐为准。
- RC04 独立复审（DS-09-rc04）：15 行 **13 对齐 / 2 部分 / 0 缺失 = 14/15 ≈ 93%**，按 Joint-03 功能面约 **90%**（RC03：8/7/0 ≈ 77%，功能面约 70%）；部分 2 行为 #8 B3（触发 UX 差异 + 真机 zh 出声未验）与 #13 UI 与性能（新面板视觉/对比度/大字号/真机未验）。DS-09 §3 的 B-1..B-16：闭环/基本闭环 11 项（B-1、2、3、5、6、7、8、9、10、12、13），部分 3 项（B-4 真机、B-14 预取/后台释放、B-16 文档——DS-16 已补交付文档待 Lead 组装），不属主仓已交付/未做 2 项（B-11 Joint-05 未合并、B-15 CX-04 未做）。
- **不宣称「与鸿蒙完全对齐 / 完全等价」**；已知差异以 `PARITY_MATRIX.md` 与 `KNOWN_ISSUES.md` 为准。

## 校验与来源

| 项 | 值 |
|---|---|
| RC04 冻结 HEAD / tree | `dda7fe55b0434c19fb920b5bbbd441ecfe8fbcbe` / `2bf48d1a3636ea694f988addae9c94bcdc90921b` |
| RC04 `app-release.apk` | 241,531,460 B；SHA-256 `5a7dfe1b6a49782d27b3e05bac33bae7104a269752ca4f1b805abb47258859dc` |
| RC04 `app-debug.apk` | 247,417,354 B；SHA-256 `17a328e61f04c8823978d4d6d97a538e8bfd56881ae0fc14dfb0399b33e57603` |
| RC04 `source.zip` | 121,615,785 B；650 条目（541 文件 + 109 目录）；SHA-256 `e27ea44b72a08308204a6cc0d0f70b43d1af2bb33a2b307349c79c7f4100fc08` |
| RC04 `changes.patch` | 3,068,426 B；102 文件；SHA-256 `7E5521A4CFFD868D69137EDD19C1A8D58D7935FB1242DA7A28BB467593965F32`（13f53a3 基线；UTF-8 无 BOM，首 3 字节 `dif`） |
| RC03 冻结值（对照） | HEAD `7ce05847247149b21d86d0f623afc20e3f69b6ab` / tree `f1daff40aab0116e8f964dfff781c18ddd76b5cd`；release 240,653,745 B `1dd45523…9083`；source.zip 120,754,032 B（615 条目）`e60d885e…22d3`；changes.patch 658,085 B（54 文件）`6fdef4e4…67dd0` |
| 许可 | 根 `LICENSE` = Apache-2.0 官方原文（11,358 B，SHA-256 `CFC7749B96F63BD31C3C42B5C471BF756814053E847C10F3EB003417BC523D30`，取自 <https://www.apache.org/licenses/LICENSE-2.0.txt>）；第三方组件/数据源/角色素材/模型权重不在本许可内，见 `THIRD_PARTY_NOTICES.md` |
| 验证数据 | 35 类 527 项 0/0/0；六时区各 527/527；DS-09-rc04 只读复审 A−（14/15 ≈ 93%）；`audit-rc04-0101` 独立审计日志全绿、最终报告待 DS-07/Lead 发布（verify-apk 21/21 PASS、APK 对比稳定条目 0 差异、探针全 PASS、JUnitCore 矩阵全绿：顺序/反序/shuffle/隔离/六区各 527/0 + 逐类独立 JVM 0 失败；官方 Gradle 六区矩阵六区全部 527/0） |

> 构建可复现性口径：同一 commit 两次构建 APK 字节不同属预期（`BUILD_TIME`、VCS 信息、`baseline.prof`）；交付身份由 `SHA256SUMS` + 签名证书 + `SOURCE_COMMIT`/`SOURCE_TREE_HASH` + `source.zip`/`changes.patch` 对应冻结树共同锁定（N32）。`source.zip` 内 README/RELEASE_NOTES/THIRD_PARTY_NOTICES 为 DS-16 早先草稿版，最终文档以本文件、仓库根 README 与 RC04 `delivery/` 交付文档为准；`source.zip` 内 `pmx-life.js` 为 CRLF（18,898 B），APK 内为 18,535 B LF（见「源码包重建注意（EOL）」）。

## 真机验证（2027-01-01 晚，小米 24129PN74G / Android 17 / HyperOS 4.0.1）

- 同签名 `adb install -r` 覆盖安装 **Success**；`firstInstallTime` 保持 `2026-12-12 05:23:10`，`lastUpdateTime` 更新为 `2027-01-01 21:25:51`；原有 HK416、星野爱卡、本地 GGUF（2323 MB）与设置保留；冷启 TotalTime 118/139/130 ms，无 FATAL/VerifyError/UnsatisfiedLinkError。
- 隐私 v3 首次引导重新同意 → 本地模式；首页 Live2D READY 396/454ms、AI 标识常驻、主动关怀问候气泡与停止朗读；TTS 日志 `speak seg ... synth=1109ms samples=55808 audio=2.53s`，AudioTrack `played 55808 samples (2.531s) in 2557ms`（仅日志证明合成/播放链路，不代表听感验收）。
- **3D 修复真机确认**：导入 `pmx_clukay_v3`，切卡后 `pmx.html` READY 92ms，PMX 模型完整可见，无 JS ERROR；强杀重启保留 active card。
- 本地 GGUF 对话：`promptTokens=281`、warm snapshot 263/281、`first token 2894ms`、`n=20`、`total 5212ms`、rss 2657MB；最近 1 轮对话重启后仍在记忆页可见。
- 假云端配置 `RealTestA`（`https://api.example.test/v1` / `demo-a` / 假 Key）保存启用，强杀重启后设置页显示“本机加密保存 · 重启自动启用”、对话页显示“云端配置 RealTestA · api.example.test · 已加密保存”；随后“切回本地并清除配置”恢复本地模式与 0 条配置。
- 测试 PMX 卡及导入文件已删除，active card 恢复 builtin HK416；动画流畅度恢复“无上限”、语音识别恢复“仅离线”、Gboard 恢复“拼音”；星野爱卡保留。
- **仍未验**：听感/真实麦克风/连续语音打断续听、zh 卡真实 `.ms` 中文出声、真实云端 function calling/外部 API、通知/重复提醒触发、120FPS 实际帧率/耗电、折叠/大字号/横屏/浅色、glTF/Spine 真机渲染、PMX 生命感长时性能、人设/清空点击流等。详见 `docs/REAL_DEVICE_RC04.md`。
