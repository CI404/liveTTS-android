# ONNX Runtime 依赖与打包配置（片段，不改工程文件）

> 本轮 A2 **不跑 Gradle、不改 `app/`**。本文只给"合并时贴到哪里、为什么"。
> 由 lead 在 A4 的提醒功能合入后统一应用并构建。
>
> 目标：`com.microsoft.onnxruntime:onnxruntime-android` + 现有 ABI/打包策略，
> 不破坏 A1 的 llama JNI、不破坏 `docs\network\NETWORK_POLICY.md` 的离线承诺。
>
> 所有版本、ABI、ELF 数据都是在 2026-12-11 对 Maven Central 上的
> `onnxruntime-android-1.32.0.aar` 实测的，不是凭印象。

---

## 0. 最小改动清单（4 处）

| # | 文件 | 改什么 | 必要性 |
|---|---|---|---|
| 1 | `app/build.gradle.kts` `dependencies {}` | 加一行 ORT 依赖 | 必需 |
| 2 | `app/src/main/AndroidManifest.xml` | 删掉 AAR 合入的 `INTERNET` / `ACCESS_NETWORK_STATE` 权限和遥测 Provider | **离线构建必需** |
| 3 | `app/build.gradle.kts` `stageExternalAssets` | 把 `meta.json` + 两个 G2P 词典打进 `assets/vits/` | **TTS 能跑必需**（当前缺失） |
| 4 | 无 | `abiFilters` / `useLegacyPackaging` 保持现状即可 | 已正确 |

不需要：`jniLibs.pickFirsts`、`packaging.resources.excludes`、NDK 改动、CMake 改动。

---

## 1. 依赖坐标与版本（已查证）

### 1.1 结论

```kotlin
// app/build.gradle.kts  dependencies { ... }
implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
```

- 版本：**1.32.0**
- 依据 1：Maven Central `maven-metadata.xml` 显示 `latest=1.32.0`、`release=1.32.0`，
  `lastUpdated=20261113101826`
  （<https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/maven-metadata.xml>）。
- 依据 2：POM 的 `description` 原文 "It includes support for **all types and operators**,
  for ONNX format models. All standard ONNX models can be executed with this package."
  （<https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/1.32.0/onnxruntime-android-1.32.0.pom>）。
- 依据 3：**PC 探针用的就是 onnxruntime 1.32.0**（`probe\out\run_tts.txt` 第一行
  `onnxruntime 1.32.0 / numpy 2.5.5`）。选同一版本，`probe\validate_ref.py` 的
  `max_abs_err=0.0` 和 `TtsSelfTest` 里的数值基线才是同源可比。
- AAR 实测：59,335,382 B，
  SHA256 `8E8DBB412ED4939675A157702F0C1E3621B436A645AF7F7244536AC20BFAD628`，
  `AndroidManifest.xml` 里 `minSdkVersion=24`（工程 `minSdk=26`，兼容）。

### 1.2 为什么不用 `onnxruntime-mobile`

- `onnxruntime-mobile` 最新只到 **1.18.0**
  （<https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-mobile/maven-metadata.xml>），
  且是精简算子集；ORT 1.19 起官方已不再发布 mobile 包
  （<https://github.com/microsoft/onnxruntime/pull/20941>）。
- A 组需要 `Trilu` / `LayerNormalization` / `Softplus` / `Erf` / `GreaterOrEqual` 等，
  精简包覆盖不了。详见 `docs\tts\kotlin\OPERATOR_COVERAGE.md`。

### 1.3 兼容性

- AAR 的 Java 类是 **class file major 61（Java 17 bytecode）**。工程是 AGP 8.9.1 + JDK 21，
  D8 支持；但不要再降 AGP/JDK，否则可能报 `Unsupported class file major version 61`。
- ORT 的 `.so` 使用 `p_align=16384`（16 KB），满足 Android 15+ 的 16 KB page 设备；
  这与 `packaging.jniLibs.useLegacyPackaging = false` 的目标一致。
- AAR 自带 `proguard.txt`（keep 遥测类），构建时自动合并；当前 debug/release 都没开
  minify，不额外处理。

---

## 2. `android {}` 里需要什么

### 2.1 保持现状即可的部分

```kotlin
android {
    namespace = "com.livetts.android"
    compileSdk = 36

    defaultConfig {
        minSdk = 26                    // ORT AAR 要求 >= 24
        targetSdk = 36
        ndk {
            // 现状，不要改：llama JNI 只有这两个 ABI 的 .so
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    packaging {
        jniLibs {
            // 现状，保持 false（= 不压缩、页对齐存放）
            useLegacyPackaging = false
        }
    }
}
```

`abiFilters` 与 ORT AAR 的 ABI 覆盖关系：

