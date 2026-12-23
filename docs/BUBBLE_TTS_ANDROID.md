# Android 角色气泡显示时长跟随 TTS 播放结束（对齐鸿蒙 2.0.1）

> 语义铁律（与鸿蒙 `docs/BUBBLE_TTS_SYNC.md` 相同）：
> **有语音可对齐时，气泡一直显示到语音真正播完；文本估算只用于没有任何语音可对齐时的兜底；
> 任何超时 / 兜底 / 隐藏路径都不调用 interrupt / stop / requestStop，绝不截断语音。**
> 唯一真相 = 语音播完事件（Android：`AudioOut.playBlocking` 返回后的 worker finally）。
>
> 范围：`app/src/main/assets/live2d/compat.js`（JS 接管）、
> `app/src/main/java/com/livetts/android/core/bubble/BubbleSync.kt`（纯状态机）、
> `ConversationController.kt` / `Live2DController.kt`（宿主接线）、
> `scripts/verify-bubble-tts.cjs`（离线校验）、`BubbleSyncTest.kt`（JVM 单测）、本文档。
> **未改**：共享 Web 资产 `app.js` / `style.css` / 引擎、鸿蒙工程、其他仓库、版本号、flavor、TTS/LLM 链路。

---

## 1. 根因

- 构建时 `stageExternalAssets` 把共享 `web/app.js` 拷进 APK（不在本仓库、构建期只读拷贝）。
- `app.js` 的 `showBubble(text, sub)`（第 75–106 行）在末尾写死：
  ```js
  if (bubbleTimer) { clearTimeout(bubbleTimer); }
  bubbleTimer = setTimeout(function () { wrap.classList.add('hidden'); }, 4200);
  ```
  `bubbleTimer` 是 IIFE 私有变量；`window.vits.say / sayBi / sayAccum` 全部走 `showBubble`。
- `app.js` 在挂载 `window.vits` 之前用**裸 `setTimeout`** 调度这个 4200ms；页面 `index.html` 的顺序是
  `probe.js → ../web/app.js → compat.js`，因此 `compat.js` 运行时可安全包裹 `window.vits.*`。
- 旧行为：声音多长、合成多慢都与气泡无关，4.2s 后必隐藏 → 长句 / 流式多句「气泡先消失、声音还在说」。
- 唯一一处绕过 `window.vits.*` 的 `showBubble` 是 `app.js` 长按反馈 `longPressAt()` 里的
  `showBubble('嗯…？', '')`（4.2s 原生定时器保留；见 §4 / §6）。

## 2. JS 接管（`compat.js`，不改 `app.js`）

`compat.js` 在 app.js 之后加载、每次页面加载都执行；先安装 `window.__bubbleTts`，再走原有的
「无内置角色」适配逻辑（原逻辑原样保留，包括空状态 `vitsHost.onReady()`）。

### 2.1 吞掉哪个 timeout

- 包裹 `window.vits.say / sayBi / sayAccum`（存在才包；已包过带 `__bubbleTtsWrapped` 标记，不二次包裹）。
- 仅在这三个函数**同步执行期间**（`depth > 0`），把 `setTimeout(fn, 4200)`（`Number(ms) === 4200`）
  丢弃并返回 `0`；其它 delay（4199 / 4201 / 100 / 120 / 长按定时器等）原样透传。
- 进入包裹函数时临时替换 `window.setTimeout`（Node vm 等 `globalThis !== window` 的环境同时替换
  `globalThis.setTimeout`），`finally` 里恢复原引用；`depth` 计数支持嵌套调用。
- 三个入口之外的 `setTimeout(..., 4200)` 不受影响；`app.js` 的 `clearTimeout(bubbleTimer)` 也不需要改
  （`bubbleTimer` 变为上一次被吞后返回的 `0`，下次 `if (bubbleTimer)` 自然跳过）。
- 安装幂等：`window.__bubbleTts.installed && __vits === window.vits` 时直接复用同一 API 对象；
  页面重载由浏览器重新加载 app.js + compat.js（新 window、新 `vits`）自动重装。
- 安装时向 `console.info` 打一行 `bubble-tts: takeover installed (say,sayBi,sayAccum)` →
  logcat 里是 `LivettsLive2D: JS LOG: ...`（每次页面加载一次，不刷屏）。

### 2.2 `window.__bubbleTts` API

| API | 作用 |
| --- | --- |
| `installed` | 恒 `true`（供宿主 / 诊断探测） |
| `version` | `1` |
| `hide()` | 给 `#bubble` 加 `hidden`、移除 `#bubble` 的 `data-main`；清 `#bubble-text` 的 `textContent`（清掉主行/副行/AI 生成标识）与 `data-main` / `data-sub`；返回 `true`。无 DOM 也安全 |
| `visible()` | `#bubble` 存在且不含 `hidden` 类时为 `true` |
| `info()` | `{installed, visible, wrapped: [...], shows, swallowed, hides}`（诊断 / lead 用 `--es livetts.debug.eval` 读取） |

