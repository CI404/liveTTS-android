# 提醒功能规格（SPEC）

> 状态：P0 交付物（A4），**第 2 版**
> 权威来源：`<assets-dir>\entry\src\main\ets\pages\ReminderEdit.ets`（1397 行）、
> `<assets-dir>\entry\src\main\ets\services\AssistantExt.ets`（提醒意图，约 430~830 行）、
> `<assets-dir>\KNOWLEDGE.md` §12.8 / §13.5。
> 本文件只定义**产品语义**（用户看到什么、失败时说什么、什么算成功），不定义 Android 实现。
> 实现方案见 `ANDROID_DESIGN.md`，可编译骨架见 `ReminderScheduler.kt.md`，验收见 `TEST_PLAN.md`。
>
> **v2 变更（2026-12-11，lead 拍板后）**：§11 五项决策全部定稿并回填正文；
> 新增铁律 7（错过不补说）、`alarmClockMode` / `lastFireAt` / `lastFireResult` 字段、
> §8.6 错过判定算法、§7.1 重注册与错过的顺序、§11.1 导入导出规格。
> v1 里叫 `firedAt` 的字段已改名 `lastFireAt`（语义也从"真正触发时刻"收窄为"计划触发时刻"）。

---

## 0. 为什么这份规格要原样继承

鸿蒙版这套提醒功能是"做完了但因为系统能力没批下来而没真正生效"的状态。它的产品逻辑不是空想的，
而是踩过一轮坑之后收敛出来的：

| 已经被踩过的坑 | 规格里对应的条款 |
|---|---|
| 界面显示"已开启"、系统里其实没有条目（假成功） | 铁律 1：开关 = 系统真实状态 |
| 报错被 `catch` 之后静默，用户不知道为什么不响 | 铁律 2：失败原因必须显示，原始 code/message 不丢 |
| 设闹钟时现调 LLM，用户干等 10 秒且台词被换掉 | 铁律 3：台词在设置时定稿；只在显式按钮上生成 |
| 先改本地再改系统，失败后界面与系统不一致 | 铁律 4：先改系统、成功后才改本地 |
| 程序化改开关触发 `onChange` 自激成死循环 | 铁律 5：值相等直接早退 |
| "点了全部关闭、开关还亮着" | 铁律 6：系统侧失败也要关本地 |
| 通知渠道用 `LEVEL_MIN`，到点静默不响 | 渠道重要性必须 HIGH |
| `notificationId` 随机，重启补注册后通知栏堆一串重复卡 | 通知 id 固定 1001/1002/1003 |
| 写 JSON 带 BOM，别的工具解析失败 | 落盘不带 BOM |
| `wantAgent` 包名/Ability 名写错，能设上但永远不响 | 组件名抽常量 + 写清来源 |
| 开机后"好心"补发错过的提醒（半夜收到早上好） | 铁律 7：错过只如实显示，绝不补说 |
| 只查了精确闹钟权限就宣布成功，通知权限其实没给 | 双权限联合校验（§6.3） |

**一个必须记住的事实**：鸿蒙侧从未在真机上验证过"提醒能响"。`KNOWLEDGE.md` §13.5 的结论是
AGC 云端能力鉴权（`Fingerprint verification error: 110002`）没过，`publishReminder` 永远失败。
所以那些"诚实降级"条款不是防御性编程的装饰，而是**目前唯一被实践检验过的部分**——
Android 侧第一次真正跑起来时，正是这些条款在防止我们把"看起来能用"当成"能用"。

---

## 1. 三个槽位（固定，不可增删）

> 形态已定（lead 2026-12-11 拍板，⑤）：**保留三个固定槽位**。
> 理由：固定槽位让「开关 = 系统真实状态」的对账有确定边界（3 条 vs 动态 N 条），
> 也和第 10 条"未注册 ≠ 已关闭"的三态角标天然契合。将来若要扩展成自由列表，单独立项。

| key | 界面标题 | 副标题 hint | 通知 id | 默认时间 | 默认开关 | 闹钟模式 | 默认台词 |
|---|---|---|---|---|---|---|---|
| `morning` | 早安问候 | 起床后的第一句 | 1001 | 07:30 | 开 | **关**（问候类） | `おはよう、今日も一緒に頑張ろうね\|\|\|早上好，今天也一起加油吧` |
| `evening` | 晚间关怀 | 睡前道一声晚安 | 1002 | 22:30 | 开 | **关**（问候类） | `おやすみ、ゆっくり休んでね\|\|\|晚安，好好休息哦` |
| `custom` | 自定义提醒 | 你自己定的时间点 | 1003 | 12:00 | 关 | **关**（用户可勾） | `時間だよ、ちょっと一息つこうか\|\|\|到时间啦，稍微歇一会儿吧` |

**「闹钟模式」是 Android 侧新增的字段（`alarmClockMode`）**，语义是把该槽位切到系统最高优先级
的调度形态（`setAlarmClock`：准点、状态栏常驻闹钟图标、可打断勿扰）。产品规则（lead 拍板，②）：

| 槽位 | 调度形态 | 为什么 |
|---|---|---|
| 早安 / 晚间（问候类） | **固定 `setExactAndAllowWhileIdle`**，不给开关 | 问候晚几分钟无伤；而 `setAlarmClock` 会在状态栏常驻闹钟图标 + 打断勿扰，**代价大于收益** |
| 自定义 | 给「闹钟模式」开关，默认**关** | 用户明确要"叫我"时才占那个图标、才允许打断勿扰 |

写进实现注释的一句话：**问候和闹钟是不同的产品语义，不要用同一种调度策略硬套。**
「闹钟模式」只解决"准不准"和"凶不凶"，不改变台词定稿、不改变通知内容。

设计要点：

- **为什么是三个固定槽位而不是任意列表**：产品只承诺"早晚各一句关怀 + 一个自定义时间点"。
  固定槽位让"开关 = 真实状态"的记账简单（三个布尔值），UI 也不必处理列表增删。
  鸿蒙侧用 `@Builder slotCard(s)` 画三张同样的卡，改样式只改一处。
