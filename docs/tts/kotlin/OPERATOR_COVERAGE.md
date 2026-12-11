# 算子覆盖：可执行的判定方法与结论

> 对应 `docs\tts\SPEC.md` §11 的硬阻塞项 #4：
> 「A 组 38 个算子没在 Android 的 AAR 上验证过」。
>
> 本文把「需验证」拆成**三步可执行判定**，并给出当前已完成的静态证据、
> 失败时的症状分类，以及四种兜底方案的取舍。
>
> 所有命令都可以在 `E:\liveTTS-Android` 目录下直接跑，不需要 Gradle，不需要改工程。

---

## 0. 结论先说

| 问题 | 答案 | 证据强度 |
|---|---|---|
| Android AAR 是否比桌面版少算子 | **不会**（同一份源码、完整版包，POM 明确写 "all types and operators"） | 文档级 + 二进制字符串级 |
| A 组 38 个算子在 AAR 里是否存在 | **38/38 全部能在 4 个 ABI 的 `libonnxruntime.so` 里找到**（arm64-v8a / armeabi-v7a / x86 / x86_64） | 实测（字符串扫描） |
| 是否 100% 证明可加载可跑 | **没有**。字符串存在不等于 kernel 注册成功 | 待模拟器实测 |
| 最终判定手段 | 在模拟器上 `TtsSelfTest.runOnnxOnly()`：**创建 `OrtSession` 就是算子覆盖门禁**，缺失 kernel 会在这一步抛异常 | 已在代码里落地 |
| 若真的缺算子 | 换 ORT 版本 / 降 opset / 换 sherpa-onnx 都不能"顺手解决"，见 §5 | 分析 |

**当前判断：风险低，但必须在真机/模拟器上过 `OrtSession` 创建这一关。**
证据链是：包类型对（完整版 AAR，不是 mobile）+ 38/38 算子名字都在二进制里
+ 桌面 ORT 1.32.0 已逐位跑通。缺的是"Android ABI 上的 kernel 注册表"这一条直接证据，
只有设备能给。

---

## 1. 判定方法（按成本从低到高，三步）

### 1.1 第一步：静态扫描（PC 上 1 分钟，先排除"包选错"）

这一步能立刻区分「完整版 AAR」和「精简版 mobile 包」，但不能证明 kernel 注册。
脚本 `probe\make_op_table.py` 会：

1. 从 `probe\inspect_onnx.json` 取 A 组两个模型的 op_type 并集（38 个）；
2. 打开 `onnxruntime-android-<ver>.aar`，对 4 个 ABI 的 `jni/<abi>/libonnxruntime.so`
   做原始字节计数；
3. 输出 §3 那张表。

```powershell
# 1) 下载 AAR（只需一次，59.3 MB）
$url = 'https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/1.32.0/onnxruntime-android-1.32.0.aar'
$aar = 'E:\liveTTS-Android\probe\out\ort\onnxruntime-android-1.32.0.aar'
Invoke-WebRequest -Uri $url -OutFile $aar

# 2) 生成 38 算子 x 4 ABI 的命中表
python probe\make_op_table.py
```

判读规则：

- **任一算子在任一 ABI 命中数为 0** -> 该包不是完整算子集，停止，换完整版 AAR；
- **38 个全部命中** -> 进入第二步；
- 命中数只说明字符串在二进制里（schema 名、kernel 注册名、错误信息都会贡献计数），
  **不能单独作为"能跑"的证明**。

### 1.2 第二步：设备上创建 session（**决定性证据**）

ORT 在 `OrtSession` 初始化阶段解析图、做算子分区、绑定 kernel。
**任何算子找不到实现，都会在 `InferenceSession` 构造时抛 `OrtException`，不会拖到 `run()`。**

落地代码：`OnnxTts.open()` -> `createSession()`。
`TtsSelfTest.runOnnxOnly()` 的第一步就是 `onnx.open()`，把这一步变成可观察的结论：

```kotlin
// 在 MainActivity 或任意后台线程里：
Thread {
    val ok = TtsSelfTest.runAllAndLog(applicationContext)
    Log.i("LivettsShell", "TTS selftest result=$ok")
}.start()
```

预期 log（TAG = `LivettsTts`）：

```
I/LivettsTts: ONNX Runtime 1.32.0
I/LivettsTts: text2dur input x INT64 shape=[1, -1] dims=[1, T_text]
I/LivettsTts: session hk416.text2dur.onnx (26 MB) in NNN ms
I/LivettsTts: session hk416.mel2wav.onnx (88 MB) in NNN ms
I/LivettsTts: selftest OK   onnx.open (operator coverage gate)  both sessions created in NNN ms; ...
```

