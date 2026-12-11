# A11 人格层（`app/src/main/java/com/livetts/android/persona/`）实施说明

> 规格来源：`docs/assets/PERSONA_PORT.md`（下称 PORT）、`docs/reminder/SPEC.md` §4、
> `docs/assets/LCARD_SPEC.md` §9。
> 只读参考：`<assets-dir>\entry\src\main\ets\services\{PersonaEngine,IntentRouter,TtsText,AssistantExt}.ets`、
> `<assets-dir>\_cards\hk416_full.lcard` 内 `lines.json`。
>
> 这一层是纯 Kotlin（**不 import `android.*`**），所以：JVM 单测能跑、真机/模拟器上
> 能脱离 App 直接用 `app_process` 验证（见 §5）。

---

## 1. 文件清单

| 文件 | 行数 | 职责 | 对应鸿蒙源码 |
|---|---|---|---|
| `persona/PersonaPrompts.kt` | 247 | `DEFAULT_PROMPT` / few-shot / 每轮 user 文本 / 情境 | `PersonaEngine.ets:98-196,318-338`、`Index.ets:722-741` |
| `persona/ReplyParser.kt` | 361 | `stripTags` / `firstSentence` / `parseReply` / `parse` / `hasKana` / `looksLikeMeta` / 早停 / `isJaSafe` | `PersonaEngine.ets:360-375,665-694,716-778` |
| `persona/IntentRouter.kt` | 446 | 9 条意图正则 + `hasTimeWord` 3 条 + 台词模板 + `jaNum/jaMinute/jaHour` | `IntentRouter.ets:13-254` |
| `persona/TtsText.kt` | 144 | `normalize` / `split`（40/硬切 80）/ 常量（30/40/80 对照） | `TtsText.ets:15-82` |
| `persona/LineBank.kt` | 417 | 懒加载卡内 `lines.json` + 内置兜底台词 | `Index.ets:27-28,765-783` |
| `test/.../persona/*Test.kt` | 6 个文件 114 用例 | 见 §4 | — |
| `test/.../persona/PersonaDeviceSelfTest.kt` | 174 | 真机/模拟器 `app_process` 自检入口（**不进 APK**） | — |

---

## 2. few-shot 是怎么塞进"只有 system+user 两段"的 JNI 的

`native/llama_jni.cpp` 只接受 system + user 两段，而鸿蒙是五段 ChatML（system、few-shot 的
user、few-shot 的 assistant、本轮 user、assistant 引导）。因为 JNI 的 tokenize 用
`add_special=true, parse_special=true`，**字符串里的 `<|im_end|>` / `<|im_start|>` 会被当成真
控制 token**，所以 few-shot 可以整段作为内容塞进两个槽之一，拼出来的字节序列与鸿蒙
`buildPrompt` **完全一致**：

- 默认：`PersonaPrompts.buildSystem(system)` 把 few-shot 接在 **system** 槽末尾，
  `buildUser(text, context)` 只放 `(情境)\n{输入}/no_think`。
  好处：A9 的 warm 快照边界就是 `BuildSystemPart(system)`，few-shot 自动进快照，
  第二轮起不再重新 prefill（约省 30 token/轮）。
- 备选：`buildSystem(system, withFewshot = false)` + `buildUserWithFewshot(text, system, context)`。
  字节完全相同，但 few-shot 每轮都要 prefill（真机约 +2.4 s/轮）。

两条路都有测试钉死（`PersonaPromptsTest.systemSlotPlacementReproducesHarmonyPrompt` /
`userSlotPlacementReproducesHarmonyPrompt` / `bothPlacementsProduceTheSamePrompt`）。

---

## 3. 与规格的偏差清单（逐条给理由）

### D1. few-shot 放 system 槽（默认）
理由见 §2。风险：如果 A9 改了 `BuildSystemPart` 的模板，这里会跟着变；
`PersonaPromptsTest` 的那三条 golden 断言就是闸门，改模板必须先改测试。
另注：PORT §2.4 第 1 条「few-shot 不能写进 system」说的是**把示例当人设正文**写进去；
这里放的是完整 ChatML 多轮结构，模型看到的 token 序列与鸿蒙一致，不违反该约束。

