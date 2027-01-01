# liveTTS-Android

> 一个跑在手机上的角色伴侣：Live2D / PMX / glTF / Spine 立绘、端侧语言模型（GGUF）、ONNX 与角色卡内语音、可选云端多模型对话（v3）。
> 属于 [liveTTS](https://github.com/CI404/liveTTS) 项目的一部分，是**与鸿蒙端 V3.0.0（3000000）对齐的 Android 端**。

**当前版本：`3.0.0`（versionCode `9`）** · 包名 `com.livetts.android` · Android 8.0+（minSdk 26）· `arm64-v8a` + `x86_64` · 签名证书与旧版相同（可覆盖升级）。

> **文档状态（2027-01-01，RC04 对齐进行中）**：本 README 已从 v2.2.0 旧文更新为 V3 / RC04 目标状态。文中标注「进行中 / 待集成 / 待最终确认」的条目**不代表已完成或已验收**；RC04 最终测试数字、APK 大小与 SHA-256 由 Lead 在最终冻结后补记（见 `docs/release/RELEASE_NOTES_v3.0.0.md`）。
> **本仓库不含任何角色资产、模型权重、语音模型与 Live2D Cubism Core**（详见[你需要自己准备](#你需要自己准备)与[许可](#许可)），clone 后需要自备资产才能构建出可用的 APK。

---

## 简介

liveTTS-Android 把「端侧 AI 角色伴侣」搬到 Android：**对话、语音、立绘全部在本机完成**，不联网也能用。默认本地模式；只有你在应用里**显式配置并同意**后才会使用云端能力（云端多模型对话、联网工具），随时可以切回本地。

- **本地优先**：默认本地 GGUF 推理 + 本机语音合成 + WebView 渲染立绘；无遥测、无统计、无广告 SDK。
- **对齐口径**：以鸿蒙主仓 **Joint-03**（2027-01-01，219 文件）为对齐基线；鸿蒙 Joint-04/05/06 为**未合并候选**（Joint-06 被 P1-01 阻断），不计入「鸿蒙已交付能力」，仅在差异中提及。
- **如实表述**：RC03 独立核实（DS-09，2027-01-01）15 行对照中 **8 行对齐 / 7 行部分对齐 / 0 行缺失**（按行 ≈77%），按功能面估算整体覆盖约 **70%**；RC04 正在补 P1/P2 缺口，**实际对齐度待各线验收后重新评估，本稿不预填数字**。请勿把本 README 理解为「与鸿蒙完全对齐」的承诺。

## 当前版本与主线

| 项 | 值 |
|---|---|
| 应用版本 | `versionName 3.0.0` / `versionCode 9`（与已发布 3.0.0 相同，未改版本号） |
| 包名 / 形态 | `com.livetts.android`（Android V3，与鸿蒙 V3.0.0 / 3000000 对齐的 Android 端） |
| SDK / ABI | minSdk 26（Android 8.0+）/ targetSdk 36 / compileSdk 36；`arm64-v8a` + `x86_64` |
| 正式签名证书 SHA-256 | `93472e06a46509b6762ff995ecdd008d3a81585859e26f54b1ee9b39fe436635`（与 v1.0.1 / v2.0.0 / v2.1.0 / v2.2.0 / v2.3.0 / 3.0.0 相同） |
| 当前源码基线 | RC03 冻结提交 `7ce05847247149b21d86d0f623afc20e3f69b6ab`，tree `f1daff40aab0116e8f964dfff781c18ddd76b5cd`（RC04 在其上并行开发，冻结提交待 Lead 最终确认） |
| 自动化测试（RC03） | 22 个测试类 **298 项 / 0 失败 / 0 错误 / 0 跳过**；六时区（UTC / Asia/Shanghai / America/Los_Angeles / Asia/Tokyo / Europe/London / Pacific/Auckland）各 **298/298** |
| 独立验收（RC03） | DS-07 阶段 B 判定 **PASS**（仅 JVM / 静态 / 脚本部分；设备侧与真机不在其结论内） |
| 设备验证（RC03） | 仅模拟器 AVD livetts_test（Android 13 / x86_64 / SwiftShader）release APK 实测；**真机未验：设备被取走用于其他项目** |
| 发布状态 | 未发布 / 未上传；RC04 对齐进行中，冻结后按 Lead 最终数据更新发布说明 |

### RC04 对齐进展（2027-01-01 进行中，以各 DS 报告与 Lead 最终冻结为准）

| 线 | 范围 | 状态 |
|---|---|---|
| DS-10 | 3D bug 修复（范围与结论以 DS-10 报告为准） | 进行中 / 待集成 |
| DS-11 | 中文语音合成（zh G2P + zh VITS / 卡内 zh 语音） | 进行中 / 待集成 |
| DS-12 | 云端联网工具（weather / time / wiki / fx / calc / unit + 隐私同意 + 设置页） | 进行中 / 待集成 |
| DS-13 | 首次引导 + 隐私同意 + 法律页（隐私政策 / 用户协议） | 进行中 / 待集成 |
| DS-14 | B1 LLM 记忆提取、最近对话只读/清空、人设编辑、今日简报完整内容 | 进行中 / 待集成 |
| DS-15 | 主动关怀事件系统 + 设置页、提醒重复类型（每天/每周/工作日/周末/每月） | 进行中 / 待集成 |
| DS-16 | 发布文档与许可对齐（根 `LICENSE`、本 README、`RELEASE_NOTES_v3.0.0.md`、`THIRD_PARTY_NOTICES.md`、`PARITY_MATRIX` 更新稿） | 本稿完成；待最终数据补记 |

> 上表是 **RC04 目标状态**，不是已验收结果。RC04 冻结前，以下「功能」与「已知限制」以 **RC03 现状**为准；RC04 各线验收结论、测试数字与模拟器/真机证据以对应 DS 报告及 Lead 冻结的交付文档为准。

## 功能

### 外观渲染（多引擎）

- **Live2D**：内置 WebView 引擎（`app/src/main/assets/live2d/index.html` + `probe.js`，pixi.js + Cubism 4 适配层）；Cubism Core 为专有软件，**不随仓库源码分发**，构建期从 `-PlivettsSourceRoot` 同步。
- **PMX**：`app/src/main/assets/character/pmx.html`（同一份 `engine.bundle.js`）。
- **glTF / GLB / Spine JSON**：`scene.html` + `scene.js` + `engine.bundle.js`（与鸿蒙自研引擎同源）。
- 角色卡 v1 / v2 / v3：卡内 Live2D、人格、台词库、语音；外观也可在角色库中另选 ZIP 或卡内模型；切卡会停止旧语音/表情/在途生成（RC03）。
- 引擎页面为仓库自有代码；角色模型、贴图、Cubism Core 等第三方资产需自备（见[你需要自己准备](#你需要自己准备)）。

### 语音

- **卡内语音 `.ms`**：MindSpore Lite 2.6.0（仅 `arm64-v8a`；加载或推理失败自动回退内置 ONNX 语音；`x86_64` 无 MindSpore 原生库，直接回退内置 ONNX）。
- **内置 ONNX 语音**：VITS 两段式（`text2dur` → `mel2wav`，ONNX Runtime 1.32.0，22.05 kHz），由 `assets/vits/` 资产提供（构建期同步）。
- **按语种与声线能力选路（RC03）**：`VoiceCapability` / `speechTextForVoice`；读不出的中文不送合成链（气泡照常显示）；切卡 `onCardChanged` / `AudioOut.cancel()` / `Voice.stopAll()` 代际丢弃；`stop()` 真打断。
- **中文语音（RC04 / DS-11，进行中）**：zh G2P 词典 + zh VITS / 卡内 zh 语音；RC03 现状为仅日语 G2P，zh 卡读日语台词（见[已知限制](#已知限制与未验项)）。
- 语音输入：使用系统语音识别服务（由系统 / 所选识别引擎处理；端侧语言不可用时会弹在线识别同意框，同意后才可能使用在线识别）；应用自身不保存麦克风音频。

### 本地语言模型（GGUF）

- llama.cpp JNI（预编译 `libllama_jni.so` 位于 `app/src/main/jniLibs/{arm64-v8a,x86_64}`；重编见 `scripts/build-llama.ps1`）。
- 用户自备 `.gguf`：设置 → 本地模型导入 / 扫描，或放到 `Android/data/com.livetts.android/files/models/` 等目录；模型文件不进 assets、不进仓库。
- RC03：`LlmSession` 每轮局部结果槽、`VmHWM` 峰值与 `mem load/gen/free/switch` 遥测日志。
- 本地 GGUF 性能优化（鸿蒙 CX-04：分块预填 / 缓存 / 后台降频）**未列入 RC04 派工范围**（待 Lead 确认），见差异表。

### 云端对话（多模型配置 v3）

- OpenAI 兼容 `/chat/completions`（HTTPS，SSE / JSON）；**默认关闭**，需用户显式配置并同意后才启用，可随时切回本地。
- **多模型 Profile v3**（RC03）：新增 / 编辑 / 删除 / 命名 / 切换 / 连接测试（错误分类矩阵）/ 仅本次 / 清除；`name` + 稳定 `id` + `activeId`；兼容 v2 / v1 无损迁移。
- **密钥安全**：Android Keystore AES-GCM（别名 `livetts.cloud.v1`）加密后存 `noBackupFilesDir`，不进系统备份 / 应用导出 / 日志；界面不回显；**跨接口不复用旧密钥**（改接口地址必须重填 Key）；`allowBackup="false"`。
- **请求隔离**：每次 `generate` 捕获会话 + 递增 generation；切换/停止/删除当前配置会中断旧请求，旧回调不串入新会话。
- **入口**：对话页「当前模型」+ 快速切换面板、陪伴面板；**首页 / 角色页入口未做**（见差异表）。
- **云端联网工具（RC04 / DS-12，进行中）**：天气 / 时间 / 百科 / 汇率 / 算式 / 单位换算 + 隐私同意 + 设置页；RC03 现状为无 tool calling，天气仅占位（`IntentRouter.kt`）。

### 陪伴能力（B2 / B3）

- **B2 情绪跟随**：从台词文本做关键词映射（与鸿蒙同口径，不是模型情绪分类）；**默认关闭**；RC03 起整轮 `finishTurn` 统一 `onAudioEnd` 同步，多段不提前回 neutral，final 晚于全部音频不闪表情。
- **B3 任务跟进**：
  - 显式授权（「请角色跟进」/「撤销跟进」）；授权存应用私有 `followup_authorizations.json`（v2，`grantId` 每次授权唯一，v1 确定性迁移）。
  - 旧回调不能消耗新授权；进程级预占 `in_flight`；`sayProactive` **真正上屏/朗读后才消耗**（`onAborted` / `proactiveVisible()` 复核）；导入/回退（`onBookReplaced`）不继承授权；内置角色使用稳定 `.builtin` card key；敏感待办禁止授权。
  - 前台 60s `FollowUpCoordinator.check()`；静默时段 22:00–07:00、冷却 30min、每日上限 2 次。
  - RC03 限制：zh 语音未移植前，B3 用内置 HK416 日语声线读 `jaLine`（气泡中文；标题中文汉字被日语 G2P 跳过，只念假名部分）；RC04 DS-11 目标为中文链路（进行中）。
- **主动问候**：RC03 为 3 时段问候（每日去重）+ 固定 22:00–07:00 静默；RC04 DS-15 目标为事件系统 + 设置页（进行中）。
- **长期记忆 / 日记**：按角色本地长期记忆（敏感信息全过程过滤、锁定/编辑/删除）；日记（清空当前/全部二次确认）；RC04 DS-14 目标：B1 LLM 记忆提取、最近对话只读/清空、人设编辑、今日简报完整内容（进行中）。

### 高帧率档位（Android 独有）

- 设置 → 角色形象 → 动画流畅度：**30 / 45 / 60 / 90 / 120 / 无上限**（无上限 = 屏幕刷新率）。
- 生成期降 20fps；首句开播恢复设置档位；一句播完仍在 decode 回 20fps；整轮结束回设置档位；后台/切页暂停；WebView 暂停双保险。
- RC03：Live2D（PIXI `Ticker.maxFPS`）、PMX（`pmx.html` rAF）、glTF/Spine（`scene.js` rAF）三条链路通过可复跑 Node 测试（假时钟）；`fpsNow` 遥测；`pmx.html` 未传 fps 默认 30、相位累加、fps 钳 1..240；`LlmSession` 每轮局部结果槽。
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

- AlarmManager 精确提醒（`USE_EXACT_ALARM`）+ 通知渠道（`POST_NOTIFICATIONS`）；自然语言时间解析（溢出保护、拒绝越界时间戳与非法日历日期）；一次性提醒（slots + pending）。
- RC04 DS-15 目标：自然语言提醒重复类型（每天 / 每周 / 工作日 / 周末 / 每月，进行中）。
- 系统通知 E1 在真机未验（RC03 仅模拟器）。

### 其他

- 角色卡 v1 / v2 / v3 导入、本地模型导入（`LocalImports`，1 MiB 缓冲复制、检查档头）、角色库 / 库面板（`LibraryPanels.kt`）。
- 设置：角色形象（动画流畅度、外观）、陪伴（记忆、情绪跟随、主动问候、任务跟进授权）、对话服务（云端多配置）等。

## 下载与安装

- GitHub Release（latest）：<https://github.com/CI404/liveTTS-android/releases/latest>
- 预编译 APK 随 GitHub Release 资产发布（源码仓库不含 APK）；下载后请核对 Release 的 `SHA256SUMS.txt`。

| 项 | 值 |
|---|---|
| 包名 | `com.livetts.android` |
| 版本 | versionName `3.0.0` · versionCode `9`（与已发布 3.0.0 相同） |
| 签名证书 SHA-256 | `93472e06a46509b6762ff995ecdd008d3a81585859e26f54b1ee9b39fe436635` |
| 系统 / 架构 | Android 8.0+（minSdk 26）；`arm64-v8a` + `x86_64`（32 位-only 设备无法安装） |
| RC04 发布包 | **待 Lead 最终冻结后补记**（文件名 / 大小 / SHA-256 写入 Release 资产与 `docs/release/RELEASE_NOTES_v3.0.0.md`） |

- **同签名可覆盖升级**：与已发布 3.0.0 同签名、同 versionCode 9、同包名/ABI/minSdk → 可直接覆盖安装并保留应用数据（RC03 模拟器 release 已验：`install -r` 保留 2 条云配置 + 1 条任务；**真机未验**）。
- **不同签名必须卸载**：例如装过 debug 测试包（debug 证书 `17a803fd…fd0e`，与正式证书不同）或其它签名的包，系统会报「签名不一致 / 应用未安装」→ 需先卸载旧包再装正式包；**卸载会清应用私有数据**，请先备份角色卡/模型/记忆。
- RC03 交付候选（对照，**不是** RC04 发布包）：`app-release.apk` 240,653,745 B，SHA-256 `1dd455239cbee2588db13943315522d7144dc1fe3812b9b66e49d28dd0ad9083`。

## 你需要自己准备

> 这不是可选优化：**缺了这些，clone 下来会白屏或没声音**。原因见[许可](#许可)与 `docs/release/OPENSOURCE_COMPLIANCE.md`。

- **角色卡 `.lcard`**（v1/v2 可带卡内 Live2D；v3 是人格/台词/语音；外观可在角色库中另选 ZIP 或卡内模型）。
- **本地模型 `.gguf`**（设置 → 本地模型导入，或放到 `Android/data/com.livetts.android/files/models/` 等目录）。
- **Live2D / 语音 / 引擎资产**：本仓库**不含**模型权重、角色素材与 Cubism Core；构建时从 `-PlivettsSourceRoot` 指向的鸿蒙工程（只读）或 `assets-link/` 的快照同步：
  - `web/`（含 `model_data.js` 与 `lib/` 下的 Cubism Core 等第三方前端库）
  - `vits/`（`onnx/v2/` 两个 ONNX + meta + `tts/` 词典）
  - RC04 zh 语音新增资产（如 `g2p/zh_dict.json` 等）以 DS-11 报告与构建脚本为准（进行中）。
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
- 资产说明：`app/build.gradle.kts` 的 `stageAssets` 从 `-PlivettsSourceRoot`（或 `LIVETTS_SRC` / `assets-link/` 快照）把 `web/`、`vits/onnx/v2/*.onnx`、`vits/tts/*` 等暂存到 `build/stagedAssets` 再打进 APK；仓库跟踪的只有自有引擎/页面（`assets/character/{engine.bundle.js,pmx.html,scene.html,scene.js}`、`assets/live2d/{index.html,probe.js}`）。缺资产时任务失败并给出 `livetts: external character assets not found ...` 提示，**不要跳过检查**。
- 测试：`./gradlew testDebugUnitTest`（RC03：22 类 298 项）；六时区用 `-PlivettsTestTz=<Zone>`（`UTC` / `Asia/Shanghai` / `America/Los_Angeles` / `Asia/Tokyo` / `Europe/London` / `Pacific/Auckland`；Windows 下只设 `TZ` 环境变量对 JVM 无效）。
- 构建来源追溯：`BuildConfig.SOURCE_COMMIT` / `SOURCE_TREE_HASH`；RC03 冻结值 `7ce0584…` / `f1daff40…`（RC04 冻结后更新）。

## 已知限制与未验项

> **口径**：未验项不得写成通过。RC03 设备证据仅模拟器 AVD livetts_test（Android 13 / x86_64 / SwiftShader，release APK）；**真机未验：设备被取走用于其他项目**。

### 真机未验（RC03 全部未操作）

- 同签名覆盖安装 RC02→RC03 与真机冷启动；真实 TTS 出声/听感、连续语音、打断延迟、回声、蓝牙/耳机路由、弱网/断网降级、来电焦点；
- 120FPS / 六档真实 GPU 帧率、生成降帧/朗读恢复的真机 `render mode` / `LIPTRACE.fpsNow` 时间线；
- Keystore 真机强杀/重启恢复、真实云端服务 HTTPS 请求与真实超时/DNS/TLS 文案；
- 内存峰值（PSS / VmHWM）、线程竞争、耗电/温升、release D8 VerifyError 真机冒烟；
- 系统通知 E1、系统浅色模式 / 大字号 / 横屏 / 折叠真机布局、Live2D / PMX 真实 GPU 渲染与 audio-end 时序；
- B2 表情视觉（模拟器无本地 GGUF 且云端为假配置，未生成回复）、真实卡片切卡。

### 模拟器已验（RC03，AVD livetts_test / release APK）

- 全新安装（先卸 debug）`install Success`；同包覆盖安装成功；旧候选 release 上 `install -r` 保留 2 条云配置 + 1 条任务；冷启 `am start -W` TotalTime **391ms**（覆盖安装后 405ms）；logcat 无 `FATAL EXCEPTION` / `VerifyError` / `UnsatisfiedLinkError`；
- Live2D `READY` **1768ms**、`MOUTH-DRIVER-OK`；TTS filler 合成正常；设置页动画流畅度 6 档选中态正常；
- 多模型 TestModelA/B 保存并启用 → 列表两条 → 切换 → `am force-stop` 重启恢复当前模型 → 快速切换 → 连接测试假域名提示「域名解析失败，请检查接口地址与网络」；
- 陪伴空间 6 页签一行；计划「Buy milk」→ 预览 → 确认；B3「请角色跟进」授权 1 条 → 模拟器时间调 10:00 后 `LivettsTts: synth: ids=45 T=45 Y=189 samples=48384` → `speak seg` → 授权 0 条（真正展示/朗读后才消耗）；
- DS-04 46 张 + Lead release 实拍 27 张截图（详见交付文档 `DEVICE_TEST_REPORT.md`）。

### 模拟器未验 / 不适用（RC03）

- 真实 GPU 帧率、耗电/温升、真实音频路由/听感；真实云端服务（仅假域名配置）；真实 Keystore 行为（`am force-stop` 恢复不等同真机 Keystore）；本地 GGUF 生成 / B2 表情视觉（模拟器无本地 GGUF）；长角色名、折叠屏、`CompanionPanel` 云端配置展开态、`DataRecoveryBanner` 损坏态、专注跨重启/到点结算、相册增删、记忆编辑/锁定/删除、小组件。

### RC04 进行中（冻结前仍按 RC03 限制；以 DS-10..DS-15 报告为准）

- **zh 语音合成未移植**（DS-11 进行中）：RC03 Android 只支持日语 G2P（`accent_dict` / `kana_phoneme` + HK416 日语 ONNX）；zh 卡读日语台词，B3 用内置 HK416 日语声线，任务标题含中文汉字时被日语 G2P 跳过（只念假名部分）。
- **云端联网工具未移植**（DS-12 进行中）：无 `tools/tool_calls`；天气能力已移除只回占位；无汇率/单位/百科/云工具设置页。
- **首次引导 + 隐私同意 + 法律页缺失**（DS-13 进行中）：无 Onboarding、无隐私政策/用户协议页（仅 ASR 在线同意框）；RC04 目标为加入引导/隐私/法律页。
- **B1 / 最近对话 / 人设编辑 / 今日简报**（DS-14 进行中）：无 B1 LLM 记忆提取与隐藏语料；无「最近对话」只读/清空（仅清空日记）；无人设编辑 UI；今日简报仅今日提醒 + 昨日日记首条（无生日/纪念日等 occasions）。
- **主动关怀 / 提醒重复**（DS-15 进行中）：主动问候仅 3 时段 + 固定静音（无事件池/配置页）；提醒仅一次性（无每天/每周/工作日/周末/每月）。
- **3D bug 修复**（DS-10 进行中）：范围与结论以 DS-10 报告为准。

### RC03 已知差异 / 未完成（P2/P3；详见交付文档 `KNOWN_ISSUES.md` 与 `PARITY_MATRIX.md`）

- **未列入 RC04 派工范围（待 Lead 确认）**：
  - PMX 生命感（呼吸/视线/眨眼，鸿蒙 `web/pmx-life.js`）未移植；Joint-06 手部 / 约束 / 动作库 / VMD（未合并候选）未对齐；
  - 多模型首页 / 角色页入口（CLOUD-01，鸿蒙 Joint-04/05 未合并候选）未做（仅对话页 + 陪伴面板）；
  - 连续语音细节：有连续对话 rearm，但 `stop()` 后不自动续听；无预取/后台释放；真机未验；
  - 本地 GGUF 性能优化（CX-04：分块预填/缓存/后台 200ms 降频）未移植；
  - 设置页项（ModeSettings / CloudToolsSettings / ProactiveSettings / Legal / Onboarding）部分随 DS-12/13/15 进行中。
- **RC03 残留**：`showBubble` 固定 4200ms（长句气泡先于声音消失，N23）；`Plans.kt` 夹取历史时间戳显示 1970-01-01（N3）；日记损坏行不提示（N4）；剪贴板大原文（N5）；`Voice.awaitIdle` 墙钟语义（N7）；`in_flight` 进程级单槽（N8/N33）；T1 语音线程 AUDIO 优先级 A/B 未定（N16）；W1 `removeJavascriptInterface("vitsHost")` / `web.onPause()` 未改（N17）；`CompanionPanel` 两处遗留（Row 溢出、清除配置弹窗 M3 默认主题，N27）；Compose composition 同步读盘（N19）；模型加载 repack 双份峰值 / 四引擎切换 PSS 回收时序未测（N20）；`probe.js attach()` 热换模型后不重挂（诊断盲区）；`Live2DTestActivity` 等 debug 入口保留。
- **鸿蒙未合并候选不计入已交付**：Joint-04/05（CLOUD-01 多模型首页、PMX 手部等）、Joint-06（动作库/VMD/手部，被 P1-01 阻断）；Android 本轮不对齐。

## 隐私说明

> 当前没有独立隐私页（RC04 DS-13 正在加入引导 / 隐私同意 / 法律页）；在隐私页落地前，以本节 + `docs/network/NETWORK_POLICY.md` + `docs/release/THIRD_PARTY_NOTICES.md` 为准。

- **本地优先**：对话、语音合成、立绘、提醒、空间/记忆/日记等核心功能在本机完成；默认本地模式，不发起网络请求。
- **云端仅用户显式配置/同意**：
  - 云端对话默认关闭；只有你在设置里填写 OpenAI 兼容的 **HTTPS** 端点 / 模型 / API Key 并同意后才把对话内容/提示词发送到**你配置的第三方端点**（由该第三方按其隐私政策处理）；可随时切回本地、清除配置或关闭。
  - 云端联网工具（RC04 DS-12 进行中）默认关闭，需显式开启并同意对应隐私说明；时间/算式/单位换算在本机完成；天气/百科/汇率等会访问对应数据源。
  - 语音输入使用系统语音识别服务；端侧语言不可用时会弹在线识别同意框（同意后才可能使用在线识别）。
  - 测试连接会访问你填写的端点（仅在主动点击时）。
- **密钥加密**：API Key 仅存于 `noBackupFilesDir`（`cloud-profile-v1`），经 Android Keystore AES-GCM 加密（别名 `livetts.cloud.v1`，12 字节 IV + 密文 + 16 字节认证标签，原子写）；不进系统备份（`allowBackup="false"`）、不进普通导出、不进日志；界面不回显；更换接口地址必须重填 Key，不复用旧接口密钥。
- **本地数据**：对话历史、长期记忆、日记、角色状态、提醒、空间数据、云配置密文均在应用私有目录（`files/` / `noBackupFilesDir`）；卸载即删除；可在应用内清空/删除（日记清空当前/全部二次确认；RC04 将加入最近对话清空）。
- **不收集遥测**：不集成统计/广告/推送 SDK；不收集设备标识、通讯录、短信、位置；不做崩溃上报；`diag.log` 仅用于本机排查（不含 token；不自动上传）。
- **权限**（以 `AndroidManifest.xml` 为准）：`INTERNET` / `ACCESS_NETWORK_STATE`（仅可选云端/联网功能）、`RECORD_AUDIO`（语音输入）、`POST_NOTIFICATIONS`（提醒，Android 13+）、`USE_EXACT_ALARM`（精确提醒）、`RECEIVE_BOOT_COMPLETED`（重启恢复提醒）、`USE_FULL_SCREEN_INTENT` / `VIBRATE` / `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`（提醒与后台可靠投递）。
- **第三方**：应用使用的第三方组件/服务（pixi.js、pixi-live2d-display、Live2D Cubism Core、llama.cpp、ONNX Runtime、MindSpore Lite、AndroidX/Compose/Material3、Kotlin、Miuix 等）各自按其许可与条款；详见 `docs/release/THIRD_PARTY_NOTICES.md`。

## 许可

- **本项目代码与文档**采用 **Apache License 2.0**：仓库根 [`LICENSE`](LICENSE) 为官方原文（取自 <https://www.apache.org/licenses/LICENSE-2.0.txt>，11,358 字节，LF，SHA-256 `CFC7749B96F63BD31C3C42B5C471BF756814053E847C10F3EB003417BC523D30`，未改写正文）。
- **第三方组件不在本项目的 Apache-2.0 许可内**：它们归各自权利人，受各自条款约束，详见 [`docs/release/THIRD_PARTY_NOTICES.md`](docs/release/THIRD_PARTY_NOTICES.md)。包括但不限于：
  - **Live2D Cubism SDK / Cubism Core**：专有软件（**非开源**），受 [Live2D Proprietary Software License Agreement](https://www.live2d.com/eula/live2d-proprietary-software-license-agreement_en.html) 约束；以 Redistributable Code 形式原样随应用分发；**不随本仓库源码分发**。
  - **MindSpore Lite 2.6.0**（卡内 `.ms` 语音，Apache-2.0，华为/OpenHarmony 社区）、**ONNX Runtime 1.32.0**（MIT，Microsoft）、**llama.cpp**（MIT，The ggml authors）、**pixi.js**（MIT）、**pixi-live2d-display**（MIT）、**AndroidX / Jetpack Compose / Material 3**（Apache-2.0）、**Kotlin / kotlinx.coroutines**（Apache-2.0）、**Miuix 0.8.8**（Apache-2.0）等——均为第三方组件，其许可不因随本项目分发而变为 Apache-2.0。
  - **角色素材**（角色模型/贴图/语音/角色卡/立绘）与 **模型权重**（GGUF / ONNX / `.ms`）以及 **G2P 词典**：各自权利人所有，**本仓库不包含**，本项目许可不覆盖。
- **不提供任何担保**：见 `LICENSE` 第 7、8 条（按「AS IS」提供，不附带明示或默示担保）。
- 商标与角色名称归各自权利人所有；本项目与 Live2D Inc.、Qwen / 阿里巴巴、miHoYo、散爆网络等均无关联，未获其背书或认证。

## 文档 / 交接

- RC04 对齐与交接：[docs/HANDOFF.md](docs/HANDOFF.md)（含「RC04 对齐进行中」一节）；[docs/ANDROID_HANDOFF_2026-12-26.md](docs/ANDROID_HANDOFF_2026-12-26.md)、[docs/ANDROID_HANDOFF_2026-12-25.md](docs/ANDROID_HANDOFF_2026-12-25.md)（历史交接）
- 发布说明：[docs/release/RELEASE_NOTES_v3.0.0.md](docs/release/RELEASE_NOTES_v3.0.0.md)；历史版本：[v2.3.0](docs/release/RELEASE_NOTES_v2.3.0.md)、[v2.2.1](docs/release/RELEASE_NOTES_v2.2.1.md)、[v2.2.0](docs/release/RELEASE_NOTES_v2.2.0.md)
- 许可与合规：[LICENSE](LICENSE)、[docs/release/THIRD_PARTY_NOTICES.md](docs/release/THIRD_PARTY_NOTICES.md)、[docs/release/LICENSE_DRAFT.md](docs/release/LICENSE_DRAFT.md)、[docs/release/OPENSOURCE_COMPLIANCE.md](docs/release/OPENSOURCE_COMPLIANCE.md)、[docs/release/REPO_CONTENTS.md](docs/release/REPO_CONTENTS.md)
- 资产获取：[docs/release/ASSET_FETCH.md](docs/release/ASSET_FETCH.md)、[docs/ASSET_MAP.md](docs/ASSET_MAP.md)
- 网络行为：[docs/network/NETWORK_POLICY.md](docs/network/NETWORK_POLICY.md)
- 其它：`docs/` 下 ARCH、REPORT、HANDOFF、assets、live2d、tts、reminder、release 等；`docs/release/README_DRAFT.md` 为 2026-12-11 的早期草稿（已被本 README 取代，保留作历史参考）。
- 随 Release 发布的交付文档（RC03 定稿，RC04 冻结后更新）：`HANDOFF_TO_GPT`、`TEST_REPORT`、`KNOWN_ISSUES`、`PARITY_MATRIX`、`DEVICE_TEST_REPORT`、`SECURITY_REVIEW`、`PERFORMANCE_REPORT`、`TIMEZONE_REPORT`（位于交付目录，不随源码仓库分发；RC04 的 `PARITY_MATRIX` 更新稿由 Lead 汇总）。
- 旧版对齐 tag：`v2.0.0`（对齐鸿蒙 2.0.1 资产/合规/记忆/云等）、`v2.1.0`（对齐版 + GPT 非 UI 能力）。

## 安装常见问题

- **之前装过调试版 / 测试包（签名不同）→ 无法覆盖安装**：GitHub 正式包使用的签名证书 SHA-256 为
  `93472e06a46509b6762ff995ecdd008d3a81585859e26f54b1ee9b39fe436635`（v1.0.1 / v2.0.0 / v2.1.0 / v2.2.0 / v2.3.0 / 3.0.0 相同）。
  若手机上装过 debug 测试包（debug 证书 `17a803fd…fd0e`）或其它签名的包，系统会报「签名不一致 / 应用未安装」：
  需先卸载旧包再装正式包（卸载会清应用私有数据，请先备份角色卡/模型/记忆）。
- **从已发布 3.0.0 升级**：同签名、同 versionCode 9、同包名/ABI/minSdk → 可直接覆盖安装并保留数据（RC03 模拟器已验；真机未验）。
- **设备架构**：APK 只含 `arm64-v8a` 与 `x86_64` 原生库，32 位-only 设备无法安装。
- **下载完整性**：APK 约 230 MB（RC03 交付包 240,653,745 B）；下载后核对 Release 里的 `SHA256SUMS.txt`。下载中断会「解析软件包时出现问题」。
- **允许安装未知来源**：用系统浏览器下载后，在「安装未知应用」里允许浏览器/文件管理器安装。
- **「解析软件包时出现问题。(33) packageInfo is null」**（安装包扫描后报错）：这是系统安装器**解析 APK 失败**，不是应用崩溃。
  - 先核对下载文件大小与 SHA-256：以 Release 附带的 `SHA256SUMS.txt` 为准；若大小不对 → 下载不完整，换稳定网络 / 用电脑下载后传到手机，再核对 `SHA256SUMS.txt`；
  - 系统版本需 **Android 8.0+（minSdk 26）**；Android 7 及以下会出现同样解析错误（无法安装）；
  - 若文件完整且 Android 8.0+：把手机型号 / Android 版本 / 之前装的版本（含是否装过 debug/测试包）/ 具体报错文字反馈到 GitHub Issues，可另出 arm64 单架构小包再试。
