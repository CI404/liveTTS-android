# liveTTS Android 移植报告

> 日期：2026-12-12 凌晨
> 设备：小米 15（24129PN74G）/ HyperOS V816 / Android 16 (SDK 36) / arm64-v8a / Snapdragon 8 Elite / 11.4 GB RAM
> 模型：Qwen3.5-4B UD-Q3_K_XL（2,436,420,768 B）+ HK416 VITS ONNX
> 基线：鸿蒙版 liveTTS（Kirin 9030 Pro）

---

## 0. 一句话结论

**功能已对标鸿蒙版，三项性能指标全部领先（prefill 快 1.5~1.9 倍、decode 快 1.6~2.5 倍、内存更省），并且多出鸿蒙版做不到的两件事：系统闹钟真能响、可以开源分发。**

---

## 1. 性能对标（真机 4B，同一份 GGUF、同一套参数）

| 指标 | 鸿蒙 4B | **Android 4B** | 结论 |
|---|---|---|---|
| **decode** | 244 ~ 294 ms/token | **111 ~ 161 ms/token** | **快 1.6 ~ 2.5 倍** |
| **prefill（稳态）** | 2870 ~ 3330 ms | **1616 ~ 2041 ms** | **快 1.5 ~ 1.9 倍** |
| **RSS** | 3.10 ~ 3.25 GB | **2.76 ~ 3.03 GB** | **更省** |
| 模型加载 | — | 1.26 ~ 2.57 s | — |
| **TTS RTF** | 未测（MindSpore Lite） | **0.40**（真机 arm64） | 优于预测值 0.7~0.9 |
| **TTS 播放** | — | 1.358 s 音频 → 1324 ms 播完 | ≈ 实时 |
| 热状态 | — | Thermal Status 0，CPU 38~41 °C | 无降频 |
| Live2D 加载 | — | 277 ~ 571 ms | — |
| Live2D 内存 | — | +223 MB PSS / +292 MB RSS | — |

### 1.1 冷启动首轮：34 s → 1.7 s（已解决）

建 warm 快照要 prefill 283 token 的 system（首次 33.9 s）。现在加了**磁盘持久化**：

```
首次安装（无缓存）   33.9 s   ← 一次性
之后每次冷启动       1.7 s    ← 从磁盘恢复
```

缓存文件 `<模型路径>.warm.bin`（2B 20.9 MB / 4B ≈184 MB），后台线程原子写入，首轮生成不等磁盘。

**指纹校验**（任一不符只重建、绝不硬用）：模型大小+mtime、n_ctx、KV 档位、llama.cpp 版本 hash、system prompt 双 64 位 hash、边界标志、payload 校验和。

**踩到的一个坑**：只做"恢复后 memcmp"不够 —— 往 payload 里写 4 KB 零之后 `equal=1` 仍然成立（恢复忠实复现了坏数据，比的是"文件 vs 恢复结果"）。**必须额外加 payload 校验和**。

| 场景 | 行为 |
|---|---|
| 冷启动有缓存 | `warm: loaded in 37ms` + `restored in 4ms` + `verify(disk) equal=1` → prefill **1134 ms** |
| 文件截断 | `is truncated in its state payload, ignoring` → 静默重建 |
| 载荷位翻转 | `checksum mismatch ..., deleted it` → 静默重建 |
| 换模型 / 改 mtime | `rejected (size=1 mtime=0 ...)` → 重建 |
| system prompt 变 | `rejected (... system=0 ...)` → 重建 |
| 孤儿缓存 | `removed orphan cache ... (model is gone)` |

