# TTS 集成步骤（A4 完成后执行）

> A2 本轮**没有跑 Gradle、没有改 `app/`**。本文是给 lead / 下一棒的合并顺序，
> 按「先合并 -> 先构建 -> 先自检 -> 再出声」排列，每一步都有可判读的预期输出。
>
> 依赖与 Manifest 的具体片段在 `docs\tts\kotlin\GRADLE_SNIPPET.md`；
> 算子覆盖的判定与兜底在 `docs\tts\kotlin\OPERATOR_COVERAGE.md`。
> 数值来源与证据在 `docs\tts\ONNX_IO.md`、`docs\tts\SPEC.md`。

---

## 0. 前提与所有权

- **等 A4 的提醒功能完成并合入**。A4 会反复 `assembleDebug`；两个 Gradle daemon 同时跑会互相拖慢，
  这不是 A2 本轮该碰的。
- 合并窗口内，`app/build.gradle.kts` 和 `AndroidManifest.xml` 可能被 A4 改过。
  A2 给的是**片段**，不是补丁，合并时按当前文件内容手工落位。
- 模拟器：`emulator-5554`，Android 13 / API 33 / `x86_64`（实测 `adb shell getprop ro.product.cpu.abi`
  = `x86_64`），与 AAR 的 x86_64 `.so` 对应。

### 0.1 staging 文件清单（6 个）

```
docs\tts\kotlin\com\livetts\android\tts\TtsConfig.kt      262 行
docs\tts\kotlin\com\livetts\android\tts\G2P.kt            368 行
docs\tts\kotlin\com\livetts\android\tts\OnnxTts.kt         777 行
docs\tts\kotlin\com\livetts\android\tts\TtsEngine.kt       386 行
docs\tts\kotlin\com\livetts\android\tts\AudioOut.kt        265 行
docs\tts\kotlin\com\livetts\android\tts\TtsSelfTest.kt     313 行
```

包名必须是 `com.livetts.android.tts`。文件必须落在：

```
app\src\main\java\com\livetts\android\tts\
```

否则 `package com.livetts.android.tts` 与目录不一致，Kotlin 编译直接失败。

---

## 1. 合并（4 步）

### 1.1 复制源码

```powershell
$dst = 'app\src\main\java\com\livetts\android\tts'
New-Item -ItemType Directory -Force $dst | Out-Null
Copy-Item 'docs\tts\kotlin\com\livetts\android\tts\*.kt' $dst
Get-ChildItem $dst | Select-Object Name, Length
```

### 1.2 加依赖

`app/build.gradle.kts` 的 `dependencies {}`：

```kotlin
implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
```

### 1.3 Manifest：删掉 AAR 合入的网络权限与遥测 Provider

按 `GRADLE_SNIPPET.md` §3.3 的 XML 片段加 `xmlns:tools`、两条 `uses-permission remove`、
一个 `provider remove`。**这是离线构建的硬性要求**，不做的话：

- `aapt dump permissions` 会出现 `android.permission.INTERNET`；
- ORT 的 `TelemetryInitializer` 会在进程启动时创建 HttpClient。

### 1.4 补 G2P 数据到 assets

按 `GRADLE_SNIPPET.md` §4.2 在 `stageExternalAssets` 里加 `meta.json` + 两个词典的 staging。
产物路径必须是：

```
assets/vits/meta.json
assets/vits/tts/accent_dict.json
assets/vits/tts/kana_phoneme.json
```