- **早安/晚间默认开、自定义默认关**：这是产品的默认意图（每天早晚各一次关怀），
  **但它不代表已经注册成功**。原注释：

  > 早安/晚间的 enabled 默认 true：这是产品的默认意图（每天早晚各一次关怀）。
  > 注意它不代表「已经注册成功」—— 进页面会立刻尝试注册，失败就翻回 false。

  这条对 Android 尤其重要：注册可能因为**两条互相独立的权限**失败（精确闹钟 / 通知），
  首次进页面就可能失败，开关必须立刻翻回关并显示原因（见 §3 铁律 1、§6.3）。
- **通知 id 固定为 1001/1002/1003**：同一个 notificationId 的通知是"覆盖"而不是"新增"，
  避免"启动重注册"之后通知栏堆出一串重复卡片。Android 侧继续沿用这三个值（见 DESIGN §4.4）。
- **`EVERY_DAY = [1..7]`**：鸿蒙侧 `ReminderRequestAlarm.daysOfWeek` 必须显式给全 1~7，
  因为"不传时文档只说默认空、不同版本语义不保证是每天"。Android 没有 `daysOfWeek` 概念，
  对应语义 = "触发后重排下一次"（DESIGN §2.2）。若将来要支持"仅工作日"，落盘用位掩码字段。

---

## 2. 槽位字段

| 字段 | 类型 | 落盘 | 语义 |
|---|---|---|---|
| `id` | number | 否（由 key 决定） | 槽位下标 0/1/2，同时是 `slots` 数组下标 |
| `label` | string | 否 | 界面标题，常量 |
| `hint` | string | 否 | 副标题，常量 |
| `notificationId` | number | 否 | 1001/1002/1003，常量 |
| `enabled` | boolean | **是** | **系统里现在确实有这条提醒**（不是"用户想要它开"） |
| `hour` | number | **是** | 0~23，读取时 clamp |
| `minute` | number | **是** | 0~59，读取时 clamp |
| `reminderId` | number | **是** | 鸿蒙侧的系统注册 id；`-1` = 从没注册成功过。**Android 无此概念，见 §5** |
| `content` | string | **是** | 触发时显示的台词，格式 `日本語\|\|\|中国語` |

`enabled` 的语义刻意收窄成"系统里现在确实有这条提醒"，而不是"用户想要它开"：

> `enabled` 的语义刻意收窄成「**系统里现在确实有这条提醒**」，而不是「用户想要它开」：
> 代理提醒失败时两者会分离，页面必须显示前者（否则就是骗用户）。

Android 侧继承这个开关语义，但**额外存一个 `desired`（用户意图）**，否则一次失败就把用户的
设置弄丢了（见 §8.5）。这是 Android 侧唯一允许的语义扩展，必须写进实现。

上表是**两端共用的字段**（可以直接和鸿蒙版互读）。Android 侧另有三类扩展字段
（`desired` / `alarmClockMode` / `lastFireAt` / `lastFireResult` 等），
全部集中在 §8.5，`merge()` 的兼容规则也在那里。

### 2.1 `content` 的双语约定

- 格式：`日本語|||中国語`，一行，`|||` 是**全 App 统一的分隔符**（模型输出格式也是这个）。
- 拆分规则（`mainLineOf` / `subLineOf`）：有 `|||` 时前段是主行、后段是译文行；
  **没有 `|||` 时整段当主行、译文留空**。这一条很重要：`PersonaBridge.trySay()` 生成的是
  **单行中文**（不含分隔符），落到界面上就是"主行有内容、译文行不显示"。
- 通知文案（`reminderContent`）：把 `|||` 换成全角 `｜`。

  > 为什么要把 `|||` 换成 `｜`：`|||` 是 App 内部的双语分隔符，原样丢进系统通知
  > 只会显示成三个竖线（噪音）。通知里一行读完更自然。

- 空台词（用户清空了输入框）一律回落到该槽位的默认台词，否则通知正文是空的。
- UI 里必须把这句话说清楚：

  > 台词（格式：日文 ||| 中文；系统通知里显示成「日文｜中文」）

Android 无变化，原样继承。

### 2.2 展示规则（这些细节都要保留）

| 规则 | 说明 / 原因 |
|---|---|
| 时间必须两位 | `fmtTime()`：`07:30`，绝不出现 `7:3`——列表里时间要一眼看全 |
| 时间字号最大 | 24sp，是"A GC 截图里最需要一眼可辨的信息" |
| 角标三态 | `已生效`（绿）/ `未注册`（灰）/ 无角标（关掉过）。见下面"未注册 vs 已关闭" |
| 主行 + 译文行 | 有 `|||` 才显示第二行；主行最多 2 行省略，译文行 1 行省略 |
| 统计行 | `已设提醒 N 条` + 右侧 `系统状态正常/异常` |
| 横幅与状态行分家 | 见 §3 铁律 2 |
| 露出"系统侧证据" | 鸿蒙露 `id 1001`；**Android 换成「下次触发：明天 07:30」**（可附 `nextTriggerAt` 毫秒值）。理由见下 |

**"未注册"和"已关闭"必须区分**：

> 「未注册」而不是「已关闭」：系统里从来没有过这条，说「已关闭」会让人以为它曾经生效过。

**为什么要把系统侧的 id / 下次触发时间露出来**：

> 把系统 id 露出来：排查「到底注册上没有」时这是唯一的硬证据，也让截图里的「已生效」可被追溯。

Android 上没有 `reminderId` 可露，等价物是 `nextTriggerAt`（我们自己算的下次触发时刻）。
它同时也是 `dumpsys alarm` 对账的依据（TEST_PLAN §4）。

**"我的生成结果到底是什么"必须说清楚**：`lineNote` 三态文案（已用当前人格生成 /
人格引擎正忙或这轮失败，已填内置默认 / 人格引擎未加载）。**不许把内置文案谎称成"生成"**。

---

## 3. 交互铁律（七条）

这一节是整份规格的核心。每一条都附原文注释，Android 侧实现时不得以"平台不同"为由绕开。

### 铁律 1 · 开关 = 系统真实状态

> **开关 = 系统真实状态**。publishReminder 失败就把开关改回「关」并落盘，
> 绝不允许出现「界面显示已开启、系统里其实没有这条提醒」的假成功。

