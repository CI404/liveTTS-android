# A12 · 端到端串联（收尾一棒）

> 日期：2026-12-12 · 设备：模拟器 `emulator-5554`（Android 13 / API 33 / x86_64 / 4608 MB）
> 模型：`qwen3.5-2b-q4km.gguf`（1221 MB，Q4_K_M）· TTS：HK416 两段式 VITS（ONNX）
> 门禁证据：`docs/wire/a12-gate-evidence.txt`（logcat 原文摘录）、`a12-logcat-emulator.txt`、`a12-logcat-reminder.txt`、同目录截图

---

## 0. 一句话

**首页就是角色**：打开 App 第一眼是 Live2D 立绘，底部一行矮输入框；
一句话进去 → 意图判定 → （没命中）LLM 流式 → 首句完成就出声 + 驱动口型 + 气泡；
模型、TTS、串行编排全部是**进程级单例**，在角色页 / 对话页 / 设置页之间来回切**不会重新加载**。

---

## 1. 信息架构（按用户意见反转）

```
一级  角色页 Character   ← 启动即这里
         ├ 右上角「对话」→ 二级 对话页（完整聊天记录，只有字）
         ├ 右上角「设置」→ 二级 设置页（提醒入口 / 本地模型 / TTS 自检 / 运行环境）
         │                      └ 提醒入口 → 三级 提醒页
         ├ 底部单行输入框（44 dp，直接说话，气泡+声音+口型都在这一页）
         ├ 轻点角色 → 台词库随机一句（气泡 + 动作 + TTS + 口型）
         └ 长按角色 → 打开对话页
```

`MainActivity.Screen` 枚举带 `parent`，`BackHandler` 按层级工作：

| 当前界面 | 返回键行为 |
|---|---|
| 对话页 / 设置页 | 回角色页 |
| 提醒页 | 回**进入它的那一页**（设置页进入 → 回设置；点通知进入 → 回角色页） |
| 角色页（一级） | **不拦截**，交给系统（保持"退出 App"语义） |

> 原来的页级 `showChat/showReminder/showLive2D` 三个布尔已合并成一个 `Screen`。
> lead 修过的「侧滑一下直接退出 App」由这条 `BackHandler` 继续保证（门禁 E 复验）。

**为什么长按进对话页、而不是就地弹输入框**：角色页底部已经常驻一个单行输入框，
就地再弹一层会把 IME、气泡、顶栏三层叠在一起；而且长按天然适合"我要看完整上下文"这个
低频动作。所以：**短句在角色页直接说，长按去对话页看记录**。

### 文本框变矮（用户第二条意见）

| | 改前（`docs/wire/before-chat.png`） | 改后（`docs/wire/a12-10-chat-page.png`） |
|---|---|---|
| 输入框 | `BasicTextField` + `heightIn(min = 40.dp)`，**多行**（长按回车会越撑越高），外面套 Miuix `Card`（上下各 8 dp 内边距） | `singleLine = true` + 固定 `height(44.dp)`，无外层卡片内边距 |
| 发送按钮 | 88 dp 宽（撑满输入区高度） | 64 × 44 dp |
| 整块输入区 | ≈ 80 dp 高 | **44 dp**（uiautomator：按钮节点 132 px → 116 px @density 2.625） |
| 空内容 | 预填「おはよう」 | 占位提示「说点什么…」，发送后清空 |

角色页底部同款：一个 44 dp 单行胶囊 + 发送按钮，不铺满下半屏。

---

## 2. 文件清单

| 文件 | 行数 | 说明 |
|---|---|---|
| `app/src/main/java/com/livetts/android/core/LlmSession.kt` | 542（新增） | 进程级 LLM 会话：模型发现/加载/流式轮询/统计/观察者；单线程 executor；**切页不卸载** |
| `app/src/main/java/com/livetts/android/core/ConversationController.kt` | 711（新增） | 端到端编排：意图 → LLM → ReplyParser → TTS → PCM 包络 → 口型 → 气泡；含 TTS host（`Voice`）与 `Live2DSink` |
| `app/src/main/java/com/livetts/android/chat/ChatScreen.kt` | 310（重写，原 456） | 改成用 `LlmSession`；单行 44 dp 输入框；性能数字压成一行 |
| `app/src/main/java/com/livetts/android/MainActivity.kt` | 864（重写，原 399） | `Screen` 层级 + 角色页（首页）+ 设置页（原首页卡片全搬过来）+ BackHandler + 调试通道 + 提醒 sayProvider 注入 |
| `docs/wire/*` | — | 本文件、门禁证据、logcat、截图、改版前对比图 |

