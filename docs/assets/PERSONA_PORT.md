# PERSONA_PORT —— 人格层移植规格（Android / Kotlin）

> 源文件（只读，均在 `<assets-dir>\entry\src\main\ets\services\`）：
> `PersonaEngine.ets`(651 行)、`IntentRouter.ets`(246 行)、`TtsText.ets`(129 行)、`G2P.ets`(312 行)，
> 以及采样参数所在的 `<assets-dir>\entry\src\main\cpp\napi_init.cpp`(1148 行) 与调用编排 `pages\Index.ets`(2383 行)。
>
> 本文是**可执行规格**：所有 prompt 文本、正则、常量都按代码原文抄录，不做「参考原实现」式描述。
> 行号按 2026-12-11 工作副本实测。**参数与正则必须原样保留**（理由见 §12）；
> 类划分、异步模型、字符串拼接方式可以按 Android 惯用法重写。

---

## 0. 分层与职责（照这个切 Kotlin 类）

```
用户输入
  │
  ├─ ① IntentRouter.route(text)  ── 同步、0 延迟 ──> RouteResult(intent, ja, zh)
  │        命中 TIME/DATE/WEATHER → 直接用现成台词，**不进 LLM**
  │        命中 BATTERY/OPEN_APP/REMINDER/ALARM → 只回占位台词，执行交给 AssistantExt
  │
  └─ ② PersonaEngine.chatStream(text, handlers) ──> 流式句 + PersonaReply(ja, zh)
             │  内部：buildPrompt（ChatML 手拼）→ llama.cpp generate
             │        getPartial 轮询 → firstSentence 切句 → onSentence
             │        parseReply(full=true) → onDone
             └─ 中文缺失时 persona.translate(ja) 补一次
  │
  └─ ③ TtsText.split / concatWithGap / normalizePeak ──> 交给 TTS 层
```

| Kotlin 类（建议） | 对应源码 | 是否必须逐字对齐 |
|---|---|---|
| `LlmBridge`（JNI/绑定层） | `napi_init.cpp` 导出的 10 个方法 | 方法名与参数语义必须一致 |
| `PersonaEngine` | `PersonaEngine.ets:32-651` | prompt 文本、正则、常量必须逐字 |
| `ReplyParser`（从 PersonaEngine 里拆出） | `stripTags` / `parseReply` / `firstSentence` / `hasKana` / `looksLikeMeta` | **必须逐字** |
| `IntentRouter` | `IntentRouter.ets:108-246` | **全部正则必须逐字** |
| `JaNumerals`（`jaNum`/`jaMinute`/`jaHour`） | `IntentRouter.ets:51-106` | 必须逐字（G2P 不吃阿拉伯数字） |
| `TtsText` | `TtsText.ets` | 常量与切分规则必须一致 |
| `TextNormalizer` | `TtsText.normalize` | 必须一致（不可见字符会污染 prompt） |

---

## 1. system prompt：完整结构与内置默认人格（原文照抄）

### 1.1 内置默认人格 `DEFAULT_PROMPT`（`PersonaEngine.ets:98-100`）

```java
static readonly DEFAULT_PROMPT =
    "あなたはHK416。ツンデレ。\n" +
    "「日本語|||簡体字中国語」の1行のみ。右は漢字、動作描写禁止。\n" +
    "/no_think";
```

拼起来就是三行（第 3 行没有结尾换行）：

```
あなたはHK416。ツンデレ。
「日本語|||簡体字中国語」の1行のみ。右は漢字、動作描写禁止。
/no_think
```

**注意**：`/no_think` 在这段文本里是 **system prompt 的一部分**，同时也出现在 user 消息末尾
（§2.2 的 `userText + '/no_think'`）。两处都有，**不是笔误**：
system 里的是「人设的一部分」（模型习惯看到它），user 里的是「输入结束的格式锚点」。

### 1.2 卡片人格（`<卡>/persona.txt`）—— 实际选定的 HK416 卡原文

`_cards\hk416_full.lcard` 内 `persona.txt`（235 B，与 `rawfile/cards/hk416/persona.txt` 相同）：

```
あなたは少女前線のHK416。ツンデレで指揮官に忠実。
返答は「日本語|||中国語」の1行だけ。動作描写は禁止。
例:「おはよう」→「ふん、遅いわよ。|||哼，好慢啊。」
/no_think
```

对照 `xya_v2.lcard` 的 `persona.txt`：

```
あなたは【推しの子】の星野愛。伝説のアイドルで、明るく甘い口調でみんなを励ます。
返答は「日本語|||中国語」の1行だけ。動作描写は禁止。
例:「おはよう」→「おはよう！今日もキラキラいこうね。|||早上好！今天也要闪闪发光哦。」
/no_think
```

**结构规律（三行契约，卡作者必须遵守）**：
1. 第 1 行：身份 + 语气
2. 第 2 行：**输出格式约束**（`「日本語|||中国語」` + 1 行 + 禁止动作描写）
3. 第 3 行：`/no_think`

### 1.3 谁优先

`Index.loadPersona()`（`Index.ets:1576-1577`）：

```ts
const persona: string = (AppStorage.get<string>('personaOverride') ?? '') as string;
const desc = await p.load(gguf, persona.length > 0 ? persona : PersonaEngine.DEFAULT_PROMPT, this.host.filesDir);
```

- 卡片带来了 persona（切卡时 `CardSession.activate` 第 2/5 步写入 `AppStorage.personaOverride`，
  `CardSession.ets:322-326`）→ **用卡片的**；
- 否则 → `DEFAULT_PROMPT`。
- 卡片**没有** persona.txt 时：**保留当前人格，不覆盖**，也不回落到 DEFAULT_PROMPT
  （`CardSession.ets:333-339`，注释说明这是有意为之，避免冲掉用户在「人格设置」里手写的内容）。

---

## 2. few-shot 与 ChatML 拼装（**逐字节对齐是硬要求**）

### 2.1 三个常量（`PersonaEngine.ets:107,131,132`）

```ts
FEWSHOT_USER    = "おはよう";                                  // :107
FEWSHOT_NEUTRAL = "おはよう。|||早上好。";                       // :131
FEWSHOT_HK416   = "ふん、遄いわ。|||哼，慢死了。";                // :132
```

**已知瑕疵（原文里就有的，照抄即可，不要"顺手修好"）**：
`FEWSHOT_HK416` 里的「遄」是错字 —— 代码点是 **U+9044**，正字应为「遅」（U+9045）。
`KNOWLEDGE.md:694` 已把它登记为已知瑕疵，「是否改由用户定」。
**Android 侧建议：先逐字照抄（便于和旧日志/旧截图对照），改字作为一个独立可回滚的提交。**

### 2.2 `buildFewshot(system)`（`PersonaEngine.ets:140-144`）

```ts
private static buildFewshot(system: string): string {
  return system === PersonaEngine.DEFAULT_PROMPT
    ? PersonaEngine.FEWSHOT_HK416      // 内置默认人格 → 傲娇示例
    : PersonaEngine.FEWSHOT_NEUTRAL;   // 卡片人格 → 中性示例
}
```

判据是 **字符串全等**（不是「包含 HK416」）。所以：
- 只要卡里带了 persona.txt（哪怕内容就是 DEFAULT_PROMPT 的复制），走的是 **NEUTRAL**；
- 实测两张真卡（`hk416_full` / `xya_v2`）都带 persona.txt，且切卡时
  `CardSession.activate` 第 2/5 步会把它的内容写进 `AppStorage.personaOverride`
  （`CardSession.ets:322-326`）→ **只要激活过一张卡，后续每轮的 few-shot 都是 NEUTRAL**；
- `FEWSHOT_HK416`（傲娇示例）只在「`personaOverride` 为空」的裸启动路径上生效
  （例如全新安装、还没导入任何卡）。

**为什么必须按人格选**（注释原文，`:111-130`）：

> 之前写死了 HK416 的傲娇台词（`ふん、遅いわ。|||哼，慢死了。`）。切到星野爱后，
> 人格说「元气偶像」而示例说「傲娇」——两者冲突，模型干脆**直接复读示例**，
> 实测 output 就是原文 `ふん、遅いわ。`。

反向的坑：用 DEFAULT_PROMPT 却给中性示例 → 「语气变弱，实测退化成 `え？`」（`KNOWLEDGE.md:694`）。

### 2.3 `buildWarmPrefix(system)` —— 快照公共前缀（`:51-58`）

```ts
return '<|im_start|>system\n' + systemPrompt + '<|im_end|>\n' +
       '<|im_start|>user\n' + FEWSHOT_USER + '<|im_end|>\n' +
       '<|im_start|>assistant\n' + buildFewshot(systemPrompt) + '<|im_end|>\n' +
       '<|im_start|>user\n';           // ← 刻意停在「下一个 user 消息的开头」