落地要点：

- 打开开关 = 一次真实的注册尝试。**注册成功之后才允许把 `enabled` 置 true**，
  并且先落盘再刷新界面。
- 注册失败时：`enabled = false`、清掉注册凭据、把错误码/文案记到横幅、落盘。
  原实现：`s.enabled = false; s.reminderId = -1; this.noteError(...); this.persist();`
- Android 侧失败面变了（`SecurityException` / `canScheduleExactAlarms()==false` /
  通知权限被拒），**但规则不变**：只要系统里没有条目，开关就不能显示"开"。

### 铁律 2 · 失败原因必须显示出来

> **失败原因必须显示出来**。每个 BusinessError 都映射成人话挂在红色横幅上，
> 原始 code/message 也一并留着（排查用）。绝不 catch 完就当没事。

两个层次要分开，不能合成一行：

| 层 | 内容 | 生命周期 |
|---|---|---|
| 横幅（`permCode` / `permMsg`） | 持续的**环境事实**：能力未授予、配额为 0、通知没开 | 一直在眼前，直到问题解决 |
| 状态行（`status`） | **最近一次操作**的结果 | 被下一次操作覆盖 |

> 为什么不复用上面那行 status：status 会被每次操作覆盖，而「能力未开通 / 配额已满」
> 是一个持续存在的环境事实，必须一直在眼前，不能被下一次点击刷掉。

横幅里三层信息都要有：人话原因 + 处置建议（按错误码分支）+ 原始 code/message（小字、
不翻译、不丢）。Android 侧的对应关系见 DESIGN §8。

### 铁律 3 · 台词在设置时定稿

> **台词在设置时定稿**。系统后台响铃那一刻 App 的代码不会运行，所以在响铃时
> 「现生成一句人格台词」在架构上不可能 —— 界面上必须把这句话说清楚。

界面必须明写（原实现两段说明文字）：

> 提醒内容在设置时定稿（系统代理提醒无法运行 App 代码）：响铃那一刻 App 的代码不会执行，
> 所以台词是保存好的固定一句，想改随时可改。

Android 上"为什么不在触发时调 LLM"的理由比鸿蒙更硬（三条，DESIGN §4.6 会给落地方式）：

1. 触发时只有一个 `BroadcastReceiver` 在跑，预算约 10 秒；本地 4B 模型冷启动 30 秒以上。
2. Doze / 国产 ROM 后台策略下，后台跑 LLM 推理正是最容易被杀的行为。
3. 用户看到的那句话应该是他确认过的那句。

**但 Android 可以补一点鸿蒙做不到的**：通知里是定稿文本（不变），
用户点通知打开 App 时，由角色**用语音把这句话说出来**。这是"定稿"之上的增量，不违反铁律。

### 铁律 4 · 先改系统，再改本地

> 顺序为什么不能反：系统侧可能失败（配额 / 权限）。如果先把新时间写进 slot 并落盘，
> 失败后页面显示新时间、系统里还是旧时间 —— 就是在骗用户。
> 所以用 probe（副本）拼请求，成功之后才把值搬回真实槽位。

落地要点：

- 用副本 `probe` 拼请求，成功后才把 `hour/minute/content` 搬回真实槽位。
- 失败时**本地一个字节都不改**，状态行写："保存失败，时间和台词保持原样（系统侧未更新）"。
- 槽位本来就没开（`!enabled`）时：只存配置、不碰系统，并明说"尚未开启，不会响"。
- 鸿蒙侧"优先 `updateReminder` 原地改、失败才 cancel+publish"的优化在 Android 上**天然消失**：
  同一个 `PendingIntent` 重设就是覆盖（DESIGN §2.3），不需要两段式。

### 铁律 5 · 不许并发，不许自激

> `cur.enabled === v` 时直接返回：程序化修改 isOn（下面失败时把开关改回关）
> 同样会触发 onChange，不拦的话会自激成死循环。

两条：

- **自激防护**：值相等直接早退（开关失败回弹、程序化设置都会再触发一次回调）。
- **并发防护**：`busy` 标志，期间禁用按钮。原实现注释：*"避免并发 publish 抢配额"*。
  Android 侧同样需要：并发 `schedule()` 会互相覆盖 `PendingIntent`，
  并发 `save()` 会写出交错的文件内容。

生成台词用独立的 `generating` 标志（不要只依赖 `busy`）：

> 为什么单独一个 flag：LLM 出话要 3~10 秒，不发「角色正在想…」这个信号，
> 用户会以为按钮没反应而反复点（重复点击会撞上引擎的「上一条还在生成」）。
> busy 仍然要一起置位 —— 否则生成中途点「确定」会把还没生成完的旧内容存下去。

### 铁律 6 · 关闭与清空的保护

三条子规则：

1. **取消时"不存在"不算失败**。鸿蒙侧 `1700003`：

   > 1700003（reminder 不存在）**不算失败**：我们想要的终态就是「系统里没有它」，
   > 已经成立。但要在状态行里写出来，不能假装是我们取消成功的。

   Android 侧对应：`AlarmManager.cancel()` 对不存在的 PendingIntent 本来就是静默无害的；
   但状态行仍要如实说"系统里本来就没有这条"。

2. **"全部关闭"即使系统侧报错，本地也必须关**：

   > 即使报错，下面仍要关本地开关，否则「点了全部关闭，开关还亮着」更糟（那才是说谎）。

3. **关掉之后不许自己复活**。这是 Android 侧新增的保护项：
   关掉一个槽位时必须销毁它的 `PendingIntent`（不只是取消闹钟），
   否则"注册探测"会一直返回"存在"，进而把已关闭的槽位当成"已生效"报给界面（DESIGN §2.5）。
   另外"全部关闭"要二次确认：Android 14 上重新打开可能要先恢复精确闹钟权限，
   误触的代价比鸿蒙高。

（`tombstone` 这个概念在鸿蒙侧属于角色卡库（`CardManager`：`removed=true` 墓碑，
"同步不会复活它"）。提醒这边不需要墓碑：`desired=false` 本身就是"别复活"的标记，
但**含义必须写进文档**，否则以后有人加"启动重排"就会把用户关掉的提醒重新排上。）