`Live2DController.hideBubble()` 执行 `window.__bubbleTts && window.__bubbleTts.hide()`，
走既有主线程就绪队列（未就绪时排队，就绪后补发）；**只改 DOM，不触碰语音 / 生成**。

> 已知影响：任何绕过宿主状态机直接调 `Live2DController.say/sayBi/sayAccum` 的入口
> （`Live2DTestActivity`、debug 广播 `DEBUG_SAY`、debug eval 里手写 `window.vits.sayBi(...)`）
> 的 4200ms 自动隐藏同样被吞掉，气泡会一直显示到下一次宿主气泡替换 / 宿主隐藏 / 页面重载。
> 这些都不是业务路径；业务路径全部经 `ConversationController.bubble()` 进状态机。

## 3. Host 状态机（`core/bubble/BubbleSync.kt`）

纯 Kotlin、无 `android.*` 依赖；可注入时钟 / 调度器 / 渲染器 / 日志器，JVM 单测直接驱动。
**线程约定**：所有事件都由 `ConversationController` 按发生顺序 `post` 到主线程串行处理
（`Handler(Looper.getMainLooper())`）；定时器回调也在主线程；状态机内部不加锁、无竞态。

### 3.1 字段

| 字段 | 含义 |
| --- | --- |
| `token` | 每次 `show()` / `hide()` / `ui-hidden` 自增；隐藏定时器捕获排程时 token，旧轮 / 被替换 / 已隐藏的回调全部失效 |
| `visible` | 宿主认为页面上当前有气泡 |
| `uiHidden` | 非角色页：`show()` 被抑制、立即隐藏当前气泡、不排任何隐藏任务；回角色页不复活旧气泡 |
| `activeSpeech` | 已真正进入语音队列、尚未 audio-end 的语音 id 集合（`LinkedHashSet`，重复入队忽略） |
| `bubbleSpeech` | 属于**当前气泡**的语音 id：`show()` 时仍在途的 + show 之后入队的 |
| `bubbleHadAudio` | 当前气泡对齐的语音里，是否至少有一段真的出声并播完（`hadAudio=true`） |
| `holds` | 正在产出回复 / 气泡的流程数（`runTurn` / `sayProactive` / `tapSpeak` / `longPressReaction`） |
| `hideTimer` / `hideReason` | 唯一隐藏定时器（`audio-end` 或 `fallback`）及其原因；新排程 / 隐藏 / `holdBegin` / 语音入队都会取消它 |
| `shownAt` / `bubbleChars` / `fallbackMs` | 最近一次 show 的时刻、兜底字数、兜底时长（日志与重排用） |

### 3.2 事件与规则

```
show(jp, zh):
  token++ ; 取消旧定时器 ; 重算 chars / fallbackMs ; shownAt = now
  bubbleSpeech = activeSpeech（当前在途语音对齐到新气泡）; bubbleHadAudio = false
  if uiHidden: 不渲染、不排计时，日志 suppressed by=ui-hidden
  else: renderer.show(jp, zh)
        if pending == 0 && holds == 0: 排 fallback（无语音兜底）

speechQueued(id):            # Voice.speak 入口 / playFiller 入队处（静音 / 空文本 / 合规拦截提前返回时不会调用）
  activeSpeech.add(id) ; if visible: bubbleSpeech.add(id) ; 取消旧定时器（如兜底）

speechEnded(id, hadAudio):   # worker finally，AudioOut.playBlocking 返回之后
  if id 不在 activeSpeech: 忽略（重复 / 旧代次）
  if visible && id ∈ bubbleSpeech && hadAudio: bubbleHadAudio = true
  if pending > 0: return
  if !visible || uiHidden || holds > 0: return（hold 结束时再按同样规则排）
  if bubbleHadAudio: 排 audio-end [+150ms]
  else: 排 fallback [fallbackMs]

holdBegin(): holds++ ; 取消当前隐藏定时器（不隐藏旧气泡，也不碰语音）
holdEnd():   holds = max(0, holds-1)
             if pending == 0 && holds == 0 && visible && !uiHidden:
                bubbleHadAudio ? audio-end +150ms : fallback

setUiHidden(true):  token++ ; 取消定时器 ; 清 bubbleSpeech / bubbleHadAudio ; renderer.hide()（幂等）
                    visible=false；此后 audio-end 只扣 pending，不排隐藏；show 只更新 token、不渲染
setUiHidden(false): 仅恢复允许显示；不重排、不复活旧气泡

定时器到点(token, reason):
  token 不等 / !visible / uiHidden → 丢弃（不隐藏、不重排）
  pending > 0 || holds > 0 → timer-blocked（不隐藏、不重排；由之后的 audio-end / holdEnd 重排）
  否则 hide(reason): token++ ; visible=false ; renderer.hide() ; 日志 hide ... by=reason
```