**没动**：`persona/`、`live2d/`、`tts/`、`native/`、`nativellama/`、`reminder/`、Gradle/Kotlin/AGP/BOM 版本。
（`reminder/` 的 `ReminderConfig.sayProvider` 是从 `MainActivity` 注入的 —— 那是它设计好的注入点。）

---

## 3. 线程模型（三个执行者，各管一段）

| 线程 | 归属 | 干什么 | 为什么不能放主线程 |
|---|---|---|---|
| `livetts-llm` | `LlmSession` | `nativeInit` / `nativeGenerate`（阻塞） | 加载 0.6~1.4 s、decode 几十秒 |
| `livetts-llm-poll` | `LlmSession` | 每 25/60 ms 轮询 `nativePartial()` → `onPartial` | 与鸿蒙 `getPartial()` 同构（不用 JNI 回调） |
| `livetts-convo` | `ConversationController` | 一轮的编排：意图、等 LLM、等 TTS | 一轮 3~90 s |
| `livetts-voice` | `ConversationController.Voice` | `synthesize` → 算包络 → `startLipSync` → `play`（播放阻塞到播完） | 合成 0.5~2 s、播放 0.5~4 s |

回调方向：`Sink`（气泡/状态/动作/口型）全部 `Handler(main).post` —— Compose 的
`mutableStateOf` 只能主线程写；Live2D 的 `evaluateJavascript` 也由 `Live2DController`
自己切主线程。

---

## 4. 一次对话的时序（有日志可对账）

```
用户输入 → ConversationController.submit(text)
  ├ IntentRouter.route(text)                      日志：intent=<id> hit=<bool> intentMs=<ms>
  │   ├ hit=true → Live2D.say(ja, zh) + Voice.speak(ja) + 气泡 → 结束（不进 LLM）
  │   └ hit=false ↓
  ├ PersonaPrompts.buildSystem(DEFAULT_PROMPT)     ← 与对话页共用同一份 system（A9 快照边界）
  ├ PersonaPrompts.buildUser(text, 情境)           ← 时间情境进 user，不进 system
  ├ LlmSession.generate(...)
  │   └ onPartial(text)：ReplyParser.parse(partial)
  │        ├ 气泡节流 120 ms 推中文主行
  │        └ jp 首句完整 && != 上次 && 括号已闭合 → Voice.speak(jp)   ← 只念第一句
  │   └ onDone(raw)：收尾（没念过的最后一句也念 + zh 兜底显示）
  └ Voice.speak：TtsText.split（≤40 字整段）→ synthesize → PCM RMS 包络(20 ms/格)
              → Live2D.startLipSync(env, 20) → play（音频与口型同一份 PCM）
```

口型包络算法（`ConversationController.envelopeOf`）：每 20 ms 取 RMS（441 采样 @22050 Hz）
→ 按本句最大值归一化 → `v^0.65` 感知曲线 → <0.08 归零 → 末格强制 0。
长度与音频严格同长（`env.size × 20 ms ≈ pcm.size / 22050`），页面按 `performance.now()` 自推进，
所以**推一次就够**（不是每帧过桥）。

---

## 5. 五道门禁（详细 logcat 见 `a12-gate-evidence.txt`）

| 门禁 | 结论 | 关键证据 | 截图 |
|---|---|---|---|
| **A 切页不卸载** | ✅ | 全进程 `init:` 1 次、`model loaded:` 1 次；设置→角色→对话→角色 四次切页 `loads=1`、`loadMs=617` | `a12-01-character.png` `a12-02-settings.png` `a12-03-chat.png` `a12-11-back-home.png` |
| **B 意图优先** | ✅ | `intent=time hit=true intentMs=7`；该时间窗内 `generate` 0 次；`played 87040 samples in 3901 ms` | `a12-07-intent-time.png` |
| **C 出声 + 口型** | ✅ | raw `ふん、遅いね。\|\|\|哼，太迟了嘛。(`；首句合成 1159 ms / 播放 2669 ms；`startLipSync=2`、`ParamMouthOpenY` 0→0.924→…→0 | `a12-12-llm-streaming.png`（流式中半句气泡） |
| **D 轻点说话** | ✅ | `tap head: key=wait ja="少し待ってて。"` → 气泡 + `playMotion=1` + `played 24832 samples in 3132 ms`；`lip.max=1` | `a12-09-tap-speaking.png` |
| **E 返回键** | ✅ | `back: Chat -> Character` / `back: Settings -> Character`；pid 2632 → 2632；一级不拦截 | `a12-11-back-home.png` |