```

**为什么停在 `user\n`**（注释原文）：这个 `<|im_start|>user\n` 也是每轮固定的，进快照后
每轮只算情境 + 输入以及后面的引导。

### 2.4 `buildPrompt(userText, jaOnly=false)` —— 每轮完整 prompt（`:273-293`）

```ts
sys = jaOnly
    ? system.replace(/「日本語\|\|\|簡体字中国語」の1行のみ。右は漢字、動作描写禁止。/,
                     '日本語の1行のみ。動作描写禁止。')
    : system;
ctxLine = context.length > 0 ? ('(' + context + ')\n') : '';

return '<|im_start|>system\n' + sys + '<|im_end|>\n'
     + '<|im_start|>user\n' + FEWSHOT_USER + '<|im_end|>\n'
     + '<|im_start|>assistant\n' + buildFewshot(this.system) + '<|im_end|>\n'
     + '<|im_start|>user\n' + ctxLine + userText + '/no_think<|im_end|>\n'
     + '<|im_start|>assistant\n<think>\n\n</think>\n\n';
```

把 HK416 卡 + 情境代入，最终形态（`␊` 代表 `\n`）：

```
<|im_start|>system␊
あなたは少女前線のHK416。ツンデレで指揮官に忠実。␊
返答は「日本語|||中国語」の1行だけ。動作描写は禁止。␊
例:「おはよう」→「ふん、遅いわよ。|||哼，好慢啊。」␊
/no_think<|im_end|>␊
<|im_start|>user␊
おはよう<|im_end|>␊
<|im_start|>assistant␊
おはよう。|||早上好。<|im_end|>␊
<|im_start|>user␊
(今は午後の3時11分。外の天気は見えない。)␊
今天好热/no_think<|im_end|>␊
<|im_start|>assistant␊
<think>␊
␊
</think>␊
␊
```

**五个非显然点，一条都不能省**：

1. **few-shot 不能塞进 system**：小模型会把示例当本轮输出直接复读（`KNOWLEDGE.md:681`、`:266-268`）。
2. **情境（时间/天气）放 user，不进 system**：system 恒定才能进快照；每轮往 system 里塞时间
   等于每轮全量重算（`:269-272`）。
3. **`/no_think` 与空 think 块两个都要**（`:287-291` 注释）：
   - Qwen3 认 `/no_think`；**Qwen3.5 取消了软开关**（只认模板的 `enable_thinking`），
     所以 `/no_think` **不能关 thinking**；
   - 但删掉 `/no_think` 输出会崩成 `||| !` —— 它是「输入结束」的格式锚点；
   - 空 think 块必须用 **`<think>\n\n</think>\n\n`（带换行）**，比紧贴的 `<think></think>`
     更贴近训练分布。
4. **`ctxLine` 的括号与换行**：`(` + context + `)` + `\n`。context 自身以 `。` 结尾，
   所以实际是 `(今は…見えない。)` —— 括号内没有多余空格。
5. **`/no_think` 紧贴 userText**，中间**没有空格**：`userText + '/no_think'`。

**长按路径的差异**（`Index.ets:378`、`:712-720`）：长按**不注入情境**，只 `setSystemPrompt`，
user 消息是 `（頭を撫でられた）` / `（肩をつつかれた）`（`Index.ets:371-372`，自带括号），
所以最终是 `（頭を撫でられた）/no_think`。**注意这里的括号是全角 `（）`，与 ctxLine 的半角 `()` 不同。**

### 2.5 快照前缀一致性（C++ 侧的硬校验）

`buildWarmPrefix` 的前三段**必须与 `buildPrompt` 的前三段逐字节一致**，
否则 C++ 侧前缀 token 比对失败 → `forkInfo = " warm-mismatch"` → 全量 prefill 兜底
（`napi_init.cpp:574-589`）。实践含义：

- 两处**必须调用同一个** `buildFewshot`（这就是它被抽成 static 方法的原因，`:129` 注释）；
- `jaOnly` 模式会改写 system 文本 → 与快照前缀**不一致** → 必然 mismatch。
  这是 `splitTranslate` 实验开关的隐含代价，正常路径（`jaOnly=false`）不受影响。

---

## 3. 双语输出 `日本語|||中国語` 的解析规则

### 3.1 `parseReply(raw, full)`（`PersonaEngine.ets:573-590`）—— 逐行规格

```ts
static parseReply(raw: string, full = false): PersonaReply {
  const s = stripTags(raw);                       // ① 先剥模板 token
  const sep = '|||';
  const idx = s.indexOf(sep);
  if (idx > 0) {                                  // ② 分隔符必须在**非 0 位置**
    const jaRaw = stripTags(s.substring(0, idx)).trim();
    const zhRawAll = stripTags(s.substring(idx + sep.length)).trim();
    const ja = full ? jaRaw : firstSentence(jaRaw);
    const zhCandidate = full ? zhRawAll : firstSentence(zhRawAll);
    if (ja.length > 0) {
      const zh = (zhCandidate.length > 0 && !hasKana(zhCandidate)) ? zhCandidate : '';
      return { ja, zh };                          // ③ 右侧有假名 → 中文留空
    }
  }
  const only = full ? s.trim() : firstSentence(s); // ④ 无分隔符 → 整段当日语
  return { ja: only, zh: '' };
}
```

规则表：

| # | 条件 | ja | zh |
|---|---|---|---|
| 1 | `|||` 在 `idx > 0` 且左侧非空 | `s[0,idx)`（`full=false` 时取首句） | `s[idx+3,)`，**若含假名则为空串** |
| 2 | `|||` 在 `idx === 0`（左空） | 落到规则 3 | `''` |
| 3 | 没有 `|||` | 整段（`full=false` 时取首句） | `''` |
| 4 | 左侧 trim 后为空 | 落到规则 3（用整段） | `''` |

**`full` 参数的语义（必须分清，这是「声音三句、气泡一句」bug 的修法）**：

- `full = true`：保留**完整多句** —— 用于**气泡**（要和声音对齐）。
  `chat`/`chatStream` 内部都用 `parseReply(raw, true)`（`:427`、`:465`）。
- `full = false`（缺省）：只取**第一句** —— 用于「只需要一句话」的场景
  （译文兜底、短提示）。`cleanup()` 就是 `parseReply(raw).ja`（`:637-639`）。
- 历史故障：流式路径把左侧每一句都送去合成（声音 3 句），气泡只取首句（显示 1 句）。
  修法即「气泡用 `full=true`」（`:560-572` 注释）。

**`hasKana(s)`**（`:549-551`）：`/[\u3040-\u309F\u30A0-\u30FF]/` —— 只需判平假名/片假名区，
不判汉字（日语里全是汉字）。用途：识别「模型假装翻译」（右侧照抄日语）。

---

## 4. `stripTags`：剥掉所有模板/特殊 token（`:600-615`）

按顺序做 4 次替换，然后截断、压缩换行：

```ts
s = s.replace(/<\|[^|]{0,40}\|>/g, ' ');                                   // ① <|im_end|> 这类
s = s.replace(/<\/?[A-Za-z_][^>]{0,60}>/g, ' ');                           // ② <think> </think>
s = s.replace(/<\/?｜[^｜]{0,60}｜>/g, ' ');                                // ③ 全角竖线版
s = s.replace(/[<>]{1,2}[A-Za-z_/｜][^<>\s]{0,40}[<>]{1,2}/g, ' ');        // ④ 半对不配对的残留
s = s.replace(/[\r\n]+/g, ' ').trim();                                     // ⑤ 换行压成空格
// ⑥ 截断标记（遇到就砍掉后面全部）
stops = ['USER:', 'User:', '指挥'];
for (stop of stops) { const i = s.indexOf(stop); if (i > 0) s = s.substring(0, i); }
return s.trim();
```

**为什么不能用「成对块」匹配**（注释原文，`:592-598`）：Qwen3 会吐**不配对**的残留
（`</tool_call> <think>` 台词），所以按「尖括号包起来的东西」一刀切；台词里不可能出现尖括号。

**`stops` 里的「指挥」是历史遗留**（`指挥` 是中文，正常日语台词不会出现），
它的作用是「模型开始用中文元话语讲话时截断」。**必须保留**，否则旧日志可复现性丢失。

---

## 5. 切句 30 字：`firstSentence`（`:617-635`）

### 5.1 逐行实现

```ts
static firstSentence(s: string): string {
  let t = s.replace(/^["「『\s]+/, '').replace(/["」』\s]+$/, '');          // ① 去首尾引号
  t = t.replace(/^[（(][^）)]{0,60}[）)][\s　]*/g, '');                     // ② 剥**开头**的（动作）
  t = t.replace(/[（(][^）)]{0,80}[）)]/g, ' ');                            // ③ 去**句中**括号内容
  t = t.replace(/\s{2,}/g, ' ').trim();                                     // ④ 压缩空格
  const m = t.match(/^[^。！？!?]{1,30}[。！？!?]?/);                        // ⑤ 上限 30 字
  if (m !== null && m[0].length > 0) t = m[0];
  return t.trim();
}
```

顺序不能换：先剥括号再截断，否则 `（动作）台词` 会把括号算进 30 字里。

### 5.2 为什么是 30 不是 60（注释原文，`PersonaEngine.ets:624-629`）

> ★ 2026-11-29：上限从 60 降到 30 字。
> 依据（crash-hunt 报告）：上一次崩溃是 AppFreeze（主线程卡 10.12s），
> 卡点是 MindSpore 的 Predict 回调。单句越长，声码器 predict 越久，
> 被判定假死的风险越高。切成 30 字内的短句能把单次 predict 的最坏耗时砍一半以上
> （m2w 基本与音节数成正比）。
> 代价：长句会被切得更碎，语音韵律略逊。

`KNOWLEDGE.md:717` 的表述一致：「m2w 大致与音节数成正比，30 字能把单次 predict 的最坏耗时砍一半以上」。

**Android 侧是否还要 30？**
必须保留。理由不变：**TTS 合成时长与音素数近似线性**，单句越长，一次合成占用越久。
Android 上虽不再是「主线程卡死 6 s 被判 AppFreeze」的机制，但仍是「首字延迟 / 单句超时」的直接因子。
**唯一可以商量的**是 §5.3 的 `TtsText.MAX_CHARS = 40`（那是 TTS 分段上限，不是 LLM 切句上限），
两者不要混为一谈。

### 5.3 三个「30/40/80」不要搞混

| 常量 | 值 | 位置 | 作用 |
|---|---|---|---|
| `firstSentence` 正则上限 | **30** | `PersonaEngine.ets:630` | LLM 台词切句（送 TTS 的单句长度） |
| `TtsText.MAX_CHARS` | **40** | `TtsText.ets:17` | TTS 分段：≤40 整段合成 |
| `TtsText.split` 硬切 | `maxChars * 2 = 80` | `TtsText.ets:59` | 单段超 80 才硬切 |
| 流式收尾句长度门槛 | `< 40` | `PersonaEngine.ets:433` | 兜底补吐最后一句时的长度上限 |

---

## 6. 采样与生成长度（实际值，全部来自 C++）

### 6.1 采样链（`napi_init.cpp:334-341`）

```cpp
auto sp   = llama_sampler_chain_default_params();
llama_sampler * smpl = llama_sampler_chain_init(sp);
llama_sampler_chain_add(smpl, llama_sampler_init_penalties(n_vocab, 96, 1.3f, 0.0f, 0.0f)); // last_n=96, repeat=1.3
llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.9f, 1));
llama_sampler_chain_add(smpl, llama_sampler_init_temp(0.75f));
llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
```

| 参数 | 值 | 备注 |
|---|---|---|
| repeat penalty | `last_n=96, repeat=1.3` | 注释：「small models repeat themselves without it」 |
| `top_k` | 40 | |
| `top_p` | 0.9 | |
| `temp` | 0.75 | |
| seed | `LLAMA_DEFAULT_SEED` | **每次运行不同**，不可复现；要复现得自己传 seed |

**旧文档写 repeat 1.1 / temp 0.8 是错的**（`KNOWLEDGE.md:460` 已纠正）。以代码为准。
这些小模型对 `temp` 极敏感：**不要"感觉一下"改成 0.8**。

### 6.2 生成长度（三层）

| 层 | 值 | 位置 | 说明 |
|---|---|---|---|
| ArkTS 传入 | `MAX_TOKENS = 30` | `PersonaEngine.ets:151` | 每次 `generate(ctxId, prompt, 30)` |
| C++ 缺省 | `kDefaultMaxTokens = 128` | `napi_init.cpp:93` | 未传参时 |
| C++ 钳制 | 入参 `<=0` 或 `>128` → **回落 64** | `napi_init.cpp:777-779` | 注释：「实测曾冲到 168 token，多出来的全是废话」 |
| 译文调用 | `translate()` 用 **40** | `PersonaEngine.ets:497` | 独立一次简单调用 |

**为什么 30**（`:146-150` 注释）：双语比单语长（要留够 JA+ZH），但也不能给太多 ——
实测设备降频时每 token 要 465 ms。`KNOWLEDGE.md:748`：「30 已经是『够一句半』的下限」，
**不要用降 MAX_TOKENS 来掩盖卡顿**。

### 6.3 早停：`ShouldStopBilingual`（`napi_init.cpp:496-502` + `HasSentenceEnd:459-478`）

```cpp
bool ShouldStopBilingual(const std::string & out) {
    const size_t sep = out.find("|||");
    if (sep == std::string::npos || sep == 0) return false;   // ① 必须非 0 位置
    return HasSentenceEnd(out, sep + 3);                      // ② ||| 之后出现过句末标点
}
```

`HasSentenceEnd` 按 **UTF-8 字节**扫（不解码）：

- ASCII `!`(0x21) / `?`(0x3F)
- 全角「。」= `E3 80 82`
- 全角「！」= `EF BC 81`、「？」= `EF BC 9F`

**判据刻意与 `parseReply` 完全对齐**（注释 `:480-495`）：停掉的字节正好是解析器本来就不要的字节，
**输出零变化**；统计串里会带 `early=1`。

Kotlin 侧等价实现（**必须同样按「字符」判，不是按字节**——Kotlin 的 String 是 UTF-16，
直接判 `'。'` `'！'` `'？'` `'!'` `'?'` 即可，比原实现更直观，行为等价）：

```kotlin
fun shouldStopBilingual(out: String): Boolean {
    val sep = out.indexOf("|||")
    if (sep <= 0) return false
    val tail = out.substring(sep + 3)
    return tail.any { it == '。' || it == '！' || it == '？' || it == '!' || it == '?' }
}
```

调用位置：**每产一个 token、`nTokens++` 之后**（`napi_init.cpp:702-709`），不满足条件就
继续跑到 `maxTokens`。

### 6.4 流式协议：轮询而不是回调（`napi_init.cpp:1082-1096`）

```cpp
// 返回 "<done>|<text>"，done=1 还在生成，done=0 已结束
const std::string out = std::string(done ? "0|" : "1|") + snapshot;
```

- **首字符 `'0'` 表示已完成**（`PersonaEngine.ets:383`：`done = raw.charAt(0) === '0'`）。
  这是**反直觉的编码**（0 = done），移植时不要"顺手改成 1=done"，否则旧日志对不上。
- 前缀固定 2 字符（`x|`），文本从 `substring(2)` 开始（`:384`）。
- 轮询间隔**自适应**（`:410-422`）：首句还没吐出且距开始 `<1500 ms` → **25 ms**，否则 **60 ms**；
  每次 `Promise.race([生成完成信号, sleep(interval)])`。
  注释给出的依据：「真机 decode 一个 token 要 91~159 ms」，60 ms 粒度等于首字白等 0~60 ms。

Android 对应做法（**可以按惯用法重写**，但语义要一致）：JNI 侧仍提供「读当前缓冲 + 是否结束」
两个状态的原子快照（`getPartial()` 一次调用拿两样），Kotlin 侧用协程
`while (true) { snapshot(); if (done) break; delay(if (firstPending && elapsed<1500) 25 else 60) }`。
**不要**改成「每 token 回调 JNI → Kotlin」，注释明确说跨线程回调在 NAPI 里容易出生命周期问题
（`:339-341`）；在 JNI/Android 上同样容易踩（局部引用、AttachCurrentThread）。

### 6.5 首句与收尾句的吐法（`:388-438`）

- 流式切句用的正则：`/^[^。！？\n]*[。！？]/`（`:392`）—— **不含 `!?` 半角**，
  与 `firstSentence`（含 `!?`）不同。移植时两个正则都要照抄，不要"统一"。
- 命中后 `firstSentence(m[0])` 再送 `onSentence`，并推进 `emittedJa += m[0].length`（`:394-396`）。
- 生成结束后**兜底再吐一次**尾部（`:429-438`）：
  `tail = stripTags(jaAll).substring(min(emittedJa, len))` → `firstSentence(tail)`，
  长度 `> 0 && < 40` 才吐。
- 单句回调异常必须吞掉（`try/catch`，`:400-404`），否则一句失败会中断整轮。

---

## 7. 中文兜底：`translate()`（`:483-514`）

独立一次生成（不是主生成的一部分），**成功率高得多**（注释：模型同时「扮演角色 + 输出双语」
时常常只吐日语）。

```ts
prompt =
  '<|im_start|>system\n翻訳機。日本語を簡体字中国語へ。訳文のみ、他の文字は禁止。<|im_end|>\n' +
  '<|im_start|>user\n訳: ' + ja + '<|im_end|>\n' +
  '<|im_start|>assistant\n<think>\n\n</think>\n\n';