隐藏原因只有四类：
1. **`audio-end`**（有语音时唯一合法隐藏）：最后一段在途语音 `speechEnded(hadAudio=true)`，且
   `pending==0 && holds==0` 后延迟 150ms（`AUDIO_END_GRACE_MS`）。
2. **`fallback`**（无语音可对齐的文本兜底）：`max(2000ms, 字数 × 180ms)`，上限 20s；
   到点仍复查 `pending==0 && holds==0`，否则绝不隐藏。
3. **`ui-hidden`**：`setUiHidden(true)` 立即 hide（只隐藏 DOM，不打断语音）。
4. **`replace`**：新气泡覆盖旧气泡时不调用 `hide()`（避免闪烁），旧定时器被 `token++` 作废，
   `show` 日志带 `replace=1`。

**没有任何最大时长 / failsafe 定时器**：有语音时只等 audio-end；若 `AudioOut.playBlocking` 极端情况下
永不返回，气泡会保留到下一次替换 / `ui-hidden`（与鸿蒙一致的有意取舍，绝不用超时去猜语音是否结束）。

### 3.3 文本兜底口径

- 字数 = **中文主行 + 日语副行去掉空白后的字符总数**（英文 / 数字 / 标点都算 1）；空白指
  `' '`、全角空格 `\u3000`、`\n`、`\r`、`\t`。与鸿蒙 `bubbleCharCount(zh, ja)` 同口径。
  气泡主/副行正是 `zh`、`jp` 两段（`zh` 空时主行显示 `jp`；`zh` 非空时主行 `zh`、副行 `jp`），
  所以直接按 `zh + jp` 计数（`Live2DController.say` 的 `mainText/subText` 是同一份文本）。
- `fallbackMs = min(20000, max(2000, chars × 180))`；例：0–11 字 → 2000ms；12 字 → 2160ms；
  20 字 → 3600ms；112 字及以上 → 20000ms。
- 兜底从「气泡可见且 `pending==0 && holds==0`」起算：
  - show 时即空闲 → 从 show 起算；
  - show 时有 hold（无语音）→ 从 `holdEnd` 起算（完整 TTL）；
  - 入队语音结束但没真的出声（`hadAudio=false`：静音竞态 / 合成空 / 播放异常）→ 从该 audio-end 起算。

### 3.4 audio-end 挂点与顺序保证（`ConversationController.Voice`）

- **入口**：`Voice.speak()` 在静音 / 空文本等提前返回**之后**、`worker.execute` **之前**：
  `speechId = nextBubbleSpeechId(); bubbleSpeechQueued(speechId)`（`main.post`）。
  静音（`voice_muted`）、合规拦截、空文本在入口就返回 → 不会入队 → 自然走无语音兜底。
- **结束**：`worker.execute` 的任务 `finally`，在 `AudioOut.playBlocking` 返回（全部 `TtsText` 切段 +
  首次 AI 语音提示 `maybePlayVoiceNotice` 都已完成）之后：
  `bubbleSpeechEnded(speechId, hadAudio)`（`main.post`），**然后**才执行原来的
  `synchronized(lock) { pending -= segments.size; lock.notifyAll() }`。
  `hadAudio = 本次 speak 的任一段真的把非空 PCM 送进 AudioOut 并正常返回`
  （`speakSegment` 仅新增 `Boolean` 返回值；合成空 / 异常 → `false`）。
- **顺序**：`speech-ended` 的 `main.post` 发生在 `notifyAll` 之前；`runTurn` 的 `awaitIdle` 被唤醒后
  `finally` 里的 `holdEnd` 排在其后 → 主线程队列里一定是 `speech-ended` 先于 `hold-end`。
  `speechQueued` 在 `worker.execute` 之前 post → 同一 id 的 `queued` 必先于 `ended`。
- **filler**：`Voice.playFiller()` 取到缓存 PCM 后、`worker.execute` 之前 `bubbleSpeechQueued`；
  worker 的 `finally` 里 `bubbleSpeechEnded(speechId, hadAudio)`（`hadAudio = playMs > 0`，
  遵守合规检查 / 静音守卫的提前返回也走 finally，`hadAudio=false`）。
  `longPressReaction` 先 `playFiller`（已入队）再 `bubble(filler, …)`：show 时该语音已在
  `activeSpeech`，自动对齐到当前气泡；首次 AI 语音提示在同一 worker 任务内、pending 未归零时播放，
  所以气泡同样等到提示音 + 语气词都播完。
- **未改**：`Voice.pending` / `awaitIdle` / `speechGen` / `resetTurn` / 静音拦截 / 合规守卫 /
  `TtsEngine` / `AudioOut` / `LlmSession` 的语义与实现；只增加了 id 计数、两个通知钩子与
  `speakSegment` 的 `Boolean` 返回值。没有给 `AudioOut` 加任何 stop/interrupt 能力。