> **真机已验证（2026-12-12 02:51，小米 15）**：
> ```
> 首次建快照  warm: built tokens=263 state=57276380 (54.62MB) prefill=32975ms save=27ms
>             warm: saved .../qwen3.5-4b-ud-q3kxl.gguf.warm.bin
>             generate done: prefill=35375ms decode=170ms/token warm=build
> 冷启动恢复  warm: loaded 263 tokens (54.62MB) in [347ms]
>             warm: restored tokens=263 pos=262..262 (verified) in 4ms
>             warm: verify(disk) bytes=57276380/57276380 equal=1
>             generate done: prefill=2586ms decode=170ms/token warm=snapshot
> ```
> **prefill 35375ms → 2586ms（13.7 倍）**。缓存文件 54.62 MB（比按 0.69MB/token 估算的 184MB 小得多），
> 外部私有目录 FUSE **允许写入**（文件所有者 = 应用 uid），不需要降级到 memory-only。

---

## 2. 功能对标

### 2.1 已有且与鸿蒙对齐

| 功能 | 状态 |
|---|---|
| Live2D 角色显示（全屏、full 取景） | ✅ WebView 复用同一套前端资产 |
| 口型驱动（按语音包络） | ✅ `ParamMouthOpenY` 实测 0.0→0.964→…→0 |
| 表情切换 | ✅ `setMood("shy")` → BrowR/MouthForm/EyeL 变化并可回落 |
| 点击/长按分区 | ✅ `TAP zone=head/body`、`LONG-PRESS zone=head` |
| 端侧 LLM 对话 | ✅ 流式出词 |
| 双语输出 `日本語\|\|\|中国語` | ✅ 真机 6/6 |
| 意图路由（不进 LLM） | ✅ `intent=time intentMs=4`，同窗口 LLM 调用 0 次 |
| 本地 TTS（日语） | ✅ ONNX VITS 两段式 |
| 台词库（`lines.json`） | ✅ 从 `.lcard` 惰性读取 |
| 定时提醒 / 闹钟 | ✅ 三槽位、精确闹钟、开机恢复 |
| **语音设闹钟** | ✅ 「明天早上八点叫我」→ 真的注册到 `AlarmManager`（`dumpsys alarm` 可见 `08:00` 条目）|
| **提醒台词用角色语音** | ✅ 提醒页每槽位「用当前人格生成台词」按钮（后台线程调 LLM，保存/响铃路径绝不触发）|
| **模型选择** | ✅ 设置页列出所有 gguf、点击切换、持久化、失败回滚 |
| **键盘让位** | ✅ `imePadding`，输入条上移到键盘正上方，Live2D 不重排 |
| **动画流畅度可调** | ✅ 60 / 45 / 30 fps 三档（设置页）|

### 2.2 已经**超过**鸿蒙的

| 项 | 说明 |
|---|---|
| **闹钟真的会响** | 鸿蒙卡在 AGC「代理提醒」云端鉴权（`110002`）一整晚没通；Android 用 `AlarmManager` 零审批。真机实测：`am kill` 杀进程 → 到点闹钟把进程拉起 → 通知 `importance=4` → 全屏意图打开 App 并透传槽位 |
| decode 速度 | 快 1.6~2.5 倍 |
| 内存占用 | 低 ~0.3 GB |
| 开源分发 | 鸿蒙版纯单机也需备案；Android 版可 GitHub 开源 |

### 2.3 还缺的（如实列出）

| 鸿蒙模块 | 行数 | Android 现状 | 影响 |
|---|---|---|---|
| **角色卡 `.lcard` 导入/切换** | ✅ **已实现**（Phase 1+2）：导入含 Zip Slip 防护、列表/切换 UI、**卡内 Live2D 模型真的换掉**（xya 卡实测换成另一角色）|
| 卡内台词库/人格 | ✅ 随卡切换生效（`lines.json` + `persona.txt`）|
| 语音输入 | ✅ **已实现**：端侧优先（Android System Intelligence），端侧不可用时**经用户显式同意**走系统在线识别；设置里可锁「仅离线」|
| `Onboarding.ets` | 562 | ❌ 无 | 首次启动没有引导（需手动 push 模型）|
| `PersonaEdit.ets` | 416 | ❌ 无 | 不能在线改人格文本 |
| 天气 | — | ❌ 未做（可选，联网允许后能做） | 鸿蒙也没有 |