raw = await generate(ctxId, prompt, 40);
s = firstSentence(stripTags(raw));
if (s.length === 0 || hasKana(s)) return '';
if (looksLikeMeta(s)) return '';
return s;
```

**`looksLikeMeta`（`:522-532`）必须原样保留**：

```ts
if (/用户(让|要|说|希望)|翻译成|只输出|译文|以下是|好的，|当然可以/.test(s)) return true;
if (/^[A-Za-z]/.test(s) || /the user|translate|Okay|Sure|I need|Japanese/i.test(s)) return true;
```

它挡的是实测两种泄漏：4B 说「好的，用户让我把日语翻译成简体中文…」；
以及直接用英文思考「Okay, the user wants me to translate…」。

**调用时机**（`Index.ets:328-334`、`:406-414`）：
主回复 `reply.zh` 为空时再调一次；**异步、不阻塞播放**（长按路径是 `.then` 里补气泡）。

---

## 8. `isJaSafe`：**存在但不在链路上，绝对不要重新启用**

`PersonaEngine.ets:314-330` 定义了 `CN_CHARS` 黑名单与 `isJaSafe()`，
但**当前没有任何调用点**（`chatStream` 里被显式移除，`:397-399` 注释）。

原文（`:306-313`）列出的误杀清单，说明为什么不能直接启用：

> ⚠ 踩过的坑（上一版误杀了整个日语台词）：
> 早（早い）、会（会話）、能（能力）、要（必要）、有（有名）、不（不満）、好（好き）、
> 在（現在）、中（中=里面）、文（文字）、与（与える）、是（是非）、因（原因）…全都不能收。
> 还有日语顿号、（U+3001）和引号「」也不能收！

而**当前实现里它们确实还在**：黑名单字符串 `:314` 含「吃/跑/走…」等，
且标点检测 `/[\uFF0C\u3001\uFF1B\uFF1A\u300C\u300D\uFF08\uFF09]/`（`:326`）
**把日语顿号 U+3001 与引号「」全拒了** —— 任何带「、」或「」的正常日语台词都会被误杀。

`KNOWLEDGE.md:705` 的结论：**不要直接重新启用**，要恢复必须先重做黑名单与标点集。
替代防线是「synth 8 秒超时」（`Index.ets:573-580`）。

**Android 侧：把 `isJaSafe` 原样搬过去但保持不被调用**，并在注释里写明原因（否则下一个人一定会「顺手」接上）。

---

## 9. `IntentRouter`：全部意图、正则、模板（**逐条抄录**）

文件：`IntentRouter.ets:108-246`。设计原则（`:8-9`）：
**能力靠代码，人格靠模板** —— 命中意图就直接用预置的几种傲娇说法（随机选），不进 LLM。

### 9.1 意图枚举（`:13-27`）

```ts
enum Intent { TIME='time', DATE='date', WEATHER='weather',
              BATTERY='battery', OPEN_APP='open_app',
              REMINDER='reminder', ALARM='alarm', NONE='none' }