---

## 6. 一次完整对话的耗时分解（模拟器 2B，Live2D 正在渲染）

「おはよう」→ 首句出声 + 口型（两次不同的轮次，取同一进程的两份日志）：

| 阶段 | 实测 | 说明 |
|---|---|---|
| 意图判定 | **0 ~ 11 ms** | 纯正则，命中就 0 延迟（门禁 B 那条 7 ms） |
| LLM prefill（首轮，建快照） | **15335 ms** | `warm=build`：71 token 系统段 prefill 后存快照 |
| LLM prefill（后续轮） | **11571 ~ 16391 ms** | `warm=fallback`（见遗留 1：A9 复用失效） |
| 首字延迟 | **11572 ~ 15385 ms** | ≈ prefill + 1 token |
| decode | **4891 ~ 4952 ms/token** | ⚠ 模拟器特有，见下 |
| 首句完成（够念了） | **35227 ~ 45194 ms** | 第 6 个 token 才凑出「。」与 `\|\|\|` |
| 首句 TTS 合成 | **984 ~ 1159 ms** | g2p 0 / t2d 58~88 / align 2~8 / **mel2wav 916~1055 ms**；RTF≈1.6~1.8 |
| 播放 | **566 ~ 2669 ms** | 音频 0.60~0.66 s；模拟器音频 sink 有时慢于实时 |
| **一轮墙钟总计** | **70682 ~ 88744 ms** | `[wire] turn done (llm)` 的 `total=` |

### 6.1 decode 为什么这么慢（重要，别当成产品数字）

同一个模拟器上，A8/A11 在**对话页**（无 WebView）实测 `prefill 3901 ms / decode 86~93 ms/token`；
本次在**角色页**（Live2D WebView 软件渲染）是 **4891 ms/token，慢 52 倍**。
`top -H` 证据：`Chrome_InProcGp` 常驻 ~100% CPU（SwiftShader 软件 WebGL），
4 个 llama 线程 + WebView 一起抢 4 个 vCPU；3 GB 时还会 swap（见遗留 2）。
**真机有 GPU，不适用这组 decode 数字。**

### 6.2 可与鸿蒙/真机直接对比的部分

| 指标 | 本次模拟器 2B | 真机 4B（`docs/perf/REAL_DEVICE_BASELINE.md`） | 鸿蒙 4B |
|---|---|---|---|
| prefill（每轮全量） | 11.6 ~ 16.4 s（慢在模拟器） | **7.4 ~ 9.4 s** | 2.9 ~ 3.3 s（有 warm 快照） |
| decode | 4.9 s/token（WebView 抢核） | **111 ~ 130 ms/token** | 244 ~ 294 ms/token |
| TTS 合成 RTF | 0.42 ~ 1.75 | **0.40** | 同量级 |
| 意图判定 | 0 ~ 11 ms | 同（纯 Kotlin 正则） | 同 |

结论：**接线本身不引入额外开销**（意图 7 ms、TTS 与 PCM 包络同一份数据、口型不过桥），
模拟器上的慢完全是"软件 WebGL + 4 vCPU"的环境税。

---

## 7. 提醒台词（做了，但有界面缺口）

- **已接**：`MainActivity.onCreate` 里把 `ReminderConfig.sayProvider` 注入成
  `PersonaPrompts.buildSystem(DEFAULT_PROMPT)` + `LlmSession.generate`，
  返回 `日本語|||中国語`；主线程调用会被**拒绝**并打日志（避免 ANR），调用方必须在工作线程。
- **只在"生成内容"时跑**：provider 唯一入口是 `ReminderUi.generateContent()`
  （保存路径、响铃路径都不碰它 —— 铁律 3）。
