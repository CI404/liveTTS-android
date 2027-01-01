# liveTTS Android 3.0 更新（RC03/RC04）

> 发布说明（2027-01-01 草稿；**RC04 对齐进行中**）。RC03 部分为已冻结事实（冻结提交 `7ce05847247149b21d86d0f623afc20e3f69b6ab`）；RC04 部分为**进行中 / 待最终确认**，最终测试数字、APK 大小与 SHA-256 由 Lead 在最终冻结后补记。标注「进行中 / 待集成 / 待确认」的条目不构成已验收承诺。
>
> 包名 `com.livetts.android` · versionName `3.0.0` · versionCode `9`（未改版本号）· 签名证书与旧版相同（可覆盖升级）· Android 8.0+（minSdk 26）· `arm64-v8a` + `x86_64` · 与鸿蒙端 V3.0.0（3000000）对齐的 Android 端（对齐进展与已知差异见下）。

## 下载

| 文件 | 大小 | SHA-256 |
|---|---:|---|
| RC04 发布包（文件名以 Release 资产为准） | **待 Lead 最终冻结后补记** | **待补记** |
| RC03 交付候选 `app-release.apk`（对照，**不是** RC04 发布包） | 240,653,745 B | `1dd455239cbee2588db13943315522d7144dc1fe3812b9b66e49d28dd0ad9083` |

- GitHub Release: <https://github.com/CI404/liveTTS-android/releases/tag/v3.0.0>
- 正式签名证书 SHA-256：`93472e06a46509b6762ff995ecdd008d3a81585859e26f54b1ee9b39fe436635`（与 v1.0.1 / v2.0.0 / v2.1.0 / v2.2.0 / v2.3.0 / 3.0.0 相同）
- 下载后请核对 Release 里的 `SHA256SUMS.txt`；RC04 的 `SHA256SUMS.txt` 与 `source.zip` / `source.sha256` / `changes.patch` 由 Lead 冻结后发布。

## 摘要

- **RC03**（2027-01-01，冻结 `7ce0584`，独立验收 PASS（仅 JVM/静态/脚本部分），模拟器 release 实测，**真机未验**）：B2 情绪跟随同步、B3 任务跟进授权生命周期、云端多模型 Profile v3、跨时区与历史数据修复、空间数据损坏隔离/恢复、UI 对比度与布局、语音切卡/打断、帧率链路修复；**22 类 298 项测试 / 六时区各 298/298**。
- **RC04**（进行中，待冻结）：按 DS-09 对齐审计补 P1/P2 缺口 —— 中文语音合成（zh G2P + zh VITS）、云端联网工具、首次引导 + 隐私同意 + 法律页、B1 LLM 记忆提取、最近对话只读/清空、人设编辑、今日简报完整内容、主动关怀事件系统 + 设置页、提醒重复类型、3D bug 修复、发布文档与许可对齐。**最终结果以 DS-10..DS-16 报告与 Lead 冻结数据为准。**

## RC03 已验收内容（冻结 `7ce0584` / tree `f1daff40`）

### 语音与陪伴（B2 / B3）

- **B2 对话情绪跟随**：修复「每段 `onAudioEnd` 提前结束 → 整轮无表情/中途回 neutral」：整轮 `finishTurn` 统一 `onAudioEnd`，`onDone` 仅在不再有新朗读且音频播完时收尾；多段不提前回 neutral；final 晚于全部音频不闪表情。规则仍为文本关键词映射（与鸿蒙同口径，非模型分类）；默认关闭。
- **B3 角色主动跟进**：
  - 授权生命周期重做：每次授权唯一 `grantId`、进程级预占 `in_flight`、`markShown(grantId, taskId, cardId, now)`、`releasePending`、旧 `markShown(taskId, now)` 恒 false；旧授权回调不再消耗新授权；导入/回退（`onBookReplaced`）不继承授权；`FollowUpCodec` v2 兼容 v1 确定性迁移。
  - `sayProactive` 改为**真正上屏/朗读后才消耗**（返回是否真正上屏、`onAborted`、`proactiveVisible()` 复核）；内置 HK416 以稳定 `.builtin` card key 可授权（提交 `7ce0584`）。
  - 修复 B3 无声/噪音：`FollowUp.jaLine` + `VoiceCapability` + `speechTextForVoice` + `G2P.isSpeakable` 标点守卫；读不出的中文不送合成（气泡照常显示）。
  - 已知限制（RC03）：**zh 语音合成未移植**，B3 用内置 HK416 日语声线（气泡中文；标题汉字被日语 G2P 跳过，只念假名部分）→ RC04 DS-11 目标（进行中）。
