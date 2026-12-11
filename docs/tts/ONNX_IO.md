# ONNX IO 实测规格（A2）

> 本文所有张量名、形状、dtype、opset、size 均来自 `onnxruntime` 1.32.0 + `onnx` 1.23.2
> 对磁盘上文件的真实读取，**没有一个数字是推测的**。
> 复现脚本：`probe\inspect_onnx.py`（明细 JSON 落在 `probe\inspect_onnx.json`）。
>
> 实测环境：Windows 11 / Intel Core Ultra 9 275HX（24 核 24 线程 2.7 GHz）/ 31.4 GB RAM
> / Python 3.12.10 / onnxruntime 1.32.0（CPUExecutionProvider）。

## 0. 先说结论：Android 要建的是哪条链

按角色把磁盘上所有 ONNX 分成两组（术语沿用 lead 的更正）：

| 组 | 文件 | 模型数 | 合计 |
|---|---|---|---|
| **A 组（两段式，对应角色卡）** | `vits\onnx\v2\hk416.text2dur.onnx`<br>`vits\onnx\v2\hk416.mel2wav.onnx` | **2** | 115.30 MB |
| **B 组（三段式）** | `vits\onnx\hk416\hk416.encp.onnx`<br>`vits\onnx\hk416\hk416.dp.onnx`<br>`vits\onnx\hk416\hk416.mel2wav.onnx` | 3 | 115.40 MB |

> **采用 A 组。** 理由见下，四条全部是实测。

1. **A 组就是角色卡自己的管线形状。** 卡内 `vits\meta.json` 只有两个模型字段：
   ```
   "model_text2dur": "text2dur.ms"      <- 对应 v2\hk416.text2dur.onnx
   "model_mel2wav":  "mel2wav.ms"       <- 对应 v2\hk416.mel2wav.onnx
   ```
   **没有** `model_encp` / `model_dp` 字段。换言之卡的数据模型就是一输入一两段，
   B 组那 3 个文件在卡协议里**没有对应的声明位置**，接上去只能靠代码硬编码，
   违反 `VITS_RUNTIME_DESIGN.md` §1「模型自描述」原则。
2. **A 组和 B 组输出逐位相同**：同一 `ids`、同一 `noise_scale=0` 下 `z_p` 完全相等，
   PCM `max_abs_diff = 0.0`（见 §8）。**B 组没有任何质量优势可言**，只是多一个文件。
3. **B 组的 `dp` 含 `NonZero` / `ScatterND` / `GatherND` / `CumSum`**，
   正是 `docs/VITS_RUNTIME_DESIGN.md` §5 记录「在 MSLite 上会死循环」的那批算子。
   **A 组的 `text2dur` 一个都没有**（改用 `GreaterOrEqual` + `ReduceSum` 的固定 bin spline，
   这就是 §5 说的「SDP 修复」）。A 组在精简运行时上的风险显著更低。
4. A 组少一个文件、少一次 session、A 段更快（7.6 ms vs 9.6 ms @ 4 线程）。

### 0.1 必须先纠正的三个资产事实

**(a) `<assets-dir>\vits\onnx\hk416\hk416.text2dur.onnx` 不存在。**

```
<assets-dir>\vits\onnx\hk416\ 实际只有: hk416.dp.onnx  hk416.encp.onnx  hk416.mel2wav.onnx
整机唯一的 text2dur:      <assets-dir>\vits\onnx\v2\hk416.text2dur.onnx   (28,245,258 B)
```

