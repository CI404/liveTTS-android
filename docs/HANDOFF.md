# 交接说明（给下一个人）

> 最后更新：2026-12-12 04:30
> 仓库：`<local-path>`　分支 `master`　62 个提交　工作区干净

> **注意（2027-01-01，DS-16）**：本文件第 1–7 节是 **2026-12-12 的 v2.x 时期交接记录**（模型路径、设备、用例数等均为当时口径，已过时），保留作历史参考，不再作为当前依据。V3 / RC03 的当前事实见 `docs/release/RELEASE_NOTES_v3.0.0.md` 与 RC03 交付文档（`HANDOFF_TO_GPT.md`、`TEST_REPORT.md`、`KNOWN_ISSUES.md`、`PARITY_MATRIX.md`、`DEVICE_TEST_REPORT.md`、`SECURITY_REVIEW.md`、`PERFORMANCE_REPORT.md`，位于 RC03 交付目录，不随源码仓库分发）。RC04 对齐进展见下节。

---

## 0. RC04 对齐定稿（2027-01-01）

> 状态：**已冻结（RC04）**。本节记录 RC04 对齐的最终状态；代码结论以 DS-10..DS-18 报告与 Lead 冻结数据为准，未验项如实标注。

### 0.1 当前版本与基线

- Android `com.livetts.android` · versionName `3.0.0` · versionCode `9`（未改版本号）· minSdk 26 / targetSdk 36 / compileSdk 36 · `arm64-v8a` + `x86_64` · 正式签名证书 SHA-256 `93472e06a46509b6762ff995ecdd008d3a81585859e26f54b1ee9b39fe436635`（apksigner verify Verifies，v2 单签名）。
- **RC04 冻结 HEAD `dda7fe55b0434c19fb920b5bbbd441ecfe8fbcbe` / tree `2bf48d1a3636ea694f988addae9c94bcdc90921b`**（工作区 clean，无 remote；基线 RC03 `7ce05847247149b21d86d0f623afc20e3f69b6ab` / tree `f1daff40aab0116e8f964dfff781c18ddd76b5cd`；共同基线 `13f53a3`）。
- 产物：release APK **241,531,460 B** / SHA-256 `5a7dfe1b6a49782d27b3e05bac33bae7104a269752ca4f1b805abb47258859dc`；debug APK **247,417,354 B** / `17a328e61f04c8823978d4d6d97a538e8bfd56881ae0fc14dfb0399b33e57603`；source.zip（650 条目：541 文件 + 109 目录，`git -c core.autocrlf=false archive HEAD`）、changes.patch（13f53a3..HEAD，UTF-8 无 BOM）与 source.sha256 同列 Release 资产；源码包哈希以资产 `source.sha256` 为准（包内含文档哈希会循环，不写死）。SHA256SUMS.txt 162 B（两 APK）。构建：`gradlew.bat assembleRelease assembleDebug testDebugUnitTest -PlivettsSourceRoot=E:/liveTTS --console=plain` → **BUILD SUCCESSFUL in 22s**。
- 测试：**35 个测试类 / 527 项 / 0 失败 / 0 错误 / 0 跳过**（RC03 22 类 298 项全部保留 + RC04 新增 13 类 229 项：CharacterAssetTest 6、ZhTtsTest 10、CloudToolsTest 47、PrivacyConsentTest 17、LegalTextTest 9、MemoryExtractionTest 18、RecentChatTest 10、PersonaEditTest 10、BriefingOccasionsTest 8、ProactiveTest 37、ReminderRepeatTest 31、PmxLifeAssetTest 5、VoiceUxTest 21）；六时区（UTC / Asia/Shanghai / America/Los_Angeles / Asia/Tokyo / Europe/London / Pacific/Auckland）每区 **35 类 527/527**（`-PlivettsTestTz=<Zone>`，`Rc03RuntimeTzTest` 自证）。相对 RC03：66 文件 +16977/-261；相对共同基线：102 文件 +26638/-734。
- 对齐基线：鸿蒙主仓 **Joint-03**（2027-01-01，219 文件，0 漂移）；Joint-04/05/06 为未合并候选（Joint-06 被 P1-01 阻断），不计入「鸿蒙已交付能力」。
- 独立复核：**DS-09-rc04 只读复审 A−**（15 行 13 对齐 / 2 部分 / 0 缺失 = 14/15 ≈ 93%；按 Joint-03 功能面约 90%；RC03：B 级 11.5/15 ≈ 77% / 约 70%）；B-1..B-16：闭环/基本闭环 11 项（B-1、2、3、5、6、7、8、9、10、12、13）、部分 3 项（B-4 真机、B-14 预取/后台释放、B-16 文档）、不属主仓已交付/未做 2 项（B-11 Joint-05 未合并、B-15 CX-04 未做）。**DS-07 RC04 独立验收：PASS**（独立构建 527/527、六时区、顺序/shuffle/逐类隔离、111 CASE 探针、verify-apk 22/22、Debug/Release 一致、升级兼容；详见 `DS-07-rc04.md`）；**DS-09-rc04 复审 A−**（13 对齐 / 2 部分 / 0 缺失 ≈93%，功能面约 90%）。
- 设备：仅模拟器 AVD livetts_test（Android 13 / x86_64 / SwiftShader）release/debug 实测（Lead：首启 Onboarding 三步、首页 AI 标识/主动关怀问候/首次朗读提示、设置各新面板、隐私与协议中心、模式设置、对话页 AI 标识、最近对话；DS-10/DS-17：PMX/glTF/Spine/Live2D 渲染与 PMX 生命感）；**真机冒烟已完成（2027-01-01 晚，小米 24129PN74G / Android 17 / HyperOS 4.0.1）**：同签名覆盖安装保数据、隐私 v3 重同意/本地模式、Live2D/PMX 真实渲染、主动关怀问候与真实 TTS 合成播放日志、本地 GGUF 生成、最近对话持久化、假云端配置 Keystore 强杀恢复/清除；测后恢复原设置与用户角色。**听感、真实麦克风/连续语音续听、zh 卡真实 `.ms` 中文出声、真实云端/function calling/外部 API、通知/重复提醒触发、120FPS 真实帧率等仍未验**。详见 `docs/REAL_DEVICE_RC04.md`。