**角色卡系统（原最大缺口）已实现 Phase 1+2**：

| 能力 | 实现 |
|---|---|
| 导入 | `.lcard`（zip）→ `filesDir/cards/<id>/`，含 **Zip Slip / zip bomb 防护**（含 `..`/绝对路径/盘符/反斜杠 → **整卡拒绝**，另有 512 条目 / 512 MB 上限）+ 进度 + 临时目录原子替换 |
| 列表 / 切换 | 设置页「角色卡」区块：当前卡、人格来源、卡列表、内置回退、SAF 导入、扫描导入 |
| 台词库 | 切卡后 `LineBank` 换成卡内 `lines.json`（实测「お疲れさま。」→ 卡里的「お疲れ様でした。」）|
| 人格 | 卡内 `persona.txt` 进 system（实测 95~125 字符），换人格会触发 warm 快照重建 |
| **Live2D 换模** | `shouldInterceptRequest` 拦虚拟域 `https://livetts.card/<id>/<rel>` 从卡目录读资产（WebView 内部拦截，**不产生网络请求**），切卡时 `reloadModelFromCard()`；xya 卡实测换成**另一个角色**（紫发偶像 vs 白发 HK416），切回内置正常 |
| 持久化 | active card id 落盘，重启后开机自动应用 |

**卡内资产实测差异**（决定实现细节）：
- `hk416_full.lcard` 与内置资产**是同一个模型**（用它测"换模"会得到假成功）
- `xya_v2.lcard`：`moc3` 2.1 MB（5 倍大）、**两张贴图**、只有 `Idle` 动作组（无 TapHead/TapBody）、`Groups.LipSync=["ParamMouthOpenY"]`
- `motions/hk416.json` 是**合法 motion3 内容但文件名缺 `.motion3` 后缀** → 拦截器不能按扩展名过滤，要照 `model3.json` 的引用原样拦

**已知边界（诚实记录）**：
- 卡里没有 `live2d/` → 保持内置形象并提示（不白屏）
- 卡内动作组缺失时（如 xya 无 TapHead）→ 轻点只出气泡+台词，不报错
- 卡内 TTS 是 `.ms`（MindSpore）→ 不能直接用，仍走全局 ONNX
- `probe.js` 的 `attach()` 有 `if (P.attached) return`，热换模型后 `frames/lip.samples` 归零 → **LIPTRACE 无法数值化验证换卡后的口型**（渲染与口型本身正常，靠截图验证）。属诊断盲区，不影响用户

**已补齐的（不再是缺口）**：
- 模型选择 ← 对标鸿蒙 `ModelPicker.ets`（977 行）
- 语音设闹钟 ← 对标鸿蒙「意图 + 执行侧」；解析器 `core/TimeParser.kt`（支持相对/绝对/时段/日期/日语全假名）
- 提醒台词生成入口 ← `ReminderUi.generateContent` 现在有按钮调用

**已知边界（诚实记录）**：
- `BATTERY` / `OPEN_APP` 两条意图仍只有占位台词，日志明确打 `skill not implemented yet`，**不假装执行**
- 语音设的是一次性提醒（`scheduleOneShot`，不落槽位、不参与每日对账），符合"说明天八点就设明天八点"
- `TimeParser` 不支持「下周三」「每月 1 号」这类日历表达（鸿蒙也没做）

---

## 3. 今晚修掉的真 bug（按代价排序）

### 3.1 `seq_pos_min() == 0` 断言写错 —— 一个 `==` 值 6 秒/轮

warm 快照恢复后的校验条件是 `pmin == 0`。但 Qwen3.5 是 **hybrid 模型**：
- `llama_memory_hybrid::seq_pos_min()` = `max(attn_min, recr_min)`，被 recurrent 侧主导
- recurrent 缓存**每个 ubatch 只存 1 个 cell**（`llama-memory-recurrent.cpp:565-568`），所以 71 token 前缀恢复后 `pos=70..70` 是**正确状态**

