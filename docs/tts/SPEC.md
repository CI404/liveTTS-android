# TTS 实现规格（Kotlin / Android + ONNX Runtime）

> 这份文档的每一条都对应 `probe\` 下可运行的代码和实测数字。
> 张量名/形状/dtype 的证据见 `docs\tts\ONNX_IO.md`；本文件讲「怎么拼起来」。
>
> 权威参考实现（PC，已跑通）：
> `probe\inspect_onnx.py` / `probe\g2p.py` / `probe\run_tts.py` / `probe\validate_ref.py`
>
> 验证状态：模型链与导出方留下的 `v2_io.npz` **逐位相同**（7 个张量 `max_abs_err = 0.0`）；
> 端到端 `probe\run_tts.py` 一条命令出 2.7748 s 的 WAV（peak 0.8633 / RMS 0.1828）。

---

## 0. 卡 → ONNX 映射规则（**先说这个：Android 代码里不要硬编码路径**）

角色卡里是 `.ms`，Android 要用 `.onnx`，两者文件名和布局都不一样。**用 `meta.json`
的字段名决定走哪条管线**，不要按目录名或文件名猜。

### 0.1 两组模型

| 组 | 文件 | 模型数 | 采用？ |
|---|---|---|---|
| **A 组（两段式）** | `vits\onnx\v2\hk416.text2dur.onnx` + `vits\onnx\v2\hk416.mel2wav.onnx` | 2 | **采用** |
| B 组（三段式） | `vits\onnx\hk416\hk416.encp.onnx` + `hk416.dp.onnx` + `hk416.mel2wav.onnx` | 3 | 不用 |

**推荐 A 组，理由（全部实测）：**

1. **A 组就是角色卡自己的管线形状。** 卡内 `vits\meta.json` 只有两个模型字段：
   `"model_text2dur": "text2dur.ms"` 和 `"model_mel2wav": "mel2wav.ms"`，
   **没有** `model_encp` / `model_dp`。B 组三个文件在卡协议里没有声明位置，
   接上去只能硬编码，违反 `VITS_RUNTIME_DESIGN.md` §1「模型自描述」。
2. **两组输出逐位相同。** 同一 `ids`、`noise_scale=0` 下 `z_p` 完全相等、
   PCM `max_abs_diff = 0.0`。**B 组没有质量优势**，「B 组更好但更慢」这个假设不成立。
3. **B 组的 `dp` 含 `NonZero` / `ScatterND` / `GatherND` / `CumSum`**，
   正是 `VITS_RUNTIME_DESIGN.md` §5 记录「MSLite 上死循环」的那批算子；
   **A 组的 `text2dur` 一个都没有**。A 组在精简运行时上风险更低。
4. A 组少一个文件、少一次 session、A 段更快（7.6 ms vs 9.6 ms @4 线程）。

### 0.2 判定逻辑（Kotlin 伪代码）

```kotlin
data class VitsMeta(
    val sampleRate: Int, val hopLength: Int, val addBlank: Boolean,
    val nSpeakers: Int, val symbols: List<String>,
    val g2pType: String, val accentDict: String, val kanaTable: String,
    val modelText2Dur: String?,   // 卡里是 "text2dur.ms"
    val modelMel2Wav: String?,    // 卡里是 "mel2wav.ms"
    val modelEncp: String?,       // 卡里没有 -> null
    val modelDp: String?,         // 卡里没有 -> null
)

fun resolvePipeline(m: VitsMeta): Pipeline = when {
    m.modelEncp != null && m.modelDp != null &&
    m.modelMel2Wav != null            -> Pipeline.ThreeStage(encp = m.modelEncp,
                                                             dp   = m.modelDp,
                                                             m2w  = m.modelMel2Wav)
    m.modelText2Dur != null &&
    m.modelMel2Wav != null            -> Pipeline.TwoStage(t2d = m.modelText2Dur,
                                                           m2w  = m.modelMel2Wav)
    else                              -> throw IllegalStateException("meta.json 无法判定管线")
}

// 卡里写的是 "text2dur.ms"，按「角色名」换成 onnx 资源路径
fun onnxAsset(role: String) = "onnx/$cardId/$role.onnx"   // 不含 "hk416." 前缀
```

### 0.3 打包约定（避免运行时做字符串手术）

打包阶段把：

```
<assets-dir>\vits\onnx\v2\hk416.text2dur.onnx  ->  assets\onnx\hk416\text2dur.onnx
<assets-dir>\vits\onnx\v2\hk416.mel2wav.onnx   ->  assets\onnx\hk416\mel2wav.onnx
```

**按角色名落盘、去掉 `hk416.` 前缀**，运行时只用 `meta.json` 里的字段名 + `.onnx` 后缀拼。
`sample_rate` / `hop_length` / `add_blank` / `symbols` / `n_speakers` / `g2p_type` /
`accent_dict` / `kana_table` **全部从 `meta.json` 读**，一个都不硬编码
（这正是 `VITS_RUNTIME_DESIGN.md` §4 列的 9 个「特化点」）。

### 0.4 精度：**没有 fp16 的 ONNX，别按 fp16 准备输入**

`VitsEngine.ets` 里 `M2W_PRECISION = 'preferred_fp16'` / `T2D_PRECISION = 'preferred_fp32'`
是 **MindSpore Lite 运行时的 `precisionMode` 开关**，**不是文件属性**。

实测：全盘扫 `<assets-dir>` 的 `*.onnx`，正式资产 8 个，**逐个查 initializer dtype，
`float16` 个数全部为 0**（全是 fp32）。A 组两个模型：
`text2dur {float32: 228}`、`mel2wav {float32: 246}`。

所以 **A 组两个模型的输入输出都是 float32**，Kotlin 侧统一用 `FloatBuffer`，不要写 fp16 分支。
如果照「mel2wav 是 fp16」去准备 `Float16` 输入，第一次 `run()` 就会报：

```
Unexpected input data type. Actual: (tensor(float16)) , expected: (tensor(float))
```

想要 fp16 只有一条路：**离线转一份 fp16 的 .onnx 一起打包**，实测可行，见 §9 坑 1 与 §8.2。

---

## 1. 调用顺序（照这个写就对了）

```
text (String)
  |
  |-- [Kotlin] TtsText.normalize()          去不可见字符/压缩空白
  |-- [Kotlin] G2P.textToIds()              词典 -> 音素串 -> 过滤 symbols -> ids
  |                                          输出 IntArray，长度 T = 2N+1（add_blank）
  |
  v
x[1,T] int64, x_lengths[1]=T int64, sid[1]=0 int64
  |
  v  session A = text2dur.onnx