所以「用 hk416 目录那 4 个文件」这条路走不通，**A 组的 text2dur 只能取 `v2\` 的**。
`ASSET_MAP.md` §2.1 那张表也需要同步修正。

**(b) 整机没有任何 fp16 的 ONNX。**

对 `<assets-dir>` 全盘扫 `*.onnx`，正式资产只有 8 个（其余在 `_scratch\` 里是实验残留）：

```
2.57 MB  vits\onnx\hk416\hk416.dp.onnx
24.47 MB vits\onnx\hk416\hk416.encp.onnx
88.36 MB vits\onnx\hk416\hk416.mel2wav.onnx
2.42 MB  vits\onnx\hk416_mobile\hk416.dp.onnx
24.47 MB vits\onnx\hk416_mobile\hk416.encp.onnx
88.36 MB vits\onnx\hk416_mobile\hk416.mel2wav.onnx
88.36 MB vits\onnx\v2\hk416.mel2wav.onnx
26.94 MB vits\onnx\v2\hk416.text2dur.onnx
```

**逐个查 initializer dtype，float16 个数全部为 0**（见 §1）。
`VitsEngine.ets` 里的 `M2W_PRECISION = 'preferred_fp16'` 是 **MindSpore Lite 运行时**的
`precisionMode` 开关，**不是文件属性**，ONNX 文件本身没有 fp16 版本。
这条很重要：如果 Kotlin 侧按「mel2wav 是 fp16」去准备 `float16` 输入，
第一次 `run()` 就会报 `Unexpected input data type. Actual: (tensor(float16)) , expected: (tensor(float))`。

**(c) `hk416\` 与 `hk416_mobile\` 的 mel2wav 是同一个文件。**
`92651844 B` + `SHA256 85CC2DF60B821C2A...` 完全相同。别打包两次。

## 1. 五个模型的总览（全部 fp32）

| 组 | 角色 | 路径 | 字节 | 人类可读 | opset | ir_version | 图节点 | fp16？ |
|---|---|---|---|---|---|---|---|---|
| **A** | text2dur | `vits\onnx\v2\hk416.text2dur.onnx` | 28,245,258 | 26.94 MB | 17 | 8 | 3975 | 否 |
| **A** | mel2wav | `vits\onnx\v2\hk416.mel2wav.onnx` | 92,655,273 | 88.36 MB | 17 | 8 | 1031 | 否 |
| B | encp | `vits\onnx\hk416\hk416.encp.onnx` | 25,660,656 | 24.47 MB | 17 | 8 | 2580 | 否 |
| B | dp | `vits\onnx\hk416\hk416.dp.onnx` | 2,694,170 | 2.57 MB | 17 | 8 | 2437 | 否 |
| B | mel2wav | `vits\onnx\hk416\hk416.mel2wav.onnx` | 92,651,844 | 88.36 MB | 17 | 8 | 1028 | 否 |

- 全部 `producer_name = pytorch`，`producer_version = 2.15.0`，`opset_import = {ai.onnx: 17}`。
- **全部是 fp32**：按 initializer 的 dtype 统计，`float16` 个数都是 **0**，
  分别是 `{float32: 228}` / `{float32: 246}` / `{float32: 112}` / `{float32: 116}`。
  换句话说 **`preferred_fp16` 那种「加载时开半精度」在 ONNX 里不存在**，见 `SPEC.md` §9 坑 1。
- 没有任何自定义 domain（`domain` 非空且不等于 `ai.onnx` 的节点数 = 0），
  全部是标准 ONNX 算子，不需要 contrib 算子包。

### 1.1 `hk416_mobile\` 是 `hk416\` 的变体（别混进来）

- `hk416_mobile\hk416.mel2wav.onnx` 与 `hk416\hk416.mel2wav.onnx` **SHA256 完全相同**。
- `hk416_mobile\` 的 `encp`/`dp` 与 `hk416\` 的**字节略不同**：
  encp 25,660,638 vs 25,660,656；dp 2,542,475 vs 2,694,170
  （`hk416_mobile\dp` 节点数 1002，`hk416\dp` 2437），但 **IO 规格完全一致**。
- 这两个目录只作历史对照。**最终打包的只有 A 组两个文件。**
- 注意 `hk416_mobile\` 里还散落着 20 多个对比用 `wav` / `bin` / `durations.json`，
  不要误打进 Android assets。

## 2. A 组 1/2：`v2\hk416.text2dur.onnx`（文本编码 + 时长一体）

| 方向 | 张量名 | 形状（ORT 原样） | dtype | 动态 |
|---|---|---|---|---|
| in | `x` | `[1, T_text]` | int64 | T_text 动态 |
| in | `x_lengths` | `[1]` | int64 | 静态 |
| in | `sid` | `[1]` | int64 | 静态 |
| out | `m_p` | `[Splitm_p_dim_0, 192, T_text]` | float32 | 动态 |
| out | `logs_p` | `[Splitm_p_dim_0, 192, T_text]` | float32 | 动态 |
| out | `x_mask` | `[1, 1, T_text]` | float32 | 动态 |
| out | `logw` | `[Mullogw_dim_0, 1, T_text]` | float32 | 动态 |

要点：

- 动态维在 ORT 里**有符号名**（`T_text` / `Splitm_p_dim_0` / `Mullogw_dim_0`），不是 `None`。
  但这些名字只是标签，**没有任何可推导的约束**，Kotlin 侧必须自己算每维长度。
- 实测 `Splitm_p_dim_0` 与 `Mullogw_dim_0` 运行时都等于 **1**（batch）。
- `x_lengths` **真的参与计算，必须等于 T**。实测把 `x_lengths` 改成 1 或 T/2，
  `logw` 相对正确值最大偏差 **3.4893 / 1.8963**。填错不会报错，只会静默出错的时长。
- **`m_p` / `logs_p` / `x_mask` 与 `sid` 无关**（sid=1/2 时与 sid=0 逐位相同），
  **只有 `logw` 随 `sid` 变**。所以换说话人只影响语速/韵律，不影响文本编码。
- 输入里**没有** `length_scale` / `noise_scale` / `add_blank`（见 §6）。

## 3. A 组 2/2：`v2\hk416.mel2wav.onnx`（声码器）

| 方向 | 张量名 | 形状（ORT 原样） | dtype | 动态 |
|---|---|---|---|---|
| in | `z_p` | `[1, 192, T_mel]` | float32 | T_mel 动态 |
| in | `y_mask` | `[1, 1, T_mel]` | float32 | T_mel 动态 |
| in | `sid` | `[1]` | int64 | 静态 |
| out | `audio` | `[1, 1, T_audio]` | float32 | T_audio 动态 |

要点：

- `T_audio = T_mel * 256`，**精确整数关系**，实测 212 帧 → 54272 样本（54272 / 212 = 256.0），
  8 条参考句全部满足。这就是 `hop_length = 256`。
- **`y_mask` 必须全 1**。实测传全 0 时 `audio` 最大偏差 **0.8256**（相当于废掉输出）。
- `audio` 是 **3 维** `[1,1,N]`，不是 1 维。Kotlin 侧写 WAV 前要 `reshape`/按 `N` 遍历。
- 输出是 **float32 且已经归一化在约 ±0.87 内**（实测峰值 0.8056~0.8662），
  转 16-bit 时直接 `x * 32767` 即可，不要额外放大。

## 4. B 组 1/3：`hk416\hk416.encp.onnx`（文本编码，输出 `g`）

| 方向 | 张量名 | 形状（ORT 原样） | dtype | 动态 |
|---|---|---|---|---|
| in | `x` | `[1, T_text]` | int64 | 动态 |
| in | `x_lengths` | `[1]` | int64 | 静态 |
| in | `sid` | `[1]` | int64 | 静态 |
| out | `xh` | `[Mulxh_dim_0, 192, T_text]` | float32 | 动态 |
| out | `m_p` | `[Splitm_p_dim_0, 192, T_text]` | float32 | 动态 |
| out | `logs_p` | `[Splitm_p_dim_0, 192, T_text]` | float32 | 动态 |
| out | `x_mask` | `[1, 1, T_text]` | float32 | 动态 |
| out | `g` | `[1, 256, 1]` | float32 | **静态** |

要点：

- 比 text2dur 多输出 `xh`（时长子网的输入）和 `g`（**说话人嵌入**，`[1,256,1]` 静态）。
- `g` 是 **`Gather(net.emb_g.weight[3,256], sid)`** 的结果，再喂给 `dp` 和 B 链的 `mel2wav`。
  实测 `net.emb_g.weight` 形状 `(3, 256)`，三行互不相同（row0 vs row1 最大差 4.81）。
- 图里含 `Pow`（`docs/VITS_RUNTIME_DESIGN.md` §5 提到 MSLite 需要 `Pow→Mul` 改写）；
  **ONNX Runtime 不需要改写**。

## 5. B 组 2/3：`hk416\hk416.dp.onnx`（时长预测）

| 方向 | 张量名 | 形状（ORT 原样） | dtype | 动态 |
|---|---|---|---|---|
| in | `xh` | `[1, 192, T_text]` | float32 | 动态 |
| in | `x_mask` | `[1, 1, T_text]` | float32 | 动态 |
| in | `g` | `[1, 256, 1]` | float32 | 静态 |
| out | `logw` | `[Mullogw_dim_0, 1, T_text]` | float32 | 动态 |

- **注意是 `g` 不是 `sid`**：`dp` 不认识 `sid`，必须先 `encp` 拿到 `g`。
- 这个模型的算子是全场最脏的：`NonZero` / `ScatterND` / `GatherND` / `CumSum` /
  `GatherElements` / `Range` / `Expand` 都在。ORT 能跑（实测通过），
  但这是**唯一一个**在精简运行时上有风险的模型 —— 又一个不选 B 链的理由。

## 6. B 组 3/3：`hk416\hk416.mel2wav.onnx`（签法与 A 组不同！）

`hk416\hk416.mel2wav.onnx` 与 A 链那个**只差第三个输入**：

| 方向 | 张量名 | 形状 | dtype |
|---|---|---|---|
| in | `z_p` | `[1, 192, T_mel]` | float32 |
| in | `y_mask` | `[1, 1, T_mel]` | float32 |
| in | **`g`** | `[1, 256, 1]` | float32（静态，来自 `encp`） |
| out | `audio` | `[1, 1, T_audio]` | float32 |

A 链是 `sid`（模型内部自己 `Gather` 成 `g`），B 链是外部喂 `g`。**不能混用。**

## 7. 「参数」到底在哪：模型输入里一个都没有

任务书问「输入里有没有 `sid` / `length_scale` / `noise_scale` / `add_blank`」。实测结论：

| 参数 | 在 ONNX 输入里？ | 真实归属 |
|---|---|---|
| `sid` | **有**（text2dur / mel2wav(A) / encp）+ `g` 替代形式（dp / mel2wav(B)） | 模型输入 |
| `length_scale` | **没有** | 宿主机算法：`w_ceil = ceil(exp(logw) * x_mask * length_scale)` |
| `noise_scale` | **没有** | 宿主机算法：`z_p = m + randn * exp(logs_p) * noise_scale` |
| `add_blank` | **没有** | 纯前端：ids 里插 0，`T = 2N + 1` |

也就是说 `repos/vits` 里那些「推理参数」在 ONNX 导出时全被固化成图了，
**只有时长缩放和噪声要在 Kotlin 里自己实现**。这反而是好事：行为完全可控、可复现。

## 8. 验证：与导出方留下的参考张量逐位比对

`<assets-dir>\vits\onnx\` 里自带两组参考张量，是**独立于我们代码**的 ground truth：

- `hk416\test_io.npz`（540,136 B）：B 链的输入与全部中间/输出
- `v2\v2_io.npz`（487,186 B）：A 链的输入与全部中间/输出

跑 `probe\validate_ref.py`，结果：

```
[2-stage] text2dur -> mel2wav   (v2/)
    m_p        max_abs_err=0.000e+00  ref_range=[-1.9717,3.1090]
    logs_p     max_abs_err=0.000e+00  ref_range=[-1.1004,-0.0600]
    x_mask     max_abs_err=0.000e+00  ref_range=[1.0000,1.0000]
    logw       max_abs_err=0.000e+00  ref_range=[-0.6701,3.4893]
    audio      max_abs_err=0.000e+00  ref_range=[-0.8056,0.7677]