- **语音链路与打断**：`AudioOut.cancel()` 协作取消、`Voice.stopAll()` 代际丢弃、`onCardChanged()` 切卡停止旧语音/表情/在途生成、`stop()` 真打断、`turnEpoch`/`stale` 隔离旧回调；`SpeechInput.destroy()` 通知、端侧语言失败弹在线同意框、弱网/限流文案补齐；角色页「■ 停止朗读」入口。

### 云端多模型配置（Profile v3）

- 多配置 CRUD / 命名 / 切换 / 连接测试（错误分类矩阵 16 类）/ 仅本次 / 清除；`{"version":3,"activeId":…,"profiles":[{id,name,url,model,token}]}`，稳定 `id`（`p_`+UUID 前 12 位）、`activeId=""` 表示本地模式；v1 / v2 无损迁移；损坏条目健壮。
- 密钥仍为 Android Keystore AES-GCM + `noBackupFilesDir`；任何路径不把 token 明文写盘或写日志；跨接口不复用旧密钥（改端点必须重填 Key）；请求 generation + Abort 隔离，切换/停止/删除当前配置使旧请求失效；`externalBusy` 保护。
- 入口：对话页「当前模型」+ 快速切换面板、陪伴面板；**首页 / 角色页入口未做**（见差异）。

### 跨时区与历史数据

- `Book.kt`：`readableTimestamp()` / `dayClamped()`、decode/encode 时区无关判据、`keepLegacyDue`、`sameDay()` 冲突判定；历史/导入/新建三类语义分离。
- 修复 LA 时区下 `Book` 解码失败（RC02 修复前 LA 226/229）；日记向西跨时区不再静默丢行；`TimeParser` 溢出保护；拒绝越界时间戳与 1970 前日期、严格校验日历日期（如 2026-02-30）。
- **六时区真实 JVM 注入**：UTC / Asia/Shanghai / America/Los_Angeles / Asia/Tokyo / Europe/London / Pacific/Auckland 每区 **298/298**（`-PlivettsTestTz=<Zone>` → `user.timezone`，`Rc03RuntimeTzTest` 自证；Windows `TZ` 环境变量无效）。

### 空间数据损坏隔离与恢复

- `SpaceStore.kt`：`items()` 不抛异常 + 损坏隔离（`items_quarantine*` + `prev` + `filesDir/space-quarantine/` 归档）+ 回退视图 + `recover()` / `discardQuarantine()` / `archivedQuarantine()`；读取路径绝不改写/清空 `items`。
- `DataRecovery.kt` 新增 `DataRecoveryBanner`（健康时零占位；损坏态恢复/清除设备流程未测）。
- 日记写回保留未来/损坏行；专注只结算一次；迁移导出/导入/回退 + 角色记忆。

### UI 对比度与布局

- 修复 Material3 / Miuix 混用黑字根因（Material3 `LocalContentColor` 默认黑 1.20:1 → `MaterialTheme(livettsMaterialColors)` + 显式 `MaterialLocalContentColor`）；全部文字令牌 ≥4.5:1（最低 4.65）；`disabledOnSurface` → `textDisabled` 5.19/4.84；新增 `outlineStrong` ≥3.85；`UiContrastTest` 8 项。
- FlowRow 页签/按钮组、320dp/大字号/横屏 760dp 版心、步进器 48dp、长模型名 3 行、IME 不遮挡、键盘+长气泡不重叠顶栏；AVD 实拍 46 张 + Lead release 实拍 27 张。

### 高帧率与稳定性