结果：**每一次成功恢复都被判成失败**，悄悄退回全量 prefill（7~14 s）。改成 4 条新判据 + `verify` 字节比对（`equal=1`）后，prefill 降到 1.6~2.0 s。

> 教训：这类"静默 fallback"最危险 —— 日志里只有一个 `warm=fallback` 词，看不出是 bug。

### 3.2 Live2D 整块不显示（真黑屏，不是抓屏问题）

`<canvas id="stage">` 默认 `position: static` 时，**Android WebView 不把 WebGL 内容放进合成树**（DOM 气泡照常绘制，canvas 整块不参与合成）。真机 Adreno/WebView 158 与模拟器 SwiftShader 都复现。

修复：`#stage { position: fixed; left:0; top:0; width:100%; height:100%; z-index:0 }`

> 教训：我一开始误判为 `screencap` 抓不到 WebGL，差点让子智能体走错方向。最终靠"给 canvas 加品红背景 → 屏幕没品红"这条实验定死。

### 3.3 二级界面侧滑直接退出 App

这些"页面"只是同一 Activity 里的条件渲染，**没有人消费返回事件**，系统就 `finish()`。
修复：`BackHandler` 按层级接管（二三级返回上一级，一级交给系统）。

### 3.4 播放时长是音频的 2.2 倍

`AudioTrack` 被复用（flush+stop+write+play），第二次起播放头推进变慢 + 线程优先级不够导致饿死。
修复：每句新建 `AudioOut`、播完 close、播放线程 `THREAD_PRIORITY_AUDIO`。
结果：1.672 s 音频从 3674 ms → **1689 ms**。

### 3.5 切页就把模型卸载了

`ChatScreen` 把"模型已加载"存在 composable 的 `remember` 里。切到别的页再回来 → 重载 2.4 GB 模型。
修复：提到进程级单例 `core/LlmSession.kt`。验收：四次切页 `loads=1`、`READY in` 只出现 1 次。

### 3.6 左槽写中文（格式崩，真机 2/3 失败）

system 里有一句 **`右は漢字`**（"右边是汉字"），但**没说左边必须是日语**。4B 理解成"两边都用汉字"，于是左槽写中文 → TTS 拒播 → **她张嘴没声音**。

修复三件套：
1. 硬规则：`【左は日本語】ひらがな・カタカナを必ず含む。漢字だけの中国語文を左に書くのは禁止。`
2. fewshot 1 组 → 3 组（全部左槽带假名）
3. 工程兜底：双检查点早停（12 字无假名 / 32 字无 `|||`）→ 重试一次 → 仍不合格用台词库兜底

结果：**真机 6/6 正常、0 次重试、6/6 出声**。

### 3.7 负结果：8 线程比 4 线程慢 2.4 倍

```
4 线程: prefill 7454 ms  decode 111 ms/tok
8 线程: prefill 17607 ms decode 158 ms/tok
```
ggml 线程池忙等自旋，8 个自旋线程在「2 大核 + 6 性能核」上互抢。**鸿蒙版定 4 线程是对的，别再调高。**

### 3.8 TimeParser 四个 bug（补测试时挖出来的）

写 `TimeParser`（276 行，决定"明天八点"落在哪个时刻）的单元测试时，29 条里有 4 条一开始就是红的 —— **都是真实用户会说的句子**：

| 输入 | 原行为 | 后果 | 修法 |
|---|---|---|---|
| `半小时后提醒我` | 解析成 **30 小时** | 设出一个第二天才响的闹钟，**且不报错** | `半` 单独处理（半小时=30 分钟）|
| `一个小时后` | 整条相对时间正则失效 → 返回 null | 用户说了时间却被告知"几点？" | 数字组加入量词「个」，`parseNumber` 去掉它 |
| `8:30叫我` | 返回 null | 文档承诺支持但实现没有 | 新增 `COLON_RE` 优先匹配 |
| `明晚八点叫我` | 只识别日期不识别 PM → 落在 **08:00** | 差 12 小时 | `PM_RE` 补「晚/明晚/晚间」|