[3-stage] encp -> dp -> mel2wav   (hk416/)
    xh         max_abs_err=0.000e+00  ref_range=[-2.3694,0.4599]
    m_p        max_abs_err=0.000e+00
    logs_p     max_abs_err=0.000e+00
    x_mask     max_abs_err=0.000e+00
    g          max_abs_err=0.000e+00  ref_range=[-2.5019,2.8656]
    logw       max_abs_err=0.000e+00
    audio      max_abs_err=0.000e+00  ref_range=[-0.7092,0.7326]
```

**7 个张量全部 `0.000e+00`**，即逐位相同。这同时证明了：
输入名、输出名、dtype（int64/float32）、维度顺序（`[1,192,T]` 是 channel-major）、
batch 维必须存在 —— 全部正确。Kotlin 侧照 §2/§3 写就不会错。

另外两条等价性证据：

- A 链与 B 链在同一 `ids`、`noise_scale=0` 下 `z_p` 完全相同，PCM `max_abs_diff = 0.0`。
- `v2_io.npz` 与 `test_io.npz` 的 `m_p`/`logs_p`/`x_mask`/`logw` 互相 `max_abs_diff = 0.0`。

## 9. 算子清单（给 Android ORT 选包用）

五个模型（A 组两个 + B 组三个）并集共 **48 个 op_type**；
**A 组只用 38 个**，B 组用 46 个，**B 组比 A 组多出这 10 个**：

```
And  CumSum  Expand  GatherElements  GatherND  LessOrEqual  NonZero  Not  Pow  ScatterND
```

这 10 个里除了 `Pow`，其余全是「动态控制流味道很重」的算子 —— 正是 B 组不该选的
技术原因（`NonZero` / `ScatterND` / `GatherND` / `CumSum` 就是 `VITS_RUNTIME_DESIGN.md`
§5 记的那批）。A 组完全不含它们。

五模型并集（48 个，供选包对照）：

```
Add And Cast Clip Concat Constant ConstantOfShape Conv ConvTranspose CumSum Div
Equal Erf Exp Expand Gather GatherElements GatherND GreaterOrEqual
LayerNormalization LeakyRelu Less LessOrEqual MatMul Mul Neg NonZero Not Pad Pow
Range ReduceSum Relu Reshape ScatterND Shape Sigmoid Slice Softmax Softplus Split
Sqrt Sub Tanh Transpose Trilu Unsqueeze Where
```

逐个模型的 op 数：

| 模型 | 节点数 | 不同 op 数 | 需要注意的算子 |
|---|---|---|---|
| `v2\text2dur` | 3975 | 34 | `Erf` `Trilu` `LayerNormalization` `ReduceSum` `GreaterOrEqual` `Softplus` `Softmax` |
| `v2\mel2wav` | 1031 | 19 | `ConvTranspose` `LeakyRelu`（纯卷积声码器，最干净） |
| `hk416\encp` | 2580 | 26 | `Pow` `LayerNormalization` `Softmax` |
| `hk416\dp` | 2437 | 39 | **`NonZero` `ScatterND` `GatherND` `CumSum` `GatherElements`** |
| `hk416\mel2wav` | 1028 | 17 | 同 `v2\mel2wav`，无风险 |

对 Android 的直接含义：

- **必须用完整版 `onnxruntime-android` AAR**，不能用 `onnxruntime-mobile`（精简算子集）。
  `Trilu`（opset 14 新增）、`LayerNormalization`、`Softplus`、`NonZero` 都不在精简包里。
- opset 17 + IR version 8 是常规配置，ORT 1.12 以后就支持 opset 17。
  选 AAR 时按「不低于 1.16」起，不要用很老的版本。
- 全部是标准 domain，**不需要 `opset_import` 补 contrib**。

## 10. 卡 → ONNX 的映射规则（**Android 代码里要这么写，不要硬编码路径**）

卡内是 `.ms`，Android 要 `.onnx`，两者文件名和目录布局都不一样：

| 卡内（`vits/` 下） | 卡 `meta.json` 字段 | Android 应解析成 |
|---|---|---|
| `text2dur.ms` | `model_text2dur` | `assets/onnx/<cardId>/text2dur.onnx` |
| `mel2wav.ms` | `model_mel2wav` | `assets/onnx/<cardId>/mel2wav.onnx` |
| `tts/accent_dict.json` | `accent_dict` | 卡内资源，直接读 |
| `tts/kana_phoneme.json` | `kana_table` | 卡内资源，直接读 |

**判定管线走 A 组还是 B 组，靠字段存在性，不靠文件名**：

```
读取卡内 vits/meta.json（或 fallback 到全局 models/<id>/meta.json）
  |
  +-- 若存在 model_encp 且存在 model_dp         -> B 组三段式 (encp -> dp -> mel2wav)
  +-- 否则若存在 model_text2dur 且存在 model_mel2wav -> A 组两段式 (text2dur -> mel2wav)
  +-- 都没有                                     -> 报错，不要猜