- 六档 30 / 45 / 60 / 90 / 120 / 无上限：修复 `pmx.html` 未传 fps 误入无上限（默认 30）、`scene.js`/`pmx.html` 45/90 档相位累加（90fps@120Hz 60→90、45 档 40→45）、fps 钳 1..240、`probe.js setTargetFps()` NaN 保持档位、`fpsNow` 遥测。
- F5：`resumeRenderingForSpeech()` 改为只 `applyRenderMode()`、`speakSegment` 先 `setSpeaking(true)`；`renderModeFor(...)` 纯函数；`VoiceFlowTest` 第 11 项回归（生成未出声 20 → 首句开播跟随设置 → 播完仍在 decode 回 20 → 整轮结束 IDLE）。
- `LlmSession.generate()` 结果槽改每轮局部（修 `onDone` 丢失/串轮）；新增 `VmHWM` 峰值与 `mem load/gen/free/switch` 遥测。
- 未改：T1（`livetts-voice` 整线程 AUDIO 优先级，需 A/B）、W1（`removeJavascriptInterface("vitsHost")` / `web.onPause()`）。

### 测试、构建与验证口径

- **PC 单测**：22 类 **298 项 / 0 失败 / 0 错误 / 0 跳过**（RC02 基线 15 类 229 项全部保留，未删测试/未降断言；新增 7 类 69 项：`FollowUpAuthTest` 15、`CloudProfilesTest` 16、`TimezoneMatrixTest` 17、`VoiceFlowTest` 11、`UiContrastTest` 8、`Rc03RuntimeTzTest` 1、`BuiltinCardFollowUpTest` 1）。
- **六时区**：每区 298/298（两条独立路径复核：官方 `-PlivettsTestTz` 与独立 JUnitCore `-Duser.timezone`，逐类独立 JVM 22×6=132 次全绿）。
- **顺序 / 独立 JVM**：默认顺序、反序、shuffle seed 1/42/2027 各 298/298；`CloudChat.enabled` 全局状态泄漏已修（`@After`）。
- **探针**：GPT 原版 `Check`（`new B authorization consumed by A callback=false`）、`ZoneCheck`、`ImportCheck`、`Probe` 同历史值；扩展探针 **100 CASE 全 PASS**（AuthProbe 14、ZoneProbe 54、ImportProbe 7、Probe 5、SpaceStoreProbe 9、MigrationProbe 6、CloudProfileMigrationProbe 5）。
- **构建**：`assembleRelease` / `assembleDebug` BUILD SUCCESSFUL；`apksigner verify` Verifies（release v2 单签名，证书 `93472e06…6635`）；`zipalign -c -P 16 -v 4` successful（12/12 `.so` 16KiB 对齐）；aapt2 badging：versionCode 9 / 3.0.0 / minSdk 26 / targetSdk 36 / arm64-v8a+x86_64；dex 内 `SOURCE_COMMIT=7ce0584…`、`SOURCE_TREE_HASH=f1daff40…`。
- **独立验收（DS-07 阶段 B）**：**PASS** —— 仅覆盖 JVM / 静态 / 脚本部分；`git archive` 独立构建（509 tracked 文件）BUILD SUCCESSFUL；产物校验 21/21 PASS；升级兼容（静态/JVM）PASS；**设备侧 / 真机不在其结论内**。
- **模拟器 release 实测（AVD livetts_test，Android 13 / x86_64 / SwiftShader）**：全新安装与覆盖安装成功；`install -r` 保留 2 条云配置 + 1 条任务；冷启 TotalTime **391ms**（覆盖安装后 405ms）；无 `FATAL EXCEPTION` / `VerifyError` / `UnsatisfiedLinkError`；Live2D `READY` 1768ms、`MOUTH-DRIVER-OK`；TTS filler 合成正常；设置页动画流畅度 6 档正常；多模型 TestModelA/B 保存/切换/`am force-stop` 恢复/连接测试假域名提示；陪伴空间 6 页签一行；计划「Buy milk」预览→确认；B3「请角色跟进」授权 1 条 → 调时间至 10:00 后 `LivettsTts: synth: ids=45 T=45 Y=189 samples=48384`、`speak seg` → 授权 **0 条**（真正展示/朗读后才消耗）。
- **真机未验：设备被取走用于其他项目，用户指示改用模拟器**。以下均未在真机验证，不得写成通过：同签名覆盖安装、真实 TTS 听感/连续语音/回声/耳机/蓝牙/弱网、120FPS 真实帧率、真实云端 HTTPS、Keystore 真机强杀恢复、内存峰值/耗电/温升、通知 E1、大字号/横屏/折叠/浅色、B2 表情视觉、真实卡切卡、GGUF 真机。