- 追加修复（2027-01-01 晚）：**生成回复期间不再强制降到 20fps**。默认保持动画时跟随「动画流畅度」设置（含无上限）；仅用户显式选择「暂停动画」才 PAUSED。实现见 `ConversationController.renderModeFor/applyRenderMode`（移除 `GEN_FPS` 分支），设置文案与 `VoiceFlowTest` 已同步。

### 0.2 RC04 各线最终状态

| 线 | 范围 | 状态 |
|---|---|---|
| DS-10 | 3D 模型不加载修复（style.css + WebView height + `__probe`；`CharacterAssetTest` 6） | **已修复**；模拟器 PMX（READY 172ms）/glTF（152ms）/Spine（51ms）/Live2D（1143ms）实测正常；真机 WebView 158 未复测 |
| DS-11 | 中文语音合成（zh G2P + zh VITS / 卡内 zh 语音；`ZhTtsTest` 10） | **已实现（代码/JVM/打包）**；真机 arm64 + 真实 `.ms` 实际出声未验 |
| DS-12 | 云端联网工具（6 工具 + 隐私同意 + 设置页 + 工具循环；`CloudToolsTest` 47） | **已实现（代码/JVM/模拟器面板）**；真实 function calling / 外部 API 真实网络未验 |
| DS-13 | 首次引导 + 隐私同意 + 法律页 + 模式设置（`PrivacyConsentTest` 17 + `LegalTextTest` 9） | **已实现（代码/JVM/模拟器）**；真机 UI/大字号未验 |
| DS-14 | B1 记忆提取、最近对话、人设编辑、今日简报（46 项测试） | **已实现（代码/JVM/模拟器面板）**；真实 LLM 质量/隐藏语料/设备点击流未验 |
| DS-15 | 主动关怀事件系统 + 设置页、提醒重复类型（`ProactiveTest` 37 + `ReminderRepeatTest` 31） | **已实现（代码/JVM；主动关怀模拟器面板/问候气泡实测）**；AlarmManager/通知/开机/时区广播未验；天气/LLM 润色未接 |
| DS-16 | 发布文档与许可（本文件、根 `LICENSE`、`README.md`、`docs/release/RELEASE_NOTES_v3.0.0.md`、`docs/release/THIRD_PARTY_NOTICES.md`、交付文档 9 份） | **已完成**；待 Lead 将 `docs-rc04/delivery-docs/` 复制进 `delivery/` |
| DS-17 | PMX 生命感（`pmx-life.js` 18,535 B 逐字节；`PmxLifeAssetTest` 5；Node 119/119） | **已实现（代码/Node/JVM/模拟器）**；`liveConversation` 宿主未接（listening/thinking 恒 false）；VMD 三态仅 Node；真机视觉/性能未验 |
| DS-18 | 连续语音打断后续听、AI 生成标识、首次朗读提示（`VoiceUxTest` 21） | **已实现（代码/JVM；模拟器可见 AI 标识/首次提示）**；真机听感/视觉未验；预取/后台释放（CX-01/02/03）未移植 |