### D2. `FEWSHOT_HK416` 用正字「遅」U+9045
PORT §2.1 记录鸿蒙旧版是错字「遄」U+9044。2026-12-12 复核当前工作副本
`PersonaEngine.ets:177` 的码点已是 `U+3075 U+3093 U+3001 **U+9045** U+3044 U+308F` ——
鸿蒙侧已自行修正，与 PORT 的"用正字"要求一致。`PersonaPromptsTest.fewshotHk416UsesCorrectKanji`
断言含 U+9045、不含 U+9044。

### D3. `BILINGUAL_RULE` 保留为 `""`
PORT §13 表 #3 说它是空字符串死代码；复核当前鸿蒙工作副本**该常量已被整段删除**
（`grep BILINGUAL_RULE` 全仓 0 命中）。保留一个空值只为对照旧日志，KDoc 明确写"必须一直是空的"。

### D4. 气泡与声音都只取第一句（`parse()`）
鸿蒙 `parseReply(raw, true)` 给气泡完整多句、流式语音也念多句。Android 侧 TTS 只念第一句
（任务给定的前提），所以 `parse()` 对 **jp 和 zh 都取第一句**，保证"听到的"与"看到的"一致；
需要完整多句的场景仍可调 `parseReply(raw, full = true)`（保留原行为，旧日志对账要用）。

### D5. `parse()` 清掉分隔符残留
鸿蒙在 `|||` 位于第 0 位时落到"整段当日语"，于是 `|||你好` 会被原样送合成；右侧再出现
`|||` 时气泡会显示 `中|||文`。竖线进 G2P 是噪音、气泡里是明显 bug，所以 `parse()` 把
2 个以上连续竖线删掉并去掉首尾单竖线。`parseReply` 保持鸿蒙原行为不动。

### D6. 全角空格修正（本项目最隐蔽的一类偏差，逐处列全）
JS 的 `\s` 含 U+3000，Kotlin/Java 的 `\s` 不含，而且 Java 的 `\S` **反而**包含 U+3000。
逐处改成 `[\s\u3000]` / `[^\s\u3000]`：

| 位置 | 原正则 | 不改会怎样 |
|---|---|---|
| `IntentRouter.OPEN_APP_RE` 前缀/动词后的空白 | `\s*` | 「打开　微信」（全角空格）漏判 → 掉进 LLM |
| `IntentRouter.OPEN_APP_RE` 应用名 | `\S{1,10}` | Java 的 `\S` 把 U+3000 当非空白，语义与 JS 相反 |
| `IntentRouter.hasTimeWord` 三条 | `\s*` | 「八　点叫我」漏判 → 掉进 LLM（ASR 会吐全角空格） |
| `IntentRouter.HOUR_WORD_RE`（定+钟点） | `\s*` | 「定一个　九　点的」漏判 |
| `ReplyParser.firstSentence` 首尾引号空白 | `\s` | 全角空格开头/结尾的引号剥不掉 |
| `ReplyParser.firstSentence` 连续空白 | `\s{2,}` | `あ　　い`（两个全角空格）不会被压成一个 |
| `ReplyParser.LEAD_ACTION` 动作括号后空白 | `[\s　]`（原样有） | 已显式含 U+3000，无需改 |
| `ReplyParser.TAG_LOOSE`（stripTags 第 4 条） | `[^<>\s]` | 带全角空格的残留 `<think>　` 匹配不上 |

`IntentRouterTest` 里 `fullWidthSpace*` / `hasTimeWord*` / `alarmVerbPlusClockFullWidthSpace`
专门钉这几个 case，并且**同时断言"朴素的 Kotlin 正则确实会漏"**，让下一个人看到这条修正是必要的。

