# TTS 集成证据（A7：把 staging 落成真代码并在设备上出声）

本目录是 A7 这一棒的原始证据，不是结论摘要。每道门禁都能从这里的文件复核，
复核命令见文末「复现」。

## 0. 环境与被测包

| 项 | 值 |
|---|---|
| 仓库 / 分支 | `<repo>` / `master` |
| 设备 | `<emulator>`，Android 13（API 33），`x86_64`，启动参数含 `-no-audio`（听不到声音，只能靠数据） |
| APK | `app-debug.apk`，231,534,640 B（231.53 MB 十进制 / 220.81 MiB） |
| APK SHA256 | `129118BC3E599912F37CF2074FCA4061F8A2E559D607A5A9A46D11710684DE8C` |
| ORT | `com.microsoft.onnxruntime:onnxruntime-android:1.32.0`（完整版 AAR，非 mobile） |
| 自检触发 | 首页按钮「跑 TTS 设备自检（出声）」，后台线程，顺序 `runOnnxOnly -> runG2p -> runEndToEndNoAudio -> say` |

日志：`logcat-selftest.txt`（`adb logcat -s LivettsTts:I` 全量，107 行）。
数值基线来源：`docs/tts/kotlin/INTEGRATION.md` §3.1 / §3.3（PC ORT 1.32.0）。

## 1. 门禁 A：算子覆盖（两个 OrtSession 成功创建）

`OnnxTts.open()` 建 session 是缺算子的硬门禁，缺失 kernel 会在这一步抛
`OrtException`（`No Op registered for ...`）。实测原文：

```
12-11 15:25:35.415  5795  5828 I LivettsTts: ONNX Runtime 1.32.0
12-11 15:25:35.719  5795  5828 I LivettsTts: session hk416.text2dur.onnx (26 MB) in 299 ms
12-11 15:25:35.940  5795  5828 I LivettsTts: session hk416.mel2wav.onnx (88 MB) in 217 ms
12-11 15:25:35.940  5795  5828 I LivettsTts: TTS sessions ready
```

自检第一项 `onnx.open (operator coverage gate)` 为 OK，三次独立 `open()`（onnx-only、
e2e、say 各一次）全部成功，无任何 `OrtException`。

**结论：PASS**。`OPERATOR_COVERAGE.md` §1.2 要求的「session 创建」在 Android x86_64
ABI 上成立，不再只是静态字符串证据。

## 2. 门禁 B：数值与参考一致

### 2.1 `runOnnxOnly()`：`v2_io.npz` 的 67-id 输入（PC 与设备同源比对）

| 检查 | PC 基线（ORT 1.32.0） | 设备实测 | 偏差 | 结论 |
|---|---|---|---|---|
| `text2dur tokens` | 67 | 67 | 0 | OK |
| `logw mean` | 0.608372390 | 0.608372 | < 1e-6 | OK |
| `x_mask` 范围 | 1.0 / 1.0 | [1.000000, 1.000000] | 0 | OK |
| `sum(w_ceil)` = `Y` | 212 | 212 | 0 | OK |
| `z_p` 元素数 | 192*212 = 40704 | 40704 | 0 | OK |
| `z_p[0]` | 0.047230 | 0.047230 | < 1e-6 | OK |
| `audio` 样本数 | 54272 | 54272 | 0 | OK |
| peak | 0.760415 | 0.760415 | < 1e-6 | OK |
| RMS | 0.156838 | 0.156838 | < 1e-6 | OK |

日志原文：

```
12-11 15:25:35.968 I LivettsTts: text2dur T=67 in 27 ms; logw mean=0.608372 min=-0.670078 max=3.489336; x_mask range=[1.000000,1.000000]
12-11 15:25:36.439 I LivettsTts: mel2wav Y=212 -> 54272 samples (2.461315 s) in 468 ms; peak=0.760415 rms=0.156838
12-11 15:25:36.468 I LivettsTts: selftest OK   duration frames  sum(w_ceil)=212 expected=212
12-11 15:25:36.468 I LivettsTts: selftest OK   align z_p[0]  got=0.047230 expected=0.047230
```

### 2.2 `runG2p()`：词典与 8 条向量

`G2P loaded: kana=110 accent=197 maxKeyLen=6`，8 项全 OK：`おはよう` -> `o↑hayoo`/15、
`ガンダム` -> `gaNdamɯ`/15、`「こんにちは」` -> `ko↑Nniʧiwa`/21、`123 456` -> `" "`/3、
`ーーー` -> `""`/0、`あ〜い` -> `ai`/5、默认句 67 ids 与 PC 完全一致、三空格被
`isSpeakable()` 拒绝。这是 `TtsEngine.create()` 之前「词典缺 asset 就会抛
`TtsSetupException`」那条缺口的直接反证。