### 铁律 7 · 错过就如实承认，绝不自己补说

> lead 2026-12-11 拍板（③）：**错过不补发**。

为什么：补发会在**错误的时间**打扰用户 —— 半夜补一句「早上好」比不补更糟。
一条 07:30 的问候如果 23:00 才出现，它已经不是问候，是 bug。

所以规则是：

1. **系统层面不补发**。开机/启动重排时，只算"下一次"，不把错过的时刻塞进调度队列。
2. **但必须让用户知道错过了一次**。下次打开 App 时在状态行如实写一行：
   「上次 07:30 的问候已错过（当时设备关机）」——不弹窗、不响铃、不发通知。
3. **绝不替她补说**。"错过"只存在于状态行，不进入语音、不进入通知、不进入对话上下文——
   除非用户自己问起。
4. 落盘留证据：`lastFireAt` + `lastFireResult`（取值见 §8.5），否则界面无从判断"到底错过没有"。

这条铁律的边界很窄，但很容易被"好心"破坏：任何形式的"开机后补发错过的提醒"
（包括延迟触发、静默通知、进入 App 自动播报）都视为违反本铁律。

---

## 4. 台词来源与"生成内容"的契约

优先级（`PersonaBridge`）：

1. `PersonaBridge.trySay(kind)`，`kind ∈ {morning, evening, custom}` —— App 在跑且人格已加载时，
   让角色自己说一句；
2. 拿不到（引擎没加载 / 正在对话 / 这轮失败）→ 该槽位的内置默认台词。

调用契约（来自 `services/PersonaBridge.ets`）：

- `available(): boolean` 同步探活；
- `trySay(kind): Promise<string | null>`，返回**单行**台词（模型给中文用中文，否则日语），
  `null` = 不可用。

> 为什么先问 available() 再 trySay：trySay 要真跑一次 LLM（3~10 秒）。
> 引擎明明没绑定时没必要让用户白等十秒才被告知「改用默认了」。

**只在显式按钮上生成**：

> 为什么不做成「保存时自动生成」：trySay 要跑 LLM。用户点「确定」时突然卡十秒、
> 而且最终台词不是他刚写的那句 —— 比不生成更糟。所以只在这个显式按钮上跑。

**绝不在这里 new PersonaEngine**：

> 绝不在这里 `new PersonaEngine()`：全局唯一的实例挂在 Index 的 private host 上，
> 而再开一个会多建一个 llama context（实测单 context 约 1.3 GB native 内存，
> 两个 context 时 VmHWM 冲到 5.71 GB 被系统杀）。

Android 侧同样适用：`ReminderScheduler` **只能调用注入进来的台词生成回调**，
不许自己 new 一个 LlmBridge（一个 llama context 约 1.3 GB，翻倍就是被杀）。

三个按钮的语义（都要保留）：

| 按钮 | 行为 |
|---|---|
| 生成内容 | 跑一次人格生成；失败回落内置默认；**结果来源写在按钮下方的小字** |
| 用默认台词 | 直接填内置默认，小字写"已填入内置默认台词" |
| 确定 | 提交（走铁律 4）；生成中禁用 |

---

## 5. 鸿蒙概念 → Android 语义边界（禁止硬套）

`reminderAgentManager` 是鸿蒙独有能力，**Android 上没有对应物**。
下表逐行给出"这个能力在 Android 上不存在 / 对应的是什么"。

| 鸿蒙概念 | 在 Android 上 | 说明 |
|---|---|---|
| `reminderAgentManager`（代理提醒） | **不存在** | 对应 `AlarmManager` + `NotificationManager` + `BroadcastReceiver` 三者组合 |
| `publishReminder()` 返回的 `reminderId` | **不存在** | `AlarmManager` 没有"注册 ID"。对应物 = 自算的 `PendingIntent` requestCode（`1000 + slotId`） |
| `getAllValidReminders()` | **不存在** | 没有"列出我的提醒"的公开 API。对应物 = 本地 flag + `PendingIntent` 存在性探测（DESIGN §8） |
| `updateReminder(id, req)` | **不存在** | 同一个 `PendingIntent` 重设即覆盖（文档保证前一条会被取消） |
| `cancelReminder(id)` / `cancelAllReminders()` | `AlarmManager.cancel(pi)` | 逐条取消；没有"批量取消我的" API，自己遍历三个槽位 |
| `ReminderRequestAlarm.daysOfWeek` | **不存在** | 语义改成"触发后重排下一次"；需要"仅工作日"时落盘位掩码 |
| `ReminderRequestTimer` / `ReminderRequestCalendar` | `setExactAndAllowWhileIdle` | 一次性提醒：相对时间 / 绝对时间都只是不同的 `triggerAtMillis` |
| `slotType = SOCIAL_COMMUNICATION` | `NotificationChannel` 的 importance | 鸿蒙的"槽位类型"承载"重要到会响"；Android 上由渠道重要性承载，**必须 `IMPORTANCE_HIGH`** |
| `ringDuration` / `ringChannel` | **不存在** | 通知音只响一次。要"像闹钟一样持续响"得自己做（DESIGN §4.5） |
| `wantAgent {pkgName, abilityName}` | `PendingIntent.getActivity()` | 用 `Intent(context, MainActivity::class.java)`，不需要写包名字符串 |
| `ohos.permission.PUBLISH_AGENT_REMINDER` | `SCHEDULE_EXACT_ALARM` / `USE_EXACT_ALARM` | 见 DESIGN §3 |
| AGC「开放能力申请」+ 云端鉴权 `110002` | **不存在** | Android 侧没有任何审批；这是本项目的核心增量 |
| 配额（180 条上限之类） | **不存在** | 精确闹钟没有"条数"配额；只有 Doze 下"每 app 每 9 分钟一次"的触发节流 |
| `1700004`（bundle/ability 名写错） | 对应"组件名写错" | Android 上表现为：Intent 指向的 receiver 没在 Manifest 声明 → **能设上但永不触发**，同样是静默坑 |
| ArkUI `@State` 的引用刷新 | Compose / 普通状态 | 与提醒语义无关，属 UI 层 |