### D7. 数字读法越界不抛异常
鸿蒙 `jaNum` 超出 0..99 会拼出 `undefined…`；Kotlin 侧会触发 `ArrayIndexOutOfBounds`。
这里改成返回阿拉伯数字本身（宁可读错，也不能在 TTS 路径上抛异常）。
`jaMinute` 同样只覆盖 0..59。

### D8. 0 分不念「ゼロふん」
PORT §9.8 已知瑕疵 1 明确建议"保留 `jaMinute` 行为，在调用处跳过 0 分词"。
实现为 `IntentRouter.minutesJa(minute)`（0 → `""`），只被 TIME 模板与
`PersonaPrompts.buildContext` 使用；`jaMinute(0)` 本身仍返回 `ゼロふん`（测试锁住）。
效果：12:00 念「今は午後のじゅうにじよ。」

### D9. `TtsText` 只移植 `normalize` / `split`，不含 `concatWithGap` / `normalizePeak`
A2 已在 `tts/G2P.kt` 末尾落了 `com.livetts.android.tts.TtsText`（`normalize`+`split`），
`TtsEngine.saySentences()` 内部已做"切句 + 插 GAP_MS + 拼接"。persona 层再写一份就是
死代码 + 双份维护。persona 需要的是"送 TTS 之前判断该切几段"，所以只留这两个方法。
两份实现的漂移由 `TtsTextTest.crossCheckAgainstTtsPackage` 逐串比对守住
（persona 不能直接复用 tts 那份：`tts/G2P.kt` 依赖 `org.json`，在 JVM 单测里是 stub）。

### D10. 分钟读法只保留一份，且 TIME/DATE/情境都用同一份
PORT §9.8 已判定两份实现"输出一致"其实是**错的**：
- `IntentRouter.jaMinute(4)` = `よんふん`，`AssistantExt.jaMinutes(4)` = `よんぷん`；
- 整十：`にじゅっぷん` vs `にじゅうぷん`。

按 PORT 的硬要求"逐字照抄 IntentRouter 那三份"，这里移植的是 `IntentRouter` 版本，
TIME/DATE/情境全部走它。**执行侧如果要报时间，必须用这一份**，不要再分叉。

### D11. 情境用假名，PORT §2.4 的示例用阿拉伯数字
PORT §2.4 的示例写成 `(今は午後の3時11分。外の天気は見えない。)`，但 §10.1 引用的代码是
`jaHour(hh) + jaMinute(mm)`（假名）。按**代码**实现：`今は午後のじゅうごじじゅういっぷん。外の天気は見えない。`
理由：G2P 会丢掉阿拉伯数字，示例里的写法会让 TTS 念不全。

### D12. `OPEN_APP` 的既有"过宽"行为照抄
鸿蒙注释说「打开」太宽所以额外锚定，但 `^…(打开…)\s*\S{1,10}$` 其实**会**命中「打开心结」。
逐字移植保留该行为（`IntentRouterTest.openAppStaysNarrow` 断言它命中，把事实写进测试），
执行侧靠"这个名字我认不认识"回落兜底台词。

### D13. `isJaSafe` 搬过来但保持不调用
PORT §8 的硬要求。测试专门断言它会误杀带 `、` 与 `「」` 的正常日语
（`ReplyParserTest.isJaSafeIsKeptButKnownToMisjudgeNormalJapanese`），谁想启用先看那条测试。

### D14. `LineBank.tapHead/tapBody` 在命中的 key 里随机
鸿蒙 `pickLine()` 是"逐个 key 找第一个命中"，任务要求"随机一条台词给轻点"。折中：
`tapHead/tapBody` 在命中的几个 key 里随机（且不会连续重复同一句），
`byKey(key)` 保留鸿蒙的精确语义。

### D15. 日志用可注入 `logger`，默认静默
persona 包不能 `import android.util.Log`（否则 JVM 单测跑不了）。
`IntentRouter.logger` / `LineBank.logger` 都是 `((String) -> Unit)?`，接线时注入
`Log.i("LivettsPersona", it)` 即可；不注入就什么都不打。