### 3.5 hold 接线（产生气泡的流程全覆盖）

所有 `bubble()` 调用点都在下面四个流程内（见 §4 清单），统一用「外壳 + try/finally」最小侵入：

| 流程 | 接线 | 覆盖内容 |
| --- | --- | --- |
| `runTurn` | 拆为 `runTurn`（`bubbleHoldBegin()` → `try { runTurnBody(...) } finally { bubbleHoldEnd() }`）+ 原函数体改名为 `runTurnBody` | NL 提醒失败 / 确认、意图直答、`runCloudTurn` 全部（onSentence/onDone/失败/提示）、本地流式 `attemptLlm`（onSentence/onDone/格式兜底/空回复/NO_MODEL/云端未就绪/refused） |
| `sayProactive` | convo 任务里 `bubbleHoldBegin()`；`finally` 里 `bubbleHoldEnd()` | 主动问候：bubble → speak → awaitIdle |
| `tapSpeak` | convo 任务里 `bubbleHoldBegin()`；`finally` 里 `bubbleHoldEnd()` | 轻点台词：bubble → speak → awaitIdle |
| `longPressReaction` | 拆为外壳 + `longPressReactionBody`，同步段 `holdBegin → try/finally → holdEnd` | 语气词 / 兜底台词气泡 + `playFiller`/`speak`；若随后 `submit()`，`runTurn` 自己的 hold 接力 |

`setUiHidden(hidden)`：先 `onMain { bubbleSync.setUiHidden(hidden) }`（主线程直接执行，否则 post），
再走原有 `pausedByUi` / `applyRenderMode()` 逻辑（渲染暂停行为不变）。
`MainActivity` 的 `LaunchedEffect(current)` 已在 `current != Screen.Character` 时调 `setUiHidden(true)`，
未改 UI 代码。

`ConversationController.stop()`：保持原语义（只 `LlmSession.stop()` + `CloudLlm.stop()`），
**没有**加隐藏/打断：正在播的语音由 audio-end 收尾；刚显示的内容由各流程 finally 的 hold-end /
兜底收尾。`Live2DSink` 新增 `override fun hideBubble() → controller()?.hideBubble()`；
`Sink` 接口新增带默认空实现的 `fun hideBubble() {}`（现有 fake sink 无需改动）。

## 4. 覆盖路径清单