| ABI | AAR 是否提供 | 工程是否会打包 | 说明 |
|---|---|---|---|
| `arm64-v8a` | 是 | **是** | 真机 |
| `x86_64` | 是 | **是** | `<emulator>` |
| `armeabi-v7a` | 是 | 否（被 abiFilters 过滤） | A1 的 llama JNI 也没有 v7a，本来就不支持 |
| `x86` | 是 | 否（被过滤） | 32 位模拟器才需要 |

所以 **不需要为 ORT 改 `abiFilters`**；AGP 会只挑出两个 ABI 的 `.so` 打包。

### 2.2 `jniLibs.pickFirsts`：不需要，而且现在加是错的

A2 对 AAR 做了逐条检查（1.32.0，42 个 entry）：

```
jni/arm64-v8a/libonnxruntime.so          36,307,784
jni/arm64-v8a/libonnxruntime4j_jni.so       122,192
jni/armeabi-v7a/libonnxruntime.so        25,791,836
jni/armeabi-v7a/libonnxruntime4j_jni.so      89,588
jni/x86/libonnxruntime.so                43,328,156
jni/x86/libonnxruntime4j_jni.so             102,684
jni/x86_64/libonnxruntime.so             44,970,184
jni/x86_64/libonnxruntime4j_jni.so          109,432
```

**AAR 里没有 `libc++_shared.so`。** 对 `libonnxruntime.so` 全文件搜索
`libc++_shared` 的命中数是 **0**；ELF `DT_NEEDED` 只有系统库：

```
libonnxruntime.so     -> libdl.so liblog.so libandroid.so libm.so libc.so
libonnxruntime4j_jni.so -> libonnxruntime.so libm.so libdl.so libc.so
```

即 ORT 静态链接了自己的 libc++。A1 的 llama JNI 用
`-DANDROID_STL=c++_static`（`scripts\build-llama.ps1:124`），同样是静态。
两个 `.so` 各带一份 libc++，**互不共享 C++ 对象，只通过 JNI 边界传 Java 类型**，
不存在 ODR/重复 `.so` 冲突。

结论：

- **不要**加 `pickFirsts += "**/libc++_shared.so"`，现在没有任何重复文件，加了反而掩盖问题；
- 如果将来某个依赖开始带 `libc++_shared.so`（构建报
  `More than one file was found with OS independent path 'lib/*/libc++_shared.so'`），
  再加这一行，并确认**只有一份**被加载；
- `packaging.resources.excludes` 目前也不需要：AAR 的 `headers/*.h` 不会进 APK，
  AAR 里没有会冲突的 `META-INF` 资源。等真的出现 `Duplicate resources` 再加。

### 2.3 `.onnx` 要不要 `noCompress`

不用改。实测当前 debug APK：

```
assets/vits/onnx/hk416.mel2wav.onnx   92,655,273 -> 86,661,323 (deflate)
assets/vits/onnx/hk416.text2dur.onnx  28,245,258 -> 26,076,523 (deflate)
```

默认压缩省 ~10.2 MB APK。`OnnxTts` 第一次启动会把 asset 流式复制到
`filesDir/tts-models/`（只做一次），压缩带来的解压开销是一次性的，可以接受。

如果将来想省首次启动时间，可以加：

```kotlin
androidResources {
    noCompress += "onnx"    // APK +约 10.2 MB，首次复制略快
}
```

二者只能选一个，别同时做 default 压缩和 noCompress 的重复实验。

---

## 3. Manifest：AAR 会合入权限和遥测 Provider（必须处理）

### 3.1 AAR 自带的 AndroidManifest.xml（原文）

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="ai.onnxruntime">
    <uses-sdk android:minSdkVersion="24" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
    <uses-permission android:name="android.permission.INTERNET" />
    <application>
        <provider
            android:name="ai.onnxruntime.TelemetryInitializer"
            android:authorities="${applicationId}.onnxruntime_telemetry_initializer"
            android:exported="false"
            android:initOrder="100" />
    </application>