另外把"相对时间匹配到了但数字解析失败"的行为从**继续走绝对时间**改成**直接返回 null** —— 宁可问一句"几点？"，也不能按错的时间设闹钟。

现在 `app/src/test/.../core/TimeParserTest.kt` 有 29 条用例，覆盖相对/绝对/时段/日期/失败/日语标签全假名/边界。全量 **286 用例 0 失败**。

### 3.9 角色卡两项防注入（Phase 1 就带上了）

```
import rejected: zip-slip entry '../../evil.txt' (含 .. 路径段)   ← 整卡拒绝，不是跳过该条目
CARD 404 https://livetts.card/etc/hostname (not found: .../cards/etc/hostname)  ← 拦截器归一化后仍在 cards/ 内
```
前者防"解压时写到目录外"，后者防"切卡后 WebView 请求穿越到别的目录"。两个都做了正向验证。

### 3.10 负结果：Live2D 跑 98 fps 吃掉 106% CPU

| 帧率 | 探针实测 | app CPU |
|---|---|---|
| 120（原默认）| 98.3 | **106%** |
| 60 | 56.6 | 72% |
| 30 | 29.4 | 48% |
| 暂停 | 0 | 6% |

修复：按场景分级 —— **待机 60fps / 生成中暂停（保留最后一帧）/ 播放 60fps / 非角色页暂停**。
生成期间暂停后 decode 从 178~224 ms 回到 **112 ms**。

### 3.12 全新用户第一次打开是"静默失败"

卸载重装模拟新用户：形象正常、TTS 就绪，但**看不到任何"还差一个本地模型"的提示**；打字后界面毫无反应，日志里才有一行
`generate refused: model not loaded (state=NO_MODEL)`。

**这是最糟的失败方式** —— 用户会以为 App 坏了，而不是自己少放了一个文件。

修复：
- 角色页常驻提示条（仅 `state == NO_MODEL`）：`本地模型未就绪 [去设置]` + 可读路径，模型加载后自动消失
- 发送时给角色口吻的台词 `まだ準備ができてないの。|||人家还没准备好呢。` 并念出来，不再静默
- 顺带核实另外两处：卡内台词库缺失 → ✅ 回落内置 9 条（不静默）；TTS 失败 → ✅ 有状态行提示


### 3.13 长按从「固定语句」改成「ん？ + LLM 现场生成」

用户反馈两轮：
1. 长按不出声（原设计是 `bubble only, no TTS`）→ 已加 TTS
2. 出声了但是固定语句（抽台词库）→ 改成 **先播预合成语气词，再走 LLM 现场生成**

现在的时序（真机实测）：
```
长按 → filler="うん？" cached=true react=1ms，动作+表情+气泡，播 221ms 片头
     → render mode=GEN_FPS（20fps，人物继续动）
     → LLM: prefill=1271ms decode=51ms/token warm=snapshot reuse=263
     → 回复 ふん、指揮官に頭を撫でられた？|||哼，被指挥官摸头了。
```
第二次长按得到**不同的回复**（`ふん、指揮官が頭撫でたの…|||哼，指挥官摸我的头了……`），证明是生成而非抽台词。

**关键设计**：语气词在进角色页时**预合成缓存**（4 个，合成 189~465ms 各一次），长按命中缓存 `react=1ms`，这是"手感"的全部来源。语气词与回复走同一 worker 队列 → 天然串行不叠音。

### 3.14 生成期间"人物定住" → 降到 20fps

为了给 llama 腾 CPU，原设计在生成期间**完全暂停渲染**（decode 178 → 112 ms/token），代价是角色在 prefill+decode 的那几秒一动不动，看起来像卡死。

