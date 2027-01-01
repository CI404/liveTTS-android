# 交接说明（给下一个人）

> 最后更新：2026-12-12 04:30
> 仓库：`<local-path>`　分支 `master`　62 个提交　工作区干净

> **注意（2027-01-01，DS-16）**：本文件第 1–7 节是 **2026-12-12 的 v2.x 时期交接记录**（模型路径、设备、用例数等均为当时口径，已过时），保留作历史参考，不再作为当前依据。V3 / RC03 的当前事实见 `docs/release/RELEASE_NOTES_v3.0.0.md` 与 RC03 交付文档（`HANDOFF_TO_GPT.md`、`TEST_REPORT.md`、`KNOWN_ISSUES.md`、`PARITY_MATRIX.md`、`DEVICE_TEST_REPORT.md`、`SECURITY_REVIEW.md`、`PERFORMANCE_REPORT.md`，位于 RC03 交付目录，不随源码仓库分发）。RC04 对齐进展见下节。

---

## 0. RC04 对齐进行中（2027-01-01）

> 状态：**进行中 / 待 Lead 最终冻结**。本节只记录 RC04 对齐的文档与许可进展；各线代码结论以 DS-10..DS-15 报告与 Lead 冻结数据为准，**不代表已完成或已验收**。

### 0.1 当前版本与基线

- Android `com.livetts.android` · versionName `3.0.0` · versionCode `9`（未改版本号）· minSdk 26 / targetSdk 36 · `arm64-v8a` + `x86_64` · 正式签名证书 SHA-256 `93472e06a46509b6762ff995ecdd008d3a81585859e26f54b1ee9b39fe436635`。
- 当前仓库 HEAD 仍为 RC03 冻结 `7ce05847247149b21d86d0f623afc20e3f69b6ab`（tree `f1daff40aab0116e8f964dfff781c18ddd76b5cd`）；RC04 各线在其上并行开发，最终冻结提交 / tree / 测试数字待 Lead 提供。
- 对齐基线：鸿蒙主仓 **Joint-03**（2027-01-01，219 文件，0 漂移）；Joint-04/05/06 为未合并候选（Joint-06 被 P1-01 阻断），不计入「鸿蒙已交付能力」。
- RC03 事实（已验收）：22 类 298 项测试全绿；六时区各 298/298；DS-07 阶段 B 独立验收 PASS（仅 JVM/静态/脚本）；模拟器 AVD livetts_test release 实测（多模型 / 计划预览 / B3 出声 / 授权消耗等）；**真机未验：设备被取走用于其他项目**。
- RC03 独立核实（DS-09）：15 行对照 8 对齐 / 7 部分 / 0 缺失（按行 ≈77%），按功能面约 70%；P1 缺口 = zh 语音、云工具、引导/隐私/法律、真机、发布文档。

### 0.2 RC04 并行线（进行中，最终以各 DS 报告为准）

| 线 | 范围 | 状态 |
|---|---|---|
| DS-10 | 3D bug 修复（范围与结论以 DS-10 报告为准） | 进行中 / 待集成 |
| DS-11 | 中文语音合成（zh G2P + zh VITS / 卡内 zh 语音） | 进行中 / 待集成 |
| DS-12 | 云端联网工具（weather / time / wiki / fx / calc / unit + 隐私同意 + 设置页） | 进行中 / 待集成 |
| DS-13 | 首次引导 + 隐私同意 + 法律页（隐私政策 / 用户协议） | 进行中 / 待集成 |
| DS-14 | B1 LLM 记忆提取、最近对话只读/清空、人设编辑、今日简报完整内容 | 进行中 / 待集成 |
| DS-15 | 主动关怀事件系统 + 设置页、提醒重复类型（每天/每周/工作日/周末/每月） | 进行中 / 待集成 |
| DS-16 | 发布文档与许可对齐（本文件、根 `LICENSE`、`README.md`、`docs/release/RELEASE_NOTES_v3.0.0.md`、`docs/release/THIRD_PARTY_NOTICES.md`、`PARITY_MATRIX` 更新稿、`docs/release/LICENSE_DRAFT.md`/`README_DRAFT.md`/`REPO_CONTENTS.md` 同步说明） | 文档已落盘；待最终数据补记 |

**未列入本轮派工范围（待 Lead 确认）**：PMX 生命感（呼吸/视线/眨眼，`web/pmx-life.js`）、Joint-06 手部/动作库/VMD、多模型首页/角色页入口（CLOUD-01）、连续语音 `stop()` 后自动续听/预取/后台释放、本地 GGUF 性能优化（CX-04）、部分设置页项。