</manifest>
```

这与工程的离线承诺直接冲突：

- `docs\network\NETWORK_POLICY.md` NET-06 禁止"任何在 `Application.onCreate` 或启动路径里
  发起请求的第三方库"；
- §3.6 的纯离线构建验收是 `aapt dump permissions` 里**没有** `android.permission.INTERNET`。

### 3.2 遥测确实会被启用（不是纸面风险）

- ORT 官方 `docs/Privacy.md`：官方构建（含 Android）**默认开启** 1DS 遥测，
  通过 HTTPS 上报 trace events；但**可用 API/环境变量关闭**
  （<https://github.com/microsoft/onnxruntime/blob/main/docs/Privacy.md>）。
- A2 在 1.32.0 的 `libonnxruntime.so` 里直接找到了上报端点字符串：
  `mobile.events.data.microsoft.com/OneCollector/1.0/`，以及 `ORT_DISABLE_TELEMETRY`。
- AAR 的 `TelemetryInitializer.onCreate()` 字节码：`System.loadLibrary("onnxruntime")`
  并 `new ai.onnxruntime.telemetry.HttpClient(...)`。**ContentProvider 在
  `Application.onCreate` 之前自动执行**，所以等 App 代码里再关就晚了。

### 3.3 处理方式（两件事都做）

**(a) 从合并后的 Manifest 里删掉它们。** 在 `app/src/main/AndroidManifest.xml`：

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <!-- ORT AAR 会合入这两个权限；离线构建不允许 INTERNET -->
    <uses-permission android:name="android.permission.INTERNET" tools:node="remove" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" tools:node="remove" />

    <application ...>
        <!-- 禁止 ORT 在进程启动时创建遥测客户端 -->
        <provider
            android:name="ai.onnxruntime.TelemetryInitializer"
            android:authorities="${applicationId}.onnxruntime_telemetry_initializer"
            android:exported="false"
            tools:node="remove" />
        ...
    </application>
</manifest>
```

**(b) 代码里显式关闭。** `OnnxTts.open()` 已经调用：

```kotlin
val env = OrtEnvironment.getEnvironment(OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING, "LivettsTts")
env.setTelemetry(false)   // 失败只记 warning，不阻断合成
```

**删 Provider 不会破坏 ORT 的加载**：`OrtEnvironment` 的静态初始化里调用
`OnnxRuntime.init()`，后者自己完成 `System.loadLibrary`（已用 javap 核对 AAR 的
`classes.jar`），不依赖这个 ContentProvider。Provider 只负责遥测初始化。

为什么两件都做：删 Provider 挡住"启动即初始化"，`setTelemetry(false)` 挡住"真正用 ORT 时"。
ORT 文档同时说明：API 只能压掉非必要事件，**在调用 API 之前可能已经发出一个最小的初始化事件**。
所以对"纯离线构建"，最终防线是**没有 INTERNET 权限**（请求直接失败）。

若要连"尝试上报"都不允许，剩下两条路（本轮不做，记录决策）：

- 用 `--no_telemetry` 自建 ORT（见 `OPERATOR_COVERAGE.md` §5.4）；
- 在第一个 ORT 调用前，用已有的 `libllama_jni.so` 暴露一个 `setenv("ORT_DISABLE_TELEMETRY","1",1)`
  的 JNI 函数（需要改 `native/` 和 `LlamaNative`，超出 A2 范围）。

### 3.4 验证命令

```powershell
# 纯离线构建验收：输出里不能有 INTERNET
$buildTools = Get-ChildItem "$env:LOCALAPPDATA\Android\Sdk\build-tools" -Directory |
    Sort-Object Name -Descending | Select-Object -First 1
& (Join-Path $buildTools.FullName 'aapt2.exe') dump permissions `
    app\build\outputs\apk\debug\app-debug.apk

# 依赖树里确认版本
.\gradlew.bat :app:dependencies --configuration debugRuntimeClasspath |
    Select-String -Pattern 'onnxruntime'