m_p[1,192,T] f32, logs_p[1,192,T] f32, x_mask[1,1,T] f32, logw[1,1,T] f32
  |
  |-- [Kotlin] w_ceil[t] = max(ceil(exp(logw[t]) * x_mask[t] * length_scale), 1)
  |            Y = sum(w_ceil)
  |-- [Kotlin] m_exp[c,Y]   = repeat column t of m_p  w_ceil[t] times
  |            logs_exp[c,Y] = repeat column t of logs_p w_ceil[t] times
  |            z_p[c,Y] = m_exp[c,Y] + randn() * exp(logs_exp[c,Y]) * noise_scale
  |            y_mask[1,1,Y] = all 1.0
  |
  v
z_p[1,192,Y] f32, y_mask[1,1,Y] f32, sid[1]=0 int64
  |
  v  session C = mel2wav.onnx
audio[1,1,Y*256] f32        (22050 Hz, 单声道, 已归一化在约 ±0.87)
  |
  v
AudioTrack
```

**三段不可乱序**，且 **A 段必须在下一次 C 段之前完成**（两次推理没有共享状态，
可以并发不同的请求，但 ONNX Runtime 的 `OrtSession` 是否线程安全取决于配置 —— 见 §8 坑 6）。

---

## 2. 常量表

全部为实测值，来源：`probe\inspect_onnx.py` + `meta.json` + `durations.json` 8 条样本。

| 常量 | 值 | 来源 / 证据 |
|---|---|---|
| `SAMPLE_RATE` | **22050** | `meta.json` `sample_rate: 22050`；WAV 实测 22050 |
| `HOP_LENGTH` | **256** | 实测 `Y*256 == audio_len` 对 8 条参考句全部精确成立；`Y=212 -> 54272` |
| `DIM`（隐层通道） | **192** | `m_p` / `z_p` 第 1 维 |
| `G_DIM`（说话人嵌入） | **256** | B 组 `g[1,256,1]`；`net.emb_g.weight` 是 `(3,256)` |
| `ADD_BLANK` | **true** | `meta.json` `add_blank: true` |
| `N_SPEAKERS` | **3** | `meta.json`；`net.emb_g.weight` 第 0 维 = 3 |
| `SID`（默认） | **0** | HK416。合法范围 0..2，见 §8 坑 5 |
| `LENGTH_SCALE` | **1.0** | `durations.json` 顶层 `length_scale: 1.0`；PC 参考实现用 1.0 |
| `NOISE_SCALE` | **0.667** | 与 `VitsEngine.ets` 默认值一致；这是 VITS 的标准 `noise_scale` |
| `SYMBOL_COUNT` | **52** | `meta.json` `symbols` 数组长度，已逐个核对 |
| 特殊 symbol id | `_ `=0, `,`=1, `.`=2, `!`=3, `?`=4, `;` 无, `↓`=49, `↑`=50, 空格=51 | 按 `symbols` 数组下标数出来的 |
| `NORMALIZE_PEAK` | 可选 0.95 | `TtsText.ets` 的 `normalizePeak`；默认不启用（模型输出峰值已 0.80~0.87） |

8 条参考句的 `audio_len = y_len * 256` 全部精确（`54272/212`、`26880/105`、`27648/108`、
`35072/137`、`61184/239`、`36096/141`、`34560/135`）。这是 `HOP_LENGTH=256` 的硬证据，
不是从配置文件抄的。

---

## 3. A 组 1/2：`text2dur`（文本编码 + 时长）

- 文件：`<assets-dir>\vits\onnx\v2\hk416.text2dur.onnx`（28,245,258 B / 26.94 MB）
- opset 17，IR 8，全 fp32，3975 节点，34 种算子

| 方向 | 名称 | 形状 | dtype |
|---|---|---|---|
| in | `x` | `[1, T]` | int64 |
| in | `x_lengths` | `[1]` | int64 |
| in | `sid` | `[1]` | int64 |
| out | `m_p` | `[1, 192, T]` | float32 |
| out | `logs_p` | `[1, 192, T]` | float32 |
| out | `x_mask` | `[1, 1, T]` | float32 |
| out | `logw` | `[1, 1, T]` | float32 |

Kotlin 骨架：

```kotlin
fun encode(env: OrtEnvironment, s: OrtSession, ids: IntArray, sid: Long): Encoded {
    val T = ids.size
    val xBuf = LongBuffer.allocate(T); ids.forEach { xBuf.put(it.toLong()) }; xBuf.rewind()
    OnnxTensor.createTensor(env, xBuf, longArrayOf(1, T.toLong())).use { x ->
      OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(T.toLong())), longArrayOf(1)).use { len ->
        OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(sid)), longArrayOf(1)).use { sidT ->
          s.run(mapOf("x" to x, "x_lengths" to len, "sid" to sidT)).use { r ->
            val mP    = (r.get("m_p").get()    as OnnxTensor).floatBuffer      // 1*192*T, idx = c*T + t
            val logsP = (r.get("logs_p").get() as OnnxTensor).floatBuffer
            val xMask = (r.get("x_mask").get() as OnnxTensor).floatBuffer      // idx = t
            val logw  = (r.get("logw").get()  as OnnxTensor).floatBuffer       // idx = t
            return Encoded(T, mP, logsP, xMask, logw)
          }
        }
      }
    }
}
```

**布局要点**：ORT Java 的 `FloatBuffer` 是 **row-major**，所以 `m_p[1,192,T]` 的
下标是 `channel * T + t`，不是 `t * 192 + channel`。ArkTS 原实现 `mP[d * T + i]` 就是这个布局。

**`x_lengths` 必须等于 T**。实测填 1 或 T/2 时 `logw` 最大偏差 3.4893 / 1.8963，
**不报错、静默给出错误的时长**（这会表现为「语速诡异但没有崩溃」，很难查）。

**输出顺序不要依赖**：按名字取（`r.get("m_p")`），不要按下标。MSLite 时代就是因为
输出顺序不保证才写了 `VitsEngine.pick()`。

---

## 4. A 组 2/2：`mel2wav`（声码器）

- 文件：`<assets-dir>\vits\onnx\v2\hk416.mel2wav.onnx`（92,655,273 B / 88.36 MB）
- opset 17，IR 8，全 fp32，1031 节点，19 种算子（纯卷积，最干净的一个）

| 方向 | 名称 | 形状 | dtype |
|---|---|---|---|
| in | `z_p` | `[1, 192, Y]` | float32 |
| in | `y_mask` | `[1, 1, Y]` | float32 |
| in | `sid` | `[1]` | int64 |
| out | `audio` | `[1, 1, Y*256]` | float32 |

```kotlin
fun vocode(env: OrtEnvironment, s: OrtSession, zP: FloatArray, Y: Int, sid: Long): FloatArray {
    OnnxTensor.createTensor(env, FloatBuffer.wrap(zP), longArrayOf(1, 192, Y.toLong())).use { z ->
      OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(Y) { 1f }),
                              longArrayOf(1, 1, Y.toLong())).use { mask ->
        OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(sid)), longArrayOf(1)).use { sidT ->
          s.run(mapOf("z_p" to z, "y_mask" to mask, "sid" to sidT)).use { r ->
            val t = r.get("audio").get() as OnnxTensor
            val n = t.floatBuffer.remaining()          // == Y * 256
            return FloatArray(n).also { t.floatBuffer.get(it) }
          }
        }
      }
    }
}
```

- `y_mask` **必须全 1.0**。传全 0 时 `audio` 最大偏差实测 **0.8256**（等于把输出废掉）。
  它不是可选的优化开关。
- `audio` 是 **3 维** `[1,1,N]`，读的时候按扁平 `N` 读，别真的去构造三维数组。
- `Y * 256` 是**精确整数**，可以用来校验：如果 `n != Y*256`，说明 `z_p` 的 `Y` 给错了。

---

## 5. 宿主机算法（3 段纯数组代码，不进模型）

### 5.1 时长

```
w_ceil[t] = max( ceil( exp(logw[t]) * x_mask[t] * length_scale ), 1 )
Y         = sum(w_ceil)
```

- `max(...,1)` 不是可选的：`exp(logw)` 可能 < 1，`ceil` 会给 0 或负数，
  某个 token 拿到 0 帧就会让 `Y` 偏小、音频被截断。ArkTS 原实现里也有这一句。
- `x_mask` 实测**全 1**（参考张量 `min=1.0 max=1.0`），但不能省 —— 它来自模型，不要假设。
- 第 20 个 token（`,` 逗号）实测 `w_ceil = 33` 帧 ≈ 0.383 s，这是模型自己在标点处的停顿。
  **不要裁剪首尾静音**，会把自然停顿去掉。

**已验证**：用参考 `logw` 算出的 `w_ceil` 与导出方记录的 `w_ceil` 数组
（`durations.json` 的 `w_ceil`）**逐个元素完全相同**，`sum = 212`。

### 5.2 对齐展开

```
for t in 0 until T:
    for k in 0 until w_ceil[t]:
        for c in 0 until 192:
            m_exp[c * Y + pos]    = m_p[c * T + t]
            logs_exp[c * Y + pos] = logs_p[c * T + t]
        pos++