| # | 调用点（`ConversationController`，除非另注） | 气泡 | 语音 / hold | 归类与隐藏方式 |
| --- | --- | --- | --- | --- |
| 1 | `sayProactive` | `bubble(u.textJa, u.textZh)` | `Voice.speak(ctx, u.text)` → `awaitIdle(20s)`；hold | **有语音 → audio-end +150ms**；静音 / 合成空 → hold 结束后 fallback |
| 2 | `runTurnBody` NL 提醒失败（`NlReminderService.handle` 抛错） | `bubble("ごめんね…", "提醒助手出错了…")` | `Voice.speak` → `awaitIdle`；hold | 有语音 → audio-end；静音 → fallback（hold 结束后） |
| 3 | `runTurnBody` NL 提醒确认 / 追问 | `bubble(nr.confirmJa, nr.confirmText)` | `Voice.speak(nr.confirmJa)` → `awaitIdle`；hold | 有语音 → audio-end；静音 → fallback |
| 4 | `runTurnBody` 意图直答（时间/天气/BATTERY/OPEN_APP/ALARM/REMINDER 执行结果） | `bubble(ja, zh)` | `Voice.speak(ctx, ja)` → `awaitIdle`；hold | 有语音 → audio-end；静音 → fallback |
| 5 | `runCloudTurn` 云端失败但回落本地 | `bubble("ごめんね…", CLOUD_LLM_FALLBACK_NOTICE)` | 无 speak；hold 仍在（同一 `runTurn` 继续本地 LLM） | **无语音提示**：若随后本地回复 `bubble` 替换则按新气泡；若本地无新气泡，hold 结束（或本地语音入队 → 等 audio-end）后 fallback / audio-end |
| 6 | `runCloudTurn` 云端失败（不回落 / 本地不可用） | `bubble("ごめんね…", message)` | `Voice.speak` → `awaitIdle`；hold | 有语音 → audio-end；静音 → fallback |
| 7 | `runTurnBody` 联网模式未就绪 | `bubble("クラウドのじゅんびが…", 说明)` | 无 speak；hold（`runTurn` finally 立即结束） | **无语音 → fallback**（hold 结束后按字数） |
| 8 | `runTurnBody` `NO_MODEL` | `bubble("まだ準備ができてないの。", "人家还没准备好呢。…")` | `Voice.speak`（**无** awaitIdle）；hold 在 return 时结束 | 有语音：hold 结束但 pending>0 → audio-end +150ms；静音 → 无语音 → fallback |
| 9 | `runTurnBody` 本地流式 `attemptLlm.onSentence` | 节流 `bubble(jp, zh)`（每次更新 token++） | 首句完整时 `Voice.speak(ctx, jp)`；hold=`runTurn` | show 可能早于 speak（hold>0，不排兜底）或晚于 speak（对齐在途语音）→ **audio-end**；合成慢 / 句间空档 / 生成慢都不隐藏 |
| 10 | `runTurnBody` 本地流式 `attemptLlm.onDone` | `bubble(jp, zh)` 收尾（替换前一次气泡，`replace=1`） | 末句未念过时先 `Voice.speak(ctx, jp)`；hold | 有语音 → 最后一段 audio-end +150ms；若语音都已结束才补气泡（无在途语音）→ hold 结束后 **fallback** |
| 11 | `runTurnBody` 本地 `LLM refused`（`attemptLlm` 返回 null） | `bubble("まだ準備ができてないの。", …)` | 无 speak；hold | **无语音 → fallback**（hold 结束后） |
| 12 | `runTurnBody` 两次格式都不合格 → 台词库兜底 | `bubble(line.text, fallbackZh)` | `Voice.speak(ctx, line.text)` → `awaitIdle`；hold | 有语音 → audio-end；静音 → fallback |
| 13 | `runTurnBody` 空回复（`parsed.isEmpty`） | 不产生新气泡（沿用 #9 最后一次） | 无新 speak；hold 结束 | 由 show 时对齐的语音决定：有在途 → audio-end；从未有语音 → 结束时 fallback |
| 14 | `runCloudTurn.onSentence` | **不显示气泡** | `Voice.speak(ctx, sentence)`；hold=`runTurn` | 仅语音入队（`bubbleSpeech` 为空，`activeSpeech` 增加）；没有可见气泡时不排隐藏 |
| 15 | `runCloudTurn.onDone` | `bubble(jp, zhN)` | 末句未念过时先 `Voice.speak(ctx, jp)`；hold | 通常与在途语音对齐 → 最后一段 **audio-end +150ms**；若语音都已播完（或全部 speech 被静音 / 失败）→ hold 结束后 **fallback** |
| 16 | `tapSpeak` | `bubble(line.text, line.zh)` | `Voice.speak` → `awaitIdle`；hold | 有语音 → audio-end；静音 / 合成空 → fallback |
| 17 | `longPressReactionBody` | `bubble(filler, 中文)` | 先 `Voice.playFiller`（缓存，独立 worker 任务，已通知入队）；缓存未就绪 → `Voice.speak(context, filler)`；hold=`longPressReaction`（+ `submit` 的 `runTurn`） | 有语音 → filler 的 audio-end +150ms（或接续到 LLM 回复）；静音 → 两者都跳过 → fallback；去重 / busy 只念语气词时同理由 pending 覆盖 |
| 18 | `app.js` 内部 `longPressAt()`（JS 侧） | `showBubble('嗯…？', '')`，不经 `window.vits.*` | 无 | JS 原生 4200ms 保留（`compat.js` 不吞入口之外的定时器）；宿主 `longPressReaction` 随即 `sayBi` 覆盖并 `clearTimeout(bubbleTimer)` 掉它；触摸互动禁用时不进宿主流程 → 维持原 4.2s 反馈 |

首次 AI 语音提示（`maybePlayVoiceNotice`）与语气词都在 `Voice.speak` / `playFiller` 的同一个
worker 任务内、pending 归零之前播放，因此气泡在提示音 / 语气词 / 正文之间不会闪，audio-end 只在
整个任务结束后发出一次（`hadAudio` 只统计真正播放了 PCM 的正文段 / 语气词段；仅提示音播放成功而
正文全失败 → 按无语音 fallback 处理，不会提前隐藏）。

## 5. 与鸿蒙的差异、取舍与限制