**未对齐（不阻塞）**：PMX 手部/约束/动作库/VMD（Joint-06 未合并，不计入 Joint-03）；多模型首页/角色页入口（CLOUD-01，Joint-04/05 未合并）；本地 GGUF 性能优化 CX-04；连续语音预取下一段/后台释放（CX-01/02/03）；PMX `liveConversation` 宿主未调用；VMD 三态仅 Node。**实现细节差异**：B3 触发 UX（授权即投递 vs 鸿蒙 20s 二次确认）；内置 HK416 仍日语声线读 `jaLine`；zh 长按语气词池仍日语；B1 默认规则抽取（LLM 注入点未接真实模型；隐藏语料未复跑）；主动关怀天气/LLM 润色未接、农历节日未内置；提醒页只能切类型；今日简报数据源限 facts；最近对话仅落盘 20 轮；人设按角色隔离。详见 `PARITY_MATRIX.md` / `KNOWN_ISSUES.md`。

### 0.3 RC04 文档与许可改动（DS-16，2027-01-01）

- **根 `LICENSE` 已落盘**：Apache License 2.0 官方原文，取自 <https://www.apache.org/licenses/LICENSE-2.0.txt>，11,358 字节，LF，无 BOM，SHA-256 `CFC7749B96F63BD31C3C42B5C471BF756814053E847C10F3EB003417BC523D30`，未改写正文（保留官方 `Copyright [yyyy] [name of copyright owner]` 附录占位）。
- **`README.md` 定稿**：3.0.0 / versionCode 9；RC04 冻结 HEAD/tree；35 类 527 项；六时区各 527/527；APK 大小/SHA-256；功能（含 RC04 补齐：3D 加载修复、zh 语音、云工具、引导/隐私/法律/模式设置、B1/最近对话/人设/简报、主动关怀/提醒重复、PMX 生命感、连续语音续听、AI 标识/首次朗读提示）；RC04 对齐完成内容 + 残余差异；下载安装（证书 `93472e06…6635`、同签名可覆盖、不同签名需卸载、Android 8.0+、arm64-v8a+x86_64）；自备资产；构建（`gradlew`、`-PlivettsSourceRoot`、资产说明）；已知限制与未验项；隐私说明；许可；文档/交接；安装 FAQ；源码包 EOL 重建注意。
- **`docs/release/RELEASE_NOTES_v3.0.0.md` 定稿**：标题「liveTTS Android 3.0 更新（RC03/RC04）」；下载表（RC04 APK 大小/SHA-256、source.zip/changes.patch）；RC04 对齐完成内容（DS-10..DS-18 九节）+ RC03 已验收内容 + 测试与验证（35/527、六时区 527/527、独立复核 A−、模拟器实测、真机未验、audit 状态）+ 已知限制 + 差异说明 + 校验来源。
- **`docs/release/THIRD_PARTY_NOTICES.md` 定稿**：§0 第三方不在 Apache-2.0 内（Cubism SDK/Core 专有、MINDSPORE Lite 2.6.0、ONNX Runtime 1.32.0、llama.cpp、pixi.js、pixi-live2d-display、AndroidX/Compose/Material3、Kotlin、Miuix、角色素材、模型权重、G2P 词典；例外：`app/src/test/resources/zh_dict.json` 随仓库）；§1.1 组件版本；§1.2 RC04 实际数据源（Open-Meteo CC BY 4.0、OSM Nominatim ODbL、Wikipedia CC BY-SA 4.0、Frankfurter/欧洲央行、和风天气、高德）与署名；§1.3 `zh_dict.json` 许可待确认；§6 待确认清单（根 NOTICE 未落盘、版权人署名待定、Live2D Expandable 未确认、`cubism4.min.js` 来源未确认、内置 HK416 与内置语音模型随构建产物打包需用户确认分发权）。
- **`PARITY_MATRIX.md` 定稿**：`E:\workspace\rc03-reports\docs-rc04\delivery-docs\PARITY_MATRIX.md`（基线 Joint-03；15 行 + B-1..B-16 RC04 定稿；A− 14/15≈93%；残余清单；DS-09-rc04 来源）。RC04 交付文档 9 份在 `docs-rc04/delivery-docs/`（TEST_REPORT、TIMEZONE_REPORT、SECURITY_REVIEW、PERFORMANCE_REPORT、PARITY_MATRIX、KNOWN_ISSUES、DEVICE_TEST_REPORT、HANDOFF_TO_GPT、BUILD_LOG；待 Lead 复制进 RC04 `delivery/`）。
- 同步说明：`docs/release/LICENSE_DRAFT.md` 加「已落地」状态行；`docs/release/README_DRAFT.md` 标注已被根 README 取代（保留历史）；`docs/release/REPO_CONTENTS.md` 加同步说明。