```

**当前 HK416 卡落在 A 组**，因为它的 `vits/meta.json` 字段是：

```
"model_text2dur": "text2dur.ms"
"model_mel2wav":  "mel2wav.ms"
"duration_mode":  "builtin"
```

**没有** `model_encp` / `model_dp`。所以「HK416 就该用 `vits\onnx\hk416\`」
这个直觉是错的 —— 那一组是三段式，卡协议里根本没有对应的声明位。

实现建议（避免字符串拼路径）：

1. 打包阶段把 `vits\onnx\v2\hk416.text2dur.onnx` 复制/改名成
   `assets\onnx\hk416\text2dur.onnx`，`hk416.mel2wav.onnx` 改成
   `assets\onnx\hk416\mel2wav.onnx`。**按「角色名」落盘，不保留 `hk416.` 前缀**。
2. 运行时：从 `meta.json` 取 `model_text2dur`，把扩展名 `.ms` 换成 `.onnx`，
   丢给 `AssetManager.open("onnx/<cardId>/" + base)`。
3. `sample_rate` / `hop_length` / `add_blank` / `symbols` / `n_speakers` /
   `g2p_type` / `accent_dict` / `kana_table` **全部从 `meta.json` 读**，
   一个都不许硬编码（`VITS_RUNTIME_DESIGN.md` §4 列的 9 个特化点就是这件事）。

代价说明：A 组没有任何质量损失（§8 实测逐位相同），所以「B 组质量更好」不成立，
不需要为质量保留 B 组。

## 11. 一句话给 A2 之后写 Kotlin 的人

> **A 组**：`vits\onnx\v2\hk416.text2dur.onnx` + `vits\onnx\v2\hk416.mel2wav.onnx`；
> 输入 `x[1,T] int64` / `x_lengths[1]=T` / `sid[1]=0`，取 `m_p[1,192,T]` / `logs_p` / `x_mask` / `logw`；
> 宿主机算 `w_ceil = max(ceil(exp(logw)*x_mask*1.0),1)` 和对齐展开得到 `z_p[1,192,Y]` + `y_mask[1,1,Y]`；
> 再喂 `z_p` / `y_mask` / `sid` 得 `audio[1,1,Y*256]`（22050 Hz 单声道 float32）。
> 全部 fp32，**没有 fp16 的 ONNX**，别按 fp16 准备输入。
> 具体实现与 Android 侧细节见 `docs\tts\SPEC.md`。