| 项 | 鸿蒙 2.0.1 | Android 本批 |
| --- | --- | --- |
| 根因与语义 | Web `showBubble` 固定 4200ms；有语音只等 `VitsEngine.play` 完成 | 相同；Android 包裹 `window.vits.say/sayBi/sayAccum`，仅同步期间吞 4200ms |
| 注入方式 | ArkTS 常量 `BUBBLE_SYNC_JS`，`onWebReady/onPageEnd/每次 bubble` 注入 | `compat.js` 打包进 APK、在 `app.js` 之后加载，每次页面加载自动执行；可重复执行（幂等）；无需逐次注入 |
| audio-end 来源 | `VitsEngine.play` 的 `onComplete` / Promise resolve（按播放头，含 250ms 余量） | 既有 `AudioOut.playBlocking` 轮询 `playbackHeadPosition` 到末尾/焦点丢失/watchdog 后返回；`Voice.speak` / `playFiller` worker 的 `finally` 通知。未改 `AudioOut` |
| 流式 hold | 显式 `bubbleStreamBegin/End`；Begin 时若旧气泡可见且无 pending 会先 `hideBubble('interrupt')` | `runTurn` / `sayProactive` / `tapSpeak` / `longPressReaction` 外壳 try/finally 计数；`holdBegin` 只取消旧定时器、不立即隐藏旧气泡（新内容到达后替换，或 hold 结束后按规则收尾） |
| 切页 / 后台 | `onPageHide → interruptSpeech`：**停止语音** + 隐藏气泡 | 本批只做 `setUiHidden(true) → 立即隐藏气泡 + 取消计划 + 抑制新气泡`，**不停止语音**（保持现有音频行为；隐藏期间 audio-end 只扣 pending，回角色页旧气泡不复活）。如需「切页即停播」属另一批产品决策，不在本批 |
| 切卡 / 重载 | `interruptSpeech` | 未改切卡逻辑；模型重载（`reloadModel`）不销毁页面；整页重载（`location.reload`）后 `compat.js` 自动重装，旧宿主状态由下一次 show / 定时器自愈（对空页面调 `hide` 无害） |
| 停止生成 | `interruptSpeech` 统一处理 | `ConversationController.stop()` 保持原样，不隐藏气泡、不碰语音；气泡由 audio-end / hold-end / fallback 收尾 |
| 兜底原因字样 | `diag.log: hidden by=timeout` | logcat `LivettsBubble: hide ... by=fallback`（语义相同的无语音兜底） |
| 气泡 DOM | `#bubble` + `data-main` / 文本 | `#bubble` + `#bubble-text`（主行/副行/AI 生成标识）；`hide()` 清 `#bubble-text` 全部子节点并移除 `data-main/data-sub` 属性（app.js 本身不用 `data-main`，为兼容保留） |
| 文本口径 | `zh + ja` 去空白 | 相同（`jp + zh` 去空白） |
| 诊断 | `diag.log` `bubble show tts=… hidden by=…` | 独立 logcat tag `LivettsBubble`（见 §6），不写 diag 文件、不动既有日志 |
| 无语音上限 | `max(2000, chars×180)` 上限 20s | 相同（`BubbleSync.FALLBACK_*`） |
| 语音完成极端不返回 | 气泡一直保留到用户动作 | 相同取舍：不设最大时长；保留到下一次替换 / `ui-hidden` / 页面重载 |

其他注意：
- 直接调 `Live2DController.say/sayBi/sayAccum` 的非业务入口（`Live2DTestActivity`、`DEBUG_SAY` 广播、
  调试 eval 里手写 `window.vits.sayBi(...)`）绕过状态机，被吞掉 4200ms 后**不会**自动隐藏；
  用 `window.__bubbleTts.hide()` 或下一次宿主气泡替换清理。验收气泡时长请走真实对话 / 轻点 / 长按 / 主动问候。
- `hide()` 也清掉气泡里的「AI 生成」标识，下一次 `showBubble` 由 app.js 重新追加。
- 未接 `ConversationController.stop()`、切卡、整页重载的额外隐藏/取消钩子（现有代码没有这样的逻辑，按要求不强行加）。

## 6. 诊断（logcat tag `LivettsBubble`）

`ConversationController.BUBBLE_TAG = "LivettsBubble"`，`Log.i`，关键事件各一行（每次语音 / 气泡一次，不按帧刷屏）；
原有 `LivettsWire` / `LivettsLive2D` / `AudioOut` 等日志全部保留。典型序列：

有语音（长句 / 流式）：

```
I LivettsBubble: hold-begin holds=1 pending=0 visible=false token=0
I LivettsBubble: show token=1 chars=29 fallback=5220ms pending=0 holds=1
I LivettsBubble: speech-queued id=7 pending=1 holds=1 visible=true token=1
I LivettsBubble: speech-end id=7 hadAudio=true pending=0 holds=1 visible=true aligned=true bubbleHadAudio=true token=1
I LivettsBubble: hold-end holds=0 pending=0 visible=true hadAudio=true token=1
I LivettsBubble: arm-hide token=1 by=audio-end delay=150ms pending=0 holds=0 hadAudio=true
I LivettsBubble: hide token=2 by=audio-end age=…ms chars=29 pending=0 holds=0
```

多句连播（上句播完、还有 pending / hold）不会出现 `arm-hide` / `hide`，直到最后一段
`speech-end` 且 `hold-end` 之后才 `arm-hide ... by=audio-end`。

无语音兜底（静音 / 云端未就绪 / 纯提示 / 合成空）：

```
I LivettsBubble: show token=5 chars=50 fallback=9000ms pending=0 holds=1
I LivettsBubble: hold-end holds=0 pending=0 visible=true hadAudio=false token=5
I LivettsBubble: arm-hide token=5 by=fallback delay=9000ms pending=0 holds=0 hadAudio=false
I LivettsBubble: hide token=6 by=fallback age=9000ms chars=50 pending=0 holds=0
```

替换 / 旧计划失效 / 切页：