### 0.4 已补记 / 仍待 Lead 处理

- **已补记**：RC04 冻结 HEAD/tree；35 类 527 项；六时区 527/527；APK/source/patch 大小与 SHA-256；DS-10..DS-18 最终状态；对齐度 A−（DS-09-rc04）；`THIRD_PARTY_NOTICES.md` 数据源/zh_dict 更新；README/RELEASE_NOTES 最终状态。
- **仍待 Lead**：① 将 `docs-rc04/delivery-docs/` 9 份 + 模拟器截图（`rc03-reports/screenshots/rc04_*.png`，16 张）复制进 RC04 `delivery/`；② README/RELEASE_NOTES/THIRD_PARTY_NOTICES/HANDOFF 最终更新为冻结后工作树改动（未入 `dda7fe55` 的 source.zip），是否追加提交/重新归档由 Lead 决定；③ 根 `NOTICE` 是否落盘 + 项目版权人署名；应用内「关于/开源许可」页是否落地（DS-13 未含）；④ 发布前复核云工具数据源条款/署名与 `docs/network/NETWORK_POLICY.md` 白名单；⑤ 真机验收（设备被取走，RC04 未验）；⑥ `audit-rc04-0101` 独立构建/矩阵/探针最终结论（已见 verify-apk 全 PASS、探针全 PASS；**`source.zip` 内 `pmx-life.js` 为 CRLF 18,898 B vs 工作树/git blob 18,535 B LF**，Windows 默认 `core.autocrlf=true` 下从 archive 重建 `PmxLifeAssetTest` 2/5 失败——需 `git -c core.autocrlf=false archive` 或解包后转 LF；APK 内为 18,535 B 不受影响）；⑦ 法务复核 `assets/legal/*.md`；`zh_dict.json` 许可确认；Live2D Expandable / 内置 HK416 分发权确认。

