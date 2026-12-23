# 人格编辑 · 能力总览 · 三个用户开关（Android 对齐鸿蒙 2.0.1 的扩展批次）

本文件记录 Android 端本批次的落盘格式、优先级、行为边界、与鸿蒙的差异、验收线索与已知限制。

范围：

- **人格编辑**：按角色卡作用域的自定义人格 override（参考鸿蒙 `PersonaEdit.ets` 的 override 文件思路，按 Android 多卡结构拆分）；
- **能力总览页**：用户原则「用户一定要知道自己能开什么能关什么」——每项能力有真实状态、一句话说明、开关或入口；
- **三个用户开关**：静音（不朗读）、触摸互动、启动时恢复上次页面；
- **首次 AI 语音提示**：仍由设置页与 `PrivacyConsent` 管理，本批只在能力总览里复用同一真相源再给一个 Switch。

不在本批：外置 Live2D 模型库 / bindings、气泡时长与 TTS 同步、版本号（仍 1.0.1）、flavor 拆分、
TTS 资产 / G2P / ONNX、鸿蒙参考工程。

> 鸿蒙参考工程只读；静音、触摸互动、启动时恢复上次页面、能力总览页是 **Android 端按用户原则新增** 的，
> 鸿蒙没有对应页面/开关，不要把它们说成「对齐鸿蒙某页」。人格 override 的文件位置与作用域也与鸿蒙不同（见 §6）。

---

## 1. 新增 / 改动文件

| 文件 | 说明 |
|---|---|
| `app/src/main/java/com/livetts/android/core/persona/PersonaOverrides.kt` | 按卡作用域的人格 override 落盘 + 优先级纯函数（新） |
| `app/src/main/java/com/livetts/android/persona/PersonaPromptAssembler.kt` | system prompt 里人格正文的拼装纯函数（从 `ConversationController.systemPromptFor` 抽出，逐字节等价） |
| `app/src/main/java/com/livetts/android/core/controls/UserControls.kt` | 三开关 + 上次页面的存储 `ControlsStore` 与进程缓存 `UserControlsState`（新） |
| `app/src/main/java/com/livetts/android/core/controls/RestorePolicy.kt` | 启动恢复的纯规则：可恢复页面白名单、非法值回退、恢复时机条件（新） |
| `app/src/main/java/com/livetts/android/core/controls/CapabilityText.kt` | 能力总览的标题常量与状态文案纯函数（新） |
| `app/src/main/java/com/livetts/android/ui/PersonaEditScreen.kt` | 人格编辑三级页（新） |
| `app/src/main/java/com/livetts/android/ui/CapabilityOverviewScreen.kt` | 能力总览三级页（新） |
| `app/src/main/java/com/livetts/android/core/CardStore.kt` | `applyActive` 按 `override > 卡内 persona.txt > 内置默认` 把最终文本交给 `ConversationController.setCardPersona` |
| `app/src/main/java/com/livetts/android/core/ConversationController.kt` | 人格来源标签；`setCardPersona` 清 system 缓存；`Voice` 静音闸门（speak / playFiller / prefetchFillers / ensureAsync / maybePlayVoiceNotice）；system prompt 改调纯函数拼装 |
| `app/src/main/java/com/livetts/android/MainActivity.kt` | `Screen.PersonaEdit` / `Screen.CapabilityOverview`；设置页两个入口 + 人格来源 summary；触摸门控；页面切换记录「上次页面」；进入 MAIN 的恢复规则；saved state；调试页名扩展；提醒台词生成改用生效人格 |
| `app/src/test/java/com/livetts/android/core/persona/PersonaOverridesTest.kt` | 16 项：优先级 / trim / 作用域隔离 / 路径安全 / 上限 / 无 BOM / 写失败 / 删失败 |
| `app/src/test/java/com/livetts/android/core/controls/UserControlsTest.kt` | 13 项：默认值 / 持久化 / 读改写不互相覆盖 / 坏文件与非法字段 / 读改写失败 / 上次页面 |
| `app/src/test/java/com/livetts/android/core/controls/RestorePolicyTest.kt` | 5 项：白名单（并断言与 `Screen` 枚举同步）/ 非法值 / 关闭 / 恢复时机条件 |
| `app/src/test/java/com/livetts/android/core/controls/CapabilityTextTest.kt` | 8 项：标题常量（uiautomator 文案）与各状态分支 |
| `app/src/test/java/com/livetts/android/persona/PersonaPromptAssemblerTest.kt` | 6 项：override / 卡人格 / 默认路径都进入最终 system；`/no_think` 语义不变；预填正文与默认/override 一致 |

没有新增第三方依赖（测试继续只用既有的 JUnit 4 与 `org.json`）。

---

## 2. 人格编辑（按角色卡作用域的 override）

### 2.1 落盘位置与作用域

```
filesDir/persona_overrides/<scope>.txt      UTF-8、无 BOM、无结尾换行；内容 = trim 后的人格原文
```

| 当前激活 | `scope` | 文件 |
|---|---|---|
| 某张角色卡（`CardStore` 的 `manifest.id`） | 卡片 id（必须匹配 `^[a-z0-9_-]{1,32}$`） | `persona_overrides/hk416.txt` |
| 无角色卡（内置 / 默认） | `PersonaOverrides.DEFAULT_SCOPE = ".default"`（保留名，合法卡 id 不能以点开头） | `persona_overrides/.default.txt` |