一句话总结：**鸿蒙的"对账"主语是系统（系统告诉你有哪些提醒），Android 的"对账"主语是我们自己**
（系统不告诉你，只能靠本地记账 + 探测）。这一条决定了 DESIGN §8 的整个设计。

---

## 6. 错误语义（必须写对，别记错）

### 6.1 鸿蒙 `reminderAgentManager` 错误码

以 SDK `@ohos.reminderAgentManager.d.ts` 为准（2026-12-11 核对）：

| code | 含义 | 用户处置 |
|---|---|---|
| `201` | **权限被拒**（本能力上表现为 ACL / 开放能力未授予） | 只能等审批 / 重签 Profile |
| `401` | 参数非法（时间越界等） | 检查 hour/minute 是否被 clamp |
| `1700001` | 通知未开启 | 用户自己去开通知 |
| `1700002` | **提醒配额已满（条数超限）** | 删几条就好，跟权限无关 |
| `1700003` | 提醒不存在 | 取消时不算失败 |
| `1700004` | 包名 / Ability 名不存在（`wantAgent` 写错） | 改常量 |

**易错点（务必按这个写）**：

> **`1700002` = 配额超限，不是权限问题。**

但它有一个同码双因的陷阱（原注释）：

> 两种完全不同的原因都会落到这个码上（2026-12-11 实测）：
> 1) 真有 N 条提醒占满了配额 -> 关掉几条即可
> 2) **代理提醒能力未授予** -> 系统侧配额直接是 0，与已有提醒条数无关
>
> 所以文案必须同时覆盖两种情况，否则会把用户引去删并不存在的提醒。

判断"到底是不是权限问题"的唯一可靠依据是 `201`：

> 真正的「权限没批」只有 201；1700002 是配额问题，不能混为一谈

### 6.2 AGC 侧 `Fingerprint verification error: 110002`

这是**云端能力鉴权层**的错误，不是我们代码的错误，也不是权限被拒（`201`）。
`KNOWLEDGE.md` §13.5 的三段日志必须原样记在这里，避免后来者重复诊断：

```
E cloudinterfaceauth/AuthService: local check callerUid: 20020335,
    ungranted capability: com.huawei.service.notification.agentreminder
E cloudinterfaceauth/AuthService: Fingerprint verification error: 110002,
    clientId: 6917623061643855782, isTestEnv: 0, Fingerprint: 15EF****3D39
W foundation/Ans: VerifyCloudCapability failed. uid = 20020335, capability = reminder_capability.
W foundation/ANS_REMINDER: The number of reminders exceeds the limit[0].
```

要点：

- `110002` 的语义 = 云端指纹校验失败（AGC 侧绑定的证书指纹与本地签名材料对不上），
  **导致的结果**才是 `1700002`（能力未授予 → 配额 0）。
- "不是没网""不是通知权限""不是签名用错证书""不是 Profile 与 p12 不配套"——这四条都已验过，
  不要重查（§13.5 有逐条证据）。
- 判据速查：`reminderId` 变真数字 + 通知真弹出 = 通；仍 `1700002` + 上述三段日志 = 能力仍未授予。

**对 Android 的意义**：整条链路（AGC 申请 → Profile 能力字段 → 云端指纹 → 配额）在 Android 上
**完全不存在**。Android 的门槛只剩**两个互相独立的权限**，且都是本地可判定的：

| 门槛 | 不满足时的现象 |
|---|---|
| 精确闹钟（`USE_EXACT_ALARM` 或 `SCHEDULE_EXACT_ALARM`） | 注册直接失败（抛异常 / `canScheduleExactAlarms()` 为 false） |
| 通知（`POST_NOTIFICATIONS` + 渠道未被关） | **闹钟照响、通知不出现**——用户视角与"没响"完全一样 |

**这两条必须一起校验，缺一不可**（lead 明确要求补的一条）：
只检查精确闹钟就宣布"已生效"，等于把鸿蒙的 `1700002` 假成功换个平台重演一遍。
实现上收敛成一个"能力门"（DESIGN §3.6）：`exactAlarmOk && notificationsOk` 全为真才允许打开开关。
注意 `USE_EXACT_ALARM` **不会**替代通知权限——它是"能排准点闹钟"，不是"能显示东西"。

### 6.3 Android 侧的错误面（实现规格见 DESIGN §3 / §8）

> 当前构建采用 `USE_EXACT_ALARM`（安装即授予，见 DESIGN §3.3），
> 所以下表前两行**在开发构建上通常不会出现**，但代码路径必须保留 ——
> 一旦切回 `SCHEDULE_EXACT_ALARM`（上架 Play 时必须切，见 DESIGN §3.4 的技术债），它们立刻生效。

| Android 状态 | 何时出现 | 用户话术（要点） | 能否自愈 |
|---|---|---|---|
| `canScheduleExactAlarms() == false` | **仅 `SCHEDULE_EXACT_ALARM` 路径**：Android 14+ 新装默认拒绝，或用户手动关闭 | "系统还没允许本应用设置精确闹钟" + 跳设置页 | 用户授权后自动重排 |
| `setExact*` 抛 `SecurityException` | 同上，且是运行时才发现 | 同上，但必须**当场回滚开关** | 同上 |
| `POST_NOTIFICATIONS` 被拒 | Android 13+ | "通知被关掉了，到点不会有任何提示" | 用户授权 |
| 通知渠道被用户关闭 | 任意版本 | "本应用的『提醒』通知渠道被关闭了" | 用户授权 |
| 勿扰模式 / 静音 | 任意版本 | 只提示、不报错（不是错误） | 用户设置 |
| 全屏通知权限被拒 | Android 14+，targetSdk >= 34 | "锁屏不会全屏弹出，只显示横幅" | 降级，不算失败 |
| 一次性提醒超过 7 天 | 解析出"下个月的某天" | "最远只能设到 {日期}，再远我记不住" | 用户改时间（**不静默截断**） |

---

## 7. 开机重注册（`resyncRemindersOnBoot`）的语义

鸿蒙侧函数签名与返回值（原样）：