## RC04 对齐新增（进行中 / 待最终确认；以各 DS 报告与 Lead 冻结为准）

| 线 | 内容（RC04 目标） | 状态 |
|---|---|---|
| DS-10 | 3D bug 修复（范围与结论以 DS-10 报告为准） | 进行中 / 待集成 |
| DS-11 | 中文语音合成：zh G2P（`zh_dict.json`）+ zh VITS / 卡内 zh 语音；B3 / sayProactive 中文链路可用 | 进行中 / 待集成 |
| DS-12 | 云端联网工具：weather / time / wiki / fx / calc / unit（tool calling）+ 隐私同意 + 云工具设置页 | 进行中 / 待集成 |
| DS-13 | 首次引导 Onboarding + 隐私同意 + 法律页（隐私政策 / 用户协议） | 进行中 / 待集成 |
| DS-14 | B1 LLM 记忆提取（含隐藏语料）、最近对话只读/清空（DS-V3-010）、人设编辑、今日简报完整内容（生日/纪念日等 occasions） | 进行中 / 待集成 |
| DS-15 | 主动关怀事件系统 + 设置页、自然语言提醒重复类型（每天/每周/工作日/周末/每月） | 进行中 / 待集成 |
| DS-16 | 发布文档与许可对齐：根 `LICENSE`（Apache-2.0 官方原文）、README、本发布说明、`THIRD_PARTY_NOTICES`、`PARITY_MATRIX` 更新稿 | 文档已落盘；待最终数据补记 |

> RC04 的测试类/项数、六时区结果、独立验收结论、模拟器/真机证据、APK 大小与 SHA-256、冻结提交与 tree 哈希**均待 Lead 最终冻结后补记**；本稿不预填任何 RC04 数字，也不把进行中项写成已完成。

## 升级与安装

- **同签名可覆盖升级**：与已发布 3.0.0 同签名（证书 `93472e06…6635`）、同 versionCode 9、同包名/ABI/minSdk → 允许 `install -r` 覆盖并保留数据（RC03 模拟器已验保留 2 条云配置 + 1 条任务；真机未验）。
- **不同签名必须卸载**：debug 包（证书 `17a803fd…fd0e`）或其它签名包不能覆盖正式包，需先卸载（会清应用私有数据，请先备份角色卡/模型/记忆）。
- **系统 / 架构**：Android 8.0+（minSdk 26）；`arm64-v8a` + `x86_64`；32 位-only 设备无法安装。
- **存储兼容**：RC03 未改存储键/schema；FollowUp v1→v2、CloudProfile v1/v2→v3、Book/Facts 历史 `due=0/MAX`、241 字历史任务、损坏隔离恢复 JVM 验证通过（RC04 新增数据的兼容性以各 DS 报告为准）。

## 已知限制与未验项

- **真机未验**：设备被取走用于其他项目（RC03 口径）；RC04 是否恢复真机验收以 Lead 最终确认为准。
- **RC04 冻结前仍以 RC03 限制为准**（详见 `KNOWN_ISSUES.md`、`PARITY_MATRIX.md`）：
  - zh 语音合成未移植（zh 卡读日语台词；B3 用内置 HK416 日语声线，标题汉字被日语 G2P 跳过）→ DS-11 进行中；
  - 无云端联网工具（天气占位）→ DS-12 进行中；
  - 无首次引导 / 隐私政策 / 用户协议页 → DS-13 进行中；
  - 无 B1 LLM 记忆提取、最近对话只读/清空、人设编辑、今日简报完整内容 → DS-14 进行中；
  - 主动问候仅 3 时段 + 固定静音（无事件池/配置页）；提醒仅一次性（无重复类型）→ DS-15 进行中；
  - **未列入 RC04 派工范围（待 Lead 确认）**：PMX 生命感（呼吸/视线/眨眼）、Joint-06 手部/动作库/VMD、多模型首页/角色页入口（CLOUD-01）、连续语音 `stop()` 后自动续听/预取/后台释放、本地 GGUF 性能优化（CX-04）、部分设置页项；
  - P2/P3 残留：`showBubble` 固定 4200ms（长句气泡先于声音消失，N23）、`Plans.kt` 夹取历史时间戳显示 1970-01-01（N3）、日记损坏行不提示（N4）、剪贴板大原文（N5）、`awaitIdle` 墙钟语义（N7）、`in_flight` 进程级单槽（N8/N33）、T1 语音线程优先级 A/B 未定（N16）、W1 `removeJavascriptInterface` / `web.onPause()` 未改（N17）、`CompanionPanel` 两处遗留（N27）、Compose composition 同步读盘（N19）、模型加载 repack 双份峰值 / 四引擎切换 PSS 回收时序未测（N20）、`DataRecoveryBanner` 损坏态设备流程未测、`probe.js attach()` 热换模型后不重挂；
  - 模拟器未验 / 不适用：真实 GPU 帧率、耗电/温升、真实音频路由/听感、真实云端服务、真实 Keystore 行为、本地 GGUF 生成、B2 表情视觉、长角色名、折叠屏、`CompanionPanel` 展开态、专注跨重启/到点结算、相册增删、记忆编辑/锁定/删除、小组件。