- **不写进 `filesDir/cards/<id>/`**：那是 `CardStore` 管理的目录（导入 / 替换可能整目录覆盖），也不放进 `persona/`（人格模型 gguf 的目录）。
- **不是单一全局 override 文件**：每张卡各自一个文件，切卡天然隔离，恢复某张卡的默认不会影响其他卡或默认作用域。
- 路径安全：`scopeForCard()` 对空 / 非法 id 一律回落 `.default`；`fileFor()` 只接受 `.default` 或 `^[a-z0-9_-]{1,32}$`，并检查 `canonicalFile.parentFile == persona_overrides/`。`..`、`/`、`\`、盘符、点号、超长、空串都返回 `InvalidScope` / `null`，绝不触碰磁盘。
- `.default` 与 Memory 的隐藏目录 `.builtin` 是两套东西，互不相关。

### 2.2 优先级与生效链路

```
effectivePersona = override（trim 非空） > 卡内 persona.txt（trim 非空） > 内置中性默认
```

由纯函数 `PersonaOverrides.resolveForController(override, cardPersona)` 决定（`PersonaOrigin.OVERRIDE / CARD / DEFAULT`）。

```
冷启 / 切卡 / 人格保存 / 恢复默认
  → CardStore.applyActive(context)
      active == null: LineBank.configure(null); scope=.default; override=read(filesDir, .default)
                      → setCardPersona(override 或 null, OVERRIDE / DEFAULT)
      active != null: LineBank.configure(card.dir); scope=card.id;
                      override=read(filesDir, scope); cardPersona=读 card.personaFile trim 非空
                      → setCardPersona(override ?: cardPersona ?: null, 对应 origin)
  → ConversationController.setCardPersona(text, origin)
      文本变了 → systemCache.clear()，下一轮 systemPromptFor() 用新文本重建
      （文本没变只更新 origin 标签并记日志；不发不必要的缓存失效）
  → systemPromptFor() = PersonaPromptAssembler.buildSystem(有效人格, ...)
  → LlmSession.generate(system, user) → native 按 system 字符串指纹拒绝旧 warm 快照