```

等价于 numpy 的 `np.repeat(m_p, w_ceil, axis=time)`。这是纯数组操作，**必须放在 Kotlin**，
不能进 ONNX（ONNX 版会引入 `NonZero`/`ScatterND`，MSLite 跑不了；
虽然 ORT 能跑，但把它留在宿主机省一次模型调用）。

### 5.3 噪声

```
z_p[i] = m_exp[i] + randn() * exp(logs_exp[i]) * noise_scale
```

- `noise_scale = 0.667`；设 0 得到确定性输出（**调试和 A/B 用这个**）。
- `randn()` 用 `VitsEngine.ets` 里那套 `xorshift32 + Box-Muller`，不要用 `java.util.Random` 的高斯 ——
  前者是定种子可复现的，PC 和手机能出**逐样本相同**的音频，方便定位问题。
  1:1 移植见 `probe\run_tts.py` 的 `class Gauss`，16 行。
- **注意消耗顺序**：ArkTS 是 `i` 从 0 到 `192*Y` 一路平铺（channel-major）。
  按同样顺序消耗，否则和 PC 对不上。

### 5.4 add_blank

```
raw  = [ids of phoneme chars, 未知字符已丢弃]     // N 个
ids  = [0, raw[0], 0, raw[1], 0, ..., raw[N-1], 0]   // 2N+1 个
T    = 2 * N + 1
```

`T` **必须**是 `2N+1`。少算会截断音频（`KNOWLEDGE.md` §6.1 的老坑）。
实测 `lines.json` 里 23 个音素 → 47 个 id，`2*23+1 = 47`。

---

## 6. G2P 规格

来源：`<assets-dir>\entry\src\main\ets\services\G2P.ets`（312 行）。
Python 1:1 移植：`probe\g2p.py`（结构与 ArkTS 一一对应，方便逐行对照）。

### 6.1 词典 JSON 结构

**`accent_dict.json`（13,713 B，带声调词表 —— 韵律的主要来源）**

```json
{ "entries": [ { "w": "指揮官", "p": "ʃI↑ki↓kaN", "g": "kanji" } ] }
```

| 键 | 含义 | Kotlin 需要吗 |
|---|---|---|
| `w` | 表层词形（汉字或假名原样） | **是**，最长匹配的 key |
| `p` | 音素串，含 `↑`(50) / `↓`(49) 声调标记 | **是**，直接拼到输出 |
| `g` | `"kanji"` / `"kana"`，标注该条目的来源类型 | **否**，`G2P.ets` 完全没读它（`loadAccentJson` 只取 `w`/`p`）。保留给人看 |

实测规模：**198 条**（135 条 `kanji` + 63 条 `kana`），最长 key **6 字符**（`max_key_len`）。

**`kana_phoneme.json`（9,371 B，假名→音素规则表）**

```json
[ { "kana": "きゃ", "guess": "kya", "phonemes": ["ky", "a"] } ]
```

| 键 | 含义 | Kotlin 需要吗 |
|---|---|---|
| `kana` | 平假名串（1~2 字符） | **是**，key |
| `phonemes` | 音素数组，按顺序 append | **是** |
| `guess` | 罗马字写法，`G2P.ets` 没读 | **否** |

实测规模：**111 行**。含 33 个拗音（`きゃ/しゃ/ちゃ/...`）+ 76 个基本假名 + `ん` + `っ` + `ー`。

**要移植的表 = 这两个 JSON 原样打进 assets**，不要在 Kotlin 里硬编码。
它们是**数据**，扩充词典就能改善韵律而不用改代码（`VITS_RUNTIME_DESIGN.md` §3 的原则）。

### 6.2 加载时的三条覆盖（必须照抄）

```
kanaMap["は"] = ["w", "a"]     // 孤立的「は」是助词，读 wa
kanaMap["へ"] = ["e"]          // 同理
kanaMap.remove("ー")           // 「ー」必须走长音规则，不能查表
```

这是硬编码在 `G2P.ets` 的 `load()` 里的，词典文件里没有。

### 6.3 切分算法（`toPhonemes`）

用**词级最长匹配 + 非词典区段走假名规则**：

```
i = 0; buf = ""; out = ""
while i < text.length:
    # 1) 词典最长匹配（max_key_len 往下试到 1）
    for ln in max_key_len downTo 1:
        seg = text[i, i+ln]
        if accent.contains(seg): hit = accent[seg]; hitN = ln; break
    if hit != null:
        out += phonemesToIpa(kanaToPhonemes(buf))   # 先把缓冲区冲刷掉
        buf = ""
        out += hit                                   # 词典值是成品音素串，不再转换
        i += hitN
    else:
        ch = text[i]
        if isKanji(ch):                              # U+4E00..U+9FFF
            out += phonemesToIpa(kanaToPhonemes(buf)); buf = ""
            i += 1                                   # 未收录汉字：直接跳过
        else:
            buf += ch; i += 1