- **实测**（走 reminder 自己的入口 `ReminderUi.generateContent(slot, sayProvider)`）：
  `kind=morning` → `いいの、遅い。|||好，太晚了。`，`source=已用当前人格生成`，耗时 73 s（模拟器 2B）。
- **卡点（需要 lead/提醒模块的人决定）**：`reminder/ReminderScreen.kt` **没有"生成内容"按钮**
  —— `ReminderUi.generateContent()` 写好了但界面一处都没调它。要真正让用户点到，需要在
  提醒页加一个按钮（`reminder/` 是只读作用域，我没改）。加按钮时请：
  ① 在后台线程调 `ReminderUi.generateContent`（它是同步的，主线程会 ANR）；
  ② 只在按钮点击时调，保存/响铃不要调。
  为了证明这条链路是通的，我加了 debuggable-only 的探针：
  `adb shell am start -n com.livetts.android/.MainActivity --es livetts.debug.reminderline morning`。

---

## 8. 遗留问题与建议（含我为了跑通做的妥协）

1. **A9 的 warm 快照在本链路第二轮起失效（最大性能问题，native/ 归 A9）**
   日志：`warm: restore verification failed (tokens=71 pos=70..70 want=70), falling back to full prefill`。
   `llama_state_seq_set_data` 之后 `llama_memory_seq_pos_min/max` 只剩 `[70,70]`，
   校验（`native/llama_jni.cpp:565-576`）判失败 → 每轮全量 prefill。
   真机上这是 **7.4 s vs 1.5~2 s** 的差。建议 A9 复查：是本 llama.cpp 版本 `seq_set_data`
   不恢复位置元数据，还是校验过严（若 cell 内容其实正确，校验口径要改）。
   *我没有改 `native/`。*
2. **模拟器环境**：原 AVD 是 `-memory 3072`，模型 + TTS + WebView 一起会 swap
   （decode 一度 5.6 s/token，`MemFree 132 MB`）。我重启成 **4608 MB** 后降到 ~4.9 s/token。
   建议把 `scripts/emulator.ps1 -MemoryMb 4608` 作为默认（脚本不在我作用域，未改）。
   另外模拟器原来是 `-no-audio`：AudioTrack 缓冲没人消费，连续播第二条会
   `write returned 0`。我改成**带音频**启动（去掉 `-no-audio`）后才稳定。
3. **TTS 短文本整段合成**（`ConversationController.Voice.speak`）：≤40 字不再按句切分。
   这本来就是 `TtsText` 文档推荐的用法（模型自己处理停顿最自然），同时规避了上面
   `-no-audio` 的连续写入问题。**不要**退回"每句一段"。
4. **2B 模型质量**：中文输入「你好」实测会跑成中文旁白
   （raw `(眯起双眼，眼神里带着几分慵懒和不耐烦) 午后的阳光很刺眼。|||哼，正午的太阳最毒`，
   日语槽里没有日语）→ `TtsEngine` 合成拿到 `.` 一个音素，**正确地拒绝了出声**（没有假成功），
   气泡照常显示中文。这是 A11 已记录的 2B「中文溢出」，产品目标是 4B（鸿蒙侧 4B 为 0 次/20）。
   门禁 C 因此用「おはよう」取证（同一条 LLM 链路）。
5. **`zh` 缺失时的兜底翻译没有启用**：`ReplyParser.TRANSLATE_SYSTEM` 那条路会换 system →
   让 A9 快照重建，代价太大；现在 `zh` 为空时气泡直接退化为日语主行（`Live2DController.say`
   自带这个行为）。要接的话建议等 A9 快照问题修好后再开。
6. **口型包络与播放的对齐**：`startLipSync` 在 `play()` 之前推给 JS，中间差一次
   AudioTrack 建轨/写入（实测 < 50 ms）。模拟器音频 sink 慢时这段差会被放大
   （0.66 s 音频播了 2.7 s，包络提前走完 → 后半段嘴是闭的）。真机 `play == 音频时长`（A10 实测），
   不受影响。要严格对齐需要 `AudioOut` 暴露"真正开始播放"的时刻（`tts/` 只读）。
7. **`playMotion("TapHead")` 在资产里没有对应动作组**：JS 日志
   `Cannot start motion at "TapHead"[0] because it's already failed in loading`。
   调用是发生了（`calls.playMotion=1`），但卡里没有这个动作组。属资产/A10 侧，
   建议换成卡里实际存在的组名（或按模型 motions 动态取第一个）。