### 2.3 `runEndToEndNoAudio()`：G2P -> text2dur -> align -> mel2wav，noise_scale=0

| 检查 | PC 基线 | 设备实测 | 偏差 | 结论 |
|---|---|---|---|---|
| ids | 67 | 67 | 0 | OK |
| `Y` | 239 | 239 | 0 | OK |
| 样本数 | 61184 | 61184 | 0 | OK |
| 时长 | 2.774785 s | 2.774785 s | 0 | OK |
| peak | 0.733715 | 0.733715 | < 1e-6 | OK |
| RMS | 0.183675 | 0.183675 | < 1e-6 | OK |
| 短输入兜底 | 未触发 | `fallback=false` | - | OK |

```
12-11 15:25:37.406 I LivettsTts: synth: ids=67 T=67 Y=239 samples=61184 g2p=1ms t2d=11ms align=1ms m2w=535ms total=548ms
12-11 15:25:37.406 I LivettsTts: mel2wav Y=239 -> 61184 samples (2.774785 s) in 533 ms; peak=0.733715 rms=0.183675
```

**结论：PASS**。整数关系（Y、样本数）精确成立；浮点量在设备上与 PC 打印精度内
完全一致（同一 ORT 版本、同一 fp32 图）。

## 3. 门禁 C：产出的音频不是静音

模拟器带 `-no-audio`，所以用 WAV 落盘 + 拉回本机 + Python 实测。两个文件：

| 文件 | 来源 | 用途 |
|---|---|---|
| `tts-selftest.wav` | `noise_scale=0` 的完整合成（与 PC 基线同参数） | 直接和 A2 基线对表 |
| `tts-say.wav` | `say()` 实际交给 AudioTrack 播放的 PCM（`noise_scale=0.667` 产品默认） | 证明「真正播出去的那份」也不是静音 |

设备路径：`/data/data/com.livetts.android/files/tts-selftest.wav` 与 `tts-say.wav`，
各 122,412 B。拉取方式：

```powershell
adb -s <emulator> exec-out run-as com.livetts.android cat files/tts-selftest.wav > tts-selftest.wav
adb -s <emulator> exec-out run-as com.livetts.android cat files/tts-say.wav      > tts-say.wav
```

`python docs/tts/evidence/verify_wav.py ...` 实测（`verify_wav.txt` 原文）：

| 指标 | A2 基线 | `tts-selftest.wav` | 偏差 | `tts-say.wav` | 偏差 |
|---|---|---|---|---|---|
| 采样率 | 22050 Hz | 22050 Hz | 0 | 22050 Hz | 0 |
| 声道 / 位深 | mono / 16-bit | mono / 16-bit | 0 | mono / 16-bit | 0 |
| 样本数 | 61184 | 61184 | 0 | 61184 | 0 |
| 时长 | 2.774785 s | 2.774785 s | 0.000000 s | 2.774785 s | 0.000000 s |
| peak | 0.733715 | 0.733726 | +0.000011 | 0.863277 | +0.129562 |
| RMS | 0.183675 | 0.183675 | -0.000000 | 0.182823 | -0.000851 |

说明：

- `tts-selftest.wav` 的 peak/RMS 与基线在 int16 量化精度内一致（peak 差 1.1e-5 = 半个 LSB），
  时长与样本数精确一致；
- `tts-say.wav` 的 peak 更高（0.863 vs 0.734）是 `noise_scale=0.667` 注入了随机噪声、
  削掉了浮点最大值的结果，RMS 基本不变（-0.00085），不是另一条管线；
- 两个文件 RMS 都在 0.18 量级、peak 在 0.7-0.9 之间，**离 0 很远**，不是静音；
- `zero_ratio` 约 0.26 是 16-bit 量化下大量小幅值样本舍入到 0 的正常现象（A2 的 PC
  WAV 同样如此），不能当作静音指标；静音应以 RMS/peak 判定。

播放侧同时证明 `AudioOut.playBlocking` 的播放头轮询正常（不是提前返回）：

```
12-11 15:25:39.057 I LivettsTts: AudioTrack ready: 22050 Hz mono 16-bit, buffer=122368 B
12-11 15:25:41.801 I LivettsTts: played 61184 samples (2.7747845804988662 s) in 2742 ms
12-11 15:25:41.801 I LivettsTts: say ok: T=67 Y=239 2.7747845804988662 s total=404 ms play=2742 ms
```