若缺算子，日志会是（示例形态，具体文字随 ORT 版本略有差异）：

```
E/LivettsTts: selftest FAIL onnx.open (operator coverage gate)
    TtsSynthesisException: OrtSession creation failed for hk416.text2dur.onnx (28245258 B).
    A missing kernel shows up here as 'No Op registered for ...' /
    'Could not find an implementation for ...'. Raw error: ...
```

### 1.3 第三步：数值校验（证明"能跑"且"跑对"）

`OnnxTts` 创建成功后，`TtsSelfTest.runOnnxOnly()` 继续做：

| 检查 | 期望值（PC ORT 1.32.0, noise_scale=0） |
|---|---|
| `T` | 67 |
| `logw` 均值 | 0.608372 ± 0.002 |
| `sum(w_ceil)` = `Y` | 212 |
| `audio` 样本数 | 54272 = 212 × 256 |
| `z_p[0]` | 0.047230 ± 0.0001 |
| peak / RMS | 0.760415 ± 0.02 / 0.156838 ± 0.003 |

这些值来自 `probe\run_tts.py` 在本机对同一份 `v2_io.npz` 输入的实跑。
其中 `Y`、样本数是整数关系，跨架构也应当精确成立；
`logw` 与 peak/RMS 允许小误差（ARM 与 x86 的 kernel 归约顺序不同）。

**三步都过 = 算子覆盖 + 数值布局 + 输出形状全部确认。**

---

## 2. 为什么说"Android 版不比桌面版少算子"

### 2.1 包本身是完整版

Maven Central 上 `com.microsoft.onnxruntime:onnxruntime-android:1.32.0` 的 POM 原文：

> ONNX Runtime is a performance-focused inference engine ...
> This package contains the Android (aar) build of ONNX Runtime.
> **It includes support for all types and operators, for ONNX format models.
> All standard ONNX models can be executed with this package.**

来源：<https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/1.32.0/onnxruntime-android-1.32.0.pom>

这与历史上存在的 `onnxruntime-mobile` 是两个包：

- `onnxruntime-mobile` 最新版本停在 **1.18.0**
  （<https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-mobile/maven-metadata.xml>），
  是精简算子集（旧文档的算子白名单见
  <https://onnxruntime.ai/docs/reference/operators/MobileOps.html>）；
- ORT 官方已移除 mobile 包：官方 PR #20941 写明
  "From ORT v1.13 onwards the 'full' ONNX Runtime package is used. It supports both ONNX and
  ORT format models, and all operators and types. From ORT v1.19 onwards, the ONNX Runtime
  Mobile packages are no longer published."
  （<https://github.com/microsoft/onnxruntime/pull/20941>）

**所以 `onnxruntime-android` 不是精简包。** `SPEC.md` §9 坑 7 的结论仍然成立：
必须用完整版 AAR，不能用 mobile。

### 2.2 但不能把"官方说全算子"当成"Android 上 38 个都注册了"

严格说，POM 描述是包级别承诺，平台差异理论上仍可能存在
（例如某 kernel 只在 x86 上实现、或 Android 构建裁掉了某个 EP 专用实现）。
我们真正需要的是 Android ABI 上 **CPUExecutionProvider 的 kernel 注册表**包含这 38 个，
唯一可靠的检查方式是 §1.2 的 session 创建。

### 2.3 这些算子不是 contrib，也不需要额外算子库

`ONNX_IO.md` §1 已实测：五个模型全部 `domain = ai.onnx`，无自定义 domain。
A 组里唯一"新"的算子是 `Trilu`（opset 14 引入）和 `LayerNormalization`（opset 17 引入），
都属于标准 opset 17 集合，完整版 AAR 必须支持。

---

## 3. 静态扫描结果（38/38）

数据来源：`onnxruntime-android-1.32.0.aar`（SHA256
`8E8DBB412ED4939675A157702F0C1E3621B436A645AF7F7244536AC20BFAD628`，59,335,382 B）
的 `jni/<abi>/libonnxruntime.so`，统计 ASCII 字节串出现次数。

A 组 op 并集 = `text2dur` 的 34 个 ∪ `mel2wav` 的 19 个 = **38 个**
（交集 15 个；B 组额外 10 个不在本文范围）。