---

## 1. 三十秒上手

```powershell
cd <local-path>

# 构建（JAVA_HOME 必须指向工程内的 JDK 21，机器上其它 JDK 都是 25，Gradle 8.x 不认）
$env:JAVA_HOME = '<local-path>'
cmd /c "gradlew.bat assembleDebug"

# 产物
app\build\outputs\apk\debug\app-debug.apk     # 约 231 MB

# 装到真机（小米 15，adb serial <device-serial>）
adb -s <device-serial> install -r app\build\outputs\apk\debug\app-debug.apk

# 单元测试（286 用例，必须全绿）
cmd /c "gradlew.bat test"
```

> ⚠️ 本机没有 PowerShell 7，`pwsh` 不在 PATH；**不要**用 `powershell -File gradlew.bat`（这是 .bat 不是 .ps1）。

---

## 2. 真机现状（用户的小米 15）

```
型号   Xiaomi 24129PN74G / HyperOS V816 / Android 16 (SDK 36) / arm64-v8a / 11.4 GB RAM
模型   qwen3.5-2b-q4km.gguf       1,280,835,840 B   ← 默认（最快）
       qwen3.5-4b-ud-q3kxl.gguf 2,436,420,768 B   ← 设置里可一键切
缓存   qwen3.5-2b-q4km.gguf.warm.bin  21.9 MB      ← 冷启动免建快照
卡片   /sdcard/Android/data/com.livetts.android/files/lcard-import/xya.lcard （可「扫描并导入」）
```

**默认模型策略**：有持久化偏好用它；否则从"头 4 字节是 GGUF 且 >1MB"的文件里取**最小**的。
真机实测：2B 时 `PSS 1390 MB`，4B 时 `PSS 2862 MB`。

**取景**：`full`（整幅立绘居中留白）。`bust` 在矮容器下会裁掉头顶，别改回去。

---

## 3. 真机操作纪律（踩过坑，务必遵守）

| 禁止 | 原因 |
|---|---|
| `adb uninstall` / `pm clear` / 删 `Android/data/com.livetts.android/` | **会连模型和卡片一起删掉**（发生过一次，丢了 2.4GB 4B 模型）|
| 跑连续实验时不打招呼就装包 | 会把别人的实验打断、把进程换掉（`LLM refused: state=LOADING`）|
| 在共用设备上 `adb logcat -c` | 清掉别人正在取证的缓冲 |
| 用 `Start-Job` 跑长任务 | pwsh 单次调用结束会带走子进程 |
| 用 PowerShell 的 `>` 抓二进制 | 会写成 UTF-16，WAV/PNG 直接坏 |
| 用 `adb shell input text` 而不先禁输入法 | 拼音/英文输入法会吞掉注入的按键，输入框始终为空 |

需要测"首次安装 / 没有模型"这类破坏性场景 → **用模拟器 `emulator-5554`**。

---

## 4. 已知限制（诚实记录）