改成分级：
```
非角色页 → 暂停
生成中   → 20 fps（默认，可设置改回"暂停动画（最快）"）
待机/播放 → 60 fps
```
真机实测生成期间 `LIPTRACE frames: 126 → 157 → 188 → 219`（人物一直在动），同时 `decode=47~51 ms/token`（2B）。

### 3.15 默认模型改成"最快可用"

原策略是"取最大的 gguf"，意味着装了两个模型的新用户默认落到 4B（首轮建快照 34 秒、PSS 2.9GB）。

用户决策：**先默认给更快的 2B**。改成：
```
有持久化偏好 → 用它
否则从"头 4 字节是 GGUF 且 >1MB"的文件里取**最小**的
全部不像 GGUF → 回退最大文件交给 native 报真实错误
```
真机效果：`model picked (smallest=fastest default)` → 2B，`PSS 1390 MB`（4B 时 2862 MB），`model loaded in 1424 ms`。

**踩到并修掉的坑**：改成"取最小"后，测试用的 7 字节 `broken.gguf` 成了最小文件，首次启动直接撞它报加载失败 → 改成"只从有效 GGUF 里挑最小"。

---

## 4. 架构

```
MainActivity（单 Activity，Screen 状态机 + 分层 BackHandler）
├── Live2DView（常驻底层，永不随页面销毁）    ← WebView + assets/web（复用鸿蒙资产）
│     └─ Live2DController（say / setMouth / startLipSync / setMood / playMotion / setRenderPaused）
├── 角色页覆盖层（透明）：右上「对话/设置」+ 底部 44dp 单行输入
├── 对话页 / 提醒页 / 设置页（不透明层）
│
├── core/LlmSession（进程级单例：模型发现/加载/流式轮询/统计）
├── core/ConversationController（意图 → LLM → ReplyParser → TTS → PCM 包络 → 口型 → 气泡）
├── persona/（IntentRouter / ReplyParser / TtsText / LineBank / PersonaPrompts）
├── tts/（ONNX Runtime 1.32.0 两段式 VITS + AudioOut）
├── reminder/（AlarmManager + NotificationManager + BootReceiver）
└── nativellama/（JNI：加载/生成/warm 快照/RSS 探针）
```

**关键参数（继承鸿蒙，勿改）**
```
n_ctx=2048  n_batch=128  n_ubatch=256  n_outputs_max=1  n_threads=4
use_extra_bufts = (模型 < 1.7 GB)      ← 2B 开、4B 关
flash_attn 启用，KV Q8_0（三级兜底 Q8_0 → F16 → default）
采样 penalties(last_n=96, repeat=1.3) → top_k 40 → top_p 0.9 → temp 0.75 → dist
warm 快照覆盖 system+fewshot+`<|im_start|>user\n`（reuse=263）
ChatML 逐字节对齐 docs/assets/PERSONA_PORT.md §2.4
```

---

## 5. 怎么构建、怎么跑

### 5.1 构建
```powershell
$env:JAVA_HOME = 'E:\liveTTS-Android\jdk\jdk-21'
powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts\build-apk.ps1
# 产物：app\build\outputs\apk\debug\app-debug.apk  （约 231 MB）
```
- 需要 `platforms;android-36`、`cmake;3.22.1`、`ndk;27.0.12077973`
- JNI 重编：`.\scripts\build-llama.ps1`（产物需同步到 `app/src/main/jniLibs/`）
- **clone 后不装 NDK 也能构建**（预编译 `.so` 已入库）

### 5.2 资产
```
Live2D  ← E:\liveTTS\entry\src\main\resources\rawfile\web   （⚠ 不是项目根的 web\，那份是旧版）
ONNX    ← E:\liveTTS\vits\onnx\v2                            （只两个文件，全 fp32）
G2P     ← E:\liveTTS\entry\src\main\resources\rawfile\models\hk416
GGUF    不入 assets，推送：
        adb push <模型>.gguf /sdcard/Android/data/com.livetts.android/files/models/
```
Gradle 通过 `-PlivettsSourceRoot` / `LIVETTS_SRC` / 默认 `E:/liveTTS` 定位源资产，**找不到时降级成瘦包而不是报错**。