```
I LivettsBubble: show token=3 chars=30 fallback=5400ms pending=1 holds=1 replace=1
I LivettsBubble: timer-drop token=2 current=3 by=audio-end visible=true uiHidden=false   # 防御分支：取消失效时到点 token 校验
I LivettsBubble: timer-blocked token=3 by=fallback pending=1 holds=0                     # 防御分支：到点仍有人在途
I LivettsBubble: hide token=4 by=ui-hidden age=…ms pending=1 holds=0
I LivettsBubble: show token=5 chars=12 fallback=2160ms suppressed by=ui-hidden pending=0 holds=1
I LivettsBubble: ui-shown token=5 visible=false pending=0 holds=0
```

> 正常的 `cancel` 生效时不会出现 `timer-drop` / `timer-blocked`；它们只会在事件竞态 / 取消失效时兜底，
> 且**永不隐藏**。验收时按 `hide ... by=` 判断实际隐藏原因即可。

## 7. 测试与校验

- **JVM 单测** `app/src/test/java/com/livetts/android/core/bubble/BubbleSyncTest.kt`：**30 项**，假时钟 +
  手动调度器（可选「取消失效」模式）覆盖：
  - 4.2s 后不隐藏，长合成 + 长播放直到 `audio-end + 150ms` 才隐藏；
  - 多段 / 连续 speak：第一段结束仍有 pending（排队 / 合成中）不隐藏，最后一段结束后 150ms 隐藏；
  - `speechQueued` 早于 `show`（云端 / 长按语气词）对齐、兜底期间入队取消兜底；
  - hold>0 流式间隙 / 上句播完下句生成中不隐藏；hold 结束且 `pending==0` 才排 audio-end / fallback；
  - 新气泡替换重置计时 / 兜底并作废旧计划（含取消失效时的 token 校验）；替换不调用 hide；
  - 重复 / 未知 / 旧代次 audio-end 忽略；重复入队 id 忽略；
  - 无语音兜底公式与上下限（0/5/11/12/50/111/112/500 字）、空白不计、`zh+jp` 计数；
  - 兜底到点复查 pending / holds（含取消失效的防御路径）；
  - 静音 / 入队后静音 / 合成空（`hadAudio=false`）→ fallback 而非 150ms；
  - `uiHidden` 立即隐藏、不排后续、隐藏期间不渲染、回角色页不复活、旧事件不隐藏新气泡、重复调用幂等；
  - 状态机只暴露 `Renderer.show/hide`（反射断言无 stop/interrupt 能力），复杂混合场景页面事件只有 show/hide。
- **离线 JS 校验** `scripts/verify-bubble-tts.cjs`（Node 内置模块，无网络 / 无 npm 依赖）：
  静态契约（`index.html` 加载顺序、包裹 `say/sayBi/sayAccum`、只吞 4200、`__bubbleTts` API、
  `BubbleSync.kt` 代码不引用 `AudioOut/speechGen/LlmSession/requestStop/interrupt/.stop(` 等）
  + vm 行为测试（假 DOM / 假定时器：`say/sayBi/sayAccum` 吞 4200、100/4199/4201 透传、入口外 4200 正常、
  `setTimeout` 恢复、`hide()` 清类/文本/data-main、重复执行幂等、无气泡 DOM / 无 say* 时既有空状态适配仍正常；
  传入共享源码根时额外确认共享 `app.js` 仍是固定 4200ms）。当前输出 **56 checks PASS**
  （`node scripts/verify-bubble-tts.cjs <shared-source-root>`；不带参数 54 checks）。
- **回归**：`node scripts/verify-live2d-runtime.cjs <shared-source-root>` 仍通过（9 项签名 + 空状态/暂停/换卡/probe）。
- **构建 / 全量单测**（2026-12-24，debug）：
  - `gradlew.bat assembleDebug -PlivettsSourceRoot=<shared-source-root> --console=plain` → BUILD SUCCESSFUL；
  - `gradlew.bat test --console=plain` → BUILD SUCCESSFUL，**866 项 / 0 失败 / 2 跳过**（418→433 × 2 个变体；基线 836 + 新增 30）。

## 8. 给 lead 的真机 / 模拟器验证建议（本批未操作设备）

准备：安装 debug 包，过隐私闸门 / 引导，角色页可见，TTS 可用（本地或云端；首次语音会有 AI 语音提示）。

1. **日志过滤**：
   `adb logcat -s LivettsBubble:I LivettsWire:I LivettsLive2D:I AudioOut:I`
   （`LivettsBubble` 是新增独立 tag；`LivettsWire` 保留 `speak seg: ... audio=Xs ... play=Nms`、`filler played`、`ai voice notice played`、`LIPTRACE` 等原日志）。