### D16. `route()` 的时钟是注入的
鸿蒙直接 `new Date()`；这里 `route(text, clock = ClockSnapshot.now(), random = Random.Default)`，
单测才能钉死时间点。等价性由 `ClockSnapshot.of` 保证（`dayOfWeek = DayOfWeek.value % 7`，
与 JS `getDay()` 一致，测试覆盖周日/周六）。

### D17. `hasTimeWord` 从 private 改为公开
测试要直接钉那三条正则；执行侧想复用也不必抄一份。

### D18. 依赖变更（唯一一处）
`app/build.gradle.kts` 的 `dependencies` 末尾加：

```kotlin
testImplementation("junit:junit:4.13.2")
```

`testImplementation` 不会进 APK。Kotlin/AGP/Gradle/BOM 版本一个都没动。

---

## 4. 验证

### 4.1 JVM 单测（114 用例，全绿）

```
.\gradlew.bat testDebugUnitTest --console=plain    ->  BUILD SUCCESSFUL

IntentRouterTest        26   0 failed
JaNumeralsTest          10   0 failed
LineBankTest            16   0 failed
PersonaPromptsTest      16   0 failed
ReplyParserTest         35   0 failed
TtsTextTest             11   0 failed
TOTAL                  114   0 failed, 0 skipped
```

明细落盘：`docs/persona/evidence/a11-unittest-summary.txt`。

要点用例：
- `ReplyParser`：正常 / 无分隔符 / 只有日语 / 流式中途（3 种）/ 空串 / 空白 / 多余换行 /
  中文含 `|||` / `|||` 在 0 位 / 假装翻译 / 模板残留 / 停止词 / 30 字上限 / 动作括号 /
  引号 / `parseReply(full)` / 早停 / `isJaSafe` 误杀事实。
- `IntentRouter`：TIME/DATE/WEATHER/BATTERY/OPEN_APP/ALARM×3/REMINDER 共 9 条正则，
  优先级、全角空格 4 组、`hasTimeWord` 三条、`ClockSnapshot` 换算。
- `JaNum/JaMinute/JaHour`：0~59 全量（`jaHour` 0~23 手写 + 24~59 公式），无阿拉伯数字。
- `LineBank`：真卡 10 条、ZIP/目录两种形态、坏路径/坏 ZIP 回落、不连续重句。
- `PersonaPrompts`：与鸿蒙 `buildPrompt` 逐字节等价的三种情形 + `/no_think` 紧贴 + 情境文案。

### 4.2 真机/模拟器自检（`app_process`，不进 APK、不碰 App 进程）

把 persona 包 + 一个自检入口编译成 dex，推到 `/data/local/tmp` 直接跑 ——
人格层是纯 Kotlin，所以能在真实 ART 上验证路由与解析，不用等接线、也不用抢 UI：

```powershell
# 1) 编译出 jar（server 侧）
#    app/build/tmp/kotlin-classes/debug/{com/livetts/android/persona/*.class}
#    + app/build/tmp/kotlin-classes/debugUnitTest/.../PersonaDeviceSelfTestKt*.class
#    + kotlin-stdlib-2.3.20.jar  ->  d8 --release --min-api 26 --lib android.jar
# 2) 推上去跑
adb -s <serial> push a11-persona.jar /data/local/tmp/a11/a11-persona.jar
adb -s <serial> push lines.json      /data/local/tmp/a11/card/lines.json   # 可选：真卡台词库
adb -s <serial> shell app_process -Djava.class.path=/data/local/tmp/a11/a11-persona.jar \
    /system/bin com.livetts.android.persona.PersonaDeviceSelfTestKt
```

结果（模拟器 `<emulator>`，Android 13 / x86_64）：
`checks=40 failures=0 elapsed=129ms`，stdout 见
`docs/persona/evidence/a11-selftest-emulator-stdout.txt`，同时用 `log -t A11` 灌进 logcat，
见 `docs/persona/evidence/a11-logcat-emulator.txt`。