### 5.3 调试通道（仅 debuggable）
```bash
adb shell am start -n com.livetts.android/.MainActivity --es livetts.debug.chat "你好"
adb shell am start -n com.livetts.android/.MainActivity --es livetts.debug.screen chat|settings|reminder|character
adb shell am start ... --es livetts.debug.context full|time|none     # 情境行三档
adb shell am start ... --es livetts.debug.nopause true               # A/B 用
```

### 5.4 测试
```powershell
.\gradlew.bat test        # 114 用例（persona 层）
```

---

## 6. 测试过程中踩到的工具坑（给后来人）

1. **`adb shell input text` 会被输入法吃掉**（拼音/英文都算），输入框始终为空 → 必须先 `ime disable <id>`
2. **PowerShell 的 `>` 重定向会把二进制写成 UTF-16** → 拉 WAV/PNG 必须 `cmd /c "adb ... exec-out ... > file"`
3. **界面坐标会变**（发完一条消息输入框上移）→ 每次 `uiautomator dump` 现查
4. **`Start-Job` 在 pwsh 单次调用里会随进程死掉** → 长任务用工具自带的后台作业
5. **`adb logcat -c` 在共用设备上会清掉别人的取证**
6. **有密码的真机 adb 无法解锁**（`wm dismiss-keyguard`/手势/菜单键全部无效）

---

## 7. 还没做完的

| 优先级 | 项 | 说明 |
|---|---|---|
| ~~中~~ ✅ | ~~**语音输入**~~ | **已完成**：`core/SpeechInput.kt` + 角色页麦克风按钮；端侧优先、在线需同意、可锁仅离线（见 `NETWORK_POLICY.md` NET-07）|
| 中 | 首次引导 Onboarding | 现在首启直接进角色页，模型要手动 push、卡要手动导入 |
| 中 | 人格编辑 PersonaEdit | 不能在线改人格文本（卡内 `persona.txt` 已生效，但没有编辑 UI）|
| 低 | 卡内 TTS（`.ms` → ONNX 映射）| 按 `LCARD_SPEC` §8 规则做，两张现有卡都靠全局 ONNX 就够用 |
| 低 | 卡内动作/表情映射 | xya 卡无 `TapHead/TapBody`、两张卡都没 `Expressions` → 按卡能力降级并在设置里显示 |
| 低 | `probe.js` 的 `attach()` 可重入 | 热换模型后 LIPTRACE 归零（诊断盲区，不影响用户）|
| 低 | `BATTERY` / `OPEN_APP` 执行侧 | 现在只有占位台词，日志明确打 `skill not implemented yet`（**不假装执行**）|
| 低 | `Live2DTestActivity` 挪进 debug source set | 现在 `exported=true`，不该进发布版 |
| 低 | 天气 | 联网允许后能做，鸿蒙也没有 |

## 8. 工程规模

```
Kotlin 主代码   36 文件 / 12462 行
Kotlin 测试      7 文件 / 286 用例（debug+release 双变体，0 失败）
JNI              1 文件 / 1634 行
文档            35 文件 / 14000+ 行（含本报告 346 行）
提交            50 个
APK            231.6 MB（Live2D 16 MB + ONNX 118 MB + ORT 82 MB）
```

## 9. 一句话给下一个接手的人

> **参数别乱调**：`n_threads=4`（8 线程慢 2.4 倍）、`use_extra_bufts` 按模型大小自动开关、ChatML 逐字节对齐规范。
> **每个性能改动都要有前后数字**：今晚最大的教训是一个 `==` 写错白丢 6 秒/轮，而日志里只有一个词。
> **每个修复都要有"失败时怎么办"**：warm 快照失败要回退、格式失败要重试再兜底、音频播放失败要如实说 —— 不许静默失败。