| 限制 | 说明 |
|---|---|
| **系统语音识别不可用** | 这台机器唯一的识别服务是 Google 端侧 `com.google.android.as`，对第三方 App 拒绝：中文 `cmn-Hans-CN`→`code=13`→`zh-CN`→`code=11`，日语同理，云端 `code=12`。用户已装离线语言包也无效。<br>**当前方案**：App 内麦克风按钮置灰；用**键盘自带的语音键**（Gboard 麦克风）输入，已实测可用。<br>`core/SpeechInput.kt` 引擎、同意框、设置里的语言/方式选项**都保留**，换一台有可用识别服务的设备即可用。 |
| 卡内 TTS（`.ms`） | 卡里是 MindSpore 模型，Android 侧走 ONNX，暂不支持；两张现有卡用全局 ONNX 就够 |
| 卡内动作/表情映射 | `xya` 卡没有 `TapHead/TapBody` 动作组、两张卡都没 `Expressions` → 动作按卡能力降级（点身体时只有气泡） |
| `probe.js` 热换模型后 LIPTRACE 归零 | 诊断盲区，不影响用户（口型本身正常，`attach()` 不可重入） |
| `BATTERY` / `OPEN_APP` 意图 | 只有占位台词，日志明确打 `skill not implemented yet`，**不假装执行** |
| `Live2DTestActivity` | `exported=true`，只适合 debug；发布前应挪进 `src/debug/` |
| 长按延迟 | 先播预合成语气词（`react=1ms`），LLM 回复约 1.3~2s 后到达 —— 这是刻意的取舍 |

---

## 5. 怎么验证它没坏（冒烟清单）

```bash
# 1) 冷启动应走磁盘快照（2B 约 1.8s 加载，首轮 prefill ~1.3s）
adb -s <device-serial> logcat -c
adb -s <device-serial> shell 'am start -n com.livetts.android/.MainActivity --es livetts.debug.chat "你好"'
sleep 12 && adb -s <device-serial> logcat -d -s LlamaJni:* -s LivettsWire:*
# 期望：warm=snapshot reuse=263 / prefill≈1300ms / decode≈50ms/token / 有 raw output

# 2) 长按应「先ん？再现场生成」（两次长按要拿到不同回复）
adb -s <device-serial> shell 'input swipe 600 1150 600 1150 800'

# 3) 提醒应真的注册到系统
adb -s <device-serial> shell 'am start -n com.livetts.android/.MainActivity --es livetts.debug.chat "明天早上八点叫我"'
adb -s <device-serial> shell 'dumpsys alarm | grep REMINDER_FIRE_ONESHOT'
```

调试通道只在 debuggable 构建生效：
```
--es livetts.debug.chat "一句话"      --es livetts.debug.screen settings|chat|reminder|character
--es livetts.debug.context full|time|none     --es livetts.debug.asrlang zh|ja|auto
--es livetts.debug.model <名字片段>   --es livetts.debug.nopause true
```

---

## 6. 下一步优先级（我建议）

1. **真的端侧语音输入**：上 `sherpa-onnx`（自带特征提取，中文准确率优于 Whisper tiny）+ 60~100MB 模型；系统 ASR 这条路在本机封死
2. **首次引导 Onboarding**：现在首启靠一条提示条告诉用户放模型，完整引导（模型/卡片/权限）还没做
3. **人格编辑**：卡内 `persona.txt` 已生效，但没有编辑 UI
4. **卡内动作/表情映射**：按卡能力降级 + 设置里显示
5. **发布前清理**：`Live2DTestActivity` 挪 debug source set；`README/LICENSE/THIRD_PARTY_NOTICES` 落地（见 `docs/release/`）

---

## 7. 别踩的思维坑（本项目真实教训）

1. **静默 fallback 最危险**：`seq_pos_min()==0` 一个断言写错，每轮白丢 6 秒，日志里只有一个 `warm=fallback` 词
2. **规则必须可判定**：system 里写 `右は漢字` 不等于"左边必须是日语"，模型左槽写中文 → 她张嘴没声音
3. **界面文案要与实现一致**：出现过两次"功能做了但界面说没做"（卡片的 Phase 1 说明、流畅度的"生成期间暂停"）
4. **叙述项目约束要回到文档原文**：我一度把"无 INTERNET 权限"讲成项目原则，实际那是鸿蒙端免备案的手段，Android 从不需要
5. **给子智能体的边界要说"不许做什么"**：只讲要做什么，会有人去 `git add -A`、去 `pm clear` 真机