```ts
export async function resyncRemindersOnBoot(ctx: common.UIAbilityContext): Promise<string>
```

- 读 `reminders.json` → `reconcileSlots()` → 再把校正后的结果 `saveSlots()` 落盘 →
  返回给日志看的一行摘要（不是给界面看的）。
- 摘要的拼接顺序固定：`系统侧已有 N 条` → `重新注册 N 条` → 错误（人话） → 落盘错误。

**为什么必须有这一步**（原注释）：

> publishReminder 返回的 reminderId 只活在系统侧。重装 / 清数据 / 系统重置后本地 json 还在、
> 系统里的提醒已经没了，此时开关显示「开」但永远不会响 —— 正是最需要防的「假成功」。
> 所以用 getAllValidReminders() 拿系统真实清单来校正本地状态。

对账函数的失败处理规则（两条，都要继承）：

1. **不抛异常**，把第一个错误码带回给调用方显示；
2. **发布失败的槽位一律 `enabled = false`**（真实状态优先）；
3. 查询系统清单这一步失败时**不要**据此认定"系统里没有"，退化成"相信本地记录"
   （原注释：ACL 没批时 `getAllValidReminders` 必然报 201，但不能因此把所有提醒重发一遍）。

三处调用点，Android 侧必须真的接上（鸿蒙侧 `resyncRemindersOnBoot` **目前没有调用方**，
原注释里承认了："即使不接，页面每次打开也会做同样的对账，只是「启动即修」变成「进页面才修」"）：

| 时机 | 鸿蒙 | Android |
|---|---|---|
| App 启动 | `EntryAbility.onCreate`（未接） | `Application.onCreate` |
| 进提醒页面 | `aboutToAppear` → `reconcile()` | 页面 `LaunchedEffect` / `onResume` |
| 开机后 | 无 | `BootReceiver` 收 `BOOT_COMPLETED`（必须新增） |

Android 多出来的两个时机（因为 `AlarmManager` 的条目会因系统事件失效）：
时区/时间被改（`ACTION_TIMEZONE_CHANGED` / `ACTION_TIME_CHANGED`）、
精确闹钟权限被授予（`ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`）。
见 DESIGN §2.6。

### 7.1 重注册与「错过」的先后顺序（不能反）

`rescheduleAll()` 会覆盖 `nextTriggerAt`，而 `nextTriggerAt` 正是判断"有没有错过"的唯一证据。
所以顺序必须是：

```
先做错过判定（写 lastFireResult = "missed"，见 §8.6）
   -> 再 schedule()（覆盖 nextTriggerAt）
   -> 最后一次 save()
```

反过来的后果：重启后先重排，旧的 `nextTriggerAt` 被明天的时刻覆盖 →
判定永远看到"未来的时刻" → **错过了也永远检测不到**，铁律 7 的"如实承认"就失效了。
这一段是 Android 侧新增的，鸿蒙侧没有对应逻辑（鸿蒙侧根本不知道有没有响过）。

---

## 8. 持久化：`reminders.json`

### 8.1 位置与结构

- 位置：`filesDir` 下，与 `persona_override.txt` / `active.txt` / `reminders.json` 同级。
  Android 对应 `context.getFilesDir()/reminders.json`（相对路径相同）。
- 键名固定为 `morning` / `evening` / `custom`，字段全可选（手改坏文件也不能让页面崩）。

```json
{
  "morning": { "enabled": true,  "hour": 7,  "minute": 30, "reminderId": 100, "content": "おはよう、今日も一緒に頑張ろうね|||早上好，今天也一起加油吧" },
  "evening": { "enabled": true,  "hour": 22, "minute": 30, "reminderId": 101, "content": "おやすみ、ゆっくり休んでね|||晚安，好好休息哦" },
  "custom":  { "enabled": false, "hour": 12, "minute": 0,  "reminderId": -1,  "content": "時間だよ、ちょっと一息つこうか|||到时间啦，稍微歇一会儿吧" }
}
```

### 8.2 读取的三种降级（必须能区分）

| 状态 | 判据 | 结果 | 是否算错 |
|---|---|---|---|
| 文件不存在 | `accessSync` 失败 / `File.exists() == false` | 用默认值 | **不算错**（第一次装 / 还没设过） |
| 文件读不出 | IO 异常 | 用默认值 + error | 算错（沙箱异常），说明原因 |
| JSON 坏了 | `JSON.parse` 抛 | 用默认值 + error | 算错（手改或写一半断电），说明原因 |

### 8.3 字段级合并与 clamp

- 逐字段合并：坏字段单独回落默认值，不让一个字段拖垮整张表（`mergeSlot`）。
- `hour` clamp 到 0~23、`minute` clamp 到 0~59，且 `Math.round` 后再 clamp
  （原注释：手改的 json 里出现 `hour=99` 这种值，原样塞给 publishReminder 会被判 `401`）。
- `reminderId` 读取时也 `Math.round`。

### 8.4 写入

鸿蒙侧直接 `CREATE|WRITE_ONLY|TRUNC` 写字符串：

> 直接写字符串走同一套 UTF-8 编码，而且**不会带 BOM**（BOM 会让 JSON.parse 在其他工具里失败）

Android 侧**改进一处**：先写 `reminders.json.tmp` + `fd.sync()`，再 `renameTo` 覆盖。
理由：鸿蒙侧 8.2 表里"JSON 坏了（写一半断电）"这个失败模式，在 Android 上用"临时文件 + 原子改名"
直接消除，成本只有三行。其余规则（UTF-8 无 BOM、返回 `null`/空串表示成功、错误文案带"重启后会丢掉这次的设置"）
原样继承。

### 8.5 Android 侧扩展字段（只增不改）