### 0.3 RC04 文档与许可改动（DS-16，2027-01-01）

- **根 `LICENSE` 已落盘**：Apache License 2.0 官方原文，取自 <https://www.apache.org/licenses/LICENSE-2.0.txt>，11,358 字节，LF，无 BOM，SHA-256 `CFC7749B96F63BD31C3C42B5C471BF756814053E847C10F3EB003417BC523D30`，未改写正文（保留官方 `Copyright [yyyy] [name of copyright owner]` 附录占位）。
- **`README.md` 已重写**（原 v2.2.0/versionCode 6 旧文）：当前版本 3.0.0 / 9；功能（多引擎外观、卡内 `.ms` + 内置 ONNX、本地 GGUF、云端多模型 v3、B2/B3、高帧率 30–120/无上限、空间/计划/专注/相册/记忆/日记/迁移、损坏数据隔离恢复）；RC04 对齐进展表（标注进行中）；下载与安装（同签名证书 `93472e06…6635`、versionCode 9 与旧 3.0.0 相同、不同签名需卸载、Android 8.0+、arm64-v8a+x86_64）；自备资产；构建（`gradlew`、`-PlivettsSourceRoot`、资产说明）；已知限制与未验项（真机未验、RC04 进行中、P2/P3 差异）；隐私说明；许可（Apache-2.0 + 第三方不在许可内）；文档/交接链接；安装常见问题。
- **`docs/release/RELEASE_NOTES_v3.0.0.md` 已重写**（原 joint-01 旧稿 175 项/未设备验收）：标题「liveTTS Android 3.0 更新（RC03/RC04）」；RC03 内容（298 项、六时区各 298/298、独立验收 PASS（仅 JVM/静态/脚本）、模拟器 release 实测：多模型/计划预览/B3 出声/授权消耗、真机未验）+ RC04 对齐新增表（DS-10..DS-16，全部标注进行中/待最终确认，不预填数字）；RC04 APK 大小/SHA-256/冻结哈希待 Lead 最终冻结后补记。
- **`docs/release/THIRD_PARTY_NOTICES.md` 已更新**：文件头注明根 `LICENSE` 已落盘（官方原文哈希）；§0 明确第三方（Live2D Cubism SDK/Core 专有、MINDSPORE Lite 2.6.0、ONNX Runtime 1.32.0、角色素材、模型权重、G2P 词典等）**不在** Apache-2.0 内；§1.1 补 MindSpore Lite 2.6.0 AAR、Miuix 0.8.8，补 ONNX Runtime 1.32.0 版本与 llama.cpp 本机树 HEAD `28148b5f…`（1.1.0，以构建时 pin 为准）；§1.2 注明 RC03 天气已移除、当前不访问 Open-Meteo/GeoNames，RC04 DS-12 若引入数据源需按实际更新；§6 待确认清单更新（根 `LICENSE` 已落盘、根 `NOTICE` 未落盘可选、版权人署名待定）。
- **`PARITY_MATRIX.md` 更新稿**：`E:\workspace\rc03-reports\docs-rc04\PARITY_MATRIX.md`（基线改 Joint-03；保留并更新 15 行；补 DS-09 §3 的 16 项未覆盖项 B-1..B-16；每行含鸿蒙参考、RC03 现状 → RC04 目标/进行中、验证级别、差异/未完成；含待 Lead 最终冻结数据补记清单）。**未写入 RC04 仓库**（由 Lead 汇总进最终交付）。
- 同步说明：`docs/release/LICENSE_DRAFT.md` 加「已落地」状态行；`docs/release/README_DRAFT.md` 标注已被根 README 取代（保留历史）；`docs/release/REPO_CONTENTS.md` 加同步说明（Gradle wrapper 现已入库、`.gitignore` 已扩充、根 `LICENSE` 已落盘）。

### 0.4 待 Lead 最终冻结后补记

1. RC04 冻结 HEAD / tree、测试类 / 项数、六时区结果、独立验收判定、模拟器 / 真机证据；
2. DS-10..DS-15 各线最终状态与范围（含未列入项是否纳入）；
3. RC04 新增资产 / 依赖（`zh_dict.json`、zh VITS、云工具数据源等）→ `THIRD_PARTY_NOTICES.md` 与 `NETWORK_POLICY.md`；
4. RC04 APK 文件名 / 大小 / SHA-256、`source.zip` / `changes.patch` 哈希；
5. 根 `NOTICE` 是否落盘与项目版权人署名；应用内「关于 / 开源许可」页是否落地；
6. RC04 验收后重新评估对齐度（本文件与 `PARITY_MATRIX.md` 均不预填百分比）。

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