同一条命令在真机 `<device>`（<device-model> / Android 16 / aarch64）上也跑过：
`checks=40 failures=0 elapsed=9ms`（该次执行发生在 lead 叫停真机操作之前，
之后没有再动真机）。

自检覆盖的三条抽验：

| # | 输入 | 期望 | 实测 |
|---|---|---|---|
| ① 问时间 | `现在几点`（时钟 15:11） | `intent=time`，直接出假名台词，不进 LLM | `今は午後のじゅうごじじゅういっぷんよ。` / `现在是下午15点11分。` |
| ② 设提醒意图 | `明天早上八点叫我`、`明天早上八　点叫我`（全角空格）、`定一个明天九点的`、`提醒我喝水`、`定个闹钟` | `alarm`/`reminder` + 占位台词；`你叫我什么` → `none`；`现在几点？提醒我喝水` → `time`（优先级） | 全部符合 |
| ③ 普通寒暄 | `你好呀，今天也要加油哦` | `intent=none`（才轮到 LLM）；随后 `ReplyParser.parse` 把模型输出拆成 jp/zh | `none` ✓，解析 4 个样本全部正确 |

### 4.3 真实模型输出 → `ReplyParser`（模拟器 2B，端到端那一步）

用 App 现有聊天页跑了两次真实生成（尚未接线，走的还是 chat 页自己的裸 prompt）：

```
# 第一次（16:50）
I LivettsChat: load result: err=none info=qwen35 2B Q4_K - Medium | params=1.88B | file=1222MB | kv=Q8_0 | repack=on | threads=4 | warm=on rss=1488MB
I LivettsChat: send: おはよう
I LivettsChat: generate done: err=none raw=<<<ふん、遅いわよ。|||哼，好慢啊。>>>
   stats=prefill=4170ms decode=94ms/token first=4173ms n=15 prompt=93 reuse=75 total=5510ms rss=1522MB early=1 warm=build

# 第二次（16:53，进程重启后的独立一次）
I LivettsChat: generate done: err=none raw=<<<ふん、遅いわよ。|||哼，好慢啊。(>>>
   stats=prefill=3901ms decode=93ms/token first=3903ms n=15 prompt=93 reuse=75 total=5222ms rss=1657MB early=1 warm=build
```

第二次的尾部多了一个**孤立的左括号** `(` —— 这正是解析层要挡的残留：
`ReplyParser.parse` 拿到 `jp="ふん、遅いわよ。" zh="哼，好慢啊。"`（括号被首句截断挡掉），
而 App 现在的 `splitBilingual` 会把它留在中文里（截图里能看到 `中：哼，好慢啊。(`）。
这个真实样本已经补成回归用例 `ReplyParserTest.realModelTrailingBracketResidueIsDropped`。

把真实输出写到 `/data/local/tmp/a11/persona-raw.txt` 后再跑自检：
`checks=43 failures=0`（真机解析这一环在设备上也是过的）。