flush buf at end
```

关键点：

- **词典命中值不再经过任何替换**（`hit` 直接 append）。所以 `p` 里必须已经是最终 IPA。
- **未收录汉字被静默丢弃**。这是端侧没有读音来源时的既定行为，不是 bug。
- **匹配顺序是先长后短**，`accentKeys` 按长度降序排过（`max_key_len` 就是这么来的）。

### 6.4 假名→音素（`kanaToPhonemes`）

```
hira = katakana -> hiragana      // U+30A1..U+30F6 减 0x60
i = 0
while i < hira.length:
    for ln in [2, 1]:                          # 先试拗音，再试单字
        seg = hira[i, i+ln]
        ph = kanaMap[seg]
        if ph == null: continue
        if seg == "う" && out.last == "o" && lastSeg.last in "おこごそぞとのほぼぽもよろょ":
            out += "o"                          # 长音：お段+う
        elif seg == "い" && out.last == "e" && lastSeg.last in "えけげせぜてでねへべぺめれ":
            out += "e"                          # 长音：え段+い
        else:
            out += ph
        lastSeg = seg; i += ln; matched = true; break
    if matched: continue
    ch = hira[i]
    when ch:
      "っ" -> out += "Q"        # 注：表里也有「っ」->["cl"]，两条路殊途同归（cl -> Q）
      "ん" -> out += "N"        # 注：表里也有「ん」->["N"]，这个分支实际不触发
      "ー" -> out += out 里最后一个元音   # 往回找 a/i/u/e/o，找到就重复
      "、" -> out += ","
      "。" -> out += "."
      "！" -> out += "!"
      "？" -> out += "?"
      "-,.!?…~ " 中任一个 -> 原样 append
      其他 -> 丢弃
    lastSeg = ch; i += 1
```

`ー` 的处理是**往回找最近的一个元音**再重复它；如果前面没有元音（如句首 `ーーー`）则什么都不加。

### 6.5 音素串 → IPA（`phonemesToIpa`）—— **顺序不能改**

```
s = phonemes.join("")
s = s.replace("ch", "ʧ")
s = s.replace("sh", "ʃ")
s = s.replace("cl", "Q")
s = s.replace("ts", "ʦ")
s = s.replace("u",  "ɯ")     // 必须最后，否则会把上面几步的输入改掉
```

这是 `zh_ja_mixture_cleaners` 的日语替换规则。`u -> ɯ` 放最后是关键：
放前面会把 `tsu` 变成 `tsɯ` 再到 `ʦɯ` 也没事，但 `sh`/`ch` 的匹配会受影响。

### 6.6 音素串 → ids

```
for ch in ipa:
    id = sym2id[ch]
    if id != null: raw.add(id)      // 不在 symbols 里的字符直接丢