2. **长回复（> 4.2s）**：`am start ... --es livetts.debug.chat "<请求长回复的文本>"`（或直接输入）。
   期望 `LivettsBubble`：`show` → `speech-queued` →（流式多句：多次 `show ... replace=1` / `speech-queued` / `speech-end`）→ `hold-end` → `arm-hide ... by=audio-end delay=150ms` → `hide ... by=audio-end`。
   隐藏时刻在最后一条 `speech-end hadAudio=true` 之后约 150ms（若 `hold-end` 更晚则是 `hold-end` + 150ms），
   早于任何语音结束不出现 `hide`；对照 `LivettsWire: speak seg:` 的 `audio=`/`play=` 与 `filler played`、`ai voice notice played` 的总时长；
   `LIPTRACE`（sayBi 次数）只增不减、未被提前清零。
3. **多句 / 流式**：长按或云端流式返回 3–4 句；确认句间 `speech-end` 之后仍有 `pending` / `holds` 时不出现 `arm-hide` / `hide`，
   最终气泡替换（`replace=1`）后只隐藏一次 `by=audio-end`。
4. **轻点台词 / 长按语气词**：轻点 → `show` + `speech-queued` + `speech-end` + `arm-hide by=audio-end`；长按 → `filler played` 完成后再隐藏（或接续 LLM 回复）。
5. **无语音兜底**：设置里打开静音 `voice_muted` 后发一句话（或使用未配置就绪的云端模式 / 无模型提示）：
   期望 `LivettsWire: speak skipped (voice muted)`（或无 speak），`LivettsBubble: arm-hide ... by=fallback delay=<字数×180, 2000..20000>`，到点 `hide ... by=fallback`；
   静音时不应有声、贴合 2s–20s 阅读时长。恢复静音后下一次朗读仍走 audio-end。
6. **切页**：播放中点右上角「对话 / 设置」→ 立即 `hide ... by=ui-hidden`；声音**继续播完**（本批不打断音频；`speak seg` / `filler played` 照常结束），
   期间 `speech-end` 只扣 pending、不排隐藏；回角色页无旧气泡复活；新气泡正常。
7. **JS 接管探测**：`am start ... --es livetts.debug.eval "JSON.stringify(window.__bubbleTts.info())"`（在角色页/WebView 就绪后）→
   期望 `{"installed":true,...,"wrapped":["say","sayBi","sayAccum"],...,"swallowed":<每次宿主 sayBi 计数>,"hides":...}`；
   `window.__bubbleTts.visible()` 在显示/隐藏后分别为 `true/false`。
   **注意**：不要用 `--es livetts.debug.eval "window.vits.sayBi(...)"` 或 debug 广播 `DEBUG_SAY` 测自动隐藏（绕过宿主状态机，按设计不再自动隐藏）。
8. **不截断语音核对**：全流程日志中不应出现新增的 stop / interrupt 调用；`ConversationController.stop()` 与 `setUiHidden` 均未触碰 `Voice`/`AudioOut` 的停止能力；
   可 grep 源码：`BubbleSync.kt` 无 `AudioOut|speechGen|LlmSession|requestStop|interrupt|.stop(`（`verify-bubble-tts.cjs` 已静态断言）。
9. **边界**：若 `AudioOut.playBlocking` 因异常永不返回，气泡保持到下一次替换 / 切页（有意取舍）；此时不会用兜底超时截断或提前隐藏。

## 9. 文件清单

| 文件 | 说明 |
| --- | --- |
| `app/src/main/assets/live2d/compat.js` | 新增 `window.__bubbleTts` 接管（包裹 say/sayBi/sayAccum、仅同步吞 4200ms、hide/visible/info）；原适配逻辑保留 |
| `app/src/main/java/com/livetts/android/core/bubble/BubbleSync.kt` | 新增纯状态机（字段 / 事件 / 兜底 / 诊断 / `Renderer` 只含 show/hide） |
| `app/src/main/java/com/livetts/android/core/ConversationController.kt` | 接入 `BubbleSync`（主线程调度）、`Sink.hideBubble()` 默认实现、`Live2DSink.hideBubble()`、`setUiHidden`、hold 外壳、`Voice.speak`/`playFiller` 的 queued/ended 通知、`speakSegment` 返回 `Boolean`、`BUBBLE_TAG` |
| `app/src/main/java/com/livetts/android/live2d/Live2DController.kt` | 新增 `hideBubble()` |
| `app/src/test/java/com/livetts/android/core/bubble/BubbleSyncTest.kt` | 新增 30 项 JVM 单测 |
| `scripts/verify-bubble-tts.cjs` | 新增离线 JS/Kotlin 契约校验（56 checks） |
| `docs/BUBBLE_TTS_ANDROID.md` | 本文档 |

未改：共享 `web/app.js` / `style.css` / `engine-host.html`、鸿蒙工程、`AudioOut.kt`、`TtsEngine.kt`、`LlmSession.kt`、`MainActivity.kt`、版本号（1.0.1）、flavor、依赖列表、构建产物不入库。