2.775 s 音频返回 2742 ms，未触发 2 s watchdog、无 `audio focus lost`。

**结论：PASS**。

## 4. 隐私 / 离线：删掉 ORT 的 INTERNET 与遥测 Provider

`aapt2 dump permissions` 原文见 `aapt-permissions.txt`，**没有 INTERNET，也没有
ACCESS_NETWORK_STATE**，只剩提醒模块的 6 条权限：

```
package: com.livetts.android
uses-permission: name='android.permission.USE_EXACT_ALARM'
uses-permission: name='android.permission.POST_NOTIFICATIONS'
uses-permission: name='android.permission.RECEIVE_BOOT_COMPLETED'
uses-permission: name='android.permission.USE_FULL_SCREEN_INTENT'
uses-permission: name='android.permission.VIBRATE'
uses-permission: name='android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS'
permission: com.livetts.android.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION
uses-permission: name='com.livetts.android.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'
```

合并后 Manifest（`manifest-merged-xmltree.txt`）里唯一的 provider 是
`androidx.startup.InitializationProvider`，`ai.onnxruntime.TelemetryInitializer` 已被
`tools:node="remove"` 剔除；`dumpsys package` 里也搜不到任何 `onnxruntime` 组件。
代码侧 `OnnxTts.open()` 的 `env.setTelemetry(false)` 正常执行（失败会打
`setTelemetry(false) failed` warning，日志里没有）。

**结论：PASS**，满足 `docs/network/NETWORK_POLICY.md` 的纯离线构建验收（§3.6）。

## 5. APK 体积

| 项 | 值 |
|---|---|
| 当前 APK | 231,534,640 B（231.53 MB / 220.81 MiB） |
| A2 预估 | 231.7 MB（150,230,736 + 81,509,592） |
| 差 | -205,688 B（TTS 类 + 3 个 JSON + Manifest 变化，量级符合预期） |
| ORT 打包体积 | arm64: 36,307,776 + 91,808；x86_64: 44,970,176 + 88,248 |

明细见 原始 dump（原始 dump 含其它应用与设备信息，未随仓库发布；关键行摘录见正文）。

## 6. 文件清单

| 文件 | 内容 |
|---|---|
| `logcat-selftest.txt` | `adb logcat -s LivettsTts:I`，本次自检全量 107 行 |
| `tts-selftest.wav` / `tts-say.wav` | 从设备 filesDir 拉回的两份 PCM |
| `verify_wav.py` / `verify_wav.txt` | WAV 度量脚本与实测输出 |
| `aapt-permissions.txt` | `aapt2 dump permissions`（无 INTERNET） |
| `manifest-merged-xmltree.txt` | `aapt2 dump xmltree`（provider 已删） |
| 原始 dump（原始 dump 含其它应用与设备信息，未随仓库发布；关键行摘录见正文） | 安装后包的权限/组件快照 |
| 原始 dump（原始 dump 含其它应用与设备信息，未随仓库发布；关键行摘录见正文） | APK 大小、SHA256、asset/lib 明细、源文件行数 |
| `selftest-screen.png` / `ui-selftest.xml` | 自检开始时界面顶部（按钮 + 前几项结果） |
| `selftest-screen-bottom.png` / `ui-selftest-bottom.xml` | 同一界面向下滚动后的尾部，含 `e2e => PASS`、两个 WAV 路径与 `result PASS in 6504 ms` |

## 7. 复现

```powershell
# 1. 构建（含 ORT 与 G2P staging）
powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts\build-apk.ps1

# 2. 安装并启动
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& $adb -s <emulator> install -r -t app\build\outputs\apk\debug\app-debug.apk
& $adb -s <emulator> logcat -c
& $adb -s <emulator> shell am start -n com.livetts.android/.MainActivity

# 3. 点首页按钮「跑 TTS 设备自检（出声）」（uiautomator 里 bounds=[53,433][592,559]）
& $adb -s <emulator> shell input tap 322 496

# 4. 收证据
& $adb -s <emulator> logcat -d -v threadtime -s LivettsTts:I > logcat-selftest.txt
cmd /c "$adb -s <emulator> exec-out run-as com.livetts.android cat files/tts-selftest.wav > tts-selftest.wav"
python docs\tts\evidence\verify_wav.py tts-selftest.wav tts-say.wav
& (Join-Path $buildTools 'aapt2.exe') dump permissions app\build\outputs\apk\debug\app-debug.apk
```

首次运行会把 115 MB 模型从 APK asset 复制到 `filesDir/tts-models/`（日志里
`materialised ...` 两行），之后复用；整轮自检在模拟器上约 6.5-7.7 s。