| op | arm64-v8a hits | x86_64 hits |
|---|---|---|
| `Add` | 420 | 464 |
| `Cast` | 614 | 665 |
| `Clip` | 82 | 123 |
| `Concat` | 143 | 145 |
| `Constant` | 256 | 291 |
| `ConstantOfShape` | 26 | 26 |
| `Conv` | 507 | 587 |
| `ConvTranspose` | 49 | 47 |
| `Div` | 100 | 134 |
| `Equal` | 71 | 94 |
| `Erf` | 14 | 16 |
| `Exp` | 684 | 760 |
| `Gather` | 278 | 305 |
| `GreaterOrEqual` | 12 | 12 |
| `LayerNormalization` | 41 | 41 |
| `LeakyRelu` | 48 | 42 |
| `Less` | 111 | 159 |
| `MatMul` | 476 | 507 |
| `Mul` | 895 | 990 |
| `Neg` | 165 | 189 |
| `Pad` | 154 | 177 |
| `Range` | 140 | 140 |
| `ReduceSum` | 38 | 36 |
| `Relu` | 123 | 155 |
| `Reshape` | 137 | 138 |
| `Shape` | 847 | 855 |
| `Sigmoid` | 92 | 108 |
| `Slice` | 122 | 124 |
| `Softmax` | 85 | 88 |
| `Softplus` | 40 | 49 |
| `Split` | 131 | 133 |
| `Sqrt` | 75 | 88 |
| `Sub` | 347 | 381 |
| `Tanh` | 80 | 110 |
| `Transpose` | 588 | 584 |
| `Trilu` | 19 | 19 |
| `Unsqueeze` | 108 | 108 |
| `Where` | 70 | 70 |

`armeabi-v7a` 与 `x86` 两个 ABI 也逐项扫描过，最小命中数为 11（`Erf`/`GreaterOrEqual` 等），
无 0 命中项。

**读法**：`Erf` 在 arm64 只有 14 次命中、`GreaterOrEqual` 12 次，说明这些名字在二进制里
出现频率低，但确实存在。**命中数不证明注册**，只用于发现"整个算子名都不存在"这种包选错的情况。

---

## 4. 失败时的症状：创建期异常 vs 推理期异常

这决定能否在 App 启动时就提示用户。结论：**可以，而且应该在启动时提示**。

### 4.1 创建期（算子缺失）—— 我们需要的

- 时机：`OrtEnvironment.createSession(...)`，也就是 `OnnxTts.createSession()`；
- Java 异常：`ai.onnxruntime.OrtException`；
- 错误码：`OrtException.OrtErrorCode.ORT_NOT_IMPLEMENTED`（枚举值已用 javap 核对）；
- 典型消息（字符串已确认在 `libonnxruntime.so` 里）：
  - `No Op registered for ...`
  - `Could not find an implementation for ...`
  - `... is not a registered function/op`
- 我们的包装：`TtsSynthesisException`，消息里保留原始 ORT 文本，
  `OnnxTts.open()` 会先关掉半建好的 session 再抛出。

**产品行为**：`TtsEngine.warmUp()` 放到后台线程，失败后把 `message` 显示在设置页/启动自检条，
不要等用户点"说话"才发现。`TtsSelfTest.runOnnxOnly()` 就是给这个用的。

### 4.2 推理期（形状/dtype/数值）—— 不是算子覆盖

`OrtSession.run()` 抛的是另一类错误：

- `Non-zero status code returned while running <Op> node. Name:'...' Status Message: ...`
  -> 形状、dtype、越界索引等；
- `Unexpected input data type. Actual: (tensor(int32)) , expected: (tensor(int64))`
  -> dtype 严格匹配问题（`SPEC.md` §9 坑 4）；
- `Invalid rank for input: z_p Got: 2 Expected: 3` -> 少了 batch 维。

这些错误**不会**因为换 ORT 版本消失，改代码即可。

### 4.3 一个容易误判的点

ORT 的图优化会删除无用节点（PC 日志里能看到 `CleanUnusedInitializersAndNodeArgs` 在删
`enc_p/encoder/...` 的常量）。理论上，如果某个不被使用的节点用了缺失算子，它可能被优化掉而不报错。
A 组两个模型的所有输出都在参考张量验证中被逐一比对过，没有发现"死分支"；
但真缺算子时请**以 session 创建时的原始错误为准**，不要用优化日志去猜。

---

## 5. 兜底方案：四种，各一句话取舍