## 与鸿蒙端的差异（诚实说明）

- 对齐基线为鸿蒙主仓 **Joint-03**（2027-01-01，219 文件）；鸿蒙 **Joint-04 / 05 / 06 为未合并候选**（CLOUD-01 多模型首页、PMX 手部/动作库/VMD 等；Joint-06 被 P1-01 阻断），**不计入「鸿蒙已交付能力」**，Android 本轮不对齐。
- 鸿蒙 V3.0.0 的 ArkTS 专项（HomeTopBar 原生布局、ArkWeb 后台/PMX/TTS 时间轴、`libllama_ohos.so`、系统通知 E1、B2/B3 宿主事件源与通知权限集成等）与 Android 实现不同，未逐文件搬移；Android 侧以等价能力与语义对齐为准。
- RC03 独立核实（DS-09）：15 行对照 8 对齐 / 7 部分 / 0 缺失（按行 ≈77%），按功能面约 70%；P1 缺口为 zh 语音、云工具、引导/隐私/法律、真机、发布文档。RC04 正在补其中多数（见上表），**对齐度不预填，待各线验收后由 Lead 重新评估**。
- 不宣称「与鸿蒙完全对齐 / 完全等价」；已知差异以 `PARITY_MATRIX.md`（RC04 更新稿）与 `KNOWN_ISSUES.md` 为准。

## 校验与来源（RC03 冻结值；RC04 待冻结后更新）

| 项 | 值 |
|---|---|
| RC03 冻结 HEAD / tree | `7ce05847247149b21d86d0f623afc20e3f69b6ab` / `f1daff40aab0116e8f964dfff781c18ddd76b5cd` |
| RC03 `app-release.apk` | 240,653,745 B；SHA-256 `1dd455239cbee2588db13943315522d7144dc1fe3812b9b66e49d28dd0ad9083` |
| RC03 `app-debug.apk` | 246,074,397 B；SHA-256 `cecb70e45daa4b64f06c8faa9739f9d420f7cdbd11447c4e90a7b710e46c8498` |
| RC03 `source.zip` | 120,754,032 B；615 条目；SHA-256 `e60d885e1e21404e61e887a6553ba7f196817b7607ce4750663a5c224a4c22d3` |
| RC03 `changes.patch` | 658,085 B；54 文件；SHA-256 `6fdef4e433b22ca2e3c514aff3397c48e7df8b12fff7a6ab0656b56d14867dd0`（13f53a3 基线 `git apply --check` exit 0） |
| RC04 | **待 Lead 最终冻结后补记**（APK 大小/SHA-256、source.zip、changes.patch、冻结 HEAD/tree、测试类/项数、六时区、独立验收、模拟器/真机） |
| 许可 | 根 `LICENSE` = Apache-2.0 官方原文（11,358 B，SHA-256 `CFC7749B96F63BD31C3C42B5C471BF756814053E847C10F3EB003417BC523D30`，取自 <https://www.apache.org/licenses/LICENSE-2.0.txt>）；第三方组件不在本许可内，见 `THIRD_PARTY_NOTICES.md` |

> 构建可复现性口径：同一 commit 两次构建 APK 字节不同属预期（`BUILD_TIME`、VCS 信息、`baseline.prof`）；交付身份由 `SHA256SUMS` + 签名证书 + `SOURCE_COMMIT`/`SOURCE_TREE_HASH` + `source.zip`/`changes.patch` 对应冻结树共同锁定（N32）。