if raw.isEmpty: return 空
ids = add_blank ? [0, raw[0], 0, raw[1], ..., raw[N-1], 0] : raw
```

`symbols` 52 个，按数组下标即 id。**`sym2id` 必须从 `meta.json` 的 `symbols` 构建**，
不要硬编码 52 —— 换模型时符号表完全不同（`VITS_RUNTIME_DESIGN.md` §2 提到别的模型是 68 个）。

### 6.7 边界行为（实测，Kotlin 要照着做）

| 输入 | 输出音素串 | ids 长度 | 说明 |
|---|---|---|---|
| `おはよう` | `o↑hayoo` | 15 | 词典命中 |
| `ガンダム` | `gaNdamɯ` | 15 | 片假名可处理（自动转平假名） |
| `ヴァイオリン` | `ioriN` | 11 | **`ヴ`被丢**（`ゔ` 不在假名表里） |
| `ぁゃゎ` | `""` | 0 | 小假名单独出现无表项 |
| `123 456` | `" "` | 3 | **数字全丢**，空格留下 |
| `Hello World` | `" "` | 3 | 拉丁字母全丢 |
| `「こんにちは」` | `ko↑Nniʧiwa` | 21 | 括号被丢，正文正常 |
| `ーーー` | `""` | 0 | 前面没有元音可重复 |
| `っっっ` | `QQQ` | 7 | |
| `あ〜い` | `ai` | 5 | **`〜`(U+301C) 被丢**，只有 ASCII `~` 才保留 |
| `abcdef` | `""` | 0 | 全丢 |
| `   `（三个空格） | `"   "` | 7 | **只剩空格也会进合成都**，见下面 |

假名表**缺**这些字（U+3041..U+3096 范围内）：
`ぁぃぅぇぉゃゅょゎゔゕゖ`。它们会被静默丢弃。

**必须加的防护**（ArkTS 原版没有，是实测发现的缺口）：

1. `ids.isEmpty()` -> 直接返回，不要调模型（`VitsEngine` 有抛错，但那时已经进推理了）。
2. **只有空格/blanks**（`raw` 里没有真正的音素）-> 也应当跳过。
   `"   "` 会得到 `T=3`、`y_len<16` 触发启发式兜底，最后出一段 0.1 s 的噪声。
   判据建议：`raw.count { it != 0 && symbols[it] != ' ' } >= 2`。
3. **数字要先转日语读法**：`123` 会整个消失。`KNOWLEDGE.md` §6.1 记了这个坑
   （`jaHour` / `jaMinute`；10~19 分钟是「じゅう」+ 个位）。

切句用 `TtsText.split()`（同一份 `probe\g2p.py` 里有移植）：
`MAX_CHARS=40`、`GAP_MS=450`、**不要裁剪首尾静音**。

### 6.8 验证数据（这个移植准不准，有硬指标）

`vits\onnx\hk416_mobile\durations.json` 里有 8 句的 pyopenjtalk 参考结果。
跑 `probe\run_tts.py --selftest`：

```
6/8 句与参考逐字符相同（忽略空格）
平均字符一致率 95.7%
```

与 `VITS_RUNTIME_DESIGN.md` §8 记录的「PC 端 6/8 句与 pyopenjtalk 完全一致，平均 94.7%」
吻合 —— 说明 Python 移植是**行为等价**的，不是「大致像」。

两句不一致的是 `hello` 和 `wait`，差异在**声调标记位置**：
```
ref: sU↑ko↓ʃi ma↓Qtetekɯdasai.
got: sU↑ko↓ʃima↓Qtetekɯ↑dasa↓i.
```
根因是 `wait` 句的 `待っててください` 在词典里拆成了 `待ってて` + `ください` 两条，
而 pyopenjtalk 是整句一起做音高分析的。**这是词典覆盖度问题，不是代码问题**，
扩充 `accent_dict.json` 即可。

**为什么参考串里有空格而我们的没有**：pyopenjtalk 会切词并在词间插 `' '`；
`G2P.ets` 不插。**以 `G2P.ets` 为准**（HarmonyOS 版线上就是它），
证据：`rawfile\models\hk416\lines.json` 里预生成的 ids **也没有空格 token**。

---

## 7. AudioTrack / PCM 规格

模型原生输出是 **float32、单声道、22050 Hz、长度 = Y*256 个样本**，数值已在约 ±0.87 内。
**`probe\run_tts.py` 生成的 `sample.wav` 按 22050 写**（模型原生，不做任何重采样）。

> **采样率一句话结论**：Android **可以**用 22050 直接播，**是否重采样取决于设备兼容性** ——
> 若 `AudioTrack.getNativeOutputSampleRate()` 是 48000（绝大多数手机），
> AudioFlinger 会在混音时自己重采样，能出声但多一层延迟；
> 鸿蒙侧选择的是**自己先重采样到 48000**（`VitsEngine.ets:626-629`）。
> 两条路都可行，建议先测 22050 直出，不满足再自己重采样。详见本节末尾。

| 项 | 值 |
|---|---|
| 声道 | **单声道**（1 ch） |
| 采样率（模型原生 / 落盘 WAV） | **22050 Hz** |
| 模型输出 dtype | float32，值域约 [-0.87, +0.87]，**无需再归一化** |
| 推荐送 AudioTrack 的格式 | `ENCODING_PCM_FLOAT`（API 21+），**4 字节/帧** |
| 备选 | `ENCODING_PCM_16BIT`，**2 字节/帧**，`sample = clamp(x, -1, 1) * 32767` 取整 |
| 帧（sample frame） | **1 个样本 = 1 帧**（单声道，无交错） |
| 字节率 | float **88,200 B/s**；16-bit **44,100 B/s** |
| 本次样例 | 61,184 帧 = **2.7748 s**；float 244,736 B / 16-bit 122,368 B |

实测交叉验证：`sample.wav` 文件 122,412 B = 44 B 头 + 61,184 × 2 B，完全对得上。

```kotlin
val fmt = AudioFormat.Builder()
    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
    .setSampleRate(22050)
    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
    .build()