- stdout：`docs/persona/evidence/a11-selftest-emulator-realmodel-stdout.txt`
- 聊天页 logcat：`docs/persona/evidence/a11-chat-logcat-emulator.txt`
- 聊天页截图（模型回「ふん、遅いわよ。|||哼，好慢啊。(」+ App 自己的日/中拆行）：
  `docs/persona/evidence/a11-chat-real-2b-emulator.png`

### 4.4 装机

`app-debug.apk`（242,581,090 B）安装到模拟器成功，`lastUpdateTime` 与安装时刻一致，
首页截图 `docs/persona/evidence/a11-app-home-emulator.png`。

> 真机 `<device>` 的装包/截图按 lead 要求**暂缓**（A9 正在跑 warm 快照对照实验）；
> 一条命令即可补：`adb -s <device> install -r app\build\outputs\apk\debug\app-debug.apk`
> 然后 `dumpsys package com.livetts.android | grep lastUpdateTime` 对时间。

---

## 5. 接线契约（给 lead 一次写对）

### 5.1 `IntentRouter.route` —— 0 延迟的确定性问答

```kotlin
fun route(
    text: String,
    clock: ClockSnapshot = ClockSnapshot.now(),   // 生产用默认值即可
    random: Random = Random.Default,
): RouteResult

data class RouteResult(
    val intent: Intent,   // TIME / DATE / WEATHER / BATTERY / OPEN_APP / REMINDER / ALARM / NONE
    val ja: String,       // 现成日语台词（NONE 时为空串）
    val zh: String,       // 现成中文译文（NONE 时为空串）
) { val hit: Boolean }    // hit == (intent != NONE)
```

用法：
1. `val r = IntentRouter.route(text)`
2. `r.hit == false` → **跑 LLM**（`intent == NONE`）。
3. `r.hit == true` → **绝对不要跑 LLM**：直接 `TtsEngine.say(r.ja)` + 气泡显示 `r.zh`。
   其中 `intent ∈ {BATTERY, OPEN_APP, REMINDER, ALARM}` 时 `r.ja/r.zh` 只是**占位台词**
   （`ちょっとまってね。` / `稍等。`），还要交给执行侧（见 5.5）。
4. `IntentRouter.classify(text)` 可单独用来判断"这是不是助手技能"（执行侧应复用同一个
   分类器，避免两处判断打架）。
5. 日志：接线时注入 `IntentRouter.logger = { Log.i("LivettsIntent", it) }`。

### 5.2 `ReplyParser.parse` —— 流式解析

```kotlin
fun parse(partial: String, done: Boolean = false): ParsedReply

data class ParsedReply(val jp: String, val zh: String, val done: Boolean) {
    val isEmpty: Boolean
}
```

- `jp` **已经是第一句**，可直接送 `TtsText.split(jp)` 再逐段 `TtsEngine.say()`；
- 何时念：`ReplyParser.isSentenceComplete(parsed.jp) && parsed.jp != lastSpoken`（避免重复念）。
  `done == true` 时即使没有句末标点也要念（模型的收尾句）。
- 气泡：显示 `jp`，`zh` 非空时显示为副行；`zh` 为空说明模型没真翻译 →
  用 `ReplyParser.TRANSLATE_SYSTEM` + `ReplyParser.translateUserText(jp)` 做**独立一次**生成
  （`maxTokens = 40`），结果过 `ReplyParser.cleanupTranslation(raw)`（空串 = 放弃）。
- 早停（可选，给 JNI）：`ReplyParser.shouldStopBilingual(partial)`。
- 完整多句（历史记录）：`ReplyParser.parseReply(raw, full = true)`。
- `ReplyParser.isJaSafe` **不要调用**（见 D13）。

### 5.3 `LineBank` —— 轻点说话

```kotlin
fun configure(path: String?)          // 切卡时调；只记路径，不做 IO
fun configureCard(card: File?)        // 同上，File 版
fun random(random: Random = Random.Default): PersonaLine   // 轻点=随机一句
fun tapHead(...): PersonaLine   // key ∈ tap_head/hello/wait/good
fun tapBody(...): PersonaLine   // key ∈ tap_body/ready/thanks/bye
fun byKey(key: String): PersonaLine?   // 鸿蒙 pickLine 的精确语义
fun current(): List<PersonaLine>; fun source(): String   // 诊断
data class PersonaLine(val key: String, val text: String, val zh: String)
```

- 卡不存在 / 读不出来 / `lines.json` 坏 → **回落到内置 9 条**（`DEFAULT_LINES`），
  `random()` 永不返回 null、永不抛异常；原因写进 `source()` 与 `logger`。
- 懒加载：`configure()` 不读盘，第一次 `random()/current()` 才读；ZIP 只取 `lines.json`
  一个条目（113 MB 的卡实测 0~2 ms）。
- 提醒模块**不要**用它：提醒的台词在设置时定稿（`docs/reminder/SPEC.md` 铁律 3），
  响铃时 App 代码不运行；响铃兜底台词在提醒模块自己的槽位里。

### 5.4 `TtsText.split` —— 送 TTS

```kotlin
fun split(text: String, maxChars: Int = 40): List<String>   // 空 = 没有可念的内容
fun normalize(text: String): String
```

`TtsEngine.say()` **不切句**（A2 的注释明确），所以调用方要么用
`TtsEngine.saySentences(text)`（内部自己切 + 插 450 ms），要么自己 `TtsText.split`
再逐段 `say()`。两者不要叠加成"切两次"。

### 5.5 提醒/闹钟意图命中后，我期望调用谁

persona 层**只做分类，不执行、不落库、不 new 任何 LLM**。期望接线：

```kotlin
when (r.intent) {
    Intent.REMINDER, Intent.ALARM -> {
        say(r.ja, r.zh)                       // 先用占位台词给即时反馈（0 延迟）
        val handled = ReminderIntentHandler.tryHandle(text)   // A4 的入口，见下
        if (handled != null) say(handled.ja, handled.zh)      // 用最终台词替换气泡
    }
    Intent.BATTERY -> ...   // BatteryManager，同样先占位后补
    Intent.OPEN_APP -> ...  // Intent/startActivity，认不出应用名回兜底台词
    else -> {}              // TIME/DATE/WEATHER 已自带台词
}
```

关于 `ReminderIntentHandler`（A4 侧目前**还没有**这个入口，需要 A4 或你补）：

- 它是"文本 → 结构化提醒"的解析入口，persona 只负责"这是提醒意图"；
- 它需要从文本里抽时间/内容（`时/点/分/秒/半/明天/后天/…`），再落库并排程；
  落库与排程请用 `reminder/Scheduler.kt` + `reminder/Slot.kt` 既有 API，
  时限 7 天（`ReminderConfig.ONESHOT_MAX_AHEAD_MS`）；
- 铁律 3：**台词在设置时定稿** —— 设置成功时把最终台词一起写进 `ReminderSlot.content`，
  响铃时只读不生成。所以 `ReminderConfig.sayProvider`（生成 morning/evening/custom 台词）
  与我这个 `LineBank` 是两件事，别混；
- 如果 A4 的解析暂时没有，最小可用接线是：命中 `ALARM/REMINDER` 时先回
  `r.ja/r.zh`，再追加一句"现在还设不了"的人格台词 —— 不要静默什么都不做。

### 5.6 情境注入（每轮 LLM 调用）

```kotlin
val sys = PersonaPrompts.buildSystem(cardPersona)     // 卡片 persona.txt 优先，否则 DEFAULT_PROMPT
val usr = PersonaPrompts.buildUser(text, PersonaPrompts.buildContext(hour, minute))
LlamaNative.generate(sys, usr, LlamaNative.MAX_TOKENS)   // 30
```

- 长按路径**不注入情境**，但保留 few-shot：
  `buildUser(PersonaPrompts.TAP_HEAD_USER)` / `TAP_SHOULDER_USER`。
- 卡片没有 `persona.txt` 时**保留当前人格、不要回落 DEFAULT_PROMPT**（PORT §1.3）。
- 换人格后必须清掉 A9 的 warm 快照（system 变了），否则前缀不匹配。

---

## 6. 没做 / 留给接线

- 没有 `PersonaEngine` 类（编排 + 流式轮询 + 采样参数）—— 那属于接线层，需要和
  A9 的 `LlamaNative` / warm 快照一起设计；本层只提供纯函数与常量。
- 没有改 `MainActivity.kt` / `chat/` / `tts/` / `live2d/` / `native/` / `nativellama/`。
- 采样参数（top_k=40 / top_p=0.9 / temp=0.75 / repeat 1.3, last_n=96）在 C++ 侧，未动。
- 提醒的时间解析（`ReminderIntentHandler`）没有实现，见 5.5。
- `LineBank` 只读 `lines.json`；卡片 `persona.txt` 需要接线时读出来交给
  `PersonaPrompts.buildSystem`（同一个 ZIP，同样只取一个条目，读法可照抄 `LineBank.readZipEntry`）。