**当前工程没有这三个文件**（实测 `app\build\stagedAssets\` 只有 `web/` 和 `vits/onnx/`）。
不补的话，`TtsEngine.create()` 会抛 `TtsSetupException` 并指出缺哪个 asset；
`TtsSelfTest.runOnnxOnly()` 仍然能跑（它不需要词典），可以用它先确认 ONNX 链路。

---

## 2. 第一次构建

### 2.1 命令

```powershell
pwsh -File scripts\build-apk.ps1
```

不要加 `-NoExternalAssets`，否则 `vits/onnx` 也不会 staged。

### 2.2 预期

| 项 | 预期 | 依据 |
|---|---|---|
| 依赖下载 | 首次多下 59.3 MB（本机 Gradle cache 里目前**没有** `com.microsoft.onnxruntime`） | 实测缓存目录不存在 |
| APK 体积 | 约 231.7 MB（当前 150,230,736 B + ORT `.so` 81,509,592 B） | 实测 AAR 与已有 APK |
| 构建时间 | 比 A4 的构建多 1-3 分钟（下载 + 81.5 MB `.so` 打包） | 体积推算 |
| 安装 | emulator 上 `adb install -r` 会明显变慢 | 同上 |

### 2.3 最可能失败的三件事（按可能性排序）

1. **ORT 依赖解析失败**：本机 Gradle cache 没有该包，首次必须访问 Maven Central（59.3 MB）。
   代理/离线/镜像不可达时，报 `Could not resolve com.microsoft.onnxruntime:onnxruntime-android:1.32.0`。
   处理：确认 `settings.gradle.kts` 的 `dependencyResolutionManagement` 里有 `mavenCentral()`（已有），
   或预先用 `--refresh-dependencies` 拉一次。
2. **Manifest merger 冲突**：`tools:node="remove"` 写错（漏 `xmlns:tools`、`provider` 的
   `android:name` 拼错、A4 同时改了 `<application>`）。报错通常直接给 element 路径，按提示改。
   如果删 provider 的节点被 merger 认为属性不匹配，可以只保留
   `android:name` + `tools:node="remove"` 两个属性再试。
3. **源码落位/合并冲突**：6 个 `.kt` 复制到了错误的目录（包路径不一致），或 A4 对
   `build.gradle.kts` 的修改与 staging 片段位置冲突。
   **纯语法/API 错误概率低**：这 6 个文件已用工程同款 Kotlin 2.1.10 编译器、`android-36` 的
   `android.jar`、ORT 1.32.0 的 `classes.jar` 做过离线编译，`exit=0`（29 个 class 文件）。
   注意这只证明"能编译"，不证明 Gradle/D8/打包环节。

另外两个**不是构建失败**但一定会遇到的：

- assets 没 staging -> 构建成功，`TtsEngine.create()` 运行时失败（有明确异常）；
- APK 变大 -> 模拟器存储不足时 `install` 失败，先 `adb shell df` 看一眼。

---

## 3. 验证阶梯（从便宜到贵，跑一步看一步）

### 3.0 已经完成的离线验证（A2 本轮做的，不需要设备）

Kotlin 的 G2P 与宿主机数学（w_ceil / 对齐 / 噪声 / Gauss）已经从 Android 依赖中剥离出来，
在桌面 JVM 上跑过与 Python 参考实现的逐值对比：

```
G2P: 23/23 cases identical                (8 条 durations.json 句子 + 边界输入)
w_ceil: identical=True sum=212
zp0:    max_abs_diff=0.000e+00  n=40704
zp0667: max_abs_diff=0.000e+00  n=40704
gauss:  max_rel_diff=0.000e+00
RESULT PASS
```

复现脚本：

- 生成数据与期望值：`python probe\kotlin_crosscheck.py`
- Java 桥接：`probe\kotlin_check_harness\Harness.java`
  （反射填 G2P 私有词典，绕开 `AssetManager`；调用 `VitsAlign`）
- 对比：`python probe\kotlin_crosscheck.py --compare`

**这一步证明的是"移植后的算法/数值布局正确"，不证明 ORT 与 AudioTrack 在 Android 上可用。**
后者只能上模拟器。

### 3.1 第一步：只跑 ONNX（不出声、不需要词典）

目的：把「算子覆盖 + 张量布局 + x_lengths」一次性验证掉。
在 `MainActivity.onCreate` 里临时加（A4 合并后删掉，或用 debug 开关包住）：

```kotlin
Thread {
    val ok = TtsSelfTest.runOnnxOnly(applicationContext)
    ok.forEach { step -> android.util.Log.i("LivettsTts", "selftest $step") }
    android.util.Log.i("LivettsTts", "onnx-only result=$ok")
}.start()
```

看 log：

```powershell
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& $adb -s emulator-5554 logcat -c
# ... 启动 App ...
& $adb -s emulator-5554 logcat -s LivettsTts
```

预期（数值来自 PC ORT 1.32.0 + `v2_io.npz` 的 67-id 输入）：

| 检查 | 期望 |
|---|---|
| `ONNX Runtime` | `1.32.0` |
| 两个 session 创建 | 成功；任一 kernel 缺失会在这里抛 `OrtSession creation failed ...` |
| `text2dur feed` | `x=[1,67] x_lengths=[67] sid=[0]` |
| `logw mean` | 0.608372 ± 0.002 |
| `x_mask` 范围 | `[1.000000,1.000000]` |
| `sum(w_ceil)` | 212 |
| `z_p[0]` | 0.047230 ± 0.0001 |
| `audio` 样本数 | 54272（2.4613 s @ 22050） |
| peak / RMS | 0.760415 ± 0.02 / 0.156838 ± 0.003 |

如果 session 创建就失败：先看完整 ORT 原文，按 `OPERATOR_COVERAGE.md` §4/§5 处理。
如果 logw 均值差很多：多半是喂错模型（比如把 B 组 `mel2wav` 当成 A 组，或 text2dur 传了
别的文件），看 `OnnxTts` 检查签名时打的 input/output 名字。

### 3.2 第二步：G2P 单独验证（不需要模型）

需要 §1.4 的三个 JSON 已 staged。调用：

```kotlin
TtsSelfTest.runG2p(applicationContext).forEach { android.util.Log.i("LivettsTts", "g2p $it") }
```

预期 8 项全 OK，其中包括：

- `おはよう` -> `o↑hayoo` / 15 ids
- `ガンダム` -> `gaNdamɯ` / 15
- `「こんにちは」` -> `ko↑Nniʧiwa` / 21
- `123 456` -> `" "` / 3
- `ーーー` -> `""` / 0
- `あ〜い` -> `ai` / 5
- 默认句 67 ids 与 PC 参考完全一致
- 三个空格被 `isSpeakable()` 拒绝

另外 `G2P loaded:` 这行会打印 `kana=110 accent=197 maxKeyLen=6`：

- 111 条假名规则里 `ー` 被 `load()` 移除，剩 110；
- 198 条 accent 词条里有 1 个重复 key（`ちょっと`），去重后 197。
  这两个数字不是 bug，是数据本身。

若这里失败，而 §3.1 通过：问题一定在 assets 路径或 JSON 解析（`org.json` 路径
在桌面 harness 里没被覆盖，因为桌面没有 Android 的 `org.json` 实现）。

### 3.3 第三步：端到端合成，不播放（确定性数值）

`TtsSelfTest.runEndToEndNoAudio(context)` 会创建真正的 `TtsEngine`，走
G2P -> text2dur -> 对齐 -> noise=0 -> mel2wav，检查：

| 检查 | 期望（PC ORT 1.32.0，noise_scale=0） |
|---|---|
| ids | 默认句 67 个，与 `probe\g2p.py` 一致 |
| `Y` | 239 |
| 样本数 | 61184（2.774785 s） |
| peak | 0.733715 ± 0.02 |
| RMS | 0.183675 ± 0.003 |
| 短输入兜底 | 未触发 |

注意这两组基线的区别，别混：

- §3.1 用的是 `v2_io.npz` 的 67 个 id（pyopenjtalk 风格，含 2 个空格 token），Y=212；
- §3.3 用的是**我们的 G2P** 产出的 67 个 id，Y=239。
  两者 T 相同纯属巧合，ids 内容不同。

### 3.4 第四步：出声

```kotlin
// 后台线程调用；say() 会阻塞到播放结束
val engine = TtsEngine.create(applicationContext)
engine.warmUp()
val pcm = engine.say("おはよう、今日も一緒に頑張ろうね")
```

预期：

- log `synth: ids=67 T=67 Y=239 samples=61184 ...`；
- `played 61184 samples (2.7748 s) in ~2800 ms`（play 用的是真实播放头轮询，
  2.77 s 音频应返回 2775-3000 ms；明显偏小说明 `AudioTrack` 提前结束，需要查）；
- 默认 `noise_scale=0.667`，PCM 与 §3.3 的 noise=0 不同是正常的（时长/样本数相同）。

如果听到的是 0.1 s 噪声：说明触发了短输入兜底或 G2P 只产出空格，
检查 `synth` 日志里的 `Y` 与 `short-input fallback engaged` 警告。

NAN/静音：若 `mel2wav peak` 明显 < 0.1，优先怀疑 `y_mask` 或模型文件版本；
`OnnxTts` 固定写全 1.0，且 session 签名检查会核对 `z_p/y_mask/sid` 与 `audio`。

### 3.5 第五步：性能与内存（真机/模拟器各一次）

采集（与 `SPEC.md` §8.2 对表）：

| 指标 | 怎么量 | 关注点 |
|---|---|---|
| text2dur / mel2wav 各自耗时 | `synth:` 日志已有 | PC 4 线程 7.2 / 395.5 ms；App 上先看量级 |
| RTF | `total_ms / (samples/22050*1000)` | fp32 预期 0.7-0.9（真机），模拟器会更快或更慢取决于主机 |
| 冷启动到第一次出声 | 首次 `warmUp` + `say` 计时 | 115 MB asset 复制到 `filesDir` 只发生一次 |
| 内存 | `adb shell dumpsys meminfo com.livetts.android` | 两个 session + 115 MB 模型 |
| 线程 | `OnnxTts` 默认 intra=4、inter=1 | 与 LLM 的 4 线程叠加不要超过大核数 |

第一次运行会在 `filesDir/tts-models/` 落两份模型（115 MB）。
若 `adb shell df` 显示空间不足，复制会抛带路径的 `TtsSetupException`。

---

## 4. 与 A4（提醒）的交互

- **主线程**：`TtsEngine.say()` / `warmUp()` / `synthesize()` 都是阻塞语义，
  必须从后台线程调用。引擎内部用单线程 executor 串行化，但**不会**替调用方切线程。
  A4 的提醒触发若在主线程，务必 `Thread`/协程 IO 派发。
- **音频焦点**：`AudioOut` 每次播放请求
  `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`，失焦时停止播放并提前返回（**不会自动续播**）。
  如果 A4 的提醒音/闹钟与 TTS 同时响，预期是 TTS 被压低或暂停；产品是否要"恢复播放"
  需要 A4/A5 一起定，当前代码只保证不串音、不卡死。
- **通知/前台服务**：TTS 播放没有前台服务，App 退到后台时长时间合成可能被系统限制；
  这属于后续播放器/会话层设计，不在本轮范围。
- **测试建议**：A4 的提醒触发 + 同时 `say` 一句，检查 logcat 是否有
  `audio focus not granted` 或 `audio focus lost, stopping playback`，以及 UI 是否卡顿。

---

## 5. 失败矩阵（按症状查）

| 症状 | 最可能原因 | 处理 |
|---|---|---|
| `Could not resolve com.microsoft.onnxruntime...` | 网络/代理/离线 cache | 检查 `mavenCentral()`；预拉依赖 |
| `Manifest merger failed ... TelemetryInitializer` | `tools:node="remove"` 写法/命名空间 | 按 `GRADLE_SNIPPET.md` §3.3；只保留 name+remove 再试 |
| `Unresolved reference: ai.onnxruntime` | 依赖没加或没同步 | §1.2 |
| `APK asset 'vits/meta.json' is missing` | G2P 数据没 staging | §1.4 |
| `OrtSession creation failed ... No Op registered for ...` | 算子覆盖（或包选错） | `OPERATOR_COVERAGE.md` §4/§5；先确认不是 mobile 包 |
| `Unexpected input data type ... expected (tensor(int64))` | 传了 IntArray/int32 | 代码已统一 `LongArray`/`LongBuffer`，出现说明被改过 |
| `logw mean` 与 0.608/0.682 差很多 | 喂错模型 / `x_lengths` 改错 / 布局转置 | 看 session 签名日志；确认 `x_lengths` 由 `ids.size` 生成 |
| 合成成功但 PCM 接近 0 | `y_mask` 被改 / 模型文件不对 | `OnnxTts.mel2Wav` 固定全 1，检查是否被替换 |
| 播放立即返回、尾音被截 | 播放头轮询/设备行为 | 看 `playback watchdog` / `played ... in N ms`；必要时改 `setNotificationMarkerPosition` |
| 主线程卡顿/ANR | 在主线程 `say()` | 移到后台线程 |
| 安装失败 `INSTALL_FAILED_INSUFFICIENT_STORAGE` | APK 232 MB + 模型复制 115 MB | 清模拟器空间/换 ABI split |

---

## 6. 回滚

1. 删 `app/src/main/java/com/livetts/android/tts/` 整个目录；
2. 删依赖行；
3. 撤掉 Manifest 的 `tools` 属性/两条 remove/一个 provider remove；
4. 撤掉 `stageExternalAssets` 的 G2P 片段；
5. `pwsh -File scripts\build-apk.ps1` 回到 P1 空壳 + A4 功能。

A2 没有改 `app/`，所以回滚只需要处理本次合并的 4 处，不涉及 A1 的 JNI/CMake。

---

## 7. 明确未验证/待定（不要当成已完成）

| # | 项 | 状态 | 怎么验 |
|---|---|---|---|
| 1 | ORT 在 Android ABI 上的 kernel 注册 | **未验证**（静态 38/38，设备未跑） | §3.1 session 创建 |
| 2 | AudioTrack 22050 直出的延迟/音质 | **未验证** | §3.4 + 设备听感 |
| 3 | 播放头轮询在真机上的行为 | **未验证**（模拟器未测） | §3.4 的 `played ... ms` |
| 4 | 真机 fp32 的 RTF | **未验证**（SPEC 推测 0.7-0.9） | §3.5 |
| 5 | 内存峰值 | **未验证** | `dumpsys meminfo` |
| 6 | `sid=1` 是否开放 | **未实现**（代码只允许 0） | 产品决策 + 试听 |
| 7 | 多角色卡路径解析 | **未实现**（`TODO(multi-card)`） | 后续任务 |
| 8 | 流式分句/预合成 | **只提供了 `saySentences()`**，未接入上层 | A5/会话层 |
| 9 | 每句是否换随机种子 | **已固定 seed**（可复现优先） | 产品听感决定 |
| 10 | 遥测彻底关闭 | 已删 provider + setTelemetry(false)，**ORT 自建 `--no_telemetry` 未做** | 见 `GRADLE_SNIPPET.md` §3.3 |
| 11 | 16-bit vs ENCODING_PCM_FLOAT | 本轮按任务要求用 16-bit | 听感/延迟对比 |
| 12 | 长句（>40 字） | 未在设备上测 | §3.5 加 40/60/80 字 |
| 13 | 数字/拉丁字母被 G2P 丢弃 | 已知行为（SPEC §6.7） | 产品层做文本改写 |
| 14 | A4 提醒与 TTS 的焦点协同 | 未联测 | §4 |

---

## 8. 一句话顺序

> 先复制 6 个 `.kt` -> 加依赖 -> 改 Manifest（删网络/遥测）-> staging 三个 JSON
> -> 构建 -> `runOnnxOnly`（算子门禁）-> `runG2p`（词典/解析）-> `runEndToEndNoAudio`（数值）
> -> `say`（出声）-> 性能/内存/与 A4 联测。