```

所有消费方都吃 `cardPersona`（已替换为 override）：

- **角色页本地对话**：`ConversationController.systemPrompt` → `systemPromptFor` → `LlmSession.generate`；
- **对话页 `ChatScreen`**：直接 `ConversationController.systemPrompt`（只有文字，不出声），无旁路；
- **云端对话**：`CloudLlm.init` 的 `personaProvider = { ConversationController.cloudPersonaPrompt() }`；`cloudPersonaPrompt()` = `cardPersona ?: PersonaPrompts.DEFAULT_PROMPT`；
- **设置页 → 提醒 → 生成内容**（提醒台词生成）：`MainActivity.generateReminderLine` 由原来的 `buildSystem(DEFAULT_PROMPT)` 改为 `buildSystem(ConversationController.cloudPersonaPrompt())`，与角色回复同一个人格来源。

### 2.3 保存 / 失败 / 长度 / 恢复默认

- **保存**：`PersonaOverrides.save(filesDir, scope, raw)`：
  1. `raw.trim()`；为空 → `SaveResult.Empty`（不写盘）；
  2. `text.length > 4000` → `SaveResult.TooLong(length)`（不写盘；上限按 `String.length`，即 UTF-16 码元数）；
  3. 校验 scope → 目标目录 `persona_overrides/` 不存在则 `mkdirs()`；
  4. 在 `persona_overrides/` 下写同目录临时文件 `.<scope>.txt.tmp-<nano>`（UTF-8 无 BOM、无结尾换行）→ `flush` + `fd.sync()` → 优先 `Files.move(REPLACE_EXISTING, ATOMIC_MOVE)`，不支持则非原子 `Files.move(REPLACE_EXISTING)`；
  5. 任一步抛错 → 删除临时文件、返回 `SaveResult.WriteFailed(reason)`，盘上原内容不被破坏。
- **UI 语义**（`PersonaEditScreen`）：
  - 成功：更新来源行；状态行（主色）显示「已保存并立即生效（N 字）。下一轮会重建人格缓存，首次回复会稍慢。」；随后 `CardStore.applyActive(context)` 立刻应用。
  - `Empty` / `TooLong` / `InvalidScope` / `WriteFailed`：状态行用 `colors.error`（红字）显示失败原因；**不**显示「已保存」、不改来源行、不应用。
  - 编辑框内继续改动会清掉上一次状态提示，避免「已保存」与框内新草稿不一致。
- **恢复默认**：`PersonaOverrides.delete(filesDir, scope)`：
  - `Deleted` / `Absent`（文件本来就不存在，等同默认）→ `CardStore.applyActive(context)` 按「卡内人格 / 内置默认」重算；编辑框回填当前实际生效文本；状态行「已恢复默认人格（当前使用角色卡人格，N 字 / 当前使用内置中性人格）」；
  - 删除失败（`Failed`，如目标不是普通文件 / 被占用 / `delete()` 返回 false）或非法 scope → 红字报错「恢复失败：…」；**不**改编辑框、**不**显示成功、不应用，原 override 继续生效；
  - 只动当前作用域文件，其他卡与默认作用域不受影响。
- **编辑页预填**（进入页面时解析一次）：
  - 有 override → override（trim 后）；
  - 否则当前卡 `persona.txt`（trim 后非空）；
  - 否则 `PersonaPrompts.NEUTRAL_PERSONA_BODY`（`あなたは親切で簡潔な会話相手。`，即本地默认分支实际使用的人设正文）。
  - 保存写出的就是框内文本 trim 后的同一段；保存/恢复后「框内文本 = 交给本地与云端的人格正文（不含程序另加的格式、`/no_think`、防幻觉与 few-shot 规则）」。
  - 关于未保存 override 时的默认值：本地默认分支 = `PersonaPrompts.NEUTRAL_PERSONA_BODY`（`ConversationController.PERSONA_BODY` 现在直接引用它）+ 程序规则 + `/no_think`，编辑框预填的正是这句人设正文；云端默认 = `PersonaPrompts.DEFAULT_PROMPT`（第一行与 `NEUTRAL_PERSONA_BODY` 逐字相同，另含双语格式说明与 `/no_think`，与鸿蒙 `DEFAULT_PROMPT` 同句）。两者是同一中性人设。本地默认分支不直接用 `DEFAULT_PROMPT` 是合规批次为规避 4B 把「右は漢字」理解成「两边都写汉字」的既有决策，本批不改；因此预填用 `NEUTRAL_PERSONA_BODY`，用户原样保存预填文本时，本地生成的 system 与原有默认分支实质一致（仅 few-shot 前多一个换行），不会把那条格式句误写进本地默认。用户保存任意 override 后，本地与云端都以该文本为唯一人格正文（+ 各自程序规则），不存在「框里显示模板、实际用另一句」的情况。
- **参考模板小字**：编辑页底部卡片标题「参考模板（内置中性人格）」，正文为 `PersonaPrompts.DEFAULT_PROMPT`（含双语格式说明与 `/no_think`），带「填入框中」按钮（只改草稿、不保存；须再点「保存人格」才生效）。它是 Android 内置中性人格常量，不是鸿蒙 `PersonaEdit.DEFAULT_PERSONA` 的逐字拷贝（第 2 行文案不同），页面上明确标注「参考模板」且不会自动生效。
- **不含「人格模型选择」**：本地模型仍在 设置 → 本地模型 里选择/加载；本页只编辑人格文本。
- **日志（供验收观察）**：
  - `LivettsWire`: `card persona -> N chars (source=OVERRIDE|CARD) ...`；文本未变时为 `card persona unchanged (...)`；
  - `LivettsCard`: `applyActive: ... persona=N chars source=OVERRIDE ... override=N cardPersona=M scope=...`；
  - `LivettsPersonaEdit`: `persona saved: scope=... chars=N active=...` / `persona reset: scope=... result=...`；
  - `LivettsPersona`: 读写 / 删除失败（`PersonaOverrides.logger`）。

---

## 3. 三个用户开关（+ 上次页面）

### 3.1 唯一存储：`filesDir/user_controls.json`

代码：`core/controls/UserControls.kt`（纯 Kotlin + `org.json`，JVM 可测）。

```json
{"version":1,"voice_muted":false,"touch_interaction":true,"restore_last_screen":false,"last_screen":"Settings"}
```

| 键 | 类型 | 默认值 | 语义 |
|---|---|---|---|
| `voice_muted` | Boolean | `false` | 静音（不朗读）；默认正常朗读 |
| `touch_interaction` | Boolean | `true` | 轻点 / 长按角色互动；默认开启 |
| `restore_last_screen` | Boolean | `false` | 启动时恢复上次页面；默认每次从角色页开始 |
| `last_screen` | String（可选） | 无 | 上次停留的页面枚举名（运行状态，不是用户开关） |

- **写入**：`ControlsStore.update()` 在当前锁内「读 → 改 → 写」整份文件（避免切页面记录和拨开关互相覆盖其他字段）；临时文件 + `fsync` + 原子替换（失败回退非原子替换）；任何失败返回 `false`，不更新 `UserControlsState` 内存值。
- **读取**：文件不存在 → 默认值；空文件 / 坏 JSON / 非普通文件 / 读异常 → 全部按默认值，并经 `ControlsStore.logger`（`MainActivity` 注入 `Log.w("LivettsControls", ...)`）记录；**某个字段缺失或类型不对 → 该字段按默认值并记录日志**（不静默沿用错误值，也不从字符串猜布尔）。缺省方向固定为：不静音、可互动、不恢复。
- **进程缓存**：`UserControlsState`（`@Volatile voiceMuted / touchInteraction / restoreLastScreen`）。`MainActivity.onCreate` 最前面调用 `UserControlsState.load(filesDir)`；之后所有修改走 `setVoiceMuted` / `setTouchInteraction` / `setRestoreLastScreen`：只有写盘成功才更新内存并返回 `true`。热路径（朗读入口、触摸回调）零 IO 读取。
- **跨进程持久**：文件在应用私有 `filesDir`；新进程 `load()` 读盘恢复。
- 文件路径不依赖 `SharedPreferences`，测试直接注入临时目录。

### 3.2 静音（`voice_muted`，默认 `false`）

**接入点**：`ConversationController.Voice`（所有角色朗读的唯一出声 worker）。

| 入口 | 静音时的行为 |
|---|---|
| `Voice.speak(context, jp)` | 方法入口与 worker 任务入口都检查静音：直接返回（不切句、不增 `pending`、不排队）；worker 已排队但尚未开始的任务被丢弃并在 `finally` 扣减 `pending`（`awaitIdle()` 立即返回）；已开始的段播完后，后续段检查静音即 `break` |
| `Voice.playFiller(context)` | 入口与 worker 入口检查；静音返回 `null`，不取缓存、不排队、不播放；`longPressReaction` 回落调用的 `Voice.speak` 同样被拦截 |
| `Voice.prefetchFillers(context)` | 静音直接跳过（不预合成）；worker 内每个词合成前再检查；静音退出时复位 `fillerPrefetchStarted`，取消静音后 `warmVoice()` 可补预合成 |
| `Voice.ensureAsync(context)` | 静音直接跳过（不建 TTS 引擎、不做 `warmUp` 合成）；worker 内再检查一次 |
| `Voice.maybePlayVoiceNotice(context)` | 静音直接返回 `false`：不播提示、不写 `ai_voice_notice.txt`；取消静音后若仍未播过且开关开，下一次真正朗读前按原规则补播一次 |
| `Voice.speakSegment` / `startLipSync` | 静音时不会到达（无 `startLipSync`，无口型残留）；正在播的一段自然播完（包络末格为 0，闭嘴） |

覆盖的角色朗读路径：本地 LLM 流式回复（`onPartial` 首句 / `onDone` 收尾句）、云端流式回复（`onSentence` / `onDone`）、轻点台词 `tapSpeak`、长按语气词与 LLM 反应 `longPressReaction`、主动问候 `sayProactive`、意图直答（时间/天气/提醒确认等 `Voice.speak`）、NL 提醒确认、无模型 / 云端失败 / 云端未就绪等提示句、提醒台词（`ReminderConfig.sayProvider` 生成的台词文本本身不被静音影响；朗读它的路径也走 `Voice`）、首次 AI 语音提示。这些路径全部经由 `Voice.speak` / `playFiller` / `maybePlayVoiceNotice`，没有第二个 `TtsEngine` / `AudioOut` 使用者。

**静音不影响**（仍照常）：

- 文字气泡、`ChatScreen`（本来就只有文字，不出声）、最近对话 / 历史；
- 记忆与日记 / 关系状态 / 最近心情（`MemoryRecorder.recordTurn`、`observeMood` 等在 `Voice` 之前/之外执行）；
- 提醒通知（系统通知、闹钟 `setAlarmClock` 铃响）与提醒重排；
- 对话 `busy` / `pending` / `generating` 状态复位：`speak` 在入口返回时不增加 `pending`，在 worker 丢弃时 `finally` 扣减，`awaitIdle(20s/30s/60s)` 立即返回；
- 设置页的 **TTS 设备自检（出声）**：`TtsDeviceSelfTest` 直接 `TtsEngine.create().say()`，不经过 `ConversationController.Voice`，不受静音影响（属于诊断工具，不是角色朗读）；
- 语音输入、联网请求、模式选择等。

**切换生效时机**：写盘成功后立即更新 `UserControlsState.voiceMuted`（volatile）。下一次调用 `speak` / `playFiller` 起生效，无需重启；已经在播的那一段不硬停。取消静音时能力总览页调用 `ConversationController.warmVoice(context)` 重新预热引擎与语气词缓存（若之前在静音下启动而跳过）。

**写失败**：`UserControlsState.setVoiceMuted` 返回 `false` → UI 保持原 Switch 状态并在顶部红字提示，内存值不变。

### 3.3 触摸互动（`touch_interaction`，默认 `true`）

**接入点**：`MainActivity` 的 `Live2DView(... onTapZone / onLongPressZone)` 两处回调（Live2D WebView 的 `vitsHost.onTap/onLongPress` → `Live2DView` → 这两处，是角色区域触摸的唯一业务入口）。

- 关闭时：两处回调只打一行 `Log.i(TAG, "tap zone=... ignored (touch interaction disabled)")` / `long-press ... ignored`，不调用 `ConversationController.tapSpeak` / `longPressReaction` → 无台词、无语气词、无 LLM 实时反应、无心情变化、无 TTS。
- 仍可正常使用：底部输入框与发送（`submit`）、右上角「对话」按钮 → `ChatScreen`、右上角「设置」按钮、设置内所有入口。静音与触摸互不影响（触摸关 + 静音开：点击角色完全无反应；触摸开 + 静音开：有气泡与动作，无声音）。
- `Live2DTestActivity`（调试自测页）不经过该门控，属于测试工具。
- **写失败**：保持原 Switch 状态，红字提示；内存值不变。

### 3.4 启动时恢复上次页面（`restore_last_screen`，默认 `false`）

**记录**：`MainShell` 中 `LaunchedEffect(current)`（仅 `AppPhase.MAIN` 的组合内有）在每次页面变化时调用 `UserControlsState.recordLastScreen(context.filesDir, current.name)`，把页面枚举名写入 `last_screen`。记录与 `restore_last_screen` 开关无关：始终更新。

- 隐私闸门（`GateRoot` / `PrivacyGateScreen`）、闸门里打开的 `LegalScreen`（`legalOverlay`）、首次引导（`OnboardingRoot`）都不在 `MainShell` 中，**不会被记录为上次页面**。
- 从未进入 MAIN 就退出（未同意 / 未完成引导）不产生页面记录（新装用户默认值下不恢复，落点为角色页）。
- 首次引导点「去设置导入」：落点显式为 Settings，并阻止本次从盘上恢复。

**冷启动恢复规则**（`MainActivity.enterMain` + `RestorePolicy`）：

1. `onCreate` 先 `UserControlsState.load(filesDir)`，读 `restore_last_screen` 与 `last_screen`。
2. 隐私闸门 / 首次引导永远先于恢复：只有进入 `AppPhase.MAIN` 且通过 `ComplianceSession.route` 判定后，才在 `enterMain()` 里做恢复。
3. `RestorePolicy.shouldRestoreFromDisk(enabled, hasSavedInstanceState, restoreConsumedInProcess, explicitTarget)` 必须全满足：
   - `restore_last_screen == true`；
   - 没有 `savedInstanceState` 里的 MAIN 页面（见下文「Activity 重建」）；
   - 本进程尚未消费过恢复判定（`restoreConsumedInProcess`，静态标记，冷启动 = 新进程 = false，判定一次后置 true）；
   - 本次不是显式目标（`finishOnboarding` 传 `allowRestore = false`）。
4. 读取 `last_screen`，`RestorePolicy.targetName(stored, enabled = true)`：
   - 合法且非 `Character` 的白名单页面 → 恢复它（`screen.value = target`）；三级页的返回链仍走 `Screen.parent`；若恢复的是 `Reminder`，`reminderParent` 置为 `Settings`（与从设置进入一致）；
   - 已删除 / 非法枚举名 / 空白 / `Character` → 不恢复，落点 `Character`。
5. 之后再按原顺序处理 `pendingIntents`（onCreate 的 intent、或同意前/引导前缓存的 intent）：`handleReminderIntent`（通知 intent → `Reminder`，`reminderParent = Character`）与 `handleDebugIntent`（`livetts.debug.screen` / `livetts.debug.chat` 等）**优先于**恢复结果——恢复先应用，intent 后覆盖。
   - `debug.chat`：`screen = Character` + `pendingChatText`，不会被恢复页吃掉；
   - 提醒通知 intent：`Reminder`，返回目标是 `Character`（既有逻辑不变）。
6. 关闭 `restore_last_screen`：`UserControlsState.lastScreenForRestore()` 直接返回 `null`，`RestorePolicy.targetName(..., enabled=false)` 也返回 `null` → 总是 `Character`。**已存值保留但忽略**；注意落点为 `Character` 后，`LaunchedEffect(Character)` 会按「页面切换照常记录」把 `last_screen` 更新为 `Character`（即用户当前停留的就是角色页）。重新开启后按最近一次停留页面恢复。
7. 切卡、切换静音/触摸/提示开关都不改变「上次页面」记录与恢复行为。

**Activity 重建（旋转 / 深色 / 进程回收）**：

- `AndroidManifest.xml` 的 `MainActivity` 声明了 `configChanges="orientation|screenSize|screenLayout|keyboardHidden|uiMode"`，旋转与深色切换本来就不重建 Activity，页面不会回到存储值。
- 若 Activity 真的被重建（例如进程在后台被回收后系统带 `savedInstanceState` 恢复、或其它配置变更）：`onSaveInstanceState` 只在 `phase == MAIN` 时保存 `screen.value.name` 与 `reminderParent.name`；`onCreate` 若读到 `savedScreen` 则直接恢复该页面并置 `hadSavedInstanceState = true`，`enterMain()` 不再从磁盘恢复。之后到达的 intent（`onNewIntent` / `pendingIntents`）仍可覆盖。
- 若同进程重建但没有 `savedInstanceState`：`restoreConsumedInProcess == true`，同样不重读盘。
- `restoreConsumedInProcess` 是 `MainActivity` 伴生对象里的 volatile 标记，只在进程内生效；新进程（冷启动）重新开始一次判定。

**恢复白名单**（`RestorePolicy.RESTORABLE_SCREENS`，必须与 `Screen` 枚举同步维护）：`Character`、`Chat`、`Settings`、`Reminder`、`Memory`、`Proactive`、`CloudLlm`、`CloudToolsSettings`、`Legal`、`PersonaEdit`、`CapabilityOverview`。

**日志（供验收观察）**：`LivettsShell`: `restore last screen: "PersonaEdit" -> PersonaEdit` / `restore last screen: none/invalid (...) -> Character` / `restore last screen skipped: enabled=... savedState=... consumed=... explicitTarget=...`。

**写失败**：切换开关时若 `UserControlsState.setRestoreLastScreen` 返回 `false` → 保持原 Switch 状态并红字报错；页面切换记录失败只记 `Log.w(TAG, "record last screen failed: ...")`（不打断导航、不弹红字）。

---

## 4. 能力总览页（`Screen.CapabilityOverview`，parent = `Settings`）

入口：设置页最顶部 `SmallTitle("能力")` → `Card` → `BasicComponent(title = "能力总览", summary = "有哪些能力、现在开/关了什么、在哪里改 —— 都在这里")`；原有设置入口（提醒、云端对话、联网智能、角色形象、语音输入、角色卡、记忆、本地模型、TTS 自检、AI 生成与语音提示、关于与法律条款、运行环境）全部保留。

页面结构（`SmallTopAppBar("能力总览")` + `Column.verticalScroll` + `Card` + `BasicComponent` + `SmallTitle`；Switch 用 Miuix `Switch`，与设置页「首次 AI 语音提示」写法一致）：

| 分组 | 项 | 控件 | 真实状态来源 | 入口 |
|---|---|---|---|---|
| 对话与联网 | 本地模型对话 | 只读信息 | `LlmSession.status`（`addObserver` 实时刷新）：`state.name` / `modelName` / `error` → `CapabilityText.localModelStatus` | —（文案提示：模型在「设置 → 本地模型」选择/加载；本地模式离线，需要 GGUF） |
| | 云端对话 | 跳转 | `InferenceMode.isCloud(context)`；`CloudLlm.get(context).configured()/currentConfig().privacyAccepted/ready()` → `cloudLlmStatus`（本地模式 / 云端模式 · 已就绪 / 未配置 / 未同意云端隐私说明 / 未就绪） | `Screen.CloudLlm` |
| | 联网智能工具 | 跳转 | `CloudTools.currentConfig()`（`enabled && privacyAccepted`）→ `cloudToolsStatus`（已开启 / 已关闭 / 已关闭（需同意隐私说明）） | `Screen.CloudToolsSettings` |
| 语音与互动 | 语音朗读 | Switch（`checked = !voiceMuted`） | `ControlsStore.read(filesDir).controls`，写走 `UserControlsState.setVoiceMuted` | — |
| | 首次 AI 语音提示 | Switch | `PrivacyConsent.isVoiceNoticeEnabled(filesDir)`（与设置页同一文件 `ai_voice_notice_enabled.txt`、同一默认开语义）；已播状态 `PrivacyConsent.voiceNoticeDone(filesDir)`；写走 `PrivacyConsent.setVoiceNoticeEnabled` | — |
| | 触摸互动 | Switch | `controls.touchInteraction`，写走 `UserControlsState.setTouchInteraction` | — |
| 关怀与记忆 | 主动关怀 | 跳转 | `ProactiveController.getConfig()`：`greetingEnabled` / `eventEnabled` → `proactiveStatus`（主动问候开启/关闭 · 随机小事件开启/关闭） | `Screen.Proactive` |
| | 角色提醒 | 跳转 | `ReminderStore.load(context)`：`slots.count { it.enabled }`（系统里当前确实启用的时段提醒数）+ `pending.count { !it.expired() }`（未来一次性提醒数）；`error != null` 时显示读取异常 → `reminderStatus` | `Screen.Reminder`（`reminderParent = Settings`） |
| | 记忆与日记 | 跳转 | 文案如实说明：只存在本机，可在面板里逐条删除或清空 | `Screen.Memory` |
| 界面与启动 | 启动时恢复上次页面 | Switch | `controls.restoreLastScreen`，写走 `UserControlsState.setRestoreLastScreen` | — |
| 始终开启、不可关闭 | AI 生成内容标识 | 只读信息 | 常量 `PrivacyConsent.AI_LABEL`（本地/内置回复）与 `PrivacyConsent.AI_LABEL_CLOUD`（云端回复）；角色页实际显示由 `ComplianceGate.aiLabelFor(cloudMode, lastReplyEngine)` 按当前模式与最近回复来源切换，持续显示、不可关闭 | — |

- 每项 = 标题 + 「当前：…」状态 + 一句话说明。
- 顶部提示条：任一开关写失败 → 红字（`colors.error`）显示 `保存失败：无法写入「…」开关，请检查存储空间后重试（开关保持原状态）`，对应 Switch 保持原状态（本地 state 不更新、`UserControlsState` 内存值不变）；成功 → 显示已保存说明。
- `首次 AI 语音提示` 与设置页两处读写同一个 `PrivacyConsent` 文件：离开一页再进另一页时两页都从文件重新读取（`when(current)` 分支切换会重新组合），状态一致。
- 底部：「这些开关只保存在本机；详细数据见隐私政策。」+「查看隐私政策与法律条款」→ `Screen.Legal`。
- 标题常量在 `CapabilityText.TITLE_*`（uiautomator 可读的可见 Text）：「本地模型对话」「云端对话」「联网智能工具」「语音朗读」「首次 AI 语音提示」「触摸互动」「主动关怀」「角色提醒」「记忆与日记」「启动时恢复上次页面」「AI 生成内容标识」。

### 4.1 设置页的人格编辑入口

`SmallTitle("角色卡")` 的卡片内、当前角色卡/人格来源文字下方新增 `BasicComponent(title = "人格编辑", summary = "当前：自定义人格（N 字） / 角色卡人格（N 字） / 默认中性人格 · 自定义人格只覆盖当前角色卡（无卡时覆盖默认人格），不改角色卡文件")`。summary 由 `PersonaOverrides.summary(read(filesDir, scopeForCard(activeId)), 卡内 persona.txt trim 非空)` 实时计算（从编辑页返回设置页会重新组合并重读）。

人格编辑页（`Screen.PersonaEdit`，parent = `Settings`）：

- 顶部返回箭头回设置页；系统返回键由 `MainActivity.BackHandler` 按 `Screen.parent` 回设置页。
- 说明文字：决定说话方式与性格；只覆盖当前作用范围；`日本語|||中文` 双语格式、`/no_think` 与防幻觉规则由程序自动追加，不需要写；保存后返回角色页立即生效、下一轮重建人格缓存首次回复稍慢。
- 当前生效来源行 + 作用范围（角色卡「name」/ 默认）。
- 多行 `OutlinedTextField`（`weight(1f)`，内部滚动；IME 弹出时自动隐藏次要说明与模板卡片，给输入区让位）。
- 字数行「字数（去首尾空白）：N / 4000」；超限变红并提示「超出上限，无法保存」。
- 状态行（成功主色 / 失败 `colors.error`）。
- 按钮：「恢复默认」「保存人格」。
- 底部参考模板卡片（非 IME 状态可见）。

---

## 5. 调试 / 验收线索

- 仅 debuggable 构建生效的 `livetts.debug.screen` 现支持（大小写不敏感）：
  `character|home`、`chat`、`settings`、`reminder`、`memory`、`proactive`、`cloudllm|cloud`、`cloudtools|cloudtoolssettings|tools`、`legal`、`personaedit|persona`、`capabilityoverview|capabilities|capability`。
  既有 `debug.chat`、`debug.card`、`debug.cardimport` 等不变。
- 日志 tag 速查：`LivettsShell`（tap/long-press/restore/record 失败/页面切换）、`LivettsWire`（`speak skipped (voice muted)`、`filler skipped (voice muted)`、`ai voice notice skipped (voice muted)`、`card persona -> ...`、`tap done: ... tts=none`）、`LivettsControls`（读写失败/非法值）、`LivettsPersona`（人格文件读写失败）、`LivettsPersonaEdit`（保存/恢复）、`LivettsCard`（applyActive）。
- 文件速查（`adb` 仅在验收端使用；本批未操作任何真机/模拟器）：`filesDir/persona_overrides/<id>.txt`、`filesDir/persona_overrides/.default.txt`、`filesDir/user_controls.json`、`filesDir/ai_voice_notice_enabled.txt`、`filesDir/ai_voice_notice.txt`。

---

## 6. 与鸿蒙 2.0.1 的差异

| 项目 | 鸿蒙 2.0.1 | Android 本批 |
|---|---|---|
| 人格 override 文件 | 单一 `filesDir/persona_override.txt`（全应用一份） | 按卡作用域 `filesDir/persona_overrides/<cardId>.txt` + 默认作用域 `.default.txt` |
| 切卡隔离 | 无（单文件全局） | 每张卡独立；默认作用域独立；恢复/删除只影响当前作用域 |
| 人格编辑里的「人格模型」 | 有「人格模型」入口/选择 | Android 已有「设置 → 本地模型」，本页不重复做模型选择 |
| 人格编辑页预填/默认 | 框内显示 `DEFAULT_PERSONA` 模板；未保存时首页实际使用 `DEFAULT_PROMPT` | 预填当前生效文本（override → 卡人格 → `NEUTRAL_PERSONA_BODY`，即本地默认分支实际使用的人设正文）；保存后生效文本 = 框内 trim 文本（+ 程序规则）；`DEFAULT_PROMPT` 仅作参考模板标注并可一键填入草稿 |
| 保存生效 | AppStorage `personaOverride` → 首页刷新 | `PersonaOverrides.save` + `CardStore.applyActive` → `setCardPersona` 清 system 缓存，本地/云端下一轮用新人格；warm 快照由 native 按 system 指纹重建 |
| 恢复默认 | 删除单文件 + 回填 | 删除当前作用域文件 + `CardStore.applyActive` 重算（卡内人格 / 内置中性）；删除失败如实报错 |
| 空/长度限制 | 空拒绝；无明确长度上限 | trim 后空拒绝；≤ 4000 字符（UTF-16 码元）；超出红字报错且不写盘 |
| 静音（voice_muted） | **无**（Android 新增） | `user_controls.json` + `UserControlsState` + `ConversationController.Voice` 唯一闸门 |
| 触摸互动（touch_interaction） | **无**（Android 新增） | `MainActivity` 两处触摸回调门控 |
| 启动恢复上次页面（restore_last_screen） | **无**（Android 新增） | `user_controls.json.last_screen` + `RestorePolicy` + `onSaveInstanceState` |
| 能力总览页 | **无**（Android 新增） | `ui/CapabilityOverviewScreen.kt`，设置页顶部入口 |

---

## 7. 测试与构建

- `gradlew.bat assembleDebug -PlivettsSourceRoot=E:/liveTTS --console=plain` → `BUILD SUCCESSFUL`，`app-debug.apk` 约 **224.45 MB**（与基线一致；未提交构建产物）。
- `gradlew.bat test --console=plain` → `BUILD SUCCESSFUL`：
  - `testDebugUnitTest`：**418** 项 / 0 失败 / 0 错误 / 1 跳过
  - `testReleaseUnitTest`：**418** 项 / 0 失败 / 0 错误 / 1 跳过
  - 合计 **836** 项 / 0 失败 / 2 跳过（基线 740 项；本批新增 48 项 × 2 变体 = 96 项）
- 新增测试全部为纯 JVM 单测（不联网、不依赖 Android 运行时）：
  - `PersonaOverridesTest` 16 项；`UserControlsTest` 13 项；`RestorePolicyTest` 5 项；`CapabilityTextTest` 8 项；`PersonaPromptAssemblerTest` 6 项。
- 既有合规 / 引导 / 闸门 / 人格解析 / 云端 / 记忆 / 提醒测试全部保持通过，未改动任何既有断言。
- 未新增第三方依赖；版本号仍 `1.0.1`（`versionCode = 3`）。

---

## 8. 已知限制与取舍

1. **静音只拦角色朗读**：不拦系统通知 / 闹钟铃声（提醒到点由系统通知与 `setAlarmClock` 发声，静音只影响角色语音），也不拦设置页 TTS 设备自检（诊断工具，独立 `TtsEngine`，会出声）。若希望静音也压住系统提醒通知声音，需要另开需求并处理 Android 通知渠道/闹钟语义，本批未做。
2. **静音时正在播的那一段不硬停**：AudioTrack 阻塞写，硬停会让口型/包络错位；切换静音后「下一次朗读」起不再合成或播放（多段台词的后续段也会被丢弃）。
3. **静音下启动时不做 TTS 预热**：因此静音期间首次取消静音后的第一次朗读会现场创建 TTS 引擎（慢一次）；能力总览页取消静音时会主动 `warmVoice()`，角色页或其它入口若有需要可在下一次朗读时懒加载。
4. **启动恢复只认白名单**：以后新增 `Screen` 枚举项时若忘记加入 `RestorePolicy.RESTORABLE_SCREENS`，该页不会被恢复（按角色页回退，不会崩溃）。`Reminder` 恢复后返回目标统一为 `Settings`（通知进入时仍是 `Character`）。
5. **恢复开关关闭时的 `last_screen`**：关闭后不读取记录，但页面切换仍更新记录；落点角色页后该记录就是 `Character`（符合「上次停留的页面」定义）。文档与 UI 提示均按此描述。
6. **Activity 重建**：旋转/深色由 `configChanges` 消化不重建；系统带 `savedInstanceState` 重建时以保存的页面为准（不再读盘），`restoreConsumedInProcess` 防止同进程再次恢复。若进程被杀后由 launcher 以全新任务冷启（无 saved state），按 `last_screen` + 开关恢复。
7. **按卡 override 与卡生命周期**：override 不随卡片目录覆盖；重新导入同一 `id` 的卡会继续沿用该 `id` 下的旧 override（需要用户在人格编辑页恢复默认或改写）。本批未做卡片删除/重命名，不存在遗留清理问题。
8. **人格编辑的「恢复默认」语义**：恢复的是「卡内自带人格或内置中性人格」，不是某个通用模板；卡片没有 `persona.txt` 时即内置中性人格。编辑页把「恢复默认」的说明写在参考模板卡片中，避免歧义。
9. **默认人格的两种载体**：见 §2.3 最后一点——本地未保存 override 时用 `NEUTRAL_PERSONA_BODY`（= `ConversationController.PERSONA_BODY`）+ 程序规则，云端默认用 `DEFAULT_PROMPT`（第一行同为 `NEUTRAL_PERSONA_BODY`，多出格式说明与 `/no_think`）；人格编辑页的预填取二者共同的人设正文 `NEUTRAL_PERSONA_BODY`，`DEFAULT_PROMPT` 只作参考模板。保存任意 override 后本地/云端都只用该 override 文本（+ 规则）。本批没有改动合规批次的默认 prompt 行为（`PERSONA_BODY` 常量值不变，只改为引用 `PersonaPrompts.NEUTRAL_PERSONA_BODY`）。
10. **读取异常**：`PersonaOverrides.read` 在 override 不是普通文件 / 读失败时记 `LivettsPersona` 日志并回落下一优先级（卡人格 / 内置默认）；`ControlsStore` 读失败 / 字段非法时记录 `LivettsControls` 日志并按默认值（不静音、可互动、不恢复）。没有在能力总览 UI 上常驻展示存储损坏警告（日志可见）。
11. **本批未做**：外置 Live2D 模型库 / bindings、气泡时长 TTS 同步、版本号改动、flavor 拆分、TTS 资产/G2P/ONNX 改动、修改鸿蒙参考工程；也没有进行任何真机/模拟器操作（构建 + 单测由本端完成，真机/模拟器验收由 lead 执行）。