8. **调试通道（debuggable-only）**：`MainActivity` 支持
   `--es livetts.debug.screen chat|settings|reminder|character` 与
   `--es livetts.debug.chat <一句话>`（走与手打完全相同的 `ConversationController.submit`），
   因为 `adb shell input text` 打不进中文。release 包里这段是死代码。
9. **语音预热**：进角色页会 `ConversationController.warmVoice()`（幂等，~0.9 s）+ `LlmSession.ensureLoaded()`，
   这样第一次打字就能出声；代价是启动时多两个后台任务。
10. **未做**：LLM 输出的第二句及之后不念（`ReplyParser` 只取首句，与 A11 契约一致）；
    对话页不发声（只显示文字，性能数字保留）；设置页没有"网络行为/关于"（不属于本轮）。

---

## 9. 复现命令（模拟器）

```powershell
# 0) 构建 + 安装（JAVA_HOME 必须指向仓库里的 JDK21）
$env:JAVA_HOME = (Resolve-Path E:\liveTTS-Android\jdk\jdk-21).Path
cd E:\liveTTS-Android; .\gradlew.bat :app:assembleDebug --console=plain
adb -s emulator-5554 install -r app\build\outputs\apk\debug\app-debug.apk

# 1) 先禁用输入法（规矩 6）
adb -s emulator-5554 shell ime disable com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME

# 2) 启动（首页就是角色，模型/TTS 自动预热）
adb -s emulator-5554 shell am force-stop com.livetts.android
adb -s emulator-5554 shell am start -n com.livetts.android/.MainActivity

# 3) 门禁 B：意图优先
adb -s emulator-5554 shell am start -n com.livetts.android/.MainActivity --es livetts.debug.chat 现在几点
# 4) 门禁 C：LLM 端到端（2B 在模拟器上要 1~1.5 分钟）
adb -s emulator-5554 shell am start -n com.livetts.android/.MainActivity --es livetts.debug.chat おはよう
# 5) 门禁 D：轻点（坐标来自 uiautomator dump，别硬编码太久）
adb -s emulator-5554 shell input tap 540 900
# 6) 门禁 E：对话页 → 返回
adb -s emulator-5554 shell input keyevent 4
# 7) 提醒台词探针
adb -s emulator-5554 shell am start -n com.livetts.android/.MainActivity --es livetts.debug.reminderline morning

# 取证（禁止 logcat -c，用 --pid 分进程）
$p = (adb -s emulator-5554 shell pidof com.livetts.android).Trim()
adb -s emulator-5554 logcat -d -v time --pid=$p
```

截图/日志都落在 `docs/wire/`；本文件里引用的行号与日志均可对账。

---

## 10. 第二轮（真机反馈后的结构性修复，2026-12-12 01:40~01:44）

证据：`docs/wire/a12-real-evidence.txt`（真机 53abbb42 / 小米 15 / 4B），截图 a12-22 / a12-27 / a12-28。

### 10.1 Live2D 提成常驻层（用户："返回角色页又要重新加载模型"）

根因：`Live2DView` 原本在 `CharacterScreen` 内部，而后者只在 `screen == Character` 时组合 →
每次切页 WebView 被销毁，回来重新解析 10 MB `model_data.js`，用户看到的就是"又加载了一遍"。

改法（`MainActivity.setContent`）：
``
Box {
    Live2DView(...)              // 整个 Activity 唯一一份，永不随页面销毁
    when (screen) {
        Character -> CharacterOverlay(...)   // 透明覆盖层：只有顶部按钮 + 底部输入
        Chat/Settings/Reminder -> 各自不透明 Scaffold 盖在上面
    }
}
``
- 非角色页 `ConversationController.setUiHidden(true)` → 渲染暂停（两条暂停原因取"或"：
  生成中 / 不在角色页），回来恢复；
- 角色覆盖层**无背景色**，点击穿透到下面的 WebView（轻点/长按照旧）。

验收（pid 25567 全量日志）：**onPageStarted = 1 / phase=LOADING = 1 / READY in = 1**，
之后 角色→对话→返回→设置→返回 全部没有第二次加载。
`render paused=true (gen=false ui=true)` / `false` 各出现两次（对话页、设置页）。

### 10.2 长按改成"就地互动"（用户："长按变成全屏对话，不接受"）