val minBuf = AudioTrack.getMinBufferSize(
    22050, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
val track = AudioTrack.Builder()
    .setAudioAttributes(AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
    .setAudioFormat(fmt)
    .setBufferSizeInBytes(maxOf(minBuf, pcm.size * 4))
    .setTransferMode(AudioTrack.MODE_STATIC)     // 一段音频一次性写完
    .build()
track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
track.play()
// 播完后 track.stop() + track.release()（下一次新建）
```

要点：

- **推荐先写 `MODE_STATIC` + 一次性 write**：一句 2.8 s 的音频只有 244 KB，一次塞进 buffer
  最简单，不涉及 write 回调线程和 `write()` 的背压问题。
  长音频（>10 s）再改 `MODE_STREAM` 分块写。
- **不要每次 `play()` 都新建 `AudioTrack`**：`VitsEngine.ets` 里记着
  「每次 create/stop/release 会在第二次就挂住（实测）」。Android 上同理，优先复用。
- **22050 直出 vs 自己重采样到 48000**：见本节开头那句话。具体展开 ——
  22050 是标准采样率，`getMinBufferSize(22050, ...)` 在主流设备上都返回正常值，
  `AudioTrack` 会接受；如果设备原生是 48000，**AudioFlinger 在混音阶段重采样**，
  这条路代码最省事但延迟不可控、且用系统重采样器的质量不可知。
  HarmonyOS 版选的是**自己线性插值重采样到 48000**（`VitsEngine.ets:626-629`），
  好处是链路可预测，代价是线性插值在语音上会产生可闻的高频镜像（**没做过 A/B**）。
  **建议：先用 22050 直出**，如果实测延迟/音质不满意，再上自己的多相重采样器
  （别照抄线性插值，那是当初的权宜实现）。
- **写完不等于播完**：`VitsEngine.ets` 的注释明确记了这个坑 ——
  `write()` 只把数据塞进缓冲，函数要等「整段时长 + 余量」再返回，
  否则上层提前释放 busy，用户能立刻发下一句，听感就是「上一句没说完被打断」。
  Android 上用 `track.getPlaybackHeadPosition()` 轮询到位，或
  `setNotificationMarkerPosition` + `OnPlaybackPositionUpdateListener`，别用 `sleep` 猜。

---

## 8. 性能预期

### 8.1 PC 实测（Intel Core Ultra 9 275HX，24 核，ONNX Runtime CPU EP）

句子 `おはよう、今日も一緒に頑張ろうね`：`T = 67`，`Y = 239`，音频 **2.7748 s** / 61,184 样本。
每个线程数取 3 次最好成绩：

| 线程数 | text2dur | mel2wav | 合计 | RTF |
|---|---|---|---|---|
| 1 | 11.8 ms | 1319.3 ms | 1353.8 ms | 0.4879 |
| 2 | 10.3 ms | 697.3 ms | 730.6 ms | 0.2633 |
| **4** | **7.2 ms** | **395.5 ms** | **425.8 ms** | **0.1535** |
| 8 | 8.1 ms | 258.4 ms | 292.4 ms | 0.1054 |

其他实测：

| 项 | 值 |
|---|---|
| G2P（67 字） | **0.04~0.05 ms** |
| 对齐展开 + 噪声（192×239） | **0.67~0.73 ms**（numpy 向量化） |
| 会话加载 `text2dur`（26.94 MB） | 266~358 ms |
| 会话加载 `mel2wav`（88.36 MB） | 111~187 ms |
| `text2dur` 4 线程（不带 mel2wav） | 7.6 ms |
| `encp`+`dp` 4 线程（B 组对照） | 9.6 ms |

读法：

- **`mel2wav` 占全部合成耗时的 93%**（395.5 / 425.8）。`text2dur` 只有 7.2 ms、占 1.7%。
  这跟 `KNOWLEDGE.md` §6.2 记录的「m2w 占 95%+」完全一致 —— **优化只值得往声码器上投**。
- **线程扩展近似线性**：1→2 是 1.89×，2→4 是 1.76×，4→8 是 1.53×。
  继续加线程在 8 之后会平（PC 上 24 核，但卷积并行度有限）。
- `expand` 那 0.7 ms 是 numpy 向量化的数字。Python 里若用逐样本 Box-Muller 会变成
  22~27 ms —— **那是解释器开销，不是算法开销**。Kotlin/JVM 写同样的循环应该在
  1~3 ms 量级（45,888 次 `sin/cos/sqrt/log`）。

### 8.2 Android 数量级推测（**未经验证，必须实测**）

依据与推理：

1. 同一个 mel2wav 在 PC 上 NumThreads 1/2/4/8 = 1319/697/396/258 ms，
   而 `KNOWLEDGE.md` §6.2 记录的**同一份 .ms** 在 PC 上是 1072/561/321/222 ms。
   **两套运行时在同一台 PC 上几乎一个量级**（ONNX 慢约 15~23%）。
   所以 PC 的 ONNX 数字可以作为鸿蒙真机 .ms 数字的近似基线。
2. 鸿蒙真机（麒麟 9030 Pro，4 线程，**fp16**）：`t2d 35~72 ms`，`m2w 341~449 ms`，
   一句合计约 0.5~1.0 s，对应 RTF 约 **0.35~0.45**。
3. 我们的 ONNX **只有 fp32**（§7 坑 1）。同架构下丢了 fp16 的 2× 峰值，
   `m2w` 大致翻倍 -> **RTF 约 0.7~0.9**。

| 阶段 | PC 实测（4 线程） | Android 预期（fp32，4 线程，中高端 SoC） | 依据 |
|---|---|---|---|
| G2P | 0.05 ms | 1~5 ms | Java/Kotlin 字符串处理，词典 198 条 HashMap |
| text2dur | 7.2 ms | 30~90 ms | 鸿蒙真机 t2d 35~72 ms 同量级 |
| 对齐展开 + 噪声 | 0.7 ms | 2~6 ms | 46k 浮点运算 + 46k 次高斯 |
| **mel2wav** | **395.5 ms** | **700~1100 ms** | 鸿蒙 fp16 341~449 ms，fp32 约翻倍 |
| **一句合计（2.8 s 音频）** | **426 ms** | **0.8~1.2 s** | RTF 0.3~0.45（fp16）/ 0.7~0.9（fp32） |

**结论与建议**：

- fp32 下 Android 大概 **RTF 0.7~0.9**，即「合成 1 秒语音要 0.7~0.9 秒」。
  首句出声会明显滞后于 LLM 的流式输出，**必须做流式分句 + 预合成**，不能等整段生成完。
- **想要实时必须上 fp16**。实测转换可行：`probe\fp16_probe.py` 把 `mel2wav` 转 fp16
  （`keep_io_types=True`）**710 ms 完成，文件 88.36 MB -> 44.30 MB**，
  数值 `max_abs_err = 2.87e-02`、`SNR = 41.27 dB`。
  但**PC 是 x86，没有原生 fp16 运算**，实测 fp16 反而慢 2×（645 ms vs 330 ms）——
  **这个数字对 ARM 完全没有预测力**，armv8.2 有原生 fp16 FMA，必须在真机上量。
- 线程数：PC 上 4 线程是性价比拐点。Android 上 LLM 会同时抢核
  （`KNOWLEDGE.md` §6.3：`llm_threads=4`，给 TTS 留核），**建议 TTS 也开 4**，
  并且两个引擎的线程数加起来不要超过大核数。

---

## 9. 坑（都是我实际踩到/实测出来的）

### 坑 1：没有 fp16 模型，`preferred_fp16` 在 ONNX 里不存在

`meta.json` / `.ms` 时代的 `precisionMode: 'preferred_fp16'` 是**运行时开关**，
写在 `VitsEngine.ets` 的 `T2D_PRECISION` / `M2W_PRECISION` 里
（t2d 用 fp32，m2w 用 fp16）。**它不是文件属性，ONNX 文件里没有这个东西。**

实测证据：全盘扫 `<assets-dir>` 的 `*.onnx`，正式资产 8 个（其余在 `_scratch\` 是实验残留），
**逐个查 initializer dtype，`float16` 个数全部为 0**，全部 fp32。
A 组两个：`text2dur {float32: 228}`、`mel2wav {float32: 246}`。

**对 Kotlin 的直接后果**：两个模型的输入输出统一 `FloatBuffer`，
**不要写 fp16 分支**。若照「mel2wav 是 fp16」去准备输入，第一次 `run()` 就会报

```
Unexpected input data type. Actual: (tensor(float16)) , expected: (tensor(float))
```

（这跟 `VitsEngine.ets` 的 `intBuffer(dtype)` 那段历史包袱正好相反：
MSLite 会把 int64 悄悄转 int32 所以要按 dtype 分支，**ORT 是严格的，没有隐式转换**。）

想要半精度只有一条路：**离线转一份 fp16 的 .onnx 一起打包**。
实测可行（`probe\fp16_probe.py`）：`keep_io_types=True` 710 ms 转完，
88.36 MB -> 44.30 MB，`max_abs_err = 2.87e-02`、`SNR = 41.27 dB`。
`keep_io_types=True` 让算子仍说 float32，**Kotlin 侧不用改一行**；
`keep_io_types=False` 则输入输出变 float16，Kotlin 要用 `ShortBuffer` 传原始位模式，不值。

### 坑 2：`hk416\` 目录里没有 `text2dur.onnx`，A 组只能取 `v2\`

原始任务书和 `ASSET_MAP.md` 都写了 `vits\onnx\hk416\hk416.text2dur.onnx`，**磁盘上不存在**。
`hk416\` 里只有 `encp` / `dp` / `mel2wav`（那是 B 组三段式），
**A 组的 text2dur 只能取 `vits\onnx\v2\hk416.text2dur.onnx`**。
第一次跑 `inspect_onnx.py` 直接
`ERROR: file not found`。

### 坑 3：`x_lengths` 填错不报错，静默出错的时长

`x_lengths` 是 `int64[1]`，**必须等于 T**。实测填 1 时 `logw` 最大偏差 **3.4893**，
没有任何异常抛出。这类错误只能靠「音频时长明显不对」发现。

### 坑 4：dtype 必须**精确**匹配，int32 会被拒

ONNX Runtime 不做隐式转换。全部实测报错原文：

| 错误 | 实际报错 |
|---|---|
| `x` 传 int32 | `Unexpected input data type. Actual: (tensor(int32)) , expected: (tensor(int64))` |
| `x` 传 float32 | `Unexpected input data type. Actual: (tensor(float)) , expected: (tensor(int64))` |
| `z_p` 传 float64 | `Unexpected input data type. Actual: (tensor(double)) , expected: (tensor(float))` |
| `sid` 传标量 `()` | `Invalid rank for input: sid Got: 0 Expected: 1` |
| `x` 传 1 维 | `Invalid rank for input: x Got: 1 Expected: 2` |
| `z_p` 少 batch 维 | `Invalid rank for input: z_p Got: 2 Expected: 3` |
| `y_mask` 传 1 维 | `Invalid rank for input: y_mask Got: 1 Expected: 3` |
| `z_p` 维度顺序反了 `[1,Y,192]` | `Got invalid dimensions for input: z_p ... index: 1 Got: 212 Expected: 192` |
| 漏传 `sid` | `Required inputs (['sid']) are missing from input feed` |

`IntArray` 直接传给 ORT 会变成 int32 —— **Kotlin 侧一定要 `LongArray` / `LongBuffer`**。
这是从 MSLite 迁过来最容易犯的错（`VitsEngine.ets` 的注释里记着 MSLite 会把 int64 转 int32，
所以那边写了按 dtype 分支的 `intBuffer`；**ORT 这边是严格的 int64，别再写那个分支**）。

### 坑 5：`sid` 不只是换音色，还会换语速；`sid=2` 基本不可用

同一句 `T=67`，三个说话人的实测结果：

| sid | 名字 | `y_len` | 音频长度 | 时长 | `logw` 均值 |
|---|---|---|---|---|---|
| **0** | HK416 | 212 | 54,272 | 2.461 s | +0.6084 |
| 1 | specialweek | 190 | 48,640 | 2.206 s | +0.5189 |
| 2 | zhongli | **100** | 25,600 | **1.161 s** | **+0.0072** |

- `m_p` / `logs_p` / `x_mask` **三个输出与 sid 完全无关**（逐位相同），
  **只有 `logw` 变**。所以换说话人 = 换韵律 + 换音色，不是「只换音色」。
- `sid=2` 的 `logw` 均值 +0.0072，等于 `exp(logw)≈1`，每个 token 1 帧，
  语速是 sid=0 的两倍多 —— **这是退化的输出，不要在产品里开放 sid=2**。
  只有 A/B 听过之后再决定。
- `sid=3` 越界，实测报错：
  `Non-zero status code returned while running Gather node. Name:'/emb_g/Gather' Status Message: indices element out of ...`
  合法范围就是 **0..2**。

### 坑 6：`OrtSession` 的线程安全

ORT 的 `OrtSession.run()` 本身是线程安全的，但**同一个 `OrtSession` 被多个线程同时 `run`
会争抢 intra-op 线程池**，实际吞吐反而掉。
`KNOWLEDGE.md` §6.4 记着 MindSpore 时代并发调 VITS **直接把 App 崩了**。
Android 这边虽然没有那个「回调在主线程同步等待」的病理，但仍然建议
**用单线程串行队列（`Executors.newSingleThreadExecutor()`）把请求排队**，
不要并发，也不要丢弃（`speakChain` 的语义：排队不丢弃）。

顺带：`KNOWLEDGE.md` §6.5 里 AppFreeze 的根因是 native 推理阻塞主线程。
Android 上把推理放在 `HandlerThread` / 单线程 Executor，**主线程永远不碰 `run()`**，
就不会有 `THREAD_BLOCK_6S` 那类问题。

### 坑 7：必须用完整版 `onnxruntime-android`

A 组两个模型共用 **38 种算子**，其中 `Trilu`（opset 14 新增）、`LayerNormalization`、
`Softplus`、`Erf`、`GreaterOrEqual`、`Clip`、`Range` 都**不在** `onnxruntime-mobile` 精简包里。
用完整 AAR `com.microsoft.onnxruntime:onnxruntime-android`。opset 17 + IR 8 是常规配置。
（B 组要多 10 种，含 `NonZero`/`ScatterND`/`GatherND`/`CumSum`，又一个不选它的理由。）

### 坑 8：`G2P.ets` 的两个分支是死代码，但结果一样

`sym` 表里 `ん -> ["N"]`、`っ -> ["cl"]`，所以 `kanaToPhonemes` 里
`if (ch === 'ん') out.push('N')` / `if (ch === 'っ') out.push('Q')` **永远不会触发**
（查表先命中了）。`っ` 走 `["cl"] -> "cl" -> 替换成 "Q"` 结果相同；
`ん` 走 `["N"]` 结果也相同。**移植时照抄无害**，但要知道它不触发，
否则以后以为「改这个分支能改变行为」会白忙。

### 坑 9：`〜`(U+301C) 会被丢掉

`kanaToPhonemes` 的标点白名单是 ASCII 的 `"-,.!?…~ "`（`~` 是 U+007E）。
日文全角波浪线 `〜` U+301C、`～` U+FF5E **都不在**，实测 `あ〜い` -> `ai`。
同理 `「」『』（）` 都被丢（不影响正文，但要知道）。
数字和拉丁字母也是**整个消失**——如果上游 LLM 输出了 `50%` 或 `OK`，那部分会静音。

### 坑 10：`y_mask` 不是开关，传 0 会把输出废掉

直觉上 `y_mask` 像「有效长度掩码」，传全 0 应该输出静音。**实测最大偏差 0.8256**，
等于输出被破坏。它对内部卷积有归一化作用，必须全 1。
（`z_p` 的第 `Y` 维已经是精确长度了，本来也不需要 padding 掩码。）

### 坑 11：`audio` 是 3 维，不是 1 维

`hk416\test_io.npz` 里 `audio` 存成 `(54272,)`，但 `v2_io.npz` 存成 `(1,1,54272)`，
**模型实际输出是 `[1,1,N]`**。按 1 维去读会拿不到数据或长度错。
`probe\validate_ref.py` 里做了 `if got.size == ref.size: got = got.reshape(ref.shape)` 的兜底，
Kotlin 侧不要留这种模糊地带，直接按扁平 buffer 读 `remaining()`。

### 坑 12：PC 上的 fp16 基准对 Android 没有参考价值

见 §8.2。x86 没有原生 fp16 运算单元，实测 fp16 比 fp32 **慢 2×**。
在 PC 上测 fp16 只会得出「fp16 更慢」的错误结论。**fp16 的收益只能在 armv8.2 真机上量。**

---

## 10. 一句话总结给写 Kotlin 的人

> **选管线看卡内 `vits\meta.json` 的字段**：有 `model_encp`+`model_dp` 走 B 组，
> 只有 `model_text2dur`+`model_mel2wav` 走 A 组（HK416 是 A 组）。别硬编码路径。
> 打包 `vits\onnx\v2\hk416.text2dur.onnx` + `vits\onnx\v2\hk416.mel2wav.onnx`
> 成 `assets\onnx\<cardId>\{text2dur,mel2wav}.onnx`；
> `ids: IntArray` -> `LongArray` 喂 `x[1,T]`/`x_lengths[1]=T`/`sid[1]=0`；
> 拿 `m_p`/`logs_p`/`x_mask`/`logw`（按名字取，4 字节浮点，`idx = channel*T + t`）；
> 算 `w_ceil = max(ceil(exp(logw)*x_mask*1.0),1)`，`Y = sum`；
> 对齐展开成 `z_p[1,192,Y]`，加 `randn*exp(logs_p)*0.667` 的噪声；
> `y_mask` 填全 1；喂 `z_p`/`y_mask`/`sid` 得 `audio[1,1,Y*256]`；
> `Y*256` 必须等于 audio 长度，否则是 `z_p` 给错了；
> 22050 Hz 单声道 float32 直接进 `AudioTrack(ENCODING_PCM_FLOAT, MODE_STATIC)`。
> 主线程不碰推理，请求走单线程队列排队不丢弃。

---

## 11. 照这份规格实现，Android 上还有哪些不确定项

按「影响 × 不确定性」排序。这些**必须真机实测**，PC 上给不出答案。

| # | 不确定项 | 为什么不确定 | 怎么验 |
|---|---|---|---|
| 1 | **fp32 下能不能实时** | PC 给 RTF 0.15，但鸿蒙真机 fp16 才 0.35~0.45；fp32 推测 0.7~0.9，**这是推测不是实测** | 真机跑同一句，量 `text2dur`/`mel2wav` 各自耗时，算 RTF |
| 2 | **fp16 能带来多少加速** | PC x86 无原生 fp16，实测反而慢 2×，**完全没有预测力** | 真机分别加载 fp32 / fp16 两个 mel2wav，同一句 A/B |
| 3 | **fp16 的音质损失能不能接受** | PC 上 SNR 41.27 dB、`max_abs_err 0.0287`，但「SNR 41 dB 在语音里算不算听得出」是主观的 | 录音对比；重点听齿音和句尾 |
| 4 | **ONNX Runtime 在 Android 上的算子覆盖** | 我这里没有 Android 设备/NDK，A 组 38 个算子（含 `Trilu`/`LayerNormalization`/`Softplus`/`Erf`/`GreaterOrEqual`/`Clip`/`Range`）**没在 Android 的 AAR 上验证过** | 装完整 `onnxruntime-android`，跑一次 `text2dur`，看是否 `NOT_IMPLEMENTED` |
| 5 | **ORM 版本与 opset 17 / IR 8 的匹配下限** | 我只验证了 ORT 1.32.0 能加载；Android 侧该选哪个版本没测 | 选 AAR 1.16+ 起，用 `OrtSession` 创建即报错来验证 |
| 6 | **22050 Hz 直出的延迟与音质** | 依赖设备原生采样率，`AudioFlinger` 会自己重采样，重采样器的质量和延迟未知 | 同一段音频，分别用 22050 直出和自己重采样到 48000 播放，量 `getPlaybackHeadPosition` 的上手延迟 |
| 7 | **4 线程是否是最优** | 合成时 LLM 同时抢核（`llm_threads=4`），两者叠加的行为 PC 上复现不了 | 真机上 2/4/6/8 线程 × 「LLM 空闲 / LLM 正在 decode」四种组合各量一次 |
| 8 | **内存占用** | 我这里没量 ORT 的 RSS。两个模型文件合计 115.3 MB，但 ORT 加载后的常驻内存（含内部张量池、arena）没测 | 真机 `dumpsys meminfo` 看 VmRSS 增量；注意 `KNOWLEDGE.md` §6.5 那台机器 RSS 3.89 GB 时的换页行为 |
| 9 | **`sid=2` 到底能不能用** | 实测 `logw` 均值 +0.0072、时长只有 sid=0 的一半，怀疑是退化输出，但没有听感结论 | 三个 sid 各合成同一句，听 + 量时长 |
| 10 | **词典覆盖率对韵律的影响** | 198 条词典，实测 6/8 句匹配 pyopenjtalk；产品句子里未收录的汉字会被**静默丢弃** | 用真实对话日志批量过 G2P，统计「被丢弃字数 / 总字数」 |
| 11 | **长句会不会对齐失败** | PC 上试到 80 字（281 ids）正常，但 `TtsText.ets` 的注释说 VITS 长序列对齐会失败，安全线是 40 字 | 真机上 40/60/80 字递增，听有没有吃字或拖长 |
| 12 | **并发/排队策略** | 建议单线程队列，但「LLM 流式一次触发 3~4 句」时的实际排布没在 Android 上验证 | 压测：连续 5 句，量端到端延迟和是否丢句 |
| 13 | **首包延迟（冷启动）** | 会话加载实测 `text2dur` 266~358 ms + `mel2wav` 111~187 ms（PC 热缓存），Android 冷启动读 115 MB 会比这慢很多 | 冷启动计时到第一次出声 |
| 14 | **重采样算法** | HarmonyOS 版用**线性插值**（`VitsEngine.resample`）。线性插值到 48k 在语音上会有可闻的高频镜像，**没有做 A/B** | 对比线性插值 vs `AudioTrack` 自带重采样 vs 正经的 sinc/多相滤波器 |

其中 **#1、#2、#4 是硬阻塞项**：如果 fp32 跑不动实时，整个 TTS 层就得先解决 fp16 或换更小的模型；
如果算子不支持，就得回头改导出（比如把 `Trilu` 换成别的写法）。
**其余都是调优项，不影响能不能跑通。**