| 新增字段 | 类型 | 语义 |
|---|---|---|
| `desired` | boolean | 用户意图（"我想让它开"）。铁律 1 要求开关显示系统真实状态；没有这个字段，一次注册失败就把用户意图丢了 |
| `registered` | boolean | 我们上一次成功注册的那条闹钟是否仍然有效（本地记账，探测为辅） |
| `nextTriggerAt` | number | 下次触发的 epoch 毫秒（0 = 没有）。给界面显示"下次触发"，也是和 `dumpsys alarm` 对账的依据；**同时是"有没有错过"的判据**（§8.6） |
| `alarmClockMode` | boolean | 「闹钟模式」。`true` = 该槽位用 `setAlarmClock`（准点、状态栏图标、可打断勿扰）。早安/晚间恒为 `false`（问候类），自定义默认 `false`、由用户勾选（lead 决策 ②） |
| `lastFireAt` | number | 上次**应当被触发**的那个时刻（epoch 毫秒，0 = 从未）。**注意不是"上次成功弹通知的时刻"**，而是"计划触发时刻"，这样才有可比较的基准 |
| `lastFireResult` | string | 上次的结果，取值见下表。**必须有**，否则界面无从判断"错过"是没响还是响过 |
| `lastError` | string | 上次失败的 code + 原始 message（横幅用，等价于鸿蒙的 `permCode`/`permMsg` 落盘） |

`lastFireResult` 的取值（只允许这四个，多一个都不行）：

| 值 | 含义 | 谁写 |
|---|---|---|
| `""` | 从没触发过 | 默认 |
| `fired` | 到点触发，且通知已发出去 | `ReminderReceiver` |
| `notify_failed` | 到点触发，但通知没发出去（权限/渠道问题） | `ReminderReceiver` |
| `missed` | 该响的时候设备不在可用状态（关机/重启/被清理），本次**不补发**，只记录 | `rescheduleAll()` 检测时写 |

**命名说明**：v1 文档里这个字段叫 `firedAt`；lead 拍板后统一成 `lastFireAt`（语义同时从
"真正触发时刻"收窄为"计划触发时刻"，否则无法判断错过）。读取时**兼容旧键** `firedAt`，
写入一律写新键 —— 因为文档 v1 从未真正落盘过，这个兼容只是防御性的，写进 `merge()` 里一行即可。

**兼容规则（重要）**：共用键名（`enabled/hour/minute/reminderId/content`）**不改名、不改语义**，
只允许增加新键。鸿蒙侧的 `RawCfg`/`RawSlot` 只取已知字段，未知键会被忽略
→ 于是这个文件在两端都读得动（Android 写入的文件拿回鸿蒙只会看到已知字段）。

### 8.6 「错过」的判定算法（唯一实现）

`rescheduleAll()` 在**覆盖 `nextTriggerAt` 之前**，必须逐槽位做一次判定，否则证据就被自己抹掉了：

```
输入：slot（含 nextTriggerAt / lastFireAt / lastFireResult）、now
1) 若 slot.desired == false            -> 跳过（用户关掉的，不关心错过）
2) 若 slot.nextTriggerAt == 0          -> 跳过（从没排过）
3) 若 now < slot.nextTriggerAt + GRACE -> 没到点/刚到点，跳过（GRACE = 90 秒，容忍触发漂移）
4) 若 slot.lastFireAt >= slot.nextTriggerAt -> 已经响过了，跳过（重排失败但确实响过，不算错过）
5) 否则：这是一次错过
      slot.lastFireResult = "missed"
      slot.lastFireAt     = slot.nextTriggerAt   // 以"计划时刻"记账，便于界面说"上次 07:30"
      -> 写一句状态行给界面（内容见铁律 7）
6) 之后才调 schedule() 覆盖 nextTriggerAt
```

`GRACE = 90` 秒的理由：`setExactAndAllowWhileIdle` 在 Doze 下可能晚到 9 分钟内，
但这段时间内触发仍会由 receiver 正常记账（`lastFireAt >= nextTriggerAt`），
所以正常的"晚到"不会落进第 5 步。90 秒只用于吸收系统时钟微调与我们的探测延迟。

**界面规则**（铁律 7 的落地）：

- 只在提醒页的**状态行**显示一次：「上次 07:30 的问候已错过（设备当时不在线）」；
- 用户看过一次后（下次进入页面或用户任何一次操作）清空 `lastFireResult`，不再重复唠叨；
- **不弹窗、不响铃、不发通知、不进对话上下文**。

---

## 9. 意图触发的提醒（来自 `AssistantExt`）

这些是"用户对着角色说一句话"产生的提醒，和上面三个固定槽位是两套东西，
但**共用同一套系统调度能力**。

### 9.1 鸿蒙侧三种请求类型 → Android 对应

| 用户说法 | 鸿蒙请求类型 | 关键参数 | Android 对应 |
|---|---|---|---|
| "10 分钟后提醒我喝水" | `REMINDER_TYPE_TIMER` | `triggerTimeInSeconds` | `setExactAndAllowWhileIdle(RTC_WAKEUP, now + relSec)` |
| "明天下午三点提醒我开会" | `REMINDER_TYPE_CALENDAR` | `dateTime{year,month,day,hour,minute}` | 同样的 API，`triggerAtMillis` 用算出来的绝对时刻 |
| "每天 7 点叫我起床" | `REMINDER_TYPE_ALARM` | `hour/min/sec/daysOfWeek` | 槽位链（触发后重排），不另开机制 |

三者共用的通知 id 分工在 Android 侧要**修一个鸿蒙的缺陷**：
鸿蒙的 `buildAgentRequest` 用 `1001/1002/1003`（timer/calendar/兜底），
与槽位页的 `1001/1002/1003` 撞号 —— 一次日历提醒会**覆盖掉槽位通知卡片**。
Android 侧：槽位固定 `1001~1003`，一次性提醒从 `2000` 起自增。这条差异要写进实现。

### 9.2 时间解析与上限（已定：保留 7 天）

- 解析顺序：先相对时间（"10 分钟后"），再绝对时间（"明天下午三点"）。
- 两样都解析不出来时**如实追问**，不许瞎猜：

  > 听懂了是提醒，但没说时间 —— 老实问一句，别瞎猜

  文案："什么时候提醒你？说个时间吧。"（闹钟版："你想定几点的闹钟？"）