`ConversationController.longPressReaction`：气泡（LineBank 一句）+ `playMotion` + `setMood`，
**不导航、不念**（念会打断当前流程；完整对话只走右上角「对话」按钮）。
日志：`long-press head: key=tap_head ja="な、なに？" zh="什、什么？" -> motion=TapHead mood=shy
(bubble only, no TTS, no navigation)`，LIPTRACE `moods:["shy"], playMotion=1, setMood=1, sayBi=1`。

### 10.3 渲染暂停接入 A10 的正式接口

`Live2DSink.setRenderPaused` 优先 `window.vits.setRenderPaused(bool)`，没有就退回
`__probe.app.ticker.stop()/start()`。两轮实测先走 ticker 兜底（`"ticker:stop"`），
A10 的接口进资产后自动切成 `"vits:true"` / `"vits:false"`，**不用改我的代码**。

### 10.4 播放不再被拖长（每句一个新 AudioTrack）

真机实测"第一条正常、后面几条被拖长 2~3 倍"（0.86 s 音频播了 2.87 s）。`AudioOut` 复用同一个
`AudioTrack`（flush+stop+write+play），第二次起播放头推进明显变慢。改成**每句新建一个
`AudioOut`、播完 close 释放音轨**，并让播放线程跑在 `THREAD_PRIORITY_AUDIO`：
`0.279 s→237 ms` / `1.591 s→1560 ms`（≈音频时长，连续两轮稳定）。

### 10.5 真机两轮数字（同一进程 pid 709）

| 轮 | 输入 | prefill | decode | warm | TTS 合成 | 播放 | 首字 |
|---|---|---|---|---|---|---|---|
| 1 | 你好呀 | **10420 ms** | **120 ms/token**（n=15） | build | 282 ms | 0.279 s→**237 ms** | 10421 ms |
| 2 | 今天好累 | **4383 ms** | **154 ms/token**（n=18） | **snapshot**（reuse=71） | 1521 ms | 1.591 s→**1560 ms** | 4384 ms |

- 对照上一版同一台真机：`decode 178 ms/tok`、`played 1.672 s→3674 ms`、`warm=build/fallback`。
- decode 154 ms 那一轮的 TTS 合成（1521 ms）与 decode 尾部完全重叠（RTF 0.96），不重叠时是 118~120 ms。
- `llm system: bytes=139 hash=242053508 (constant)` 两轮一致 —— 动态时间只进 user 段。
- ORT 显式压到 `intra=2 / inter=1`（A2 默认 intra=4，与 llama 4 线程在 8 核上互踩）。
- 口型：`startLipSync=1`、`ParamMouthOpenY` 0→0.971→0，暂停/恢复切换后正常。

### 10.6 首页

模型状态那一行已删（只保留 Live2D 未就绪时的加载提示；模型/耗时/上一轮数字都在设置页）。
截图 `a12-22-real-home.png`。
---

## 11. 第三轮：fewshot 位置核实 + 情境行压缩（真机，2026-12-12 01:50~01:54）

- **fewshot 已经在 system 里**（`PersonaPrompts.buildSystem` 默认 `withFewshot=true`），A9 的 77-token 快照已覆盖它：`llm system: chars=150`（DEFAULT 56 + fewshot 81 + 天气行 13）、`warm: built tokens=77`、`reuse=77`。不需要再挪。
- 真正吃 token 的是 **user 段的情境行**：full 26 字符 ≈ 19 token → time `今は午前。` 5 字符 ≈ 4 token。
- 实测（同进程、同输入、只改情境）：full prompt=114/new=37/**prefill 3.05~3.20 s**；time prompt=99/new=22/**prefill 1.99~2.06 s**；none prompt=95/new=18/**prefill 1.53 s**。
- 拆分：情境 ≈19 / JNI 固定开销 ≈14 / 输入 ≈3~4 token。**Kotlin 侧到顶 ≈1.5 s**，≤1.0 s 要 A9 动那 14 token 的模板。
- 默认切到 `ContextMode.TIME`；天气那句挪进 system 开头（固定内容，落快照，第 2 轮起免费）。质量对比见 `docs/wire/a12-context-evidence.txt`：没有系统性退化，NONE 明显变差。
- 调试开关：`--es livetts.debug.context full|time|none`。