按"如果真缺算子"的可行性排序。注意：**A 组 38 个都是标准 opset 17 算子，
AAR 又是完整版，"真缺"的概率低**；下面的顺序是为了万一。

### 5.1 换 ORT 版本（成本最低，但只对"版本回归"有效）

- 1.32.0 是当前 Maven Central 最新（`latest=1.32.0`, `release=1.32.0`,
  `lastUpdated=20261113101826`），也是 PC probe 实测通过的版本；
- 若 Android 上 1.32.0 出问题，可试 1.31.1 / 1.30.0 / 1.23.2（改一行依赖）；
- **取舍**：1 行改动 + 重跑 §1.3 的数值基线。不能解决"该版本本来就没这个 kernel"的问题；
  另外实测只有 1.32.0 的 `.so` `p_align=16384`（16 KB），退版本前要确认目标版本同样对齐，
  否则 Android 15+ 的 16 KB page 设备可能加载失败。

### 5.2 降 opset（**不成立**，别浪费时间）

直觉是"17 太新，降到 12 兼容性更好"，但这批模型降不了：

- `LayerNormalization` 是 **opset 17 才有的算子**，opset < 17 时图里不存在等价单算子；
- `Trilu` 需要 opset 14+；
- `onnxconverter-common` 的 `version_converter` 只能改写**已有算子的属性/输入形式**，
  不能把 `LayerNormalization` 分解成 `ReduceMean/Sub/Pow/ReduceSum/Sqrt/Div/Mul/Add`；
- 所以"降 opset"实际要做的是**离线图改写 + 重新导出 + 重新做逐位验证**，
  这就不是兜底，而是新功能，得不偿失。

### 5.3 换 sherpa-onnx（解决的是另一个问题）

- sherpa-onnx 自带 ONNX Runtime 与 VITS/VITS2 前端，能省掉我们这层 Kotlin glue；
- **它不会凭空多出 kernel**：它的 ORT 构建若也是完整版，覆盖集合同源；
- **取舍**：引入一套 C++/JNI 依赖与它自己的文本前端（词典、normalize 规则与
  `G2P.ets` 不同），要重新验证 HK416 的韵律与 198 条 accent 词典行为；
  只有在我们同时需要它的流式/端点检测时才值得。

### 5.4 自定义 ORT 构建（只在两种情况值得）

- 需要 `--no_telemetry`（见 `GRADLE_SNIPPET.md` §4 的隐私问题）；
- 需要 `--include_ops_by_config` 砍体积（单个 ABI 的 `libonnxruntime.so`：arm64 36.3 MB /
  x86_64 45.0 MB），但**会主动减少算子**，
  与"覆盖"目标相反，必须用 A 组 38 个算子做 include 白名单并重新验证；
- **取舍**：CI/构建成本高，不改变完整版的覆盖结论。没有隐私/体积硬需求就不做。

### 5.5 真正缺算子时的正解（补一条）

如果 §1.2 真的失败，且错误明确指向某个算子：

1. 先用 `OrtSession` 的完整错误确认是"没有 kernel"还是"kernel 不支持该 dtype/属性"；
2. 若是前者：找该算子引入的 opset，用 ONNX 图改写把它替换成基础算子组合（GPU/CPU 都通用），
   或回到 PyTorch 用更低 opset 重新导出；
3. 无论哪条，都要用 `probe\validate_ref.py` 重新对 `v2_io.npz` 做**逐位**验证；
   改写后 `max_abs_err` 不再保证 0，验收线要重新定。

---

## 6. 与代码的对应关系

| 判定步骤 | 代码位置 | 产物 |
|---|---|---|
| 静态扫描 | `probe\make_op_table.py` | §3 表 |
| 创建期门禁 | `OnnxTts.createSession()` / `OnnxTts.open()` | `TtsSynthesisException` + 原始 ORT 文本 |
| 设备自检 | `TtsSelfTest.runOnnxOnly()` | logcat 中逐项 OK/FAIL |
| 数值基线 | `probe\run_tts.py` + `probe\v2_io.npz` | §1.3 表 |
| 集成顺序 | `docs\tts\kotlin\INTEGRATION.md` | 先自检、后出声 |

**一句话**：静态扫描已经排除"包选错"；`OrtSession` 创建是唯一的硬门禁；
在模拟器上跑一次 `TtsSelfTest.runOnnxOnly()` 就能把 `SPEC.md` §11 #4 从"硬阻塞"降级为"已验证"。