```

### 9.2 `route(text)` 的主流程（`:114-187`）

```
t = text.trim(); 若空 → {NONE,'',''}
now = new Date(); hh = getHours(); mm = getMinutes()
log "[intent] input=… len=…"
① TIME 命中 → 返回随机变体
② DATE 命中 → 返回随机变体
③ WEATHER 命中 → 返回固定台词
④ skill = classify(t)；若 != NONE → 返回占位 { ja:'ちょっとまってね。', zh:'稍等。' }
⑤ 否则 {NONE,'',''}
```

**优先级是硬要求**：助手技能**故意放最后**，不能抢 TIME/DATE/WEATHER 的既有说法（`:171`）。
`classify` 的正则**一律往窄了写**：「宁可漏判落到 LLM，也不要误判」（`:197`）。

### 9.3 TIME（`:127-142`）

正则（**原文**）：

```
/几点|几时|什么时[间候]|时[间刻].*(样|多少|几)|现在.*时[间刻]|当[前刻].*时[间刻]|時[刻間]|何時|なんじ|いまなんじ/
```

时段词（`:128-129`）：

| 小时 | `partJa` | `partZh` |
|---|---|---|
| `hh < 6` | `深夜` | `凌晨` |
| `6 <= hh < 12` | `午前` | `上午` |
| `12 <= hh < 18` | `午後` | `下午` |
| `hh >= 18` | `夜` | `晚上` |

三个变体（**原文**，`hhJa = jaHour(hh)`、`mmJa = jaMinute(mm)`、`pad2(mm)`）：

```ts
[`今は${partJa}の${hhJa}${mmJa}よ。`,              `现在是${partZh}${hh}点${pad2(mm)}分。`],
[`今は${hhJa}${mmJa}よ。そんなこと聞いてどうするの？`, `现在是${hh}点${pad2(mm)}分。问这个干嘛？`],
[`今${hhJa}${mmJa}。時間くらい自分で見なさいよ。`,   `现在${hh}点${pad2(mm)}分。时间自己看啊。`],
```

选法：`variants[Math.floor(Math.random() * n) % n]`（`:139`）—— 均匀随机，Android 用 `Random.nextInt(n)` 等价。

**为什么日语侧一律假名**（`:130-131` 注释，**跨模块的硬约束**）：
「端侧 G2P 会丢掉阿拉伯数字（实测「0時11分。」-> 只剩「。」），症状就是『文字对但话说不全』。
所以所有给 TTS 的文本都不能含数字。」
→ Kotlin 侧的中文文案可以用阿拉伯数字（`${hh}点`），**日语文案绝对不能**。

### 9.4 DATE（`:145-155`）

```
/几号|什么日期|星期几|周几|今日は何日|何曜日|日期/
```

```ts
WEEKDAY_JA = ['日曜日','月曜日','火曜日','水曜日','木曜日','金曜日','土曜日']   // :38
WEEKDAY_ZH = ['周日','周一','周二','周三','周四','周五','周六']                 // :39
dateJa = `${jaNum(month+1)}がつ${jaNum(date)}にち、${WEEKDAY_JA[wd]}`
dateZh = `${month+1}月${date}日，${WEEKDAY_ZH[wd]}`
```

变体：

```ts
[`今日は${dateJa}よ。`,    `今天是${dateZh}。`],
[`${dateJa}。忘れたの？`,  `${dateZh}。忘了？`],
```

### 9.5 WEATHER（`:159-168`）

```
/天气|天気|气温|氣溫|下雨|下雪|冷不冷|热不热|多少度|何度|雨(吗|が|は)|雪(吗|が|は)/
```

固定台词（**天气功能已整体移除**，见 §10）：

```
ja: 外の様子は見えないのよ。窓の外、自分で見てきなさい。
zh: 我看不见外面呢。你自己去窗边看一眼吧。
```

注释说明必须**明确说看不见**：不能落回「正在查」（假承诺），也不能交给 LLM（模型只会编一个温度出来）。

### 9.6 `classify(text)`（`:201-236`）—— 五个技能的识别顺序

| 顺序 | 意图 | 正则（**原文**） | 行号 |
|---|---|---|---|
| 1 | `BATTERY` | `/电量|電量|电池|電池|バッテリー|多少电|几格电|还有多少电/` | `:208` |
| 2 | `OPEN_APP` | `/^(帮我|给我|你|麻烦|请)?\s*(打开|开启|启动|起動|开一下)\s*\S{1,10}$/` | `:215` |
| 3 | `ALARM` | `/闹钟|闹铃|アラーム|目覚まし|めざまし|叫我起床|叫我起来/` | `:220` |
| 4 | `ALARM` | `/叫我|起こして|おこして/` **且** `hasTimeWord(t)` | `:226` |
| 5 | `REMINDER` | `/提醒|别忘了|知らせて|しらせて|リマインド/` | `:231` |
| — | 都不中 | `NONE` | `:235` |

顺序理由（注释）：
- 「闹钟」词最明确，**放在提醒前面先抢**（`:219`）；
- 单独一个「叫我」太宽（"你叫我什么"），**必须同时出现明确时间**才算叫醒（`:224-225`）；
- 「打开」太宽（打开心结、打开话匣子），所以 OPEN_APP 额外要求**整句是「（帮我）打开 + 名字」的短命令句**
  （`^…$` 锚定 + `\S{1,10}`）。

`hasTimeWord(t)`（`:239-245`，**原文**）：

```
/半\s*(小时|小時|時間|时间)/
/[0-9〇零一二三四五六七八九十]\s*[点时點時]/
/[0-9〇零一二三四五六七八九十]\s*(秒钟|秒鐘|秒|分钟|分鐘|分|小时|小時|时间|時間)/
```

### 9.7 四条「确定性技能」的占位台词（`:177-184`）

```ts
// route() 对 BATTERY / OPEN_APP / REMINDER / ALARM 一律只回占位：
{ intent: skill, ja: 'ちょっとまってね。', zh: '稍等。' }
```

**真正的执行与最终台词在 `AssistantExt`**（`Index.ets:271-295` 调 `AssistantExt.tryHandle`，
`handled=true` 时用它的 `ja/zh` 替换气泡与语音）。Android 侧对应：

| 意图 | AssistantExt 的台词模板（原文） | 源码 |
|---|---|---|
| `BATTERY` 正常 | `バッテリーは${ja0to99(soc)}パーセントよ。` / `电量 ${soc}%。` | `AssistantExt.ets:319-320` |
| `BATTERY` 充电中 | 追加 `いま、じゅうでんちゅうね。` / `正在充电。` | `:321-324` |
| `BATTERY` 低电（≤20 且未充） | 追加 `そろそろ、じゅうでんしたほうがいいわよ。` / `该充电了。` | `:325-328` |
| `BATTERY` 读不到 | `バッテリーのようす、わからなかったわ。` / `没能读到电量（系统没给数据）。` | `:334` |
| `OPEN_APP` 未知应用 | `そのアプリは、まだおぼえてないわ。` / `这个应用我还不认识（不在我的应用清单里）。` | `:356` |
| `OPEN_APP` 成功 | `ほら、${labelJa}をあけてあげたわよ。` / `帮你打开${labelZh}了。` | `:367` |
| `OPEN_APP` 失败 | 按错误码四选一：`けんげんがなくて、あけられなかったわ。` / `そのアプリは、そとからあけられないみたい。` / `システムにとめられちゃったわ。` / `ごめん、あけられなかったわ。` | `:417-428` |
| `ALARM` 未说时间 | `なんじのアラームにするの？` / `你想定几点的闹钟？` | `:447` |
| `REMINDER` 未说时间 | `いつしらせるの？じかんをおしえて。` / `什么时候提醒你？说个时间吧。` | `:449` |
| `ALARM/REMINDER` 设置成功 | `${baseJa}に、めざましをかけるわね。`（闹钟）/ `${baseJa}に、しらせるわね。`（提醒） | `:518-520` |
| `ALARM/REMINDER` 超一周 | `いちしゅうかんより、さきのことは、まだおぼえられないわ。` / `超过一周的提醒我记不住，说个近一点的时间吧。` | `:438-439` |
| 完全失败 | `ごめん、いまは、うまくせっていできないわ。` / `抱歉，这次没能设置成功。` | `:486` |

**Android 侧取舍**：这四条技能的**识别正则必须原样保留**（否则用户说"几点了"会被 LLM 瞎编），
但**执行部分必须重写**（鸿蒙的 `batteryInfo` / `startAbility` / `reminderAgentManager` 在 Android
对应 `BatteryManager` / `Intent` / `AlarmManager`——后者属 A4 子项目）。台词模板建议沿用，
因为它们和人格语气绑定了。

### 9.8 日语数字读法（**必须逐字照抄**，三种写法各有坑）

`jaNum(n)`（`:51-63`）—— 0~99：

```ts
const d = ['ゼロ','いち','に','さん','よん','ご','ろく','なな','はち','きゅう'];
if (n < 10)  return d[n];
if (n < 20) { const o = n % 10; return 'じゅう' + (o === 0 ? '' : d[o]); }   // 10..19
const t = Math.floor(n / 10), o = n % 10;
return d[t] + 'じゅう' + (o === 0 ? '' : d[o]);                               // 20..99
```

`jaMinute(n)`（`:66-89`）—— 0~59，含不规则音：

```ts
special = { 1:'いっぷん', 6:'ろっぷん', 8:'はっぷん', 10:'じゅっぷん' };
if (special.has(n)) return special.get(n);
if (n < 10) return jaNum(n) + (n === 3 ? 'ぷん' : 'ふん');    // にふん/さんぷん/よんふん…
const t = Math.floor(n/10), o = n % 10;
if (o === 0) return jaNum(t) + 'じゅっぷん';                  // 20/30/40/50
if (t === 1) return 'じゅう' + jaMinute(o);                   // 11..19 → じゅう＋個位
return jaNum(t) + 'じゅう' + jaMinute(o);                     // 21..59
```

`jaHour(n)`（`:92-106`）：

```ts
0 → 'れいじ'   4 → 'よじ'   7 → 'しちじ'   9 → 'くじ'
其它 → jaNum(n) + 'じ';       // 1..3,5,6,8,10..23
```

**两个已知瑕疵（照抄即可，但要知道）**：

1. `jaMinute(0)` 返回 **`ゼロふん`**（走 `n < 10` 分支、`jaNum(0)='ゼロ'`）→
   「12時0分」会读成「じゅうにじゼロふん」。日语的正常说法是只说「じゅうにじ」。
   **建议在 Android 侧保留行为但在调用处跳过 `mm === 0` 的分钟词**（这是「更正确」的偏离，
   要单独记一笔，不要偷偷改 `jaMinute` 本身，否则 TIME 正则的其它调用点行为会一起变）。
2. `AssistantExt.ets:92-98` 的注释声称 `IntentRouter.jaMinute` 会「对 11~19 分拼成
   `いちじゅうごふん`」，因此另写了一份 `jaMinutes`。**这句注释与当前代码不符**：
   `IntentRouter.jaMinute` 有 `if (t === 1) return 'じゅう' + jaMinute(o);`
   （`:85-87`），15 分返回的是正确的 `じゅうごふん`。
   → 两份实现**输出一致**，只是 `AssistantExt` 那份多了 `n <= 0 → 'ゼロふん'` 与 `>=60` 的进位。
   Android 侧可以只保留一份（建议保留 `AssistantExt` 的 `jaMinutes` 版本，它覆盖更全），
   但**TIME/DATE 文案的调用点必须用同一份**，别再分叉。

---

## 10. 情境注入：当前时间 + 「看不见天气」

### 10.1 时间（`Index.ets:722-741` `updatePersonaContext`）

```ts
const now = new Date();
const hh = now.getHours(), mm = now.getMinutes();
const part = hh < 6 ? '深夜' : (hh < 12 ? '午前' : (hh < 18 ? '午後' : '夜'));
ctx = `今は${part}の${jaHour(hh)}${jaMinute(mm)}。`;
ctx += '外の天気は見えない。';           // ← 固定句，没有"天气数据"
this.persona.context = ctx;
```

拼进 prompt 后是 `(今は午後の3時11分。外の天気は見えない。)\n{用户输入}`。

### 10.2 天气：**已放弃，但必须保留「看不见」这句**

- 鸿蒙侧：天气服务对第三方未开放（AGC Profile 能力鉴权，`KNOWLEDGE.md` §1.4 / §12），
  默认关闭，恒返回 `1011900001 Capability is not configured`。
- 当前代码的处理：**不查询、不承诺**，只在情境里如实说「外の天気は見えない。」（`Index.ets:739`）。
  注释理由：不这么说的话，用户说一句「今天好热」，模型会自己编一个天气接下去。
- **Android 侧行动**：Android 也没有系统级天气 API。**按现状移植**（保留那句固定日文），
  不要为了实现「天气」而引入网络（那会破坏离线承诺）。若将来要接公开数据源，
  先把 `updatePersonaContext` 里的固定句换成真实描述，**并保证天气数据只进 user 消息**
  （不能进 system，否则快照前缀失效，见 §2.5）。
- `IntentRouter` 的 WEATHER 意图**保留**：用户问天气时直接回「看不见外面」比让 LLM 瞎编更诚实。

### 10.3 什么时候注入 / 什么时候不注入

| 场景 | 是否注入情境 | 代码 |
|---|---|---|
| 文字/语音对话 `chat()` | **注入**（时间 + 看不见天气） | `Index.ets:320` |
| 长按（摸头/戳肩） | **不注入**（只应用 personaOverride） | `Index.ets:378`、`:712-720` |

长按不注入的理由（注释原文）：长按的 user 消息是固定的 `（頭を撫でられた）`，
时间/天气对它没意义；而每多 1 token 都是 prefill 时间，「省掉情境注入就是省掉 ~8 token / 0.2s」。
**但** `KNOWLEDGE.md:682` 的说法是「长按场景干脆不注入」——一致。

---

## 11. `TtsText`（切分 / 拼接 / 归一化）

| 常量 / 方法 | 值 / 行为 | 位置 | 说明 |
|---|---|---|---|
| `MAX_CHARS` | 40 | `TtsText.ets:17` | ≤40 整段合成（让模型自己处理停顿最自然） |
| `GAP_MS` | 450 | `:19` | 段间静音，接近模型自己在「。」处的停顿 |
| `SENT_END` | `。！？!?\n` | `:21` | 切句标点 |
| `TRAIL_OK` | `。！？!?,、` | `:22` | 纯标点段判定用 |
| `normalize` | 去 `\ufeff \u200b \u200c \u200d \u3000`（各替换成空格）、压缩连续空格、trim | `:25-35` | **必须一致**，不可见字符会污染 prompt 与 G2P |
| `split` | 先按句末标点切；只对 `> maxChars*2` 的段硬切；丢弃纯标点段 | `:38-82` | |
| `concatWithGap` | 段间插 `sr * gapMs / 1000` 个 0 | `:85-108` | |
| `normalizePeak` | 峰值归一到 `target=0.95`；`peak <= 1e-4` 原样返回 | `:111-128` | 调用点传 `0.95`（`Index.ets:594`） |

**不要裁剪首尾静音**（`:13` 注释）：「会把自然停顿一起去掉」。

---

## 12. 必须原样照抄 vs 可以按 Android 惯用法重写

### 12.1 必须逐字照抄（改一个字符都会改变行为）

| 项 | 为什么 |
|---|---|
| `DEFAULT_PROMPT` / 卡内 persona 文本 | 已实测调优过；长度直接换算成 prefill 延迟（约 17~39 ms/token） |
| `FEWSHOT_USER` / `FEWSHOT_NEUTRAL` / `FEWSHOT_HK416`（含「遄」错字） | 影响模型语气与格式稳定性；与快照前缀强耦合 |
| ChatML 模板的**每一个字符**（`<|im_start|>`、`\n` 位置、`<think>\n\n</think>\n\n`、`/no_think` 的位置） | 少一个换行就会掉出训练分布 |
| `stripTags` 的 4 条正则 + `stops` 列表 | 模型会吐不配对残留，成对匹配会漏 |
| `firstSentence` 的 5 步顺序 + `{1,30}` | 30 是切句性能的上限（§5.2） |
| `parseReply` 的 `idx > 0` / `hasKana` / `full` 三分支 | 决定「显示什么」和「念什么」的一致性 |
| `IntentRouter` 的**全部正则**（9 条）+ `hasTimeWord`（3 条） | 漏一个词就落到 LLM，而 LLM 不知道真实时间/电量 |
| `jaNum` / `jaMinute` / `jaHour` 的映射表与进位逻辑 | G2P **会丢掉阿拉伯数字**，写错会「文字对但话说不全」 |
| 采样参数 `top_k=40 / top_p=0.9 / temp=0.75 / repeat=1.3(last_n=96)` | 小模型对温度极敏感，旧文档的 1.1/0.8 已证伪 |
| `MAX_TOKENS = 30`、`firstSentence` 30、`GAP_MS = 450`、`MAX_CHARS = 40` | 全部是实测调出来的折中 |
| `getPartial` 的 `"0|"`/`"1|"` 编码 | 反直觉但下游全依赖它 |
| 台词模板的日语文案（TIME/DATE/WEATHER/技能） | 与人格语气绑定，且已全部假名化（不含数字） |

### 12.2 可以按 Android 惯用法重写（只要行为等价）

| 项 | 建议 |
|---|---|
| 类划分 | `PersonaEngine` / `ReplyParser` / `IntentRouter` / `JaNumerals` / `TtsText`（§0） |
| 异步模型 | ArkTS 的「手动 Promise 链 + 轮询」→ Kotlin **协程 + `Flow`**，但要保留 25/60 ms 自适应粒度与「先判定 done 再 sleep」的语义 |
| `speakChain` 串行队列 | → `Mutex` 或 `Channel(UNLIMITED)` + 单消费者协程（原实现是 Promise 链，`Index.ets:537-545`） |
| 字符串拼接 | 用 `buildString {}` / raw string，但**必须保证输出字节序列一致**（建议加一个单测：把拼出的 prompt 与 golden 字符串逐码点比较） |
| 早停判据 | Kotlin 直接判 `'。''！''？''!''?'`，不需要按 UTF-8 字节扫（§6.3） |
| 正则引擎注意点 | JS 的 `\s` 包含全角空格 U+3000，Java/Kotlin 默认**不包含**。凡用到 `\s` 的地方（OPEN_APP、hasTimeWord）要么改成 `[\s\u3000]`，要么给 Regex 加 `Pattern.UNICODE_CHARACTER_CLASS`。**这是移植最隐蔽的一类偏差** |
| `looksLikeMeta` / `hasKana` | 原样搬，但要注意 Kotlin `Regex` 的 `i` 选项写法（`RegexOption.IGNORE_CASE`） |
| 日志 | `diag.log` / `chat.log` 的格式建议保留（`promptTokens=… reused=… genTokens=… prefill=…ms decode=…ms`），便于与旧设备日志对照 |
| `isJaSafe` | 搬过去但**保持不被调用**（§8） |

### 12.3 明确不要做的三件事

1. **不要用 Android 系统 TTS 替换人格语音**（`ARCH.md` ADR-003 已否决）：会丢掉角色音色。
2. **不要在 `PersonaEngine` 里加「意图识别 + 生成」的混合路径**：`route()` 命中就绝对不进 LLM，
   否则 0 延迟优势全丢。
3. **不要把 `translate()` 合并进主生成**（注释明确：实测合并后经常只吐日语）。

---

## 13. 文档与代码不一致（本节范围内）

| # | 文档/注释说 | 代码是 | 影响 |
|---|---|---|---|
| 1 | `AssistantExt.ets:95-97` 注释：`IntentRouter.jaMinute` 对 11~19 分会拼成「いちじゅうごふん」 | 有 `if (t === 1) return 'じゅう' + jaMinute(o);`（`IntentRouter.ets:85-87`），15 分输出 `じゅうごふん`，**正确** | 照注释会误以为要修 `jaMinute`；实际它是对的，两份实现输出一致（§9.8） |
| 2 | `napi_init.cpp:484-485` 注释：`firstSentence`「遇到 。！？!? 就截断，**或最多 60 字**」 | 代码是 **30** 字（`PersonaEngine.ets:630`），注释是 2026-11-29 降 60→30 之前的残留 | 若按注释实现 60 字，单句合成耗时翻倍，首字延迟回退 |
| 3 | `PersonaEngine.ets:63` 注释提到「小模型不保证格式，所以解析侧有兜底（见 parseReply）」，并声明了 `BILINGUAL_RULE` 常量 | `BILINGUAL_RULE` 是**空字符串**（`:65`），全代码无引用 —— 死代码 | 别指望从这个常量读格式约束；格式约束在 `DEFAULT_PROMPT` 与卡内 persona 里 |
| 4 | `KNOWLEDGE.md:694`：「`system === DEFAULT_PROMPT` → 用傲娇示例」是**主要路径** | 两张真卡都带 persona.txt，切卡后 `system` 就等于 persona.txt 内容、永不等于 DEFAULT_PROMPT → **激活过卡之后走的是 NEUTRAL**；`FEWSHOT_HK416` 只在无卡裸启动时生效 | 调参时别按「主路径是傲娇示例」去估语气（§2.2） |
| 5 | `KNOWLEDGE.md:705` 说 `isJaSafe` 的黑名单「还有一批会误伤日语汉字的字」 | 正确，但**当前代码里它仍带着完整黑名单与含 `、`「」的标点集**（`PersonaEngine.ets:314,326`），只是没被调用 | 有人「恢复」它就会立即误杀所有带「、」的正常台词（§8） |
| 6 | `KNOWLEDGE.md:717`「切句上限是 30 字」与 `TtsText.MAX_CHARS=40` 并存易混 | 两个不同概念：30 是 LLM 切句，40 是 TTS 分段（§5.3） | 只看到一个数字就套用会得到错误的分段行为 |
| 7 | `KNOWLEDGE.md:745`「`MAX_TOKENS = 30`；C++ 侧 `kDefaultMaxTokens = 128`，入参 `<=0` 或 `>128` 回落 64」 | 完全一致（`napi_init.cpp:93`、`:777-779`） | 无 |

---

## 14. 实现顺序建议（少走弯路）

1. **先搬纯函数**：`stripTags` / `firstSentence` / `parseReply` / `JaNumerals` / `IntentRouter` ——
   零依赖，可以对着旧日志写单测（`parseReply` 用 `KNOWLEDGE.md` 里记过的真实输出做 golden）。
2. **再搬 prompt 拼装**：用「逐码点比较」的单测把 `buildPrompt` 钉死（这是最容易悄悄改坏的地方）。
3. **接 JNI**：先只要 `initModel` / `generate` / `getPartial` / `lastStats` 四个，
   跑通「一句输入 → 一段带 `|||` 的输出」。
4. **补流式**：加 `warmup` / `clearWarmState` / `stop`，验证 `forkInfo = warm-snapshot`。
5. **最后接 TTS 与气泡**：此时 `parseReply(raw, true)` 的输出应该能直接喂给两边。
6. 联调必看日志字段：`promptTokens / reused / genTokens / prefill / decode / warm-snapshot|warm-mismatch / early=1`。
   与鸿蒙侧基线对照见 `PARAMS_INHERIT.md`。