- **上限保留 `MAX_TIMER_SEC = 7 * 24 * 3600`**（lead 2026-12-11 拍板，①）。
  超了就说：

  > 超过一周的提醒我记不住，说个近一点的时间吧。

  理由（为什么技术上做得到却不做）：

  - 这是**陪伴类**提醒，不是日程管理。设三个月后的提醒，在换机/重装/清数据后必然失效，
    属于**给出无法兑现的承诺**；
  - 7 天既够用，又能在"一次重装/一次长时间离线"的窗口内保住兑现率；
  - 超过 7 天的单次提醒不在任何"已注册可核对"的范围内，它的失败用户无从察觉。

  **UI 规则**：超限时**明确挡住并说明原因**（"最远只能设到 X 月 X 日"），
  **绝不静默截断**——静默截断等于用户以为设上了、实际时间被改过，就是另一个版本的假成功。

  Android 侧唯一的例外：**三个固定槽位是每天重复的，不受 7 天限制**（它们每次触发后只排下一次，
  永远落在 7 天内）。7 天限制只作用于一句话产生的一次性提醒。

### 9.3 失败时的诚实说明（`localOnly`）

鸿蒙侧代理提醒失败时会退到内存定时器（`setTimeout`），并强制加一句提醒：

> 之前只说「アプリをひらいているあいだだけど」太轻描淡写，用户会以为真设上了。
> 必须说清楚：这不是系统闹钟，关掉 App 就没了

Android 侧：`AlarmManager` 是系统能力，不需要"内存定时器兜底"，
所以这段悲观文案**基本用不上**。但保留一个例外：当精确闹钟权限被拒、用户又坚持设置时，
可以说"这个提醒只在 App 打开时有效"——**前提是真的用内存定时器实现了**。
没有实现就别说，直接如实报"现在设不了"（对应鸿蒙侧"抱歉，这次没能设置成功"）。

### 9.4 前台时"顺便说出来"

鸿蒙用内存回调（`setLocalFireHandler`），因为 App 被冻结时不走通知也能听见。
Android 上 receiver 会在**独立进程生命周期**里被拉起，那个内存回调不一定存在。所以：

- 通知**永远**由 receiver 发（不依赖 App 是否活着）；
- "让她顺便说出来"改为两种：用户点通知打开 App 后朗读；或 App 恰好在运行时由 receiver 回调触发。

---

## 10. 不在本规格范围

- 天气 / 电量 / 打开应用等其它意图（属 `AssistantExt` 其它分支，A3 负责移植清单）
- 提醒页的视觉稿（沿用鸿蒙配色：背景 `#0E1016`、卡片 `#161A22`、主色 `#5FD3A0`、错误 `#FF7B72`）
- 卡片/角色的选择（属 A3）

## 11. 已定决策（lead 2026-12-11 拍板）

五项全部已拍板，**不再开放讨论**；后续如要推翻，在 `ANDROID_DESIGN.md` 加一条新 ADR，不要悄悄改。

| # | 议题 | 决策 | 理由（原文要点） | 影响面 |
|---|---|---|---|---|
| ① | 一次性提醒上限 | **保留 7 天**，超限 UI 明确挡住 | 陪伴类提醒不是日程管理；三个月后的提醒在换机/重装/清数据后必然失效，属于**给出无法兑现的承诺**；不静默截断 | §9.2、`scheduleOneShot()` 的范围校验 |
| ② | 早安是否用 `setAlarmClock` | **分级，默认不用**：问候类固定 `setExactAndAllowWhileIdle`；自定义给「闹钟模式」开关（默认关），勾上才 `setAlarmClock` | 问候晚几分钟无伤，而 `setAlarmClock` 的状态栏常驻图标 + 打断勿扰**代价大于收益**；**问候和闹钟是不同的产品语义，不要用同一种调度策略硬套** | 新增 `alarmClockMode` 字段、`schedule()` 分支、UI 开关 |
| ③ | 错过是否补发 | **不补发**。打开 App 时状态行如实写"上次 07:30 的问候已错过"，落盘 `lastFireAt` + `lastFireResult`，**仍不许它自己补说** | 补发会在错误时间打扰（半夜补一句早上好比不补更糟） | 铁律 7、§8.5、§8.6、`rescheduleAll()` |
| ④ | json 导入入口 | **做，但排在 P2**：SAF `OpenDocument` 选文件 + 严格校验（字段 clamp、`\|\|\|` 格式、时间范围）。**导出一起做**（换机要用），导出到 `Download/` 走 MediaStore | 迁移/备份价值高，成本低 | 新页面（不在本次骨架内） |
| ⑤ | 三固定槽位形态 | **保留** | 固定槽位让"开关=系统真实状态"的对账有确定边界（3 条 vs 动态 N 条），且与"未注册 ≠ 已关闭"的三态角标天然契合；将来扩展成自由列表再单独立项 | 无需改动 |

### 11.1 ④ 的导入/导出规格（P2 实现时照这个做）

导出：

- 目标：`MediaStore.Downloads` 下的 `liveTTS/reminders-YYYYMMDD-HHmm.json`（不需要存储权限）；
- 内容：**原样的 `reminders.json` 文本**（含 Android 扩展键），UTF-8 无 BOM；
- 同时导出到 `Download/` 而不是仅 `filesDir`，否则用户换机时拿不到。

导入（`ActivityResultContracts.OpenDocument`）：

| 校验项 | 规则 | 失败处理 |
|---|---|---|
| 是合法 JSON 对象 | `JSONObject` 能解析 | 拒绝并提示"文件不是 reminders.json" |
| 顶层键 | 至少含 `morning`/`evening`/`custom` 之一 | 拒绝 |
| `hour` / `minute` | clamp 到 0~23 / 0~59 | 静默 clamp（与读取路径一致） |
| `content` | 长度上限（如 500 字符）、`\|\|\|` 最多一个 | 超限截断并提示 |
| `enabled` / `desired` | 只采用 `desired`；**`enabled` 一律置 false 后再重排** | 必须——导入的"开"在这个设备上没有任何系统条目（与 §7.3 的迁移规则同源） |
| `reminderId` | 忽略，写 `-1` | 无 |
| 文件大小 | 上限 1 MB | 拒绝 |

导入完成后必须走一次 `rescheduleAll()`，失败的槽位按铁律 1 回弹。