```

---

## 4. G2P 词典与 meta.json：**当前打包里缺这三个文件**

### 4.1 现状（实测）

`app/build.gradle.kts` 的 `stageExternalAssets` 目前只把：

- `entry/src/main/resources/rawfile/web` -> `assets/web/...`
- `<assets-dir>/vits/onnx/v2/hk416.{text2dur,mel2wav}.onnx` -> `assets/vits/onnx/...`

实际 `app\build\stagedAssets\` 里只有 `web/` 和 `vits/onnx/` 两类，
**没有 `vits/meta.json`，也没有 `vits/tts/*.json`**。

而 `docs\tts\kotlin` 的 G2P 需要三个 asset：

```
assets/vits/meta.json                     960 B   SHA256 D187EA8EC95912337C77C49C02F671481690C5021CA5BF0BB61BD244A00A39AA
assets/vits/tts/accent_dict.json       13,713 B   SHA256 3901C1952C145A4CE5D0B9EE48208FEF68D48566D9F3B0ABEC4A92FF9AC40C7D
assets/vits/tts/kana_phoneme.json       9,371 B   SHA256 BC536CF0DBDCA6271FD374F684FB36D99ACFCF04DEB4534C3D973D446C0E52BC
```

不补的后果：`TtsEngine.create()` 抛 `TtsSetupException`，消息会直接指出缺哪个 asset 和怎么补
（不会静默无声）。`TtsSelfTest.runOnnxOnly()` 不需要它们，可以先单独验证 ONNX。

### 4.2 片段：在 `stageExternalAssets` 里加一段

`resolvedSourceRoot` / `File` 在 `app/build.gradle.kts` 里已经有，直接复用：

```kotlin
val stageExternalAssets = tasks.register<Sync>("stageExternalAssets") {
    // ... 现有的 web / onnx 代码不动 ...

    // G2P 数据 + 卡元数据：小文件，但仍然从源工程取，避免仓库里出现第二份
    val cardModelsDir: File? = resolvedSourceRoot
        .takeIf { it.isNotEmpty() }
        ?.let { File(it, "entry/src/main/resources/rawfile/models/hk416") }
        ?.takeIf { it.isDirectory }

    if (cardModelsDir != null) {
        from(File(cardModelsDir, "meta.json")) { into("vits") }
        from(File(cardModelsDir, "tts")) {
            include("accent_dict.json", "kana_phoneme.json")
            into("vits/tts")
        }
    }
}
```

产物路径与 `TtsConfig` 的常量一一对应：

| 源文件 | APK 内路径 | `TtsConfig` 常量 |
|---|---|---|
| `models/hk416/meta.json` | `assets/vits/meta.json` | `ASSET_META` |
| `models/hk416/tts/accent_dict.json` | `assets/vits/tts/accent_dict.json` | `ASSET_ACCENT_DICT` |
| `models/hk416/tts/kana_phoneme.json` | `assets/vits/tts/kana_phoneme.json` | `ASSET_KANA_TABLE` |
| `vits/onnx/v2/hk416.text2dur.onnx` | `assets/vits/onnx/hk416.text2dur.onnx` | `ASSET_TEXT2DUR` |
| `vits/onnx/v2/hk416.mel2wav.onnx` | `assets/vits/onnx/hk416.mel2wav.onnx` | `ASSET_MEL2WAV` |

**注意**：A2 的代码按**当前实际挂载路径**写死为 `vits/onnx/hk416.*.onnx`
（与 `SPEC.md` §0.3 提议的 `onnx/<cardId>/{text2dur,mel2wav}.onnx` 不同）。
多角色卡是后续任务，代码里已用 `TODO(multi-card)` 标注。

如果不想依赖 `<assets-dir>` 存在，也可以把这三个 JSON（共 24,044 B）直接提交到
`app/src/main/assets/vits/...`；两种方式都能满足 `TtsConfig` 的路径，二选一即可。

---

## 5. 体积与构建时间

### 5.1 APK 体积

当前 debug APK（含 web + ONNX assets，无 ORT）：**150,230,736 B**。

ORT 1.32.0 会增加（`.so` 不压缩，`useLegacyPackaging=false`）：

```
arm64-v8a : 36,307,784 + 122,192 = 36,429,976
x86_64    : 44,970,184 + 109,432 = 45,079,616
合计                               81,509,592  (~77.7 MiB)
```

预计 debug APK 约 **231.7 MB**（十进制）/ 221 MiB。首次 `assembleDebug` 还要从
Maven Central 下载 59.3 MB 的 AAR。

可选优化（不阻塞本轮）：按 ABI split，一次只装一个 ABI，单包减少 ~36-45 MB；
但 emulator 要 x86_64、真机要 arm64-v8a，`scripts\build-apk.ps1` 目前不区分，
合并时先不做。

### 5.2 首次构建可能的等待

- AAR 下载 59.3 MB（网络决定）；
- D8/dex 处理 classes.jar（149 KB）很快；
- `.so` 解压/对齐 81.5 MB；
- APK 安装到 emulator 会明显变慢（150 MB -> 232 MB）。

---

## 6. 一页速查

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
}
```

```xml
<!-- app/src/main/AndroidManifest.xml -->
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">
    <uses-permission android:name="android.permission.INTERNET" tools:node="remove" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" tools:node="remove" />
    <application ...>
        <provider
            android:name="ai.onnxruntime.TelemetryInitializer"
            android:authorities="${applicationId}.onnxruntime_telemetry_initializer"
            android:exported="false"
            tools:node="remove" />
    </application>
</manifest>
```

```kotlin
// app/build.gradle.kts -> stageExternalAssets 内追加（G2P 数据）
val cardModelsDir: File? = resolvedSourceRoot
    .takeIf { it.isNotEmpty() }
    ?.let { File(it, "entry/src/main/resources/rawfile/models/hk416") }
    ?.takeIf { it.isDirectory }
if (cardModelsDir != null) {
    from(File(cardModelsDir, "meta.json")) { into("vits") }
    from(File(cardModelsDir, "tts")) {
        include("accent_dict.json", "kana_phoneme.json")
        into("vits/tts")
    }
}
```

不改：`abiFilters`、`useLegacyPackaging`、`CMakeLists.txt`、`native/`。
不加：`pickFirsts`、`resource excludes`、`noCompress`。
